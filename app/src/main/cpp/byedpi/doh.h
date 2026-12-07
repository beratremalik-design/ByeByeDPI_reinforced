/* P11: DoH-резолвер (RFC 8484) поверх mbedTLS — интерфейс.
 *
 * Спека patches_D1_D2_spec.md §5 (P5): DoH-запросы ядра идут по TLS (TCP 443)
 * мимо desync-эшелонов; при неудаче — fallback на getaddrinfo (~3 с дедлайн),
 * параметры не роняют резолвинг. Кэш ответов в памяти, TTL из ответа,
 * cap 600 с (чистка ленивая при вставке — эквивалент таймеру conev,
 * см. README_P11).
 *
 * Сборка: только с -DDOH_SUPPORT (NDK-сборка Android и харнес `make DOH=1`).
 * Опция ядра: --doh <url> (long-only слот 1005, см. main.c).
 */
#ifndef CIADPI_DOH_H
#define CIADPI_DOH_H

#include <stdbool.h>

#include "params.h"

#ifdef DOH_SUPPORT

/* Разобрать и провалидировать URL эндпоинта (https://host[:port]/path).
 * Вызывается из parse_args до старта цикла; при ошибке возвращает -1
 * (некорректное значение опции — движок не стартует). Сеть не трогает. */
int doh_config(const char *url);

/* Включён ли DoH (URL передан и провалидирован). */
bool doh_enabled(void);

/* Резолвинг host (NUL-terminated) через DoH; af = AF_INET / AF_INET6 /
 * AF_UNSPEC (при UNSPEC — A, при отсутствии A-ответов — AAAA).
 * Успех: 0, addr заполнен (порт 0; порт ставят вызывающие).
 * Неуспех (сеть/таймаут/сервер/парсинг): -1 — вызывающий делает fallback. */
int doh_resolve(const char *host, int af, union sockaddr_u *addr);

#endif /* DOH_SUPPORT */

#endif /* CIADPI_DOH_H */
