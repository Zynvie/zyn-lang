/*
 * TLS for native programs, on top of the connections of zyn_net.c, with the copy of Mbed TLS in runtime/tls. Built
 * in only when the program uses std.http (with ZYN_TLS defined).
 *
 * The server's certificate is checked against the system's trusted certificates: the file SSL_CERT_FILE names, or
 * else the system's bundle (Linux, macOS, the BSDs) or certificate store (Windows). Everything here runs while the
 * task is parked, so it uses malloc, never the collector.
 */
#define _POSIX_C_SOURCE 200809L
#define _DEFAULT_SOURCE
#ifdef _WIN32
#include <winsock2.h>
#include <windows.h>
#include <wincrypt.h>
#endif
#include "zyn.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "mbedtls/ctr_drbg.h"
#include "mbedtls/entropy.h"
#include "mbedtls/error.h"
#include "mbedtls/ssl.h"
#include "mbedtls/threading.h"
#include "mbedtls/x509_crt.h"
#include "psa/crypto.h"

typedef struct {
    int64_t millis;
    int64_t deadline;
} ZynNetLimits;
int zyn_net_wait(intptr_t sock, bool write, const ZynNetLimits* limits, char* error, size_t error_size);
long zyn_net_recv_now(intptr_t sock, char* buf, size_t len, char* error, size_t error_size);
long zyn_net_send_now(intptr_t sock, const char* buf, size_t len, char* error, size_t error_size);
#define TOO_LONG (-2)

typedef struct ZynTls {
    mbedtls_ssl_context ssl;
    /* One task can read while another writes (a WebSocket's do). Mbed TLS does one thing at a time on a connection, so it's
       only used with this lock held, and never waits with it: it says what it waits for, and that's waited for here */
    ZynMutex lock;
    intptr_t sock;
    const ZynNetLimits* limits;
    char reason[300]; /* why the connection under it failed */
} ZynTls;

/* ---- Mbed TLS's locks, made from the runtime's ---- */

static void tls_mutex_init(mbedtls_threading_mutex_t* m) {
    zyn_mutex_init((ZynMutex*)m->opaque);
    m->is_valid = 1;
}
static void tls_mutex_free(mbedtls_threading_mutex_t* m) { m->is_valid = 0; }
static int tls_mutex_lock(mbedtls_threading_mutex_t* m) {
    if (!m->is_valid) return MBEDTLS_ERR_THREADING_BAD_INPUT_DATA;
    zyn_mutex_lock((ZynMutex*)m->opaque);
    return 0;
}
static int tls_mutex_unlock(mbedtls_threading_mutex_t* m) {
    if (!m->is_valid) return MBEDTLS_ERR_THREADING_BAD_INPUT_DATA;
    zyn_mutex_unlock((ZynMutex*)m->opaque);
    return 0;
}
_Static_assert(sizeof(ZynMutex) <= sizeof(((mbedtls_threading_mutex_t*)0)->opaque), "mbedtls_threading_mutex_t is too small");

/* ---- What every connection shares, set up the first time ---- */

static ZynMutex setup_lock;
static bool set_up = false;
static char setup_error[300];
static mbedtls_entropy_context entropy;
static mbedtls_ctr_drbg_context drbg;
static mbedtls_x509_crt trusted;
static mbedtls_ssl_config config;

__attribute__((constructor)) static void tls_init(void) { zyn_mutex_init(&setup_lock); }

/* Adds the certificates in a PEM file: how many it had */
static int add_pem_file(const char* path) {
    FILE* f = fopen(path, "rb");
    if (f == NULL) return 0;
    size_t cap = 1 << 20, len = 0;
    unsigned char* data = malloc(cap + 1);
    size_t n;
    while ((n = fread(data + len, 1, cap - len, f)) > 0) {
        len += n;
        if (len == cap) {
            cap *= 2;
            data = realloc(data, cap + 1);
        }
    }
    fclose(f);
    data[len] = 0;
    int before = 0;
    for (mbedtls_x509_crt* c = &trusted; c != NULL && c->raw.len > 0; c = c->next) before++;
    mbedtls_x509_crt_parse(&trusted, data, len + 1); /* certificates it can't read are skipped */
    free(data);
    int after = 0;
    for (mbedtls_x509_crt* c = &trusted; c != NULL && c->raw.len > 0; c = c->next) after++;
    return after - before;
}

static bool load_trusted(void) {
    const char* file = getenv("SSL_CERT_FILE");
    if (file != NULL && file[0] != 0) {
        if (add_pem_file(file) > 0) return true;
        snprintf(setup_error, sizeof setup_error, "There are no certificates in %s (from SSL_CERT_FILE)", file);
        return false;
    }
#ifdef _WIN32
    HCERTSTORE store = CertOpenSystemStoreA(0, "ROOT");
    int count = 0;
    if (store != NULL) {
        const CERT_CONTEXT* c = NULL;
        while ((c = CertEnumCertificatesInStore(store, c)) != NULL) {
            if (c->dwCertEncodingType == X509_ASN_ENCODING && mbedtls_x509_crt_parse_der(&trusted, c->pbCertEncoded, c->cbCertEncoded) == 0) count++;
        }
        CertCloseStore(store, 0);
    }
    if (count > 0) return true;
#else
    static const char* bundles[] = {
        "/etc/ssl/certs/ca-certificates.crt",                /* Debian, Ubuntu, Arch, Gentoo */
        "/etc/pki/ca-trust/extracted/pem/tls-ca-bundle.pem", /* Fedora, RHEL */
        "/etc/pki/tls/certs/ca-bundle.crt",                  /* older Fedora, RHEL */
        "/etc/ssl/ca-bundle.pem",                            /* openSUSE */
        "/etc/ssl/cert.pem",                                 /* macOS, Alpine, the BSDs */
        "/usr/local/etc/ssl/cert.pem",                       /* FreeBSD */
        "/etc/certs/ca-certificates.crt",
    };
    for (size_t i = 0; i < sizeof bundles / sizeof bundles[0]; i++) {
        if (add_pem_file(bundles[i]) > 0) return true;
    }
#endif
    snprintf(setup_error, sizeof setup_error, "Can't find the system's trusted certificates: set SSL_CERT_FILE to a file of them");
    return false;
}

static bool setup(void) {
    zyn_mutex_lock(&setup_lock);
    if (set_up) {
        zyn_mutex_unlock(&setup_lock);
        return setup_error[0] == 0;
    }
    set_up = true;
    mbedtls_threading_set_alt(tls_mutex_init, tls_mutex_free, tls_mutex_lock, tls_mutex_unlock);
    if (psa_crypto_init() != PSA_SUCCESS) {
        snprintf(setup_error, sizeof setup_error, "Can't start TLS: there's no source of random numbers");
        zyn_mutex_unlock(&setup_lock);
        return false;
    }
    mbedtls_entropy_init(&entropy);
    mbedtls_ctr_drbg_init(&drbg);
    mbedtls_x509_crt_init(&trusted);
    mbedtls_ssl_config_init(&config);
    if (mbedtls_ctr_drbg_seed(&drbg, mbedtls_entropy_func, &entropy, (const unsigned char*)"zyn", 3) != 0) {
        snprintf(setup_error, sizeof setup_error, "Can't start TLS: there's no source of random numbers");
    } else if (load_trusted()) {
        mbedtls_ssl_config_defaults(&config, MBEDTLS_SSL_IS_CLIENT, MBEDTLS_SSL_TRANSPORT_STREAM, MBEDTLS_SSL_PRESET_DEFAULT);
        mbedtls_ssl_conf_authmode(&config, MBEDTLS_SSL_VERIFY_REQUIRED);
        mbedtls_ssl_conf_ca_chain(&config, &trusted, NULL);
        mbedtls_ssl_conf_rng(&config, mbedtls_ctr_drbg_random, &drbg);
        static const char* alpn[] = {"http/1.1", NULL};
        mbedtls_ssl_conf_alpn_protocols(&config, alpn);
    }
    zyn_mutex_unlock(&setup_lock);
    return setup_error[0] == 0;
}

/* ---- The connection under TLS ---- */

static int bio_send(void* ctx, const unsigned char* buf, size_t len) {
    ZynTls* t = ctx;
    long n = zyn_net_send_now(t->sock, (const char*)buf, len, t->reason, sizeof t->reason);
    return n == TOO_LONG ? MBEDTLS_ERR_SSL_WANT_WRITE : n < 0 ? MBEDTLS_ERR_SSL_INTERNAL_ERROR : (int)n;
}

static int bio_recv(void* ctx, unsigned char* buf, size_t len) {
    ZynTls* t = ctx;
    long n = zyn_net_recv_now(t->sock, (char*)buf, len, t->reason, sizeof t->reason);
    return n == TOO_LONG ? MBEDTLS_ERR_SSL_WANT_READ : n < 0 ? MBEDTLS_ERR_SSL_INTERNAL_ERROR : (int)n;
}

/* True if [r] only says that the connection isn't ready */
static bool not_ready(int r) { return r == MBEDTLS_ERR_SSL_WANT_READ || r == MBEDTLS_ERR_SSL_WANT_WRITE; }

/* Why [code] happened, for people: true if that's a whole sentence, false if it's only a reason like "it took too long" */
static bool describe(ZynTls* t, int code, const char* host, char* error, size_t size) {
    if (t != NULL && t->reason[0] != 0) {
        snprintf(error, size, "%s", t->reason);
        return false;
    }
    if (code == MBEDTLS_ERR_X509_CERT_VERIFY_FAILED && t != NULL) {
        uint32_t flags = mbedtls_ssl_get_verify_result(&t->ssl);
        const char* why = "it can't be checked";
        if (flags & MBEDTLS_X509_BADCERT_EXPIRED) why = "it has expired";
        else if (flags & MBEDTLS_X509_BADCERT_FUTURE) why = "it isn't valid yet";
        else if (flags & MBEDTLS_X509_BADCERT_CN_MISMATCH) why = "it's for another name";
        else if (flags & MBEDTLS_X509_BADCERT_NOT_TRUSTED) why = "it isn't signed by an authority this system trusts";
        else if (flags & MBEDTLS_X509_BADCERT_REVOKED) why = "it has been revoked";
        snprintf(error, size, "The certificate of %s isn't trusted: %s", host, why);
        return true;
    }
    if (code == MBEDTLS_ERR_SSL_FATAL_ALERT_MESSAGE) {
        snprintf(error, size, "%s refused the secure connection", host);
        return true;
    }
    if (code == MBEDTLS_ERR_SSL_HANDSHAKE_FAILURE || code == MBEDTLS_ERR_SSL_BAD_PROTOCOL_VERSION) {
        snprintf(error, size, "%s and Zyn have no TLS version or cipher in common", host);
        return true;
    }
    char text[200];
    mbedtls_strerror(code, text, sizeof text);
    snprintf(error, size, "%s", text);
    return false;
}

void zyn_tls_close(ZynTls* t) {
    /* (A task that was reading has ended by now) */
    mbedtls_ssl_free(&t->ssl);
    free(t);
}

/* Starts TLS on [sock], checking that the server is [host]. Null if it failed, with why in [error]. */
ZynTls* zyn_tls_start(intptr_t sock, const char* host, const ZynNetLimits* limits, char* error, size_t error_size) {
    if (!setup()) {
        snprintf(error, error_size, "%s", setup_error);
        return NULL;
    }
    ZynTls* t = calloc(1, sizeof(ZynTls));
    t->sock = sock;
    zyn_mutex_init(&t->lock);
    t->limits = limits;
    mbedtls_ssl_init(&t->ssl);
    int r = mbedtls_ssl_setup(&t->ssl, &config);
    if (r == 0) r = mbedtls_ssl_set_hostname(&t->ssl, host);
    if (r == 0) {
        mbedtls_ssl_set_bio(&t->ssl, t, bio_send, bio_recv, NULL);
        while (not_ready(r = mbedtls_ssl_handshake(&t->ssl))) {
            if (zyn_net_wait(sock, r == MBEDTLS_ERR_SSL_WANT_WRITE, limits, t->reason, sizeof t->reason) < 0) break;
        }
    }
    if (r != 0) {
        char why[300];
        if (describe(t, r, host, why, sizeof why)) snprintf(error, error_size, "%s", why);
        else snprintf(error, error_size, "Can't make a secure connection to %s: %s", host, why);
        zyn_tls_close(t);
        return NULL;
    }
    return t;
}

/* Reads up to [len] bytes, waiting at most as long as [limits] says: the count, 0 at the end, or -1 for an error and TOO_LONG if
   the time was up (with why in [error]) */
long zyn_tls_read(ZynTls* t, char* buf, size_t len, const ZynNetLimits* limits, char* error, size_t error_size) {
    for (;;) {
        zyn_mutex_lock(&t->lock);
        int r = mbedtls_ssl_read(&t->ssl, (unsigned char*)buf, len);
        bool ended = r == 0 || r == MBEDTLS_ERR_SSL_PEER_CLOSE_NOTIFY || r == MBEDTLS_ERR_SSL_CONN_EOF;
        bool again = not_ready(r);
#ifdef MBEDTLS_ERR_SSL_RECEIVED_NEW_SESSION_TICKET
        again = again || r == MBEDTLS_ERR_SSL_RECEIVED_NEW_SESSION_TICKET;
#endif
        if (r < 0 && !ended && !again) describe(t, r, "the server", error, error_size);
        zyn_mutex_unlock(&t->lock);
        if (r > 0) return r;
        if (ended) return 0;
        if (!again) return -1;
        if (not_ready(r)) {
            int ready = zyn_net_wait(t->sock, r == MBEDTLS_ERR_SSL_WANT_WRITE, limits, error, error_size);
            if (ready < 0) return ready;
        }
    }
}

/* Writes all of [buf]: false for an error (in [error]). One task at a time */
bool zyn_tls_write(ZynTls* t, const char* buf, size_t len, char* error, size_t error_size) {
    while (len > 0) {
        zyn_mutex_lock(&t->lock);
        int r = mbedtls_ssl_write(&t->ssl, (const unsigned char*)buf, len);
        if (r < 0 && !not_ready(r)) describe(t, r, "the server", error, error_size);
        zyn_mutex_unlock(&t->lock);
        if (not_ready(r)) {
            if (zyn_net_wait(t->sock, r == MBEDTLS_ERR_SSL_WANT_WRITE, t->limits, error, error_size) < 0) return false;
            continue;
        }
        if (r < 0) return false;
        buf += r;
        len -= (size_t)r;
    }
    return true;
}
