/*
 * Network connections for native programs, for std.http: TCP sockets, and TLS on them (zyn_tls.c, built in when
 * the program uses std.http). Mirrors the "network" part of Std.java: same results, same messages. POSIX and
 * Windows.
 *
 * A connection is a number, like a process. Everything that waits (looking up names, connecting, reading, writing)
 * parks the task, so the garbage collector doesn't wait for it, and gives up after the connection's timeout.
 */
#define _POSIX_C_SOURCE 200809L
#define _DEFAULT_SOURCE
#define _DARWIN_C_SOURCE
#ifdef _WIN32
#include <winsock2.h>
#include <ws2tcpip.h>
#include <windows.h>
#endif
#include "zyn.h"

#ifdef __wasi__
/* WebAssembly (the docs site's playground) has no network: connecting gives an error, like being offline */
#include <string.h>

#define NO_NETWORK "The playground has no network: run this with zyn on your computer"

static ZynVal no_network(void) {
    ZynList* l = zyn_list_new(2);
    zyn_list_push(l, zyn_v_str(zyn_string("err", 3)));
    zyn_list_push(l, zyn_v_str(zyn_string(NO_NETWORK, (int64_t)strlen(NO_NETWORK))));
    return zyn_v_list(l);
}

ZynVal zs_fn___netConnect__sii(ZynString* host, int64_t port, int64_t millis, int line) { (void)host; (void)port; (void)millis; (void)line; return no_network(); }
ZynVal zs_fn___netListen__si(ZynString* host, int64_t port, int line) { (void)host; (void)port; (void)line; return no_network(); }
void zs_fn___netSetTimeout__ii(int64_t id, int64_t millis, int line) { (void)id; (void)millis; zyn_error("Runtime error", NO_NETWORK, line); }
void zs_fn___netSetDeadline__ii(int64_t id, int64_t millis, int line) { (void)id; (void)millis; zyn_error("Runtime error", NO_NETWORK, line); }
ZynVal zs_fn___netStartTls__is(int64_t id, ZynString* host, int line) { (void)id; (void)host; (void)line; return no_network(); }
ZynVal zs_fn___netAccept__ii(int64_t id, int64_t millis, int line) { (void)id; (void)millis; zyn_error("Runtime error", NO_NETWORK, line); }
ZynVal zs_fn___netReadLine__i(int64_t id, int line) { (void)id; zyn_error("Runtime error", NO_NETWORK, line); }
ZynString* zs_fn___netRead__ii(int64_t id, int64_t count, int line) { (void)id; (void)count; zyn_error("Runtime error", NO_NETWORK, line); }
ZynVal zs_fn___netWrite__is(int64_t id, ZynString* text, int line) { (void)id; (void)text; zyn_error("Runtime error", NO_NETWORK, line); }
ZynVal zs_fn___netReadBytes__ii(int64_t id, int64_t count, int line) { (void)id; (void)count; zyn_error("Runtime error", NO_NETWORK, line); }
ZynVal zs_fn___netWriteBytes__iv(int64_t id, ZynVal bytes, int line) { (void)id; (void)bytes; zyn_error("Runtime error", NO_NETWORK, line); }
ZynVal zs_fn___netTryRead__iii(int64_t id, int64_t count, int64_t millis, int line) { (void)id; (void)count; (void)millis; zyn_error("Runtime error", NO_NETWORK, line); }
void zs_fn___netClose__i(int64_t id, int line) { (void)id; (void)line; }

#else

#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#ifndef _WIN32
#include <fcntl.h>
#include <netdb.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <arpa/inet.h>
#include <poll.h>
#include <sys/socket.h>
#include <unistd.h>
#endif

#ifdef _WIN32
typedef SOCKET Sock;
#define NO_SOCK INVALID_SOCKET
#define close_sock closesocket
#else
typedef int Sock;
#define NO_SOCK (-1)
#define close_sock close
#endif

/* How long the waits on a connection may take */
typedef struct {
    int64_t millis;    /* each wait; negative for no limit */
    int64_t deadline;  /* when all of them must be over, in nanoseconds of the monotonic clock; 0 for no limit */
} ZynNetLimits;

#ifdef ZYN_TLS
typedef struct ZynTls ZynTls;
ZynTls* zyn_tls_start(intptr_t sock, const char* host, const ZynNetLimits* limits, char* error, size_t error_size);
long zyn_tls_read(ZynTls* t, char* buf, size_t len, const ZynNetLimits* limits, char* error, size_t error_size);
bool zyn_tls_write(ZynTls* t, const char* buf, size_t len, char* error, size_t error_size);
void zyn_tls_close(ZynTls* t);
#endif

/* ---- Connections ---- */

typedef struct {
    Sock sock;
    bool listener;
    bool ended;        /* the other side has stopped sending */
    ZynNetLimits limits;
    char* buf;         /* what was received and not read yet: buf[start..len) */
    size_t start, len, cap;
#ifdef ZYN_TLS
    ZynTls* tls;
#endif
} Conn;

static Conn** conns = NULL;
static int64_t conns_cap = 0;
static ZynMutex conns_lock;

#ifdef _WIN32
__attribute__((constructor)) static void net_init(void) {
    WSADATA data;
    WSAStartup(MAKEWORD(2, 2), &data);
    zyn_mutex_init(&conns_lock);
}
#else
__attribute__((constructor)) static void net_init(void) { zyn_mutex_init(&conns_lock); }
#endif

static int64_t add_conn(Conn* c) {
    zyn_mutex_lock(&conns_lock);
    int64_t id = 0;
    while (id < conns_cap && conns[id] != NULL) id++;
    if (id == conns_cap) {
        int64_t cap = conns_cap * 2 + 16;
        conns = realloc(conns, (size_t)cap * sizeof(Conn*));
        for (int64_t i = conns_cap; i < cap; i++) conns[i] = NULL;
        conns_cap = cap;
    }
    conns[id] = c;
    zyn_mutex_unlock(&conns_lock);
    return id;
}

static Conn* conn_of(int64_t id, int line) {
    zyn_mutex_lock(&conns_lock);
    Conn* c = id >= 0 && id < conns_cap ? conns[id] : NULL;
    zyn_mutex_unlock(&conns_lock);
    if (c == NULL) zyn_error("Runtime error", "This connection is closed", line);
    return c;
}

/* The last network error, as a reason like "connection refused" */
static const char* net_reason(char* buf, size_t size) {
#ifdef _WIN32
    int e = WSAGetLastError();
    switch (e) {
        case WSAECONNREFUSED: return "connection refused";
        case WSAECONNRESET: return "the connection was reset";
        case WSAETIMEDOUT: return "it took too long";
        case WSAEHOSTUNREACH: case WSAENETUNREACH: return "it can't be reached";
        case WSAEADDRINUSE: return "the port is already in use";
        case WSAEACCES: return "permission denied";
    }
    DWORD n = FormatMessageA(FORMAT_MESSAGE_FROM_SYSTEM | FORMAT_MESSAGE_IGNORE_INSERTS, NULL, (DWORD)e, 0, buf, (DWORD)size, NULL);
    while (n > 0 && (buf[n - 1] == '\n' || buf[n - 1] == '\r' || buf[n - 1] == '.')) buf[--n] = 0;
    if (n == 0) snprintf(buf, size, "error %d", e);
    if (buf[0] >= 'A' && buf[0] <= 'Z') buf[0] = (char)(buf[0] - 'A' + 'a');
    return buf;
#else
    int e = errno;
    switch (e) {
        case ECONNREFUSED: return "connection refused";
        case ECONNRESET: case EPIPE: return "the connection was reset";
        case ETIMEDOUT: return "it took too long";
        case EHOSTUNREACH: case ENETUNREACH: return "it can't be reached";
        case EADDRINUSE: return "the port is already in use";
        case EACCES: case EPERM: return "permission denied";
    }
    snprintf(buf, size, "%s", strerror(e));
    if (buf[0] >= 'A' && buf[0] <= 'Z') buf[0] = (char)(buf[0] - 'A' + 'a');
    return buf;
#endif
}

/* Puts the last network error's reason into [why] */
static void keep_reason(char* why, size_t size) {
    char buf[200];
    const char* reason = net_reason(buf, sizeof buf);
    snprintf(why, size, "%s", reason);
}

static bool interrupted(void) {
#ifdef _WIN32
    return false;
#else
    return errno == EINTR;
#endif
}

/* Nothing can be read (or sent) right now: sockets never wait themselves, so that every wait has a limit */
static bool would_wait(void) {
#ifdef _WIN32
    return WSAGetLastError() == WSAEWOULDBLOCK;
#else
    return errno == EAGAIN || errno == EWOULDBLOCK;
#endif
}

/* Waits until the socket can be read (or written): 1 if it can, 0 if [millis] passed first, -1 for an error */
static int wait_ready(Sock s, bool write, int64_t millis) {
    for (;;) {
#ifdef _WIN32
        fd_set set, errors;
        FD_ZERO(&set);
        FD_ZERO(&errors);
        FD_SET(s, &set);
        FD_SET(s, &errors);
        struct timeval tv = {(long)(millis / 1000), (long)(millis % 1000) * 1000};
        int r = select(0, write ? NULL : &set, write ? &set : NULL, &errors, millis < 0 ? NULL : &tv);
        if (r > 0 && FD_ISSET(s, &errors) && !FD_ISSET(s, &set)) {
            /* A connection that failed: its error is the socket's */
            int e = 0;
            int size = sizeof e;
            getsockopt(s, SOL_SOCKET, SO_ERROR, (char*)&e, &size);
            WSASetLastError(e != 0 ? e : WSAECONNREFUSED);
            return -1;
        }
#else
        struct pollfd p = {s, write ? POLLOUT : POLLIN, 0};
        int r = poll(&p, 1, millis < 0 ? -1 : (millis > 0x7FFFFFFF ? 0x7FFFFFFF : (int)millis));
#endif
        if (r < 0 && interrupted()) continue;
        return r > 0 ? 1 : r;
    }
}

/* The milliseconds that the next wait may take: 0 once the deadline has passed, negative for no limit */
static int64_t next_wait(const ZynNetLimits* limits) {
    if (limits->deadline == 0) return limits->millis;
    int64_t left = (limits->deadline - zs_fn___monotonicNanos__(0)) / 1000000;
    if (left < 0) left = 0;
    return limits->millis < 0 || left < limits->millis ? left : limits->millis;
}

static int64_t deadline_in(int64_t millis) {
    if (millis < 0) return 0;
    int64_t most = 3600LL * 24 * 365 * 1000; /* (a year is no limit too, and can't overflow) */
    return zs_fn___monotonicNanos__(0) + (millis < most ? millis : most) * 1000000 + 1;
}

/* What zyn_net_recv and zyn_net_wait give when the time was up */
#define TOO_LONG (-2)

/* Waits until the socket can be read (or written), as long as [limits] says at most: 1, or -1 for an error and TOO_LONG if
   the time was up (with why in [error]). Called parked. */
int zyn_net_wait(intptr_t sock, bool write, const ZynNetLimits* limits, char* error, size_t error_size) {
    int ready = wait_ready((Sock)sock, write, next_wait(limits));
    if (ready == 0) {
        snprintf(error, error_size, write ? "it took too long to take what was sent" : "it took too long to answer");
        return TOO_LONG;
    }
    if (ready < 0) keep_reason(error, error_size);
    return ready;
}

/* Receives what there is, up to [len] bytes: the count, 0 at the end, TOO_LONG if there's nothing yet, -1 for an error */
long zyn_net_recv_now(intptr_t sock, char* buf, size_t len, char* error, size_t error_size) {
    for (;;) {
        long n = (long)recv((Sock)sock, buf, (int)(len > 0x40000000 ? 0x40000000 : len), 0);
        if (n < 0 && interrupted()) continue;
        if (n < 0 && would_wait()) return TOO_LONG;
        if (n < 0) keep_reason(error, error_size);
        return n;
    }
}

/* Sends as much of [buf] as can go now: the count, TOO_LONG if nothing can, -1 for an error */
long zyn_net_send_now(intptr_t sock, const char* buf, size_t len, char* error, size_t error_size) {
    for (;;) {
#if defined(MSG_NOSIGNAL)
        long n = (long)send((Sock)sock, buf, len > 0x40000000 ? 0x40000000 : len, MSG_NOSIGNAL);
#else
        long n = (long)send((Sock)sock, buf, (int)(len > 0x40000000 ? 0x40000000 : len), 0);
#endif
        if (n < 0 && interrupted()) continue;
        if (n < 0 && would_wait()) return TOO_LONG;
        if (n < 0) keep_reason(error, error_size);
        return n;
    }
}

/* Receives up to [len] bytes, waiting at most as long as [limits] says: the count, 0 at the end, or -1 for an error and
   TOO_LONG if the time was up (with why in [error]). Called parked. */
long zyn_net_recv(intptr_t sock, char* buf, size_t len, const ZynNetLimits* limits, char* error, size_t error_size) {
    for (;;) {
        int ready = zyn_net_wait(sock, false, limits, error, error_size);
        if (ready < 0) return ready;
        long n = zyn_net_recv_now(sock, buf, len, error, error_size);
        if (n != TOO_LONG) return n;
    }
}

/* Sends all of [buf]: false for an error (in [error]). Called parked. */
bool zyn_net_send(intptr_t sock, const char* buf, size_t len, const ZynNetLimits* limits, char* error, size_t error_size) {
    while (len > 0) {
        if (zyn_net_wait(sock, true, limits, error, error_size) < 0) return false;
        long n = zyn_net_send_now(sock, buf, len, error, error_size);
        if (n == TOO_LONG) continue;
        if (n < 0) return false;
        buf += n;
        len -= (size_t)n;
    }
    return true;
}

static void dont_wait(Sock s) {
#ifdef _WIN32
    u_long on = 1;
    ioctlsocket(s, FIONBIO, &on);
#else
    fcntl(s, F_SETFL, fcntl(s, F_GETFL, 0) | O_NONBLOCK);
#endif
}

static void tune(Sock s) {
    int on = 1;
    setsockopt(s, IPPROTO_TCP, TCP_NODELAY, (const char*)&on, sizeof on);
#ifdef SO_NOSIGPIPE
    setsockopt(s, SOL_SOCKET, SO_NOSIGPIPE, (const char*)&on, sizeof on);
#endif
}

static Conn* new_conn(Sock s, bool listener, int64_t millis) {
    Conn* c = calloc(1, sizeof(Conn));
    c->sock = s;
    c->listener = listener;
    c->limits.millis = millis;
    return c;
}

static ZynVal ok_list(const char* a, const char* b) {
    ZynList* l = zyn_list_new(3);
    zyn_list_push(l, zyn_v_str(zyn_string("ok", 2)));
    zyn_list_push(l, zyn_v_str(zyn_string(a, (int64_t)strlen(a))));
    if (b != NULL) zyn_list_push(l, zyn_v_str(zyn_string(b, (int64_t)strlen(b))));
    return zyn_v_list(l);
}

static ZynVal one_list(const char* word, const char* text) {
    ZynList* l = zyn_list_new(2);
    zyn_list_push(l, zyn_v_str(zyn_string(word, (int64_t)strlen(word))));
    if (text != NULL) zyn_list_push(l, zyn_v_str(zyn_string(text, (int64_t)strlen(text))));
    return zyn_v_list(l);
}

/* ---- Connecting ---- */

typedef struct {
    const char* host;
    int64_t port;
    int64_t millis;
    Sock sock;
    char error[400];
} Connecting;

static void do_connect(void* arg) {
    Connecting* w = arg;
    char port[16];
    snprintf(port, sizeof port, "%lld", (long long)w->port);
    struct addrinfo hints;
    memset(&hints, 0, sizeof hints);
    hints.ai_family = AF_UNSPEC;
    hints.ai_socktype = SOCK_STREAM;
    struct addrinfo* found = NULL;
    if (getaddrinfo(w->host, port, &hints, &found) != 0 || found == NULL) {
        snprintf(w->error, sizeof w->error, "Can't find the address of %s", w->host);
        return;
    }
    char why[200] = "it can't be reached";
    ZynNetLimits limits = {w->millis, deadline_in(w->millis)}; /* (for all of its addresses together) */
    for (struct addrinfo* a = found; a != NULL; a = a->ai_next) {
        Sock s = socket(a->ai_family, a->ai_socktype, a->ai_protocol);
        if (s == NO_SOCK) continue;
        dont_wait(s);
        int r = connect(s, a->ai_addr, (int)a->ai_addrlen);
#ifdef _WIN32
        bool pending = r != 0 && WSAGetLastError() == WSAEWOULDBLOCK;
#else
        bool pending = r != 0 && (errno == EINPROGRESS || errno == EINTR);
#endif
        if (r != 0 && !pending) {
            keep_reason(why, sizeof why);
            close_sock(s);
            continue;
        }
        if (pending) {
            int ready = wait_ready(s, true, next_wait(&limits));
            if (ready == 0) {
                snprintf(why, sizeof why, "it took too long");
                close_sock(s);
                continue;
            }
            int e = 0;
            socklen_t size = sizeof e;
            if (ready < 0) {
                keep_reason(why, sizeof why);
                close_sock(s);
                continue;
            }
            getsockopt(s, SOL_SOCKET, SO_ERROR, (char*)&e, &size);
            if (e != 0) {
#ifdef _WIN32
                WSASetLastError(e);
#else
                errno = e;
#endif
                keep_reason(why, sizeof why);
                close_sock(s);
                continue;
            }
        }
        tune(s);
        w->sock = s;
        freeaddrinfo(found);
        return;
    }
    freeaddrinfo(found);
    snprintf(w->error, sizeof w->error, "Can't connect to %s:%lld: %s", w->host, (long long)w->port, why);
}

/* ["ok", id] or ["err", message] */
ZynVal zs_fn___netConnect__sii(ZynString* host, int64_t port, int64_t millis, int line) {
    (void)line;
    Connecting w;
    memset(&w, 0, sizeof w);
    w.host = host->data;
    w.port = port;
    w.millis = millis;
    w.sock = NO_SOCK;
    zyn_blocking(do_connect, &w);
    if (w.sock == NO_SOCK) return one_list("err", w.error);
    char id[24];
    snprintf(id, sizeof id, "%lld", (long long)add_conn(new_conn(w.sock, false, millis)));
    return ok_list(id, NULL);
}

void zs_fn___netSetTimeout__ii(int64_t id, int64_t millis, int line) {
    conn_of(id, line)->limits.millis = millis;
}

/* Everything on the connection from now on must be over in [millis] (negative for no limit) */
void zs_fn___netSetDeadline__ii(int64_t id, int64_t millis, int line) {
    conn_of(id, line)->limits.deadline = deadline_in(millis);
}

/* ---- TLS ---- */

#ifdef ZYN_TLS
typedef struct {
    Conn* c;
    const char* host;
    char error[400];
} Starting;

static void do_start_tls(void* arg) {
    Starting* w = arg;
    w->c->tls = zyn_tls_start((intptr_t)w->c->sock, w->host, &w->c->limits, w->error, sizeof w->error);
}
#endif

/* Makes the connection a secure one (HTTPS), checking that the server is [host]: null if it worked, or why not */
ZynVal zs_fn___netStartTls__is(int64_t id, ZynString* host, int line) {
    Conn* c = conn_of(id, line);
#ifdef ZYN_TLS
    Starting w;
    memset(&w, 0, sizeof w);
    w.c = c;
    w.host = host->data;
    zyn_blocking(do_start_tls, &w);
    if (c->tls == NULL) return zyn_v_str(zyn_string(w.error, (int64_t)strlen(w.error)));
    return ZYN_NULLV;
#else
    (void)c;
    (void)host;
    const char* m = "This program was built without TLS, so it can't use HTTPS";
    return zyn_v_str(zyn_string(m, (int64_t)strlen(m)));
#endif
}

/* ---- Listening ---- */

/* ["ok", id, port] or ["err", message] */
ZynVal zs_fn___netListen__si(ZynString* host, int64_t port, int line) {
    (void)line;
    char portText[16];
    snprintf(portText, sizeof portText, "%lld", (long long)port);
    struct addrinfo hints;
    memset(&hints, 0, sizeof hints);
    hints.ai_family = AF_UNSPEC;
    hints.ai_socktype = SOCK_STREAM;
    hints.ai_flags = AI_PASSIVE;
    struct addrinfo* found = NULL;
    const char* name = host->len == 0 ? NULL : host->data;
    if (getaddrinfo(name, portText, &hints, &found) != 0 || found == NULL) {
        char m[400];
        snprintf(m, sizeof m, "Can't find the address of %s", host->data);
        return one_list("err", m);
    }
    char why[200] = "it can't be used";
    for (struct addrinfo* a = found; a != NULL; a = a->ai_next) {
        Sock s = socket(a->ai_family, a->ai_socktype, a->ai_protocol);
        if (s == NO_SOCK) continue;
#ifndef _WIN32
        int on = 1;
        setsockopt(s, SOL_SOCKET, SO_REUSEADDR, &on, sizeof on);
#endif
        if (bind(s, a->ai_addr, (int)a->ai_addrlen) != 0 || listen(s, 128) != 0) {
            char reason[200];
            snprintf(why, sizeof why, "%s", net_reason(reason, sizeof reason));
            close_sock(s);
            continue;
        }
        struct sockaddr_storage addr;
        socklen_t size = sizeof addr;
        getsockname(s, (struct sockaddr*)&addr, &size);
        int actual = addr.ss_family == AF_INET6 ? ntohs(((struct sockaddr_in6*)&addr)->sin6_port) : ntohs(((struct sockaddr_in*)&addr)->sin_port);
        freeaddrinfo(found);
        char id[24], portOut[16];
        snprintf(id, sizeof id, "%lld", (long long)add_conn(new_conn(s, true, -1)));
        snprintf(portOut, sizeof portOut, "%d", actual);
        return ok_list(id, portOut);
    }
    freeaddrinfo(found);
    char m[400];
    snprintf(m, sizeof m, "Can't listen on port %lld: %s", (long long)port, why);
    return one_list("err", m);
}

typedef struct {
    Sock listener;
    int64_t millis;
    Sock sock;
    int ready;
    char address[80];
    char error[300];
} Accepting;

static void do_accept(void* arg) {
    Accepting* w = arg;
    w->ready = wait_ready(w->listener, false, w->millis);
    if (w->ready <= 0) {
        if (w->ready < 0) {
            char why[200];
            snprintf(w->error, sizeof w->error, "Can't take a connection: %s", net_reason(why, sizeof why));
        }
        return;
    }
    struct sockaddr_storage addr;
    socklen_t size = sizeof addr;
    Sock s = accept(w->listener, (struct sockaddr*)&addr, &size);
    if (s == NO_SOCK) {
        w->ready = 0; /* another task took it first, or it went away: try again */
        return;
    }
    dont_wait(s);
    tune(s);
    w->sock = s;
    void* ip = addr.ss_family == AF_INET6 ? (void*)&((struct sockaddr_in6*)&addr)->sin6_addr : (void*)&((struct sockaddr_in*)&addr)->sin_addr;
    if (inet_ntop(addr.ss_family, ip, w->address, sizeof w->address) == NULL) snprintf(w->address, sizeof w->address, "unknown");
}

/* Waits up to [millis] for a connection: ["ok", id, address of the other side], ["timeout"] or ["err", message] */
ZynVal zs_fn___netAccept__ii(int64_t id, int64_t millis, int line) {
    Conn* c = conn_of(id, line);
    Accepting w;
    memset(&w, 0, sizeof w);
    w.listener = c->sock;
    w.millis = millis;
    w.sock = NO_SOCK;
    zyn_blocking(do_accept, &w);
    if (w.ready < 0) return one_list("err", w.error);
    if (w.sock == NO_SOCK) return one_list("timeout", NULL);
    char newId[24];
    snprintf(newId, sizeof newId, "%lld", (long long)add_conn(new_conn(w.sock, false, 60000)));
    return ok_list(newId, w.address);
}

/* ---- Reading and writing ---- */

typedef struct {
    Conn* c;
    const ZynNetLimits* limits;
    long got;
    char error[300];
} Receiving;

static void do_receive(void* arg) {
    Receiving* w = arg;
    Conn* c = w->c;
    if (c->len + 16384 > c->cap) {
        c->cap = c->cap * 2 + 16384;
        c->buf = realloc(c->buf, c->cap);
    }
#ifdef ZYN_TLS
    if (c->tls != NULL) {
        w->got = zyn_tls_read(c->tls, c->buf + c->len, 16384, w->limits, w->error, sizeof w->error);
        return;
    }
#endif
    w->got = zyn_net_recv((intptr_t)c->sock, c->buf + c->len, 16384, w->limits, w->error, sizeof w->error);
}

/* Receives more into the connection's buffer, waiting as long as [limits] says at most: 1, 0 at the end, or TOO_LONG. An error
   stops the program (std.http catches it). */
static int receive_within(Conn* c, const ZynNetLimits* limits, bool may_be_late, int line) {
    if (c->ended) return 0;
    if (c->start > 0) {
        memmove(c->buf, c->buf + c->start, c->len - c->start);
        c->len -= c->start;
        c->start = 0;
    }
    Receiving w;
    memset(&w, 0, sizeof w);
    w.c = c;
    w.limits = limits;
    zyn_blocking(do_receive, &w);
    if (w.got == TOO_LONG && may_be_late) return TOO_LONG;
    if (w.got < 0) {
        char m[400];
        snprintf(m, sizeof m, "The connection failed: %s", w.error);
        zyn_error("Runtime error", m, line);
    }
    if (w.got == 0) {
        c->ended = true;
        return 0;
    }
    c->len += (size_t)w.got;
    return 1;
}

static bool receive_more(Conn* c, int line) { return receive_within(c, &c->limits, false, line) > 0; }

/* The next line, without its line break; null at the end */
ZynVal zs_fn___netReadLine__i(int64_t id, int line) {
    Conn* c = conn_of(id, line);
    size_t searched = c->start;
    for (;;) {
        char* nl = c->len > searched ? memchr(c->buf + searched, '\n', c->len - searched) : NULL;
        if (nl != NULL || (c->ended && c->len > c->start)) {
            size_t end = nl != NULL ? (size_t)(nl - c->buf) : c->len;
            size_t textEnd = end > c->start && c->buf[end - 1] == '\r' ? end - 1 : end;
            ZynString* text = zyn_outside_text(c->buf + c->start, (int64_t)(textEnd - c->start));
            c->start = nl != NULL ? end + 1 : end;
            return zyn_v_str(text);
        }
        if (c->len - c->start > 1048576) zyn_error("Runtime error", "The connection sent a line longer than 1 MB", line);
        size_t pending = c->len - c->start;
        if (!receive_more(c, line) && c->len == c->start) return ZYN_NULLV;
        searched = c->start + pending;
    }
}

/* [count] bytes as text (fewer if the connection ends first), or everything until it ends if [count] is negative */
ZynString* zs_fn___netRead__ii(int64_t id, int64_t count, int line) {
    Conn* c = conn_of(id, line);
    while (count < 0 || (int64_t)(c->len - c->start) < count) {
        if (!receive_more(c, line)) break;
    }
    size_t have = c->len - c->start;
    size_t n = count < 0 || (size_t)count > have ? have : (size_t)count;
    ZynString* text = zyn_string(c->buf + c->start, (int64_t)n);
    c->start += n;
    return text;
}

typedef struct {
    Conn* c;
    const char* data;
    size_t len;
    bool ok;
    char error[300];
} Sending;

static void do_send(void* arg) {
    Sending* w = arg;
#ifdef ZYN_TLS
    if (w->c->tls != NULL) {
        w->ok = zyn_tls_write(w->c->tls, w->data, w->len, w->error, sizeof w->error);
        return;
    }
#endif
    w->ok = zyn_net_send((intptr_t)w->c->sock, w->data, w->len, &w->c->limits, w->error, sizeof w->error);
}

/* Sends [text]: null if it worked, or why not */
ZynVal zs_fn___netWrite__is(int64_t id, ZynString* text, int line) {
    Conn* c = conn_of(id, line);
    /* The text is copied, so the collector can move on while it's sent */
    char* copy = malloc((size_t)text->len + 1);
    memcpy(copy, text->data, (size_t)text->len);
    Sending w;
    memset(&w, 0, sizeof w);
    w.c = c;
    w.data = copy;
    w.len = (size_t)text->len;
    zyn_blocking(do_send, &w);
    free(copy);
    if (w.ok) return ZYN_NULLV;
    char m[400];
    snprintf(m, sizeof m, "The connection failed: %s", w.error);
    return zyn_v_str(zyn_string(m, (int64_t)strlen(m)));
}

/* The same, with Bytes: a ZynString's struct with another tag */
ZynVal zs_fn___netReadBytes__ii(int64_t id, int64_t count, int line) {
    return zyn_v_bytes(zs_fn___netRead__ii(id, count, line));
}

/* [count] bytes once they've come (fewer if the connection ends first), or null if they don't within [millis]: what did come
   waits for the next read */
ZynVal zs_fn___netTryRead__iii(int64_t id, int64_t count, int64_t millis, int line) {
    Conn* c = conn_of(id, line);
    ZynNetLimits limits = {millis, deadline_in(millis)};
    while ((int64_t)(c->len - c->start) < count) {
        int got = receive_within(c, &limits, true, line);
        if (got == TOO_LONG) return ZYN_NULLV;
        if (got == 0) break;
    }
    return zs_fn___netReadBytes__ii(id, count < (int64_t)(c->len - c->start) ? count : (int64_t)(c->len - c->start), line);
}

ZynVal zs_fn___netWriteBytes__iv(int64_t id, ZynVal bytes, int line) {
    return zs_fn___netWrite__is(id, bytes.p, line);
}

void zs_fn___netClose__i(int64_t id, int line) {
    (void)line;
    zyn_mutex_lock(&conns_lock);
    Conn* c = id >= 0 && id < conns_cap ? conns[id] : NULL;
    if (c != NULL) conns[id] = NULL;
    zyn_mutex_unlock(&conns_lock);
    if (c == NULL) return;
#ifdef ZYN_TLS
    if (c->tls != NULL) zyn_tls_close(c->tls);
#endif
    close_sock(c->sock);
    free(c->buf);
    free(c);
}

#endif /* __wasi__ */
