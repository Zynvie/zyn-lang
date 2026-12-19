/* Copyright The Mbed TLS Contributors
 * SPDX-License-Identifier: Apache-2.0 OR GPL-2.0-or-later
 * Taken from Mbed TLS 3.6.8 without its comments: see runtime/tls/README.md */
#ifndef MBEDTLS_CONSTANT_TIME_H
#define MBEDTLS_CONSTANT_TIME_H
#include <stddef.h>
#ifdef __cplusplus
extern "C" {
#endif
int mbedtls_ct_memcmp(const void *a,
                      const void *b,
                      size_t n);
#ifdef __cplusplus
}
#endif
#endif  
