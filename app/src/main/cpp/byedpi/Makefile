TARGET = ciadpi

CPPFLAGS = -D_DEFAULT_SOURCE
CFLAGS += -I. -std=c99 -O2 -Wall -Wno-unused -Wextra -Wno-unused-parameter -pedantic
WIN_LDFLAGS = -lws2_32 -lmswsock

HEADERS = conev.h desync.h error.h extend.h kavl.h mpool.h packets.h params.h proxy.h win_service.h
SRC = packets.c main.c conev.c proxy.c desync.c mpool.c extend.c
WIN_SRC = win_service.c

# P11: сборка с DoH-резолвером (mbedTLS, vendored subset).
# `make DOH=1` — харнес песка; идентичный набор файлов перечислен
# в app/src/main/cpp/CMakeLists.txt (NDK-сборка Android).
DOH ?= 0
ifeq ($(DOH),1)
MBEDTLS_DIR := ../mbedtls
MBEDTLS_OBJDIR := dohbuild
MBEDTLS_LIBS = aes asn1parse asn1write base64 bignum bignum_core cipher \
	cipher_wrap constant_time ctr_drbg debug ecdh ecdsa ecp ecp_curves \
	entropy entropy_poll gcm md md5 oid pem pk pk_ecc pk_wrap pkparse \
	platform platform_util rsa rsa_alt_helpers sha1 sha256 sha512 \
	ssl_ciphersuites ssl_client ssl_debug_helpers_generated ssl_msg \
	ssl_tls ssl_tls12_client ssl_tls12_server x509 x509_crt x509_crl error
MBEDTLS_SRC = $(addprefix $(MBEDTLS_DIR)/library/,$(addsuffix .c,$(MBEDTLS_LIBS)))
MBEDTLS_OBJ = $(addprefix $(MBEDTLS_OBJDIR)/,$(notdir $(MBEDTLS_SRC:.c=.o)))
MBEDTLS_CFLAGS = -I$(MBEDTLS_DIR) -DMBEDTLS_CONFIG_FILE='"doh_mbedtls_config.h"' -w -O2
SRC += doh.c
HEADERS += doh.h doh_roots.h
CPPFLAGS += -DDOH_SUPPORT -I$(MBEDTLS_DIR)/include
endif

OBJ = $(SRC:.c=.o)
WIN_OBJ = $(WIN_SRC:.c=.o)

PREFIX := /usr/local
INSTALL_DIR := $(DESTDIR)$(PREFIX)/bin/

all: $(TARGET)

$(TARGET): $(OBJ) $(MBEDTLS_OBJ)
	$(CC) -o $(TARGET) $(OBJ) $(MBEDTLS_OBJ) $(LDFLAGS)

windows: $(OBJ) $(WIN_OBJ)
	$(CC) -o $(TARGET).exe $(OBJ) $(WIN_OBJ) $(WIN_LDFLAGS)

$(OBJ): $(HEADERS)
$(MBEDTLS_OBJDIR)/%.o: $(MBEDTLS_DIR)/library/%.c
	@mkdir -p $(MBEDTLS_OBJDIR)
	$(CC) $(CPPFLAGS) $(MBEDTLS_CFLAGS) -c $< -o $@

.c.o:
	$(CC) $(CPPFLAGS) $(CFLAGS) -c $<

clean:
	rm -f $(TARGET) $(TARGET).exe $(OBJ) $(WIN_OBJ)
	rm -rf $(MBEDTLS_OBJDIR)

install: $(TARGET)
	mkdir -p $(INSTALL_DIR)
	install -m 755 $(TARGET) $(INSTALL_DIR)

.PHONY: all clean install windows
