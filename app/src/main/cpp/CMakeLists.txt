cmake_minimum_required(VERSION 3.22.1)

project(byedpi_native)

file(GLOB BYE_DPI_SRC byedpi/*.c)
list(REMOVE_ITEM BYE_DPI_SRC ${CMAKE_CURRENT_SOURCE_DIR}/byedpi/win_service.c)

# P11: mbedTLS (vendored subset, TLS 1.2-клиент для DoH) — статическая
# библиотека из явно перечисленных файлов (набор идентичен `make DOH=1`
# в byedpi/Makefile; состав и обоснование — mbedtls/README.md).
set(MBEDTLS_DIR ${CMAKE_CURRENT_SOURCE_DIR}/mbedtls)
set(MBEDTLS_LIBS
    aes asn1parse asn1write base64 bignum bignum_core cipher
    cipher_wrap constant_time ctr_drbg debug ecdh ecdsa ecp ecp_curves
    entropy entropy_poll gcm md md5 oid pem pk pk_ecc pk_wrap pkparse
    platform platform_util rsa rsa_alt_helpers sha1 sha256 sha512
    ssl_ciphersuites ssl_client ssl_debug_helpers_generated ssl_msg
    ssl_tls ssl_tls12_client ssl_tls12_server x509 x509_crt x509_crl error)
set(MBEDTLS_SRC ${MBEDTLS_LIBS})
list(TRANSFORM MBEDTLS_SRC PREPEND ${MBEDTLS_DIR}/library/)
list(TRANSFORM MBEDTLS_SRC APPEND .c)

add_library(mbedtls_doh STATIC ${MBEDTLS_SRC})
target_include_directories(mbedtls_doh PRIVATE
    ${MBEDTLS_DIR}/include ${MBEDTLS_DIR})
target_compile_definitions(mbedtls_doh PRIVATE
    MBEDTLS_CONFIG_FILE="doh_mbedtls_config.h")
target_compile_options(mbedtls_doh PRIVATE -w -O2)

# doh.c входит в GLOB byedpi/*.c; DOH_SUPPORT включает его активную часть
add_library(byedpi SHARED ${BYE_DPI_SRC} byedpi-jni.c hev-jni.c)
target_include_directories(byedpi PRIVATE
    byedpi ${MBEDTLS_DIR}/include ${MBEDTLS_DIR})
target_compile_definitions(byedpi PRIVATE
    ANDROID_APP DOH_SUPPORT MBEDTLS_CONFIG_FILE="doh_mbedtls_config.h")

target_compile_options(byedpi PRIVATE -std=c99 -O2 -Wall -Wno-unused -Wextra -Wno-unused-parameter -pedantic)
target_link_libraries(byedpi PRIVATE mbedtls_doh android log dl)
target_link_options(byedpi PRIVATE "-Wl,--wrap=daemon")
set(CMAKE_SHARED_LINKER_FLAGS "${CMAKE_SHARED_LINKER_FLAGS} -Wl,-z,max-page-size=16384")
