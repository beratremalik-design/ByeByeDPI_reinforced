/* P11: DoH-резолвер (RFC 8484) ciadpi.
 *
 * Спека patches_D1_D2_spec.md §5 (P5) + зафиксированный дизайн 08.12:
 *  - plain TLS (mbedTLS 3.6.8, vendored subset) МИМО desync-эшелонов;
 *  - HTTP POST wireformat (application/dns-message), id случайный;
 *  - дедлайн ~3 с на попытку; любая неудача → fallback getaddrinfo
 *    (выполняется в proxy.c resolve());
 *  - кэш в памяти: TTL из ответа, cap 600 с, размер 64 записи, чистка
 *    ленивая при вставке (эквивалент таймеру conev — см. README_P11);
 *  - верификация сервера обязательна: встроенные корни (doh_roots.h:
 *    GTS R1-R4, GlobalSign, ISRG X1, Baltimore, DigiCert) + best-effort
 *    системное хранилище; отключение проверки не предусмотрено;
 *  - SNI: домен-эндпоинт → его имя; IP-эндпоинт → известное имя сервиса
 *    (8.8.8.8/8.8.4.4 → dns.google), иначе SNI не отображается и
 *    верификация идёт по IP-SAN (RFC 9525, поддержан mbedTLS 3.6);
 *  - AF_UNSPEC: запрос A; при NODATA (rcode 0, нет A-записей) — один
 *    повтор AAAA; транспортные сбои — сразу fallback (не удваиваем
 *    дедлайн).
 *
 * Потокобезопасность: resolve() вызывается из цикла conev (один поток),
 * но в одном процессе возможны два движка (рабочий + диагностический) —
 * все глобальные состояния под мьютексом.
 *
 * Собирается только с -DDOH_SUPPORT (NDK-сборка и `make DOH=1`).
 */
#ifndef DOH_SUPPORT

typedef int doh_empty_t; /* пустой TU без DOH_SUPPORT */

#else /* DOH_SUPPORT */

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <errno.h>
#include <time.h>
#include <unistd.h>
#include <fcntl.h>
#include <poll.h>
#include <pthread.h>
#include <netdb.h>
#include <netinet/in.h>
#include <sys/socket.h>

#include <mbedtls/entropy.h>
#include <mbedtls/ctr_drbg.h>
#include <mbedtls/error.h>
#include <mbedtls/net_sockets.h>
#include <mbedtls/x509_crt.h>
#include <mbedtls/ssl.h>
#include <mbedtls/debug.h>

#include "doh.h"
#include "error.h"
#include "doh_roots.h"

/* размер структуры адреса по семейству (копия макроса из proxy.h —
 * включать proxy.h нельзя: conev.h переопределяет POLLIN/POLLOUT
 * на epoll-константы, конфликтует с системным <poll.h>) */
#define DOH_SA_SIZE(s) \
    (((const struct sockaddr *)(s))->sa_family == AF_INET6) \
        ? (socklen_t)sizeof(struct sockaddr_in6) \
        : (socklen_t)sizeof(struct sockaddr_in)

#define DOH_TIMEOUT_MS      3000    /* спека §5: ~3 с */
#define DOH_CACHE_N         64
#define DOH_CACHE_TTL_MAX   600     /* спека §5 */
#define DOH_RESP_MAX        16384
#define DOH_BODY_MAX        8192
#define DOH_DEFAULT_PATH    "/dns-query"

/* коды doh_query */
#define DOH_OK        0
#define DOH_NODATA    1  /* ответ 200, rcode 0, но записей нужного типа нет */
#define DOH_ERROR    (-1) /* транспорт/TLS/протокол/сервер */

/* ------------------------- состояние ------------------------- */

struct doh_ep {
    char host[256];       /* хост или IP-литерал (без скобок) */
    char port[8];         /* строковый порт для getaddrinfo */
    uint16_t port_num;
    char path[192];       /* путь запроса, начинается с '/' */
    char tls_name[256];   /* SNI/имя верификации */
    char http_host[288];  /* значение Host: ([v6] в скобках, порт при 443) */
    bool is_ip;
    int family;           /* AF_INET/AF_INET6 для IP-литерала */
    union sockaddr_u addr;
    bool addr_ready;
};

static struct doh_ep ep;
static bool configured;

static mbedtls_entropy_context entropy;
static mbedtls_ctr_drbg_context drbg;
static mbedtls_x509_crt ca;
static mbedtls_ssl_config conf;
static mbedtls_ssl_session saved_sess; /* TLS-сессия для resumption */
static bool have_sess;
static bool tls_ready;

static pthread_mutex_t doh_lock = PTHREAD_MUTEX_INITIALIZER;

struct doh_cache_entry {
    char host[256];
    int af;               /* запрошенный af (ключ) */
    time_t expire;
    union sockaddr_u addr;
};

static struct doh_cache_entry cache[DOH_CACHE_N];
static int cache_n;

/* ------------------------- утилиты ------------------------- */

static int ci_eq(const char *a, const char *b)
{
    while (*a && *b) {
        char ca = *a, cb = *b;
        if (ca >= 'A' && ca <= 'Z') ca += 32;
        if (cb >= 'A' && cb <= 'Z') cb += 32;
        if (ca != cb) return -1;
        a++; b++;
    }
    return (*a || *b) ? -1 : 0;
}

static int64_t now_ms(void)
{
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

static int wait_fd(int fd, short events, int64_t deadline)
{
    int64_t left = deadline - now_ms();
    if (left <= 0) {
        return -1;
    }
    struct pollfd p = { .fd = fd, .events = events, .revents = 0 };
    int r = poll(&p, 1, (int)left);
    return (r <= 0) ? -1 : 0;
}

static void doh_dbg(void *ctx, int level,
        const char *file, int line, const char *str)
{
    (void)ctx;
    (void)level;
    LOG(LOG_L, "mbedtls: %s:%04d: %s", file, line, str);
}

/* SNI для известных IP-эндпоинтов: соединение выглядит как штатный
 * DoH-запрос к соответствующему сервису; сертификат Google отдаёт один
 * и тот же с SNI dns.google и без него, SAN покрывает и IP, и имя
 * (проверено openssl 08.12 и в харнесе P11). */
static const struct { const char *ip; const char *name; } sni_map[] = {
    { "8.8.8.8",              "dns.google" },
    { "8.8.4.4",              "dns.google" },
    { "2001:4860:4860::8888", "dns.google" },
    { "2001:4860:4860::8844", "dns.google" },
    { "1.1.1.1",              "cloudflare-dns.com" },
    { "1.0.0.1",              "cloudflare-dns.com" },
    { "2606:4700:4700::1111", "cloudflare-dns.com" },
    { "2606:4700:4700::1001", "cloudflare-dns.com" },
};

/* ------------------------- разбор URL ------------------------- */

int doh_config(const char *url)
{
    if (!url) {
        return -1;
    }
    memset(&ep, 0, sizeof(ep));

    if (strncmp(url, "https://", 8) != 0) {
        LOG(LOG_E, "doh: url must be https://...\n");
        return -1;
    }
    const char *rest = url + 8;
    const char *slash = strchr(rest, '/');
    size_t hp_len = slash ? (size_t)(slash - rest) : strlen(rest);
    if (!hp_len || hp_len >= 320) {
        return -1;
    }
    char hp[320];
    memcpy(hp, rest, hp_len);
    hp[hp_len] = 0;

    snprintf(ep.path, sizeof(ep.path), "%s",
             slash ? slash : DOH_DEFAULT_PATH);
    if (ep.path[0] != '/') {
        return -1;
    }

    /* host[:port], IPv6 в скобках */
    const char *h = hp;
    size_t hl = 0;
    const char *port_s = 0;
    bool v6 = false;
    if (hp[0] == '[') {
        const char *rb = strchr(hp, ']');
        if (!rb) {
            return -1;
        }
        h = hp + 1;
        hl = (size_t)(rb - h);
        v6 = true;
        if (rb[1] == ':') {
            port_s = rb + 2;
        }
        else if (rb[1] != 0) {
            return -1;
        }
    }
    else {
        const char *colon = strrchr(hp, ':');
        if (colon && colon[1]) {
            hl = (size_t)(colon - hp);
            port_s = colon + 1;
        }
        else {
            hl = strlen(hp);
        }
    }
    if (!hl || hl >= sizeof(ep.host)) {
        return -1;
    }
    memcpy(ep.host, h, hl);
    ep.host[hl] = 0;

    unsigned port = 443;
    if (port_s) {
        char *end = 0;
        long v = strtol(port_s, &end, 10);
        if (*end || end == port_s || v < 1 || v > 65535) {
            return -1;
        }
        port = (unsigned)v;
    }
    ep.port_num = (uint16_t)port;
    snprintf(ep.port, sizeof(ep.port), "%u", port);

    struct in_addr a4;
    struct in6_addr a6;
    if (inet_pton(AF_INET, ep.host, &a4) == 1) {
        ep.is_ip = true;
        ep.family = AF_INET;
    }
    else if (inet_pton(AF_INET6, ep.host, &a6) == 1) {
        ep.is_ip = true;
        ep.family = AF_INET6;
        v6 = true;
    }

    /* Host: для IPv6 — в скобках (RFC 3986); порт — только если не 443 */
    if (ep.port_num == 443) {
        snprintf(ep.http_host, sizeof(ep.http_host),
                 v6 ? "[%s]" : "%s", ep.host);
    }
    else {
        snprintf(ep.http_host, sizeof(ep.http_host),
                 v6 ? "[%s]:%u" : "%s:%u", ep.host, ep.port_num);
    }

    if (!ep.is_ip) {
        snprintf(ep.tls_name, sizeof(ep.tls_name), "%s", ep.host);
    }
    else {
        const char *mapped = ep.host;
        for (size_t i = 0; i < sizeof(sni_map) / sizeof(*sni_map); i++) {
            if (ci_eq(ep.host, sni_map[i].ip) == 0) {
                mapped = sni_map[i].name;
                break;
            }
        }
        snprintf(ep.tls_name, sizeof(ep.tls_name), "%s", mapped);
    }

    configured = true;
    LOG(LOG_S, "doh: endpoint: https://%s%s (tls: %s)\n",
        ep.http_host, ep.path, ep.tls_name);
    return 0;
}

bool doh_enabled(void)
{
    return configured;
}

/* ------------------------- кэш ------------------------- */

static void cache_key(char *dst, size_t dstsz, const char *host)
{
    snprintf(dst, dstsz, "%s", host);
    for (char *c = dst; *c; c++) {
        if (*c >= 'A' && *c <= 'Z') {
            *c += 32; /* DNS регистронезависим */
        }
    }
}

static void cache_put(const char *host, int af,
        const union sockaddr_u *addr, long ttl)
{
    if (ttl <= 0) {
        return; /* TTL 0 не кэшируем */
    }
    if (ttl > DOH_CACHE_TTL_MAX) {
        ttl = DOH_CACHE_TTL_MAX;
    }
    time_t now = time(NULL);

    /* ленивая чистка просроченных (эквивалент таймеру conev) */
    for (int i = 0; i < cache_n; ) {
        if (cache[i].expire <= now) {
            cache[i] = cache[--cache_n];
        }
        else {
            i++;
        }
    }
    /* вытеснение самой старой записи при переполнении */
    if (cache_n >= DOH_CACHE_N) {
        int old = 0;
        for (int i = 1; i < cache_n; i++) {
            if (cache[i].expire < cache[old].expire) {
                old = i;
            }
        }
        cache[old] = cache[--cache_n];
    }
    struct doh_cache_entry *e = &cache[cache_n++];
    memset(e, 0, sizeof(*e));
    cache_key(e->host, sizeof(e->host), host);
    e->af = af;
    e->addr = *addr;
    e->expire = now + ttl;
}

static int cache_get(const char *host, int af, union sockaddr_u *addr)
{
    char key[256];
    cache_key(key, sizeof(key), host);
    time_t now = time(NULL);
    for (int i = 0; i < cache_n; i++) {
        if (cache[i].af == af && cache[i].expire > now
                && !strcmp(cache[i].host, key)) {
            *addr = cache[i].addr;
            LOG(LOG_S, "doh: cache hit: %s\n", key);
            return 0;
        }
    }
    return -1;
}

/* ------------------------- DNS wireformat ------------------------- */

#define QTYPE_A    1
#define QTYPE_AAAA 28

static size_t build_query(const char *host, int qtype,
        uint8_t *buf, size_t bufsz)
{
    if (strlen(host) > 253 || bufsz < 17) {
        return 0;
    }
    uint8_t rnd[2];
    if (mbedtls_ctr_drbg_random(&drbg, rnd, sizeof(rnd)) != 0) {
        return 0;
    }
    buf[0] = rnd[0];               /* id случайный */
    buf[1] = rnd[1];
    buf[2] = 0x01; buf[3] = 0x00;  /* флаги: RD */
    buf[4] = 0; buf[5] = 1;        /* QDCOUNT = 1 */
    buf[6] = 0; buf[7] = 0;
    buf[8] = 0; buf[9] = 0;
    buf[10] = 0; buf[11] = 0;

    size_t off = 12;
    const char *s = host;
    while (*s) {
        const char *dot = strchr(s, '.');
        size_t l = dot ? (size_t)(dot - s) : strlen(s);
        if (l == 0 || l > 63 || off + 1 + l + 5 > bufsz) {
            return 0;
        }
        buf[off++] = (uint8_t)l;
        memcpy(buf + off, s, l);
        off += l;
        if (!dot) {
            break;
        }
        s = dot + 1;
        if (!*s) {
            break; /* завершающая точка */
        }
    }
    buf[off++] = 0;                        /* корень */
    buf[off++] = (uint8_t)(qtype >> 8);
    buf[off++] = (uint8_t)qtype;
    buf[off++] = 0; buf[off++] = 1;        /* IN */
    return off;
}

/* пропуск имени в DNS-сообщении с поддержкой сжатия (указатели
 * строго назад — циклы исключены); *pos продвигается за имя в потоке */
static int skip_name(const uint8_t *buf, size_t blen, size_t *pos)
{
    int jumps = 0;
    size_t p = *pos;
    for (;;) {
        if (p >= blen) {
            return -1;
        }
        unsigned l = buf[p];
        if (l == 0) {
            if (!jumps) {
                *pos = p + 1;
            }
            return 0;
        }
        if ((l & 0xC0) == 0xC0) {
            if (p + 1 >= blen) {
                return -1;
            }
            size_t ptr = ((size_t)(l & 0x3F) << 8) | buf[p + 1];
            if (!jumps) {
                *pos = p + 2;
            }
            if (ptr >= p || ++jumps > 64) {
                return -1;
            }
            p = ptr;
            continue;
        }
        if (l & 0xC0) {
            return -1;
        }
        if (p + 1 + l > blen) {
            return -1;
        }
        p += 1 + l;
    }
}

/* 0 — запись найдена (addr/ttl), DOH_NODATA — rcode 0, записей нет,
 * DOH_ERROR — битое/чужое сообщение или NXDOMAIN */
static int parse_response(const uint8_t *b, size_t n, uint16_t id, int qtype,
        union sockaddr_u *addr, long *ttl_out)
{
    if (n < 12) {
        return DOH_ERROR;
    }
    uint16_t rid = (uint16_t)((b[0] << 8) | b[1]);
    if (rid != id) {
        return DOH_ERROR;
    }
    uint16_t flags = (uint16_t)((b[2] << 8) | b[3]);
    if (!(flags & 0x8000)) {
        return DOH_ERROR; /* не ответ */
    }
    if ((flags & 0x000F)) {
        return DOH_ERROR; /* NXDOMAIN и др. — сразу fallback */
    }
    uint16_t an = (uint16_t)((b[6] << 8) | b[7]);
    size_t pos = 12;
    if (skip_name(b, n, &pos) || pos + 4 > n) {
        return DOH_ERROR;
    }
    pos += 4; /* QTYPE/QCLASS вопроса */

    int found = 0;
    long ttl_min = 0;
    for (int i = 0; i < an; i++) {
        if (skip_name(b, n, &pos) || pos + 10 > n) {
            return DOH_ERROR;
        }
        uint16_t type = (uint16_t)((b[pos] << 8) | b[pos + 1]);
        long ttl = ((long)b[pos + 4] << 24) | ((long)b[pos + 5] << 16)
                 | ((long)b[pos + 6] << 8) | (long)b[pos + 7];
        uint16_t rdlen = (uint16_t)((b[pos + 8] << 8) | b[pos + 9]);
        pos += 10;
        if (pos + rdlen > n) {
            return DOH_ERROR;
        }
        size_t want = (qtype == QTYPE_A) ? 4 : 16;
        if (type == qtype && rdlen == want && !found) {
            memset(addr, 0, sizeof(*addr));
            if (qtype == QTYPE_A) {
                addr->in.sin_family = AF_INET;
                memcpy(&addr->in.sin_addr, b + pos, 4);
            }
            else {
                addr->in6.sin6_family = AF_INET6;
                memcpy(&addr->in6.sin6_addr, b + pos, 16);
            }
            found = 1;
            ttl_min = ttl;
        }
        else if (type == qtype && rdlen == want && ttl < ttl_min) {
            ttl_min = ttl;
        }
        pos += rdlen;
    }
    if (!found) {
        return DOH_NODATA;
    }
    *ttl_out = ttl_min;
    return DOH_OK;
}

/* ------------------------- TLS/HTTP ------------------------- */

static int net_send(void *ctx, const unsigned char *buf, size_t len)
{
    int fd = *(int *)ctx;
    ssize_t n = send(fd, buf, len, 0);
    if (n < 0) {
        if (errno == EAGAIN || errno == EWOULDBLOCK) {
            return MBEDTLS_ERR_SSL_WANT_WRITE;
        }
        return MBEDTLS_ERR_NET_SEND_FAILED;
    }
    return (int)n;
}

static int net_recv(void *ctx, unsigned char *buf, size_t len)
{
    int fd = *(int *)ctx;
    ssize_t n = recv(fd, buf, len, 0);
    if (n < 0) {
        if (errno == EAGAIN || errno == EWOULDBLOCK) {
            return MBEDTLS_ERR_SSL_WANT_READ;
        }
        return MBEDTLS_ERR_NET_RECV_FAILED;
    }
    return (int)n; /* 0 = EOF → MBEDTLS_ERR_SSL_PEER_CLOSE_NOTIFY */
}

static int ep_bootstrap(void)
{
    if (ep.addr_ready) {
        return 0;
    }
    if (ep.is_ip) {
        memset(&ep.addr, 0, sizeof(ep.addr));
        if (ep.family == AF_INET) {
            ep.addr.in.sin_family = AF_INET;
            ep.addr.in.sin_port = htons(ep.port_num);
            if (inet_pton(AF_INET, ep.host, &ep.addr.in.sin_addr) != 1) {
                return -1;
            }
        }
        else {
            ep.addr.in6.sin6_family = AF_INET6;
            ep.addr.in6.sin6_port = htons(ep.port_num);
            if (inet_pton(AF_INET6, ep.host, &ep.addr.in6.sin6_addr) != 1) {
                return -1;
            }
        }
        ep.addr_ready = 1;
        return 0;
    }
    /* один плейнтекст-бутстрап имени эндпоинта (допустимо по дизайну:
     * дефолт — IP-эндпоинт, сюда попадает только dns.google и т.п.) */
    struct addrinfo hints = { 0 }, *res = 0;
    hints.ai_socktype = SOCK_STREAM;
    hints.ai_flags = AI_ADDRCONFIG;
    if (getaddrinfo(ep.host, ep.port, &hints, &res) || !res) {
        return -1;
    }
    memcpy(&ep.addr, res->ai_addr, DOH_SA_SIZE(res->ai_addr));
    freeaddrinfo(res);
    ep.addr_ready = 1;
    return 0;
}

static int load_trust(void)
{
    mbedtls_x509_crt_init(&ca);
    int ok = 0;
    for (size_t i = 0; doh_root_pems[i]; i++) {
        int r = mbedtls_x509_crt_parse(&ca,
            (const unsigned char *)doh_root_pems[i],
            strlen(doh_root_pems[i]) + 1);
        if (r == 0) {
            ok++;
        }
    }
    if (!ok) {
        LOG(LOG_E, "doh: no embedded roots parsed\n");
        return -1;
    }
    /* системные хранилища — best-effort (ошибки игнорируются):
     * Android /system и conscrypt apex, десктопный /etc/ssl/certs */
    static const char *store_dirs[] = {
        "/system/etc/security/cacerts",
        "/apex/com.android.conscrypt/cacerts",
        "/etc/ssl/certs",
        0,
    };
    for (size_t i = 0; store_dirs[i]; i++) {
        mbedtls_x509_crt_parse_path(&ca, store_dirs[i]);
    }
    LOG(LOG_S, "doh: trust store ready (%d embedded roots)\n", ok);
    return 0;
}

static int tls_init(void)
{
    if (tls_ready) {
        return 0;
    }
    if (load_trust()) {
        return -1;
    }
    mbedtls_entropy_init(&entropy);
    mbedtls_ctr_drbg_init(&drbg);
    if (mbedtls_ctr_drbg_seed(&drbg, mbedtls_entropy_func, &entropy,
            (const unsigned char *)"ciadpi-doh", 10) != 0) {
        LOG(LOG_E, "doh: ctr_drbg_seed failed\n");
        return -1;
    }
    mbedtls_ssl_config_init(&conf);
    if (mbedtls_ssl_config_defaults(&conf, MBEDTLS_SSL_IS_CLIENT,
            MBEDTLS_SSL_TRANSPORT_STREAM,
            MBEDTLS_SSL_PRESET_DEFAULT) != 0) {
        LOG(LOG_E, "doh: ssl_config_defaults failed\n");
        return -1;
    }
    mbedtls_ssl_conf_min_tls_version(&conf, MBEDTLS_SSL_VERSION_TLS1_2);
    mbedtls_ssl_conf_max_tls_version(&conf, MBEDTLS_SSL_VERSION_TLS1_2);
    mbedtls_ssl_conf_authmode(&conf, MBEDTLS_SSL_VERIFY_REQUIRED);
    mbedtls_ssl_conf_ca_chain(&conf, &ca, 0);
    mbedtls_ssl_conf_rng(&conf, mbedtls_ctr_drbg_random, &drbg);
    mbedtls_ssl_conf_dbg(&conf, doh_dbg, 0);
    mbedtls_debug_set_threshold(3);
    tls_ready = 1;
    return 0;
}

static int doh_connect(int64_t deadline)
{
    int fd = socket(ep.addr.sa.sa_family, SOCK_STREAM, 0);
    if (fd < 0) {
        return -1;
    }
    int fl = fcntl(fd, F_GETFL, 0);
    if (fl >= 0) {
        fcntl(fd, F_SETFL, fl | O_NONBLOCK);
    }
    int r = connect(fd, &ep.addr.sa, DOH_SA_SIZE(&ep.addr));
    if (r && errno != EINPROGRESS) {
        close(fd);
        return -1;
    }
    if (r) {
        if (wait_fd(fd, POLLOUT, deadline)) {
            close(fd);
            return -1;
        }
        int so = 0;
        socklen_t sl = sizeof(so);
        if (getsockopt(fd, SOL_SOCKET, SO_ERROR, &so, &sl) || so) {
            close(fd);
            return -1;
        }
    }
    return fd;
}

/* регистронезависимый поиск заголовка Content-Length; нет — читаем до EOF */
static long resp_content_length(const uint8_t *h, size_t n)
{
    const char *key = "content-length:";
    size_t kl = strlen(key);
    for (size_t i = 0; i + kl < n; i++) {
        size_t j = 0;
        while (j < kl) {
            char c = (char)h[i + j];
            if (c >= 'A' && c <= 'Z') {
                c += 32;
            }
            if (c != key[j]) {
                break;
            }
            j++;
        }
        if (j != kl) {
            continue;
        }
        size_t p = i + kl;
        while (p < n && (h[p] == ' ' || h[p] == '\t')) {
            p++;
        }
        long v = 0;
        int digits = 0;
        while (p < n && h[p] >= '0' && h[p] <= '9') {
            v = v * 10 + (h[p] - '0');
            if (v > 1000000) {
                return -1;
            }
            digits++;
            p++;
        }
        return digits ? v : -1;
    }
    return -1;
}

static size_t compose_request(uint8_t *pkt, size_t pktsz,
        const uint8_t *req, size_t reqlen)
{
    char hdr[512];
    int hl = snprintf(hdr, sizeof(hdr),
        "POST %s HTTP/1.1\r\n"
        "Host: %s\r\n"
        "Content-Type: application/dns-message\r\n"
        "Accept: application/dns-message\r\n"
        "Content-Length: %zu\r\n"
        "Connection: close\r\n"
        "\r\n",
        ep.path, ep.http_host, reqlen);
    if (hl <= 0 || (size_t)hl >= sizeof(hdr)
            || reqlen + (size_t)hl > pktsz) {
        return 0;
    }
    memcpy(pkt, hdr, (size_t)hl);
    memcpy(pkt + hl, req, reqlen);
    return (size_t)hl + reqlen;
}

/* один HTTP POST wireformat; 0 → addr/ttl заполнены */
static int doh_query(const uint8_t *req, size_t reqlen, uint16_t id,
        int qtype, union sockaddr_u *addr, long *ttl)
{
    int ret = DOH_ERROR;
    int fd = -1;
    mbedtls_ssl_context ssl;
    int64_t dl = now_ms() + DOH_TIMEOUT_MS;

    uint8_t pkt[1024];
    size_t pkt_len = compose_request(pkt, sizeof(pkt), req, reqlen);
    if (!pkt_len) {
        return DOH_ERROR;
    }

    uint8_t resp[DOH_RESP_MAX];
    size_t rp = 0;
    bool hdr_done = false;
    size_t body_start = 0;
    long clen = -1;

    mbedtls_ssl_init(&ssl);

    fd = doh_connect(dl);
    if (fd < 0) {
        LOG(LOG_S, "doh: connect failed: %s\n", ep.host);
        goto out;
    }
    if (mbedtls_ssl_setup(&ssl, &conf) != 0
            || mbedtls_ssl_set_hostname(&ssl, ep.tls_name) != 0) {
        goto out;
    }
    mbedtls_ssl_set_bio(&ssl, &fd, net_send, net_recv, 0);
    if (have_sess && mbedtls_ssl_set_session(&ssl, &saved_sess) != 0) {
        goto out;
    }

    int hs;
    while ((hs = mbedtls_ssl_handshake(&ssl)) != 0) {
        if (hs == MBEDTLS_ERR_SSL_WANT_READ) {
            if (wait_fd(fd, POLLIN, dl)) {
                LOG(LOG_S, "doh: handshake timeout\n");
                goto out;
            }
        }
        else if (hs == MBEDTLS_ERR_SSL_WANT_WRITE) {
            if (wait_fd(fd, POLLOUT, dl)) {
                goto out;
            }
        }
        else {
            char ebuf[160];
            mbedtls_strerror(hs, ebuf, sizeof(ebuf));
            LOG(LOG_S, "doh: handshake failed: %s\n", ebuf);
            goto out;
        }
    }
    {
        if (have_sess) {
            mbedtls_ssl_session_free(&saved_sess);
            have_sess = false;
        }
        mbedtls_ssl_session_init(&saved_sess);
        if (mbedtls_ssl_get_session(&ssl, &saved_sess) == 0) {
            have_sess = true;
        }
    }

    size_t sent = 0;
    while (sent < pkt_len) {
        int w = mbedtls_ssl_write(&ssl, pkt + sent, pkt_len - sent);
        if (w == MBEDTLS_ERR_SSL_WANT_WRITE) {
            if (wait_fd(fd, POLLOUT, dl)) {
                goto out;
            }
        }
        else if (w <= 0) {
            goto out;
        }
        else {
            sent += (size_t)w;
        }
    }

    for (;;) {
        if (hdr_done && clen >= 0 && rp >= body_start + (size_t)clen) {
            break;
        }
        if (rp >= sizeof(resp)) {
            LOG(LOG_S, "doh: response too big\n");
            goto out;
        }
        int n = mbedtls_ssl_read(&ssl, resp + rp, sizeof(resp) - rp);
        if (n == MBEDTLS_ERR_SSL_WANT_READ) {
            if (wait_fd(fd, POLLIN, dl)) {
                LOG(LOG_S, "doh: read timeout\n");
                goto out;
            }
            continue;
        }
        if (n == MBEDTLS_ERR_SSL_WANT_WRITE) {
            if (wait_fd(fd, POLLOUT, dl)) {
                goto out;
            }
            continue;
        }
        if (n == 0 || n == MBEDTLS_ERR_SSL_PEER_CLOSE_NOTIFY
                || n == MBEDTLS_ERR_SSL_CONN_EOF) {
            break; /* конец потока */
        }
        if (n < 0) {
            char ebuf[160];
            mbedtls_strerror(n, ebuf, sizeof(ebuf));
            LOG(LOG_S, "doh: read failed: %s\n", ebuf);
            goto out;
        }
        rp += (size_t)n;
        if (!hdr_done) {
            for (size_t i = 0; i + 3 < rp; i++) {
                if (resp[i] == '\r' && resp[i + 1] == '\n'
                        && resp[i + 2] == '\r' && resp[i + 3] == '\n') {
                    hdr_done = true;
                    body_start = i + 4;
                    if (rp < 14 || memcmp(resp, "HTTP/", 5)
                            || resp[9] != '2' || resp[10] != '0'
                            || resp[11] != '0') {
                        LOG(LOG_S, "doh: http status != 200\n");
                        goto out;
                    }
                    clen = resp_content_length(resp, body_start - 2);
                    if (clen >= 0
                            && body_start + (size_t)clen > sizeof(resp)) {
                        LOG(LOG_S, "doh: body too big\n");
                        goto out;
                    }
                    break;
                }
            }
        }
    }
    if (!hdr_done) {
        goto out;
    }
    size_t body_len = (clen >= 0) ? (size_t)clen : rp - body_start;
    if (body_len < 12 || body_start + body_len > rp) {
        goto out;
    }
    if (body_len > DOH_BODY_MAX) {
        body_len = DOH_BODY_MAX;
    }
    ret = parse_response(resp + body_start, body_len, id, qtype, addr, ttl);

out:
    mbedtls_ssl_free(&ssl);
    if (fd >= 0) {
        close(fd);
    }
    return ret;
}

/* ------------------------- resolve ------------------------- */

int doh_resolve(const char *host, int af, union sockaddr_u *addr)
{
    if (!configured) {
        return -1;
    }
    int ret = -1;
    pthread_mutex_lock(&doh_lock);

    if (cache_get(host, af, addr) == 0) {
        ret = 0;
        goto out;
    }
    if (tls_init() || ep_bootstrap()) {
        goto out;
    }

    int qtype = (af == AF_INET6) ? QTYPE_AAAA : QTYPE_A;
    uint8_t req[512];
    union sockaddr_u a;
    long ttl = 0;

    size_t reqlen = build_query(host, qtype, req, sizeof(req));
    if (!reqlen) {
        goto out;
    }
    uint16_t id = (uint16_t)((req[0] << 8) | req[1]);
    int r = doh_query(req, reqlen, id, qtype, &a, &ttl);
    if (r == DOH_NODATA && af == AF_UNSPEC && qtype == QTYPE_A) {
        /* NODATA по A → один повтор AAAA (транспортный сбой не повторяем) */
        reqlen = build_query(host, QTYPE_AAAA, req, sizeof(req));
        if (!reqlen) {
            goto out;
        }
        id = (uint16_t)((req[0] << 8) | req[1]);
        r = doh_query(req, reqlen, id, QTYPE_AAAA, &a, &ttl);
    }
    if (r != DOH_OK) {
        goto out;
    }

    *addr = a;
    cache_put(host, af, &a, ttl);
    {
        INIT_ADDR_STR(a);
        LOG(LOG_S, "doh: resolved: %s -> %s (ttl %ld)\n",
            host, ADDR_STR, ttl);
    }
    ret = 0;

out:
    pthread_mutex_unlock(&doh_lock);
    return ret;
}

#endif /* DOH_SUPPORT */
