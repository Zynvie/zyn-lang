/*
 * zyn profile: how often each of the program's functions ran, and for how long. The generated code calls
 * zyn_profile_enter and zyn_profile_leave around each function's body (only in a profiled program). Time a thread
 * spends waiting (asleep, for a lock, for the network) isn't counted as a function's: it's kept apart.
 *
 * When the program ends, the counts go to the file named by ZYN_PROFILE_TO, which zyn makes a report of
 * (compiler/src/profile.zyn, which says what's in the file). runtime/jvm/zyn/runtime/Profile.java and
 * compiler/src/interp/profiler.zyn do the same for the other two ways of running a program.
 */

#define _POSIX_C_SOURCE 200809L
#include "zyn.h"
#include "zyn_std.h"

#ifdef _WIN32
#include <windows.h>
#else
#include <pthread.h>
#include <unistd.h>
#endif
#ifndef __wasi__
#include <signal.h>
#endif
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

/* A function in the calls that led to it. A function that calls itself again, directly or not, is there once */
typedef struct Node {
    int fn;
    struct Node *outer, *first, *next;
    int64_t calls;      /* how often it was called here */
    int64_t made;       /* how many calls it made, whichever function's they were */
    int64_t own, waited;
} Node;

typedef struct {
    int64_t total;      /* the time from its calls' starts to their ends, counted once where it calls itself */
    int64_t times;      /* how many of its calls that is: not those inside another one of its calls */
    int64_t calls_in;   /* how many calls happened in that time (itself too), to take off what counting them took */
    int64_t started, calls_then;
    int64_t active;     /* how many of its calls are running */
} Whole;

typedef struct Thread {
    Node root;
    Node* now;
    Whole* wholes;      /* by function: 1, 2, ... */
    ZynProfiled* top;
    int64_t last;       /* up to when time was counted */
    int64_t waited;     /* how long it has waited in all: its clock leaves that out */
    int64_t waits_since;
    int waiting;        /* how many waits it's in (one can be inside another) */
    int64_t calls;
    struct Thread* next;
    bool free;          /* its thread has ended: a new one goes on counting here */
} Thread;

bool zyn_profiling = false;
static int functions;
static Thread* threads = NULL;
static Thread* first; /* the one that runs main */
static ZynMutex threads_lock;
static _Thread_local Thread* mine = NULL;

static int64_t nanos(void) { return zs_fn___monotonicNanos__(0); }

static Thread* new_thread(void) {
    Thread* t = calloc(1, sizeof(Thread));
    if (t != NULL) t->wholes = calloc((size_t)functions + 1, sizeof(Whole));
    if (t == NULL || t->wholes == NULL) {
        fprintf(stderr, "Runtime error: out of memory\n");
        _Exit(70);
    }
    t->now = &t->root;
    t->last = nanos();
    return t;
}

/* This thread's, or if it has none yet, that of a thread that ended (or else a new one) */
static Thread* here(void) {
    if (mine != NULL) return mine;
    while (!zyn_mutex_try_lock(&threads_lock)) {}
    for (Thread* t = threads; t != NULL && mine == NULL; t = t->next) {
        if (t->free) mine = t;
    }
    if (mine == NULL) {
        mine = new_thread();
        mine->next = threads;
        threads = mine;
        if (first == NULL) first = mine;
    }
    mine->free = false;
    mine->last = nanos() - mine->waited;
    zyn_mutex_unlock(&threads_lock);
    return mine;
}

/* Counts the time since the last time as the running function's. The thread's clock */
static inline int64_t count(Thread* t) {
    int64_t now = nanos() - t->waited;
    t->now->own += now - t->last;
    t->last = now;
    return now;
}

static Node* inside(Node* outer, int fn) {
    for (Node* n = outer; n != NULL; n = n->outer) {
        if (n->fn == fn) return n;
    }
    for (Node* n = outer->first; n != NULL; n = n->next) {
        if (n->fn == fn) return n;
    }
    Node* made = calloc(1, sizeof(Node));
    if (made == NULL) {
        fprintf(stderr, "Runtime error: out of memory\n");
        _Exit(70);
    }
    made->fn = fn;
    made->outer = outer;
    made->next = outer->first;
    outer->first = made;
    return made;
}

static inline void enter(Thread* t, ZynProfiled* f, int fn) {
    int64_t now = count(t);
    f->fn = fn;
    f->outer = t->top;
    f->node = t->now;
    t->top = f;
    t->now->made++;
    t->now = inside(t->now, fn);
    t->now->calls++;
    Whole* w = &t->wholes[fn];
    if (w->active++ == 0) {
        w->started = now;
        w->calls_then = t->calls;
        w->times++;
    }
    t->calls++;
}

static inline void leave(Thread* t, ZynProfiled* f) {
    int64_t now = count(t);
    Whole* w = &t->wholes[f->fn];
    if (--w->active == 0) {
        w->total += now - w->started;
        w->calls_in += t->calls - w->calls_then;
    }
    t->now = f->node;
    t->top = f->outer;
}

void zyn_profile_enter(ZynProfiled* f, int fn) { enter(here(), f, fn); }
void zyn_profile_leave(ZynProfiled* f) { leave(mine, f); }

/* The function running, for an error to go back to */
ZynProfiled* zyn_profile_top(void) { return mine != NULL ? mine->top : NULL; }

/* An error ended the calls inside [f] */
void zyn_profile_back_to(ZynProfiled* f) {
    while (mine != NULL && mine->top != NULL && mine->top != f) leave(mine, mine->top);
}

/* The program's own code starts to run (once the standard library is ready): its time counts from now on */
void zyn_profile_code_starts(void) { here(); }

/* The thread ends */
void zyn_profile_thread_ends(void) {
    if (mine == NULL) return;
    while (mine->top != NULL) leave(mine, mine->top);
    count(mine);
    while (!zyn_mutex_try_lock(&threads_lock)) {}
    mine->free = true;
    zyn_mutex_unlock(&threads_lock);
    mine = NULL;
}

void zyn_profile_wait(bool starts) {
    Thread* t = here();
    if (starts) {
        if (t->waiting++ == 0) {
            count(t);
            t->waits_since = nanos();
        }
    } else if (--t->waiting == 0) {
        int64_t waited = nanos() - t->waits_since;
        t->waited += waited;
        t->now->waited += waited;
    }
}

/* ---- The end ---- */

/* What counting a call takes, in picoseconds: [in] of it counts as the call's own time, and [around] as its caller's */
static void measure(int64_t* in, int64_t* around) {
    enum { TIMES = 5000 };
    int64_t best = INT64_MAX;
    *in = *around = 0;
    for (int round = 0; round < 8; round++) {
        Thread* t = new_thread();
        for (int i = 0; i < TIMES; i++) {
            ZynProfiled f;
            enter(t, &f, functions > 0 ? 1 : 0);
            leave(t, &f);
        }
        int64_t inner = t->root.first != NULL ? t->root.first->own : 0;
        if (inner + t->root.own < best) {
            best = inner + t->root.own;
            *in = inner * 1000 / TIMES;
            *around = t->root.own * 1000 / TIMES;
        }
    }
}

static void write_node(FILE* out, Node* n, int depth) {
    fprintf(out, "node %d %d %lld %lld %lld %lld\n", depth, n->fn, (long long)n->calls, (long long)n->made, (long long)n->own,
            (long long)n->waited);
    for (Node* c = n->first; c != NULL; c = c->next) write_node(out, c, depth + 1);
}

static void write_profile(void) {
    static volatile int written = 0;
    if (written) return;
    written = 1;
    const char* to = getenv("ZYN_PROFILE_TO");
    FILE* out = to != NULL ? fopen(to, "wb") : NULL;
    if (out == NULL) return;
    for (Thread* t = threads; t != NULL; t = t->next) {
        /* What's still running (after exit(), or Ctrl+C) counts up to now */
        if (t->waiting > 0) {
            int64_t waited = nanos() - t->waits_since;
            t->waited += waited;
            t->now->waited += waited;
        }
        int64_t now = t->free ? t->last : count(t);
        fprintf(out, "%s\n", t == first ? "main" : "task");
        for (int i = 1; i <= functions; i++) {
            Whole* w = &t->wholes[i];
            if (w->active > 0) {
                w->total += now - w->started;
                w->calls_in += t->calls - w->calls_then;
            }
            if (w->times > 0) fprintf(out, "total %d %lld %lld %lld\n", i, (long long)w->total, (long long)w->times, (long long)w->calls_in);
        }
        write_node(out, &t->root, 0);
    }
    int64_t in, around;
    measure(&in, &around);
    fprintf(out, "call %lld %lld\n", (long long)in, (long long)around);
    fclose(out);
}

#if defined(_WIN32)
static BOOL WINAPI on_ctrl(DWORD kind) {
    (void)kind;
    write_profile();
    ExitProcess(130);
}
#elif !defined(__wasi__)
/* A signal's handler can do very little, so it wakes a thread that writes the profile */
static int wakes[2];

static void on_signal(int sig) {
    unsigned char number = (unsigned char)sig;
    if (write(wakes[1], &number, 1) != 1) _exit(128 + sig);
}

static void* until_signal(void* arg) {
    (void)arg;
    unsigned char sig = 0;
    while (read(wakes[0], &sig, 1) != 1) {}
    fflush(stdout);
    write_profile();
    _exit(128 + sig);
}
#endif

/* The program starts: it has [count] functions to profile. Ctrl+C, which is how a server ends, shows the profile too */
void zyn_profile_start(int count) {
    functions = count;
    zyn_mutex_init(&threads_lock);
    zyn_profiling = true;
    atexit(write_profile);
#if defined(_WIN32)
    SetConsoleCtrlHandler(on_ctrl, TRUE);
#elif !defined(__wasi__)
    pthread_t thread;
    if (pipe(wakes) == 0 && pthread_create(&thread, NULL, until_signal, NULL) == 0) {
        signal(SIGINT, on_signal);
        signal(SIGTERM, on_signal);
    }
#endif
}
