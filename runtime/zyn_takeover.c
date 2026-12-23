/*
 * How a program that zyn run interprets goes on natively. Once it has run for a while, zyn builds it in the background,
 * and starts what that made next to the interpreter. The native program does everything from the start again, but instead
 * of asking the world anything or changing it, it gets what the interpreter got: every file, answer, time and random
 * number, in order. What the interpreter has printed isn't printed again. It's much faster, so it catches up. Then the
 * interpreter stops between two steps of the program, and this one goes on from there: with the same variables, objects
 * and calls, as it has done the same things.
 *
 * Both sides are here. The interpreter's (__takeoverNote and the ones after it) writes down each call and what it gave,
 * and sends that to the native program. The other side is for programs built with zyn_takeover.h. A call that isn't the one
 * the interpreter made ends the native program at once, before it did anything, and the interpreter just goes on.
 *
 * What's sent, after each other: a kind (a byte), a size (8 bytes) and that many bytes.
 *     E  a call: a number made from its name and arguments (8 bytes), then what it gave
 *     G  go: the interpreter has stopped. Whether the input has ended (a byte), then what it had read of it but not used
 * Each time the native program has come to all the calls it knows of, it sends how many that were (8 bytes). If there
 * weren't any more, the interpreter stops: whatever it has worked out since then is worked out again, much faster.
 */

#define _POSIX_C_SOURCE 200809L
#include "zyn.h"
#include "zyn_std.h"

#ifdef _WIN32
#include <windows.h>
#elif !defined(__wasi__)
#include <pthread.h>
#include <signal.h>
#include <unistd.h>
#endif
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

volatile bool zyn_following = false;
static const char* run_by = NULL;

ZynVal zyn_run_by(void) { return run_by == NULL ? ZYN_NULLV : zyn_v_str(zyn_string(run_by, (int64_t)strlen(run_by))); }

/* ---- Calls, as numbers and bytes ---- */

static uint64_t mix(uint64_t h, uint64_t x) {
    h = (h ^ x) * 0x9E3779B97F4A7C15ULL;
    return h ^ (h >> 32);
}

static uint64_t mix_bytes(uint64_t h, const char* bytes, size_t n) {
    h = mix(h, n);
    for (; n >= 8; n -= 8, bytes += 8) {
        uint64_t word;
        memcpy(&word, bytes, 8);
        h = mix(h, word);
    }
    if (n > 0) {
        uint64_t word = 0;
        memcpy(&word, bytes, n);
        h = mix(h, word);
    }
    return h;
}

static uint64_t mix_value(uint64_t h, ZynVal v) {
    h = mix(h, v.tag);
    switch (v.tag) {
        case ZYN_INT: return mix(h, (uint64_t)v.i);
        case ZYN_FLOAT: {
            uint64_t bits;
            memcpy(&bits, &v.f, 8);
            return mix(h, bits);
        }
        case ZYN_BOOL: return mix(h, v.b);
        case ZYN_CHAR: return mix(h, v.c);
        case ZYN_STRING:
        case ZYN_BYTES: {
            ZynString* s = v.p;
            return mix_bytes(h, s->data, (size_t)s->len);
        }
        case ZYN_LIST: {
            ZynList* l = v.p;
            h = mix(h, (uint64_t)l->len);
            for (int64_t i = 0; i < l->len; i++) h = mix_value(h, l->items[i]);
            return h;
        }
        default: return h;
    }
}

static uint64_t call_number(const char* name, int64_t n, const ZynVal* args) {
    uint64_t h = mix_bytes(1, name, strlen(name));
    for (int64_t i = 0; i < n; i++) h = mix_value(h, args[i]);
    return h;
}

/* Printing "a" and a line break is the same as printing "a\n" */
static uint64_t print_number(const char* text, size_t n, bool newline) {
    if (!newline && n > 0 && text[n - 1] == '\n') {
        n--;
        newline = true;
    }
    return mix(mix_bytes(2, text, n), newline);
}

#ifdef __wasi__
/* There's one program, and nothing to build another with */
void zyn_takeover_begin(void) {}
bool zyn_follow(const char* name, int n, const ZynVal* args, ZynVal* result) { (void)name; (void)n; (void)args; (void)result; return false; }
bool zyn_follow_print(ZynString* text, bool newline) { (void)text; (void)newline; return false; }
void zyn_follow_all(void) {}
bool zs_fn___takeoverNote__svv(ZynString* name, ZynVal args, ZynVal result, int line) { (void)name; (void)args; (void)result; (void)line; return false; }
bool zs_fn___takeoverStart__vv(ZynVal command, ZynVal env, int line) { (void)command; (void)env; (void)line; return false; }
int64_t zs_fn___takeoverStep__(int line) { (void)line; return -1; }
int64_t zs_fn___takeoverFinish__(int line) { (void)line; return 70; }
void zs_fn___takeoverStop__(int line) { (void)line; }
#else

/* ---- The interpreter's side ---- */

/* What isn't sent yet. More than this isn't kept: the program stays with the interpreter */
#define MOST_NOTED ((size_t)100 * 1024 * 1024)
static char* noted = NULL;
static size_t noted_len = 0, noted_cap = 0;
static int64_t noted_calls = 0;
static bool following_me = false; /* a native program follows this one */
static int64_t reached = -1;      /* how many calls it has come to, as far as it said */

static void note(const void* bytes, size_t n) {
    if (noted_len + n > noted_cap) {
        noted_cap = (noted_len + n) * 2 + 4096;
        noted = realloc(noted, noted_cap);
        if (noted == NULL) {
            fprintf(stderr, "Out of memory\n");
            exit(70);
        }
    }
    memcpy(noted + noted_len, bytes, n);
    noted_len += n;
}

/* False for a value that can't be sent (none of the calls that are noted give one) */
static bool note_value(ZynVal v) {
    unsigned char tag = (unsigned char)v.tag;
    note(&tag, 1);
    switch (v.tag) {
        case ZYN_NULL:
        case ZYN_UNIT: return true;
        case ZYN_INT: note(&v.i, 8); return true;
        case ZYN_FLOAT: note(&v.f, 8); return true;
        case ZYN_BOOL: note(&v.b, 1); return true;
        case ZYN_CHAR: note(&v.c, 4); return true;
        case ZYN_STRING:
        case ZYN_BYTES: {
            ZynString* s = v.p;
            note(&s->len, 8);
            note(s->data, (size_t)s->len);
            return true;
        }
        case ZYN_LIST: {
            ZynList* l = v.p;
            note(&l->len, 8);
            for (int64_t i = 0; i < l->len; i++) {
                if (!note_value(l->items[i])) return false;
            }
            return true;
        }
        default: return false;
    }
}

static void note_frame(char kind, uint64_t size) {
    note(&kind, 1);
    note(&size, 8);
}

bool zs_fn___takeoverNote__svv(ZynString* name, ZynVal args, ZynVal result, int line) {
    (void)line;
    ZynList* items = args.p;
    size_t start = noted_len;
    note_frame('E', 0);
    uint64_t number;
    if (strcmp(name->data, "print") == 0) {
        ZynString* text = zyn_as_str(items->items[0]);
        number = print_number(text->data, (size_t)text->len, false);
    } else {
        number = call_number(name->data, items->len, items->items);
    }
    note(&number, 8);
    if (!note_value(result)) return false;
    uint64_t size = noted_len - start - 9;
    memcpy(noted + start + 1, &size, 8);
    noted_calls++;
    return noted_len <= MOST_NOTED;
}

bool zs_fn___takeoverStart__vv(ZynVal command, ZynVal env, int line) {
    (void)line;
    if (following_me || !zyn_next_start(command.p, env.p)) return false;
    following_me = true;
    reached = -1;
    return true;
}

/* 1 if the native program has caught up with the last call, 0 if it hasn't yet, and -1 if it's gone */
int64_t zs_fn___takeoverStep__(int line) {
    (void)line;
    if (!following_me) return -1;
    if (noted_len > 0) {
        if (!zyn_next_write(noted, noted_len)) return -1;
        noted_len = 0;
        if (noted_cap > 1024 * 1024) {
            free(noted);
            noted = NULL;
            noted_cap = 0;
        }
    }
    static char numbers[512];
    static long have = 0; /* a number may come in two parts */
    for (;;) {
        long n = zyn_next_read(numbers + have, (long)sizeof numbers - have);
        if (n < 0) return -1;
        if (n == 0) break;
        have += n;
        if (have < 8) continue;
        memcpy(&reached, numbers + have - have % 8 - 8, 8);
        memmove(numbers, numbers + have - have % 8, (size_t)(have % 8));
        have %= 8;
    }
    return reached == noted_calls ? 1 : 0;
}

/* Hands the program over, after a step that gave 1. Its exit code, once it has ended */
int64_t zs_fn___takeoverFinish__(int line) {
    (void)line;
    fflush(stdout);
    fflush(stderr);
    const char* left;
    bool ended;
    size_t n = zyn_input_left(&left, &ended);
    note_frame('G', n + 1);
    unsigned char end = ended;
    note(&end, 1);
    note(left, n);
    zyn_next_write(noted, noted_len);
    return zyn_next_wait();
}

void zs_fn___takeoverStop__(int line) {
    (void)line;
    if (following_me) zyn_next_stop();
    following_me = false;
    free(noted);
    noted = NULL;
    noted_len = noted_cap = 0;
}

/* ---- The native program's side ---- */

/* A call the interpreter made that this program hasn't come to yet */
typedef struct Call {
    struct Call* next;
    size_t size;
    char bytes[];
} Call;

/* A thread of its own reads what comes, so the interpreter never has to wait to send it */
#ifdef _WIN32
static SRWLOCK calls_lock = SRWLOCK_INIT;
static CONDITION_VARIABLE calls_changed = CONDITION_VARIABLE_INIT;
#define LOCK() AcquireSRWLockExclusive(&calls_lock)
#define UNLOCK() ReleaseSRWLockExclusive(&calls_lock)
#define WAIT() SleepConditionVariableSRW(&calls_changed, &calls_lock, INFINITE, 0)
#define CHANGED() WakeAllConditionVariable(&calls_changed)
#else
static pthread_mutex_t calls_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t calls_changed = PTHREAD_COND_INITIALIZER;
#define LOCK() pthread_mutex_lock(&calls_lock)
#define UNLOCK() pthread_mutex_unlock(&calls_lock)
#define WAIT() pthread_cond_wait(&calls_changed, &calls_lock)
#define CHANGED() pthread_cond_broadcast(&calls_changed)
#endif
static Call *first_call = NULL, *last_call = NULL;
static Call* go = NULL;
static int64_t seen = 0; /* how many calls this program has come to */

/* Ends this program before it has done anything: the interpreter goes on without it */
static _Noreturn void give_up(void) {
    _exit(0);
}

static bool read_all(char* into, size_t n) {
    while (n > 0) {
        long got = zyn_first_read(into, n);
        if (got <= 0) return false;
        into += got;
        n -= (size_t)got;
    }
    return true;
}

static void read_calls(void) {
    for (;;) {
        char head[9];
        if (!read_all(head, 9)) break;
        uint64_t size;
        memcpy(&size, head + 1, 8);
        Call* c = malloc(sizeof(Call) + size);
        if (c == NULL || !read_all(c->bytes, size)) break;
        c->next = NULL;
        c->size = size;
        LOCK();
        if (head[0] == 'G') {
            go = c;
        } else if (last_call == NULL) {
            first_call = last_call = c;
        } else {
            last_call->next = c;
            last_call = c;
        }
        CHANGED();
        UNLOCK();
    }
    LOCK();
    bool taken_over = go != NULL;
    UNLOCK();
    if (!taken_over) give_up();
    /* zyn was stopped without a chance to pass that on: so is the program */
#ifdef _WIN32
    TerminateProcess(GetCurrentProcess(), 143);
#else
    kill(getpid(), SIGTERM);
#endif
}

#ifdef _WIN32
static DWORD WINAPI read_calls_thread(LPVOID unused) { (void)unused; read_calls(); return 0; }
#else
static void* read_calls_thread(void* unused) { (void)unused; read_calls(); return NULL; }
#endif

/* The next call the interpreter made, or NULL once there are none: then this program goes on by itself */
static Call* next_call(void) {
    bool parked = zyn_park();
    LOCK();
    while (first_call == NULL && go == NULL) WAIT();
    Call* c = first_call;
    if (c != NULL) {
        first_call = c->next;
        if (first_call == NULL) last_call = NULL;
    }
    UNLOCK();
    zyn_unpark(parked);
    seen++;
    if (c == NULL) {
        zyn_input_give(go->bytes + 1, go->size - 1, go->bytes[0] != 0);
        zyn_following = false;
    }
    return c;
}

typedef struct { const char* at; } Reading;

static void take(Reading* r, void* into, size_t n) {
    memcpy(into, r->at, n);
    r->at += n;
}

static ZynVal value_of(Reading* r) {
    unsigned char tag;
    take(r, &tag, 1);
    ZynVal v = {.tag = tag};
    v.i = 0;
    switch (tag) {
        case ZYN_INT: take(r, &v.i, 8); break;
        case ZYN_FLOAT: take(r, &v.f, 8); break;
        case ZYN_BOOL: take(r, &v.b, 1); break;
        case ZYN_CHAR: take(r, &v.c, 4); break;
        case ZYN_STRING:
        case ZYN_BYTES: {
            int64_t n;
            take(r, &n, 8);
            v.p = zyn_string(r->at, n);
            r->at += n;
            break;
        }
        case ZYN_LIST: {
            int64_t n;
            take(r, &n, 8);
            ZynList* l = zyn_list_new(n);
            for (int64_t i = 0; i < n; i++) zyn_list_push(l, value_of(r));
            v.p = l;
            break;
        }
        default: break;
    }
    return v;
}

static bool follow(uint64_t number, ZynVal* result) {
    Call* c = next_call();
    if (c == NULL) return false;
    Reading r = {c->bytes};
    uint64_t made;
    take(&r, &made, 8);
    if (made != number) give_up();
    LOCK();
    bool all = first_call == NULL && go == NULL;
    UNLOCK();
    if (all) zyn_first_write((const char*)&seen, 8);
    if (result != NULL) *result = value_of(&r);
    free(c);
    return true;
}

bool zyn_follow(const char* name, int n, const ZynVal* args, ZynVal* result) {
    return follow(call_number(name, n, args), result);
}

bool zyn_follow_print(ZynString* text, bool newline) {
    return follow(print_number(text == NULL ? "" : text->data, text == NULL ? 0 : (size_t)text->len, newline), NULL);
}

void zyn_follow_all(void) {
    if (zyn_following && next_call() != NULL) give_up();
}

void zyn_takeover_begin(void) {
    run_by = zyn_env_taken("ZYN_RUN_BY");
    int opened = zyn_first_open();
    if (opened == 0) return;
    if (opened < 0) give_up();
    zyn_following = true;
    zyn_before_end = zyn_follow_all;
#ifdef _WIN32
    HANDLE thread = CreateThread(NULL, 0, read_calls_thread, NULL, 0, NULL);
    if (thread == NULL) give_up();
    CloseHandle(thread);
#else
    /* The program's signals go to its own threads */
    sigset_t all, before;
    sigfillset(&all);
    pthread_sigmask(SIG_SETMASK, &all, &before);
    pthread_t thread;
    int started = pthread_create(&thread, NULL, read_calls_thread, NULL);
    pthread_sigmask(SIG_SETMASK, &before, NULL);
    if (started != 0) give_up();
    pthread_detach(thread);
#endif
    /* In case the program hasn't called anything yet */
    zyn_first_write((const char*)&seen, 8);
}
#endif
