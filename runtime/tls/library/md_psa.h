/* Copyright The Mbed TLS Contributors
 * SPDX-License-Identifier: Apache-2.0 OR GPL-2.0-or-later
 * Taken from Mbed TLS 3.6.8 without its comments: see runtime/tls/README.md */
#ifndef MBEDTLS_MD_PSA_H
#define MBEDTLS_MD_PSA_H
#include "common.h"
#include "mbedtls/md.h"
#include "psa/crypto.h"
int mbedtls_md_error_from_psa(psa_status_t status);
#endif  
