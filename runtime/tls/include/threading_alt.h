/* mbedTLS's locks, made from the Zyn runtime's (see runtime/zyn_tls.c) */
#ifndef ZYN_THREADING_ALT_H
#define ZYN_THREADING_ALT_H
typedef struct mbedtls_threading_mutex_t {
    _Alignas(16) unsigned char opaque[64];
    char is_valid;
} mbedtls_threading_mutex_t;
#endif
