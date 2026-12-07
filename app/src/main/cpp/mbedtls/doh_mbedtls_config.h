/* P11: минимальная конфигурация mbedTLS 3.6.x для DoH-резолвера ciadpi.
 *
 * Собирается с -DMBEDTLS_CONFIG_FILE='"doh_mbedtls_config.h"' вместо
 * штатного config.h: всё неопределённое — выключено. Это TLS 1.2-клиент
 * с ECDHE-ECDSA/ECDHE-RSA + AES-GCM, проверка цепочки по встроенным
 * корням (doh_roots.h) и системному хранилищу (best-effort).
 *
 * Умышленно выключены: TLS 1.3, DTLS, CBC-режимы, RSA-статический kx,
 * серверная сторона, PSA-криптоядро (легаси-пути 3.6 без
 * MBEDTLS_USE_PSA_CRYPTO), PSK/ARIA/CAMELLIA/DES/MD5, тикеты и
 * сериализация сессий. Расширять только по обоснованию в README_P11.
 */
#ifndef DOH_MBEDTLS_CONFIG_H
#define DOH_MBEDTLS_CONFIG_H

/* --- платформа --- */
#define MBEDTLS_HAVE_TIME
#define MBEDTLS_HAVE_TIME_DATE
#define MBEDTLS_FS_IO /* загрузка корней из системного хранилища */

/* --- симметричная криптография --- */
#define MBEDTLS_CIPHER_C
#define MBEDTLS_AES_C
#define MBEDTLS_GCM_C
#define MBEDTLS_MD_C
#define MBEDTLS_SHA1_C
#define MBEDTLS_SHA256_C
#define MBEDTLS_SHA384_C
#define MBEDTLS_SHA512_C

/* --- асимметричная криптография --- */
#define MBEDTLS_BIGNUM_C
#define MBEDTLS_RSA_C
#define MBEDTLS_PKCS1_V15
#define MBEDTLS_PKCS1_V21
#define MBEDTLS_PK_C
#define MBEDTLS_PK_PARSE_C
#define MBEDTLS_ECP_C
#define MBEDTLS_ECDH_C
#define MBEDTLS_ECDSA_C
#define MBEDTLS_ECP_DP_SECP256R1_ENABLED
#define MBEDTLS_ECP_DP_SECP384R1_ENABLED
#define MBEDTLS_ECP_DP_CURVE25519_ENABLED

/* --- энтропия/RNG --- */
#define MBEDTLS_ENTROPY_C
#define MBEDTLS_CTR_DRBG_C

/* --- кодирование --- */
#define MBEDTLS_ASN1_PARSE_C
#define MBEDTLS_ASN1_WRITE_C
#define MBEDTLS_BASE64_C
#define MBEDTLS_PEM_PARSE_C
#define MBEDTLS_OID_C

/* --- X.509 --- */
#define MBEDTLS_X509_USE_C
#define MBEDTLS_X509_CRT_PARSE_C
#define MBEDTLS_X509_CRL_PARSE_C
#define MBEDTLS_X509_RSASSA_PSS_SUPPORT

#define MBEDTLS_ERROR_C /* расшифровка кодов ошибок в логах */

/* --- TLS 1.2 клиент --- */
#define MBEDTLS_SSL_TLS_C
#define MBEDTLS_SSL_CLI_C
#define MBEDTLS_SSL_PROTO_TLS1_2
#define MBEDTLS_KEY_EXCHANGE_ECDHE_RSA_ENABLED
#define MBEDTLS_KEY_EXCHANGE_ECDHE_ECDSA_ENABLED
#define MBEDTLS_SSL_SERVER_NAME_INDICATION
#define MBEDTLS_SSL_EXTENDED_MASTER_SECRET
#define MBEDTLS_DEBUG_C

/* Набор шифров фиксирован: GCM-сьюты, доступные у Google/Cloudflare
 * на TLS 1.2 (IANA id). CBC-сьюты не предлагаются вовсе. */
#define MBEDTLS_SSL_CIPHERSUITES \
    0xC02B, /* TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256 */ \
    0xC02F, /* TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256   */ \
    0xC02C, /* TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384 */ \
    0xC030  /* TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384   */

#endif /* DOH_MBEDTLS_CONFIG_H */
