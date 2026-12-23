/*
 * Zyn's garbage collector for native programs: a conservative mark-and-sweep collector.
 *
 * Conservative means it doesn't need to know where pointers are: it treats every word on the stack, in the
 * registered globals and inside objects as a possible pointer. A word that points into an object keeps it
 * alive, even if it points into the middle (the C compiler may keep only such pointers). Now and then a
 * number that happens to look like an address keeps some garbage alive; that's the price of not needing
 * the compiler's help to find pointers.
 *
 * The heap: small objects live in 256 KB chunks, each holding slots of one size (16, 32, 48, ... bytes).
 * A big object gets a region of its own. Chunks and regions start at multiples of 256 KB, and a two-level table
 * maps each 256 KB segment to its chunk, so checking whether a word points into the heap is quick.
 *
 * "Atomic" objects (strings, arrays of numbers) hold no pointers, so they aren't scanned.
 *
 * A collection happens when the program has allocated more than max(32 MB, the live heap) since the
 * last one, so the heap stays within about twice what's live. Environment variables:
 *   ZYN_GC_THRESHOLD=<bytes>  collect after this many bytes instead of 32 MB (small values test the collector)
 *   ZYN_GC_STATS=1            print what the collector did when the program ends
 *
 * Threads: once a task starts (std.concurrent), allocating takes a lock, and a collection first stops every
 * thread. Threads stop at their next call, loop iteration or allocation (ZYN_POLL), saving their registers, and
 * the collector looks through every thread's stack. A thread in a wait (zyn_blocking) has stopped already.
 */
#include "zyn.h"

#include <setjmp.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#ifdef _WIN32
#include <malloc.h>
#include <windows.h>
#else
#include <errno.h>
#include <pthread.h>
#include <sys/time.h>
#include <time.h>
#endif

/* ---- Mutexes and condition variables ---- */

#ifdef _WIN32
#define MUTEX(m) ((SRWLOCK*)(m)->bytes)
#define COND(c) ((CONDITION_VARIABLE*)(c)->bytes)
_Static_assert(sizeof(SRWLOCK) <= sizeof(ZynMutex), "ZynMutex is too small");
_Static_assert(sizeof(CONDITION_VARIABLE) <= sizeof(ZynCond), "ZynCond is too small");
void zyn_mutex_init(ZynMutex* m) { InitializeSRWLock(MUTEX(m)); }
static void raw_lock(ZynMutex* m) { AcquireSRWLockExclusive(MUTEX(m)); }
bool zyn_mutex_try_lock(ZynMutex* m) { return TryAcquireSRWLockExclusive(MUTEX(m)) != 0; }
void zyn_mutex_unlock(ZynMutex* m) { ReleaseSRWLockExclusive(MUTEX(m)); }
void zyn_cond_init(ZynCond* c) { InitializeConditionVariable(COND(c)); }
static bool raw_wait(ZynCond* c, ZynMutex* m, int64_t millis) {
    DWORD ms = millis < 0 ? INFINITE : (millis >= 0x7FFFFFFF ? 0x7FFFFFFE : (DWORD)millis);
    return SleepConditionVariableSRW(COND(c), MUTEX(m), ms, 0) != 0;
}
void zyn_cond_signal(ZynCond* c, bool all) {
    if (all) WakeAllConditionVariable(COND(c));
    else WakeConditionVariable(COND(c));
}
#else
#define MUTEX(m) ((pthread_mutex_t*)(m)->bytes)
#define COND(c) ((pthread_cond_t*)(c)->bytes)
_Static_assert(sizeof(pthread_mutex_t) <= sizeof(ZynMutex), "ZynMutex is too small");
_Static_assert(sizeof(pthread_cond_t) <= sizeof(ZynCond), "ZynCond is too small");
void zyn_mutex_init(ZynMutex* m) { pthread_mutex_init(MUTEX(m), NULL); }
static void raw_lock(ZynMutex* m) { pthread_mutex_lock(MUTEX(m)); }
bool zyn_mutex_try_lock(ZynMutex* m) { return pthread_mutex_trylock(MUTEX(m)) == 0; }
void zyn_mutex_unlock(ZynMutex* m) { pthread_mutex_unlock(MUTEX(m)); }
void zyn_cond_init(ZynCond* c) { pthread_cond_init(COND(c), NULL); }
static bool raw_wait(ZynCond* c, ZynMutex* m, int64_t millis) {
    if (millis < 0) return pthread_cond_wait(COND(c), MUTEX(m)) == 0;
    struct timeval now;
    gettimeofday(&now, NULL);
    int64_t ns = (int64_t)now.tv_usec * 1000 + (millis % 1000) * 1000000;
    struct timespec until;
    until.tv_sec = now.tv_sec + (time_t)(millis / 1000) + (time_t)(ns / 1000000000);
    until.tv_nsec = (long)(ns % 1000000000);
    return pthread_cond_timedwait(COND(c), MUTEX(m), &until) != ETIMEDOUT;
}
void zyn_cond_signal(ZynCond* c, bool all) {
    if (all) pthread_cond_broadcast(COND(c));
    else pthread_cond_signal(COND(c));
}
#endif

#define CHUNK_SIZE ((uintptr_t)256 * 1024)
#define LARGE ((size_t)32 * 1024)

/* Slot states */
#define FREE 0
#define USED 1
#define MARKED 2
#define LISTED 3 /* given back with zyn_free: on its class's free list */

typedef struct Chunk {
    char* start;
    size_t size;   /* bytes per slot */
    uint64_t inverse; /* 2^34 / size, rounded up, to divide by size with (see slot_of); 0 for a big object */
    size_t count;  /* slots */
    size_t region; /* bytes of memory, a multiple of CHUNK_SIZE */
    bool atomic;
    int cls;       /* size class, or -1 for a big object */
    uint8_t* state;
    size_t live;   /* slots in use after the last sweep */
    struct Chunk* next_partial;
} Chunk;

static const size_t class_sizes[] = {
    16, 32, 48, 64, 80, 96, 128, 160, 192, 256, 320, 384, 512, 640, 768, 1024, 1280, 1536, 2048,
    2560, 3072, 4096, 5120, 6144, 8192, 10240, 12288, 16384, 20480, 24576, 32768,
};
#define NCLASSES ((int)(sizeof class_sizes / sizeof class_sizes[0]))
/* The class of each size, by size / 16 rounded up */
static uint8_t class_index[LARGE / 16 + 1];

/* Slots that zyn_free gave back, linked through their first word; [1] for atomic objects */
static void* free_lists[2][NCLASSES];
/* The chunks of each class with free slots, from the sweep. A thread that needs slots takes a whole chunk: it can
   then go through the chunk without the lock */
static Chunk* partial[2][NCLASSES];
/* The chunk each class allocates from without threads, and the first of its slots that may be free */
static Chunk* current[2][NCLASSES];
static size_t cursor[2][NCLASSES];

static Chunk** chunks;
static size_t nchunks, chunks_cap;

/* Segment address → chunk, in two levels: the address's top bits choose a table, made when a chunk first needs it, and
   the next LEAF_BITS bits the chunk in it. That covers the 48 bits that addresses have on 64-bit systems. */
#define SEGMENT_BITS 18
#define LEAF_BITS 15
#define LEAF_SIZE ((size_t)1 << LEAF_BITS)
#define TOP_SIZE (sizeof(void*) > 4 ? (size_t)1 << (48 - SEGMENT_BITS - LEAF_BITS) : (size_t)1)
_Static_assert(USED == 1 && FREE == 0, "sweep relies on these");
_Static_assert(((uintptr_t)1 << SEGMENT_BITS) == CHUNK_SIZE, "SEGMENT_BITS must match CHUNK_SIZE");
static Chunk** segments[sizeof(void*) > 4 ? 1 << (48 - SEGMENT_BITS - LEAF_BITS) : 1];

/* Globals that may hold pointers, registered by the generated code */
typedef struct { void* p; size_t size; } Root;
static Root* roots;
static size_t nroots, roots_cap;

static size_t allocated_since;  /* bytes allocated since the last collection */
static size_t allocated_alone;  /* bytes allocated before that, while there was only one thread */
/* Every chunk is between these addresses: a word outside them can't point into the heap */
static uintptr_t heap_lo = UINTPTR_MAX, heap_hi;
static size_t threshold = (size_t)32 * 1024 * 1024;
static size_t min_threshold = (size_t)32 * 1024 * 1024;
static size_t heap_bytes, peak_heap_bytes, live_bytes;
static int64_t collections;
static bool started, show_stats;

/* Objects found alive but not yet scanned */
static Chunk** mark_chunks;
static size_t* mark_slots;
static size_t mark_len, mark_cap;

static void* raw_alloc(size_t size) {
    void* p = malloc(size);
    if (p == NULL) {
        fprintf(stderr, "Runtime error: out of memory\n");
        exit(70);
    }
    return p;
}

static void* raw_grow(void* p, size_t size) {
    void* q = realloc(p, size);
    if (q == NULL) {
        fprintf(stderr, "Runtime error: out of memory\n");
        exit(70);
    }
    return q;
}

static void* region_alloc(size_t size) {
    void* p = NULL;
#ifdef _WIN32
    p = _aligned_malloc(size, CHUNK_SIZE);
#elif defined(__wasi__)
    /* WebAssembly's posix_memalign doesn't align this far: the region starts at an aligned address in a bigger
       block, whose start is kept just before the region, for region_free */
    void* raw = malloc(size + CHUNK_SIZE);
    if (raw != NULL) {
        p = (void*)(((uintptr_t)raw + sizeof(void*) + CHUNK_SIZE - 1) & ~(CHUNK_SIZE - 1));
        ((void**)p)[-1] = raw;
    }
#else
    if (posix_memalign(&p, CHUNK_SIZE, size) != 0) p = NULL;
#endif
    if (p == NULL) {
        fprintf(stderr, "Runtime error: out of memory\n");
        exit(70);
    }
    return p;
}

static void region_free(void* p) {
#ifdef _WIN32
    _aligned_free(p);
#elif defined(__wasi__)
    free(((void**)p)[-1]);
#else
    free(p);
#endif
}

/* ---- The segment table ---- */

/** Makes [c] (or NULL) the chunk of the [region] bytes from [start]. */
static void set_segments(char* start, size_t region, Chunk* c) {
    for (size_t offset = 0; offset < region; offset += CHUNK_SIZE) {
        uint64_t n = (uint64_t)((uintptr_t)start + offset) >> SEGMENT_BITS;
        size_t top = (size_t)(n >> LEAF_BITS);
        if (top >= TOP_SIZE) {
            fprintf(stderr, "Runtime error: memory at an address the garbage collector can't use\n");
            exit(70);
        }
        if (segments[top] == NULL) {
            segments[top] = calloc(LEAF_SIZE, sizeof(Chunk*));
            if (segments[top] == NULL) {
                fprintf(stderr, "Runtime error: out of memory\n");
                exit(70);
            }
        }
        segments[top][n & (LEAF_SIZE - 1)] = c;
    }
}

/** The chunk that [address] is in, or NULL. */
static inline Chunk* chunk_of(uintptr_t address) {
    if (address < heap_lo || address >= heap_hi) return NULL;
    uint64_t n = (uint64_t)address >> SEGMENT_BITS;
    Chunk** leaf = segments[n >> LEAF_BITS];
    return leaf == NULL ? NULL : leaf[n & (LEAF_SIZE - 1)];
}

/** Which slot of [c] the byte at [offset] is in: offset / c->size (exact, as offset < 2^18 and size <= 2^15). */
static inline size_t slot_of(const Chunk* c, uintptr_t offset) {
    return (size_t)(((uint64_t)offset * c->inverse) >> 34);
}

/* ---- Chunks ---- */

static Chunk* new_chunk(size_t size, size_t count, size_t region, bool atomic, int cls) {
    Chunk* c = raw_alloc(sizeof(Chunk));
    c->start = region_alloc(region);
    c->size = size;
    c->inverse = cls < 0 ? 0 : (((uint64_t)1 << 34) + size - 1) / size;
    c->count = count;
    c->region = region;
    c->atomic = atomic;
    c->cls = cls;
    c->state = raw_alloc(count);
    memset(c->state, FREE, count);
    c->live = 0;
    if (nchunks == chunks_cap) {
        chunks_cap = chunks_cap == 0 ? 64 : chunks_cap * 2;
        chunks = raw_grow(chunks, sizeof(Chunk*) * chunks_cap);
    }
    chunks[nchunks++] = c;
    set_segments(c->start, region, c);
    if ((uintptr_t)c->start < heap_lo) heap_lo = (uintptr_t)c->start;
    if ((uintptr_t)c->start + region > heap_hi) heap_hi = (uintptr_t)c->start + region;
    heap_bytes += region;
    if (heap_bytes > peak_heap_bytes) peak_heap_bytes = heap_bytes;
    return c;
}

static void delete_chunk(Chunk* c) {
    heap_bytes -= c->region;
    set_segments(c->start, c->region, NULL);
    region_free(c->start);
    free(c->state);
    free(c);
}

/* ---- Marking ---- */

static void push_mark(Chunk* c, size_t slot) {
    if (mark_len == mark_cap) {
        mark_cap = mark_cap == 0 ? 4096 : mark_cap * 2;
        mark_chunks = raw_grow(mark_chunks, sizeof(Chunk*) * mark_cap);
        mark_slots = raw_grow(mark_slots, sizeof(size_t) * mark_cap);
    }
    mark_chunks[mark_len] = c;
    mark_slots[mark_len] = slot;
    mark_len++;
}

/** If [word] points into a live object that isn't marked yet, marks it (to be scanned later). */
static inline void consider(uintptr_t word) {
    Chunk* c = chunk_of(word);
    if (c == NULL) return;
    size_t slot = slot_of(c, word - (uintptr_t)c->start);
    if (slot >= c->count || c->state[slot] != USED) return;
    c->state[slot] = MARKED;
    if (!c->atomic) push_mark(c, slot);
}

static void scan(const char* from, const char* to) {
    from = (const char*)(((uintptr_t)from + sizeof(void*) - 1) & ~(uintptr_t)(sizeof(void*) - 1));
    for (const char* p = from; p + sizeof(void*) <= to; p += sizeof(void*)) {
        uintptr_t word;
        memcpy(&word, p, sizeof word);
        consider(word);
    }
}

/* Objects wait here a little before they're scanned, so the memory they're in is on its way to the cache by then */
#define AHEAD 8

static void drain(void) {
    struct { char* obj; size_t size; } waiting[AHEAD];
    size_t first = 0, count = 0;
    while (mark_len > 0 || count > 0) {
        while (mark_len > 0 && count < AHEAD) {
            mark_len--;
            Chunk* c = mark_chunks[mark_len];
            char* obj = c->start + mark_slots[mark_len] * c->size;
            __builtin_prefetch(obj);
            size_t at = (first + count) % AHEAD;
            waiting[at].obj = obj;
            waiting[at].size = c->size;
            count++;
        }
        char* obj = waiting[first].obj;
        size_t size = waiting[first].size;
        first = (first + 1) % AHEAD;
        count--;
        scan(obj, obj + size);
    }
}

/* ---- Threads ---- */

typedef struct Thread {
    char* stack_base;   /* NULL until the thread runs */
    char* stack_top;    /* where its stack ended when it stopped */
    jmp_buf registers;  /* its registers when it stopped */
    bool stopped;       /* parked: waiting, or stopped for a collection */
    void* keep;         /* what it runs, kept alive from before it starts */
    /* Free slots of each class that only this thread allocates from, without the lock. They're marked as used
       already (so the collector frees the ones left), and emptied at each collection. */
    void* cache[2][NCLASSES];
    /* A new chunk of each class that only this thread allocates from: the next slot, and the chunk's end */
    char* bump[2][NCLASSES];
    char* bump_end[2][NCLASSES];
    size_t allocated; /* bytes it allocated from its caches since it last counted them in allocated_since */
    size_t total;     /* bytes it allocated before those, once there were several threads */
    struct Thread* next;
} Thread;

static void start(void);
static Thread main_thread;
static Thread* threads;              /* every thread but the main one */
static _Thread_local Thread* self;   /* NULL on a thread that isn't Zyn's */
static ZynMutex world;               /* the heap and the list of threads */
static ZynCond stopped_cond, resume_cond;
static int64_t running = 1;          /* threads that haven't stopped */
static bool multi;                   /* a second thread was started: allocating takes the lock */
volatile int zyn_gc_stop;

static void scan_stack(char* top, char* base) {
    if (base == NULL) return;
    if (top < base) scan(top, base);
    else scan(base, top);
}

/* Not inlined, so the caller's registers (saved by setjmp) are on the stack above this frame */
__attribute__((noinline)) static void mark_roots(void) {
    char here;
    if (self != NULL) scan_stack(&here, self->stack_base);
    drain();
    for (Thread* t = threads; t != NULL; t = t->next) {
        if (t == self) continue;
        scan((char*)&t->keep, (char*)&t->keep + sizeof t->keep);
        if (t->stack_base != NULL) {
            scan((char*)&t->registers, (char*)&t->registers + sizeof t->registers);
            scan_stack(t->stack_top, t->stack_base);
        }
        drain();
    }
    if (self != &main_thread && main_thread.stack_base != NULL) {
        scan((char*)&main_thread.registers, (char*)&main_thread.registers + sizeof main_thread.registers);
        scan_stack(main_thread.stack_top, main_thread.stack_base);
        drain();
    }
    for (size_t i = 0; i < nroots; i++) {
        scan(roots[i].p, (char*)roots[i].p + roots[i].size);
        drain();
    }
}

/* ---- Sweeping ---- */

static void sweep(void) {
    memset(free_lists, 0, sizeof free_lists);
    memset(current, 0, sizeof current);
    memset(partial, 0, sizeof partial);
    live_bytes = 0;
    size_t kept = 0;
    size_t empty_small = 0;
    for (size_t i = 0; i < nchunks; i++) {
        Chunk* c = chunks[i];
        size_t live = 0;
        uint8_t* state = c->state;
        /* MARKED (alive) becomes USED, and the rest FREE */
        for (size_t s = 0; s < c->count; s++) {
            uint8_t alive = state[s] == MARKED;
            state[s] = alive; /* USED is 1 and FREE is 0 */
            live += alive;
        }
        c->live = live;
        live_bytes += live * c->size;
        /* Give empty chunks back to the system (keeping a few small ones for reuse) */
        if (live == 0 && (c->cls < 0 || ++empty_small > 32)) {
            delete_chunk(c);
            continue;
        }
        chunks[kept++] = c;
        if (c->cls >= 0 && live < c->count) {
            c->next_partial = partial[c->atomic][c->cls];
            partial[c->atomic][c->cls] = c;
        }
    }
    nchunks = kept;
}

/* Stops here until the collection that's waiting for this thread is done. With the world lock. */
__attribute__((noinline)) static void stop_locked(void) {
    setjmp(self->registers);
    char here;
    self->stack_top = &here;
    self->stopped = true;
    running--;
    zyn_cond_signal(&stopped_cond, true);
    while (zyn_gc_stop) raw_wait(&resume_cond, &world, -1);
    self->stopped = false;
    running++;
}

void zyn_safepoint(void) {
    if (self == NULL) return;
    raw_lock(&world);
    if (zyn_gc_stop) stop_locked();
    zyn_mutex_unlock(&world);
}

__attribute__((noinline)) bool zyn_park(void) {
    /* Parking again while parked (a lock taken while waiting for the network, say) does nothing */
    if (self == NULL || self->stopped) return false;
    /* What the program printed shows before it waits, also where that goes to a file or another program */
    fflush(stdout);
    if (zyn_profiling) zyn_profile_wait(true);
    if (!multi) {
        /* (There's no other thread to collect meanwhile. A thread that starts now is started by this one) */
        if (zyn_profiling) self->stopped = true;
        return zyn_profiling;
    }
    raw_lock(&world);
    setjmp(self->registers);
    char here;
    self->stack_top = &here;
    self->stopped = true;
    running--;
    zyn_cond_signal(&stopped_cond, true);
    zyn_mutex_unlock(&world);
    return true;
}

void zyn_unpark(bool parked) {
    if (!parked) return;
    if (multi) {
        raw_lock(&world);
        while (zyn_gc_stop) raw_wait(&resume_cond, &world, -1);
        running++;
    }
    self->stopped = false;
    if (multi) zyn_mutex_unlock(&world);
    if (zyn_profiling) zyn_profile_wait(false);
}

void zyn_blocking(void (*wait)(void* arg), void* arg) {
    bool parked = zyn_park();
    wait(arg);
    zyn_unpark(parked);
}

static void lock_wait(void* m) { raw_lock(m); }

void zyn_mutex_lock(ZynMutex* m) {
    if (zyn_mutex_try_lock(m)) return;
    zyn_blocking(lock_wait, m);
}

typedef struct { ZynCond* c; ZynMutex* m; int64_t millis; bool signaled; } CondWait;
static void cond_wait(void* arg) {
    CondWait* w = arg;
    w->signaled = raw_wait(w->c, w->m, w->millis);
}

bool zyn_cond_wait(ZynCond* c, ZynMutex* m, int64_t millis) {
    CondWait w = {c, m, millis, false};
    zyn_blocking(cond_wait, &w);
    return w.signaled;
}

#ifdef __wasi__
/* There are no threads: a task runs on the stack of the one that started it (see start_thread in zyn_system.c) */
void* zyn_gc_thread_new(void* keep) { return NULL; }
void zyn_gc_thread_begin(void* thread, void* stack_base) {}
void zyn_gc_thread_end(void* thread) {}
#else
void* zyn_gc_thread_new(void* keep) {
    Thread* t = calloc(1, sizeof(Thread));
    if (t == NULL) {
        fprintf(stderr, "Out of memory\n");
        exit(70);
    }
    t->keep = keep;
    t->stopped = true;
    if (!multi) {
        zyn_mutex_init(&world);
        zyn_cond_init(&stopped_cond);
        zyn_cond_init(&resume_cond);
    }
    raw_lock(&world);
    if (!started) start();
    if (!multi) main_thread.total = allocated_alone + allocated_since;
    multi = true;
    t->next = threads;
    threads = t;
    zyn_mutex_unlock(&world);
    return t;
}

void zyn_gc_thread_begin(void* thread, void* stack_base) {
    Thread* t = thread;
    self = t;
    raw_lock(&world);
    while (zyn_gc_stop) raw_wait(&resume_cond, &world, -1);
    t->stack_base = stack_base;
    t->stopped = false;
    running++;
    zyn_mutex_unlock(&world);
}

void zyn_gc_thread_end(void* thread) {
    Thread* t = thread;
    raw_lock(&world);
    for (Thread** p = &threads; *p != NULL; p = &(*p)->next) {
        if (*p == t) {
            *p = t->next;
            break;
        }
    }
    if (!t->stopped) running--;
    zyn_cond_signal(&stopped_cond, true);
    zyn_mutex_unlock(&world);
    if (self == t) self = NULL;
    free(t);
}
#endif

/* With the world lock if there are threads */
static void collect(void) {
    if (multi) {
        zyn_gc_stop = 1;
        while (running > 1) raw_wait(&stopped_cond, &world, -1);
    }
    jmp_buf registers;
    setjmp(registers); /* puts the registers on the stack, where mark_roots finds them */
    mark_roots();
    /* The slots in the threads' caches are unmarked, so the sweep frees them */
    memset(main_thread.cache, 0, sizeof main_thread.cache);
    memset(main_thread.bump, 0, sizeof main_thread.bump);
    memset(main_thread.bump_end, 0, sizeof main_thread.bump_end);
    main_thread.total += main_thread.allocated;
    main_thread.allocated = 0;
    for (Thread* t = threads; t != NULL; t = t->next) {
        t->total += t->allocated;
        t->allocated = 0;
        memset(t->cache, 0, sizeof t->cache);
        memset(t->bump, 0, sizeof t->bump);
        memset(t->bump_end, 0, sizeof t->bump_end);
    }
    sweep();
    collections++;
    allocated_alone += multi ? 0 : allocated_since;
    allocated_since = 0;
    /* The next collection comes after allocating 1.5 times what's live: fewer collections of a big heap, for at
       most 2.5 times its memory */
    threshold = live_bytes + live_bytes / 2 > min_threshold ? live_bytes + live_bytes / 2 : min_threshold;
    if (multi) {
        zyn_gc_stop = 0;
        zyn_cond_signal(&resume_cond, true);
    }
}

void zyn_gc_collect(void) {
    bool locked = multi;
    if (locked) {
        raw_lock(&world);
        while (zyn_gc_stop && self != NULL) stop_locked();
    }
    collect();
    if (locked) zyn_mutex_unlock(&world);
}

/* ---- Allocating ---- */

static void print_stats(void) {
    fprintf(stderr, "gc: %lld collections, peak heap %.1f MB, heap at exit %.1f MB\n",
        (long long)collections, peak_heap_bytes / 1048576.0, heap_bytes / 1048576.0);
}

static void start(void) {
    started = true;
    const char* t = getenv("ZYN_GC_THRESHOLD");
    if (t != NULL && atoll(t) > 0) min_threshold = threshold = (size_t)atoll(t);
    const char* s = getenv("ZYN_GC_STATS");
    show_stats = s != NULL && *s != '\0' && strcmp(s, "0") != 0;
    if (show_stats) atexit(print_stats);
    for (size_t i = 0, cls = 0; i < sizeof class_index; i++) {
        while (class_sizes[cls] < i * 16) cls++;
        class_index[i] = (uint8_t)cls;
    }
}

/** The class for objects of [size] bytes, at most LARGE. */
static inline int class_of(size_t size) { return class_index[(size + 15) / 16]; }

/** Clears a slot. (The sizes of most objects are written out: that's quicker than calling memset.) */
static inline void clear(void* p, size_t slot) {
    switch (slot) {
        case 16: __builtin_memset_inline(p, 0, 16); return;
        case 32: __builtin_memset_inline(p, 0, 32); return;
        case 48: __builtin_memset_inline(p, 0, 48); return;
        case 64: __builtin_memset_inline(p, 0, 64); return;
        default: memset(p, 0, slot);
    }
}

static void* allocate_locked(size_t size, bool atomic);

/* About this many bytes of slots go into a thread's cache at a time */
#define CACHE_BATCH ((size_t)64 * 1024)

/*
 * Gives the thread slots of class [cls]: a chunk with free slots (*fresh is false) or a new chunk (*fresh is true),
 * for it to take slots from after the lock is let go; or NULL after moving slots from the free list (given back
 * before there were threads) into its cache. With the lock.
 */
static Chunk* refill(Thread* t, bool atomic, int cls, bool* fresh) {
    if (!started) start();
    allocated_since += t->allocated;
    t->total += t->allocated;
    t->allocated = 0;
    if (allocated_since >= threshold && t->stack_base != NULL) collect();
    void** list = &free_lists[atomic][cls];
    size_t slot = class_sizes[cls];
    *fresh = false;
    if (*list == NULL) {
        Chunk* c = partial[atomic][cls];
        if (c != NULL) {
            partial[atomic][cls] = c->next_partial;
            return c;
        }
        c = new_chunk(slot, CHUNK_SIZE / slot, CHUNK_SIZE, atomic, cls);
        *fresh = true;
        return c;
    }
    size_t want = CACHE_BATCH / slot > 0 ? CACHE_BATCH / slot : 1;
    void** cache = &t->cache[atomic][cls];
    Chunk* c = NULL;
    for (size_t n = 0; n < want && *list != NULL; n++) {
        void* p = *list;
        *list = *(void**)p;
        if (c == NULL || (char*)p < c->start || (char*)p >= c->start + c->region) c = chunk_of((uintptr_t)p);
        c->state[slot_of(c, (uintptr_t)((char*)p - c->start))] = USED;
        *(void**)p = *cache;
        *cache = p;
    }
    return NULL;
}

static void* allocate(size_t size, bool atomic) {
    if (!multi) return allocate_locked(size, atomic);
    Thread* t = self;
    if (t == NULL || size > LARGE) {
        raw_lock(&world);
        while (zyn_gc_stop && t != NULL) stop_locked();
        if (t != NULL) t->total += size;
        void* p = allocate_locked(size, atomic);
        zyn_mutex_unlock(&world);
        return p;
    }
    ZYN_POLL();
    int cls = class_of(size == 0 ? 1 : size);
    void** cache = &t->cache[atomic][cls];
    size_t slot = class_sizes[cls];
    t->allocated += slot;
    if (*cache == NULL) {
        char* bump = t->bump[atomic][cls];
        if (bump != NULL && bump < t->bump_end[atomic][cls]) {
            t->bump[atomic][cls] = bump + slot;
            memset(bump, 0, slot);
            return bump;
        }
        raw_lock(&world);
        while (zyn_gc_stop) stop_locked();
        bool fresh;
        Chunk* c = refill(t, atomic, cls, &fresh);
        zyn_mutex_unlock(&world);
        if (c != NULL && fresh) {
            /* Every slot counts as used: the collector frees the ones the thread didn't get to */
            memset(c->state, USED, c->count);
            t->bump[atomic][cls] = c->start + slot;
            t->bump_end[atomic][cls] = c->start + c->count * slot;
            memset(c->start, 0, slot);
            return c->start;
        }
        if (c != NULL) {
            /* The chunk is this thread's until the next collection: its free slots go into the cache */
            for (size_t s = c->count; s-- > 0;) {
                if (c->state[s] != FREE) continue;
                c->state[s] = USED;
                void* p = c->start + s * slot;
                *(void**)p = *cache;
                *cache = p;
            }
        }
    }
    void* p = *cache;
    *cache = *(void**)p;
    clear(p, slot);
    return p;
}

static void* allocate_locked(size_t size, bool atomic) {
    if (!started) start();
    if (size == 0) size = 1;
    if (allocated_since >= threshold && self != NULL && self->stack_base != NULL) collect();
    if (size > LARGE) {
        size_t region = (size + CHUNK_SIZE - 1) & ~(CHUNK_SIZE - 1);
        Chunk* c = new_chunk(size, 1, region, atomic, -1);
        c->state[0] = USED;
        allocated_since += size;
        if (!atomic) memset(c->start, 0, size);
        return c->start;
    }
    int cls = class_of(size);
    size_t slot = class_sizes[cls];
    allocated_since += slot;
    void* p = free_lists[atomic][cls];
    if (p != NULL) {
        free_lists[atomic][cls] = *(void**)p;
        Chunk* c = chunk_of((uintptr_t)p);
        c->state[slot_of(c, (uintptr_t)((char*)p - c->start))] = USED;
    } else {
        /* The next free slot of the class's chunk: slots used one after the other are next to each other in memory */
        Chunk* c = current[atomic][cls];
        size_t i = cursor[atomic][cls];
        for (;;) {
            if (c != NULL) {
                while (i < c->count && c->state[i] != FREE) i++;
                if (i < c->count) break;
            }
            c = partial[atomic][cls];
            if (c != NULL) partial[atomic][cls] = c->next_partial;
            else c = new_chunk(slot, CHUNK_SIZE / slot, CHUNK_SIZE, atomic, cls);
            current[atomic][cls] = c;
            i = 0;
        }
        c->state[i] = USED;
        cursor[atomic][cls] = i + 1;
        p = c->start + i * slot;
    }
    clear(p, slot);
    return p;
}

void* zyn_alloc(size_t size) { return allocate(size, false); }
void* zyn_alloc_atomic(size_t size) { return allocate(size, true); }

static void free_locked(void* p);

void zyn_free(void* p) {
    /* With threads, the collector frees it: it may be in a thread's cache */
    if (p == NULL || multi) return;
    free_locked(p);
}

static void free_locked(void* p) {
    Chunk* c = chunk_of((uintptr_t)p);
    if (c == NULL) return;
    size_t slot = slot_of(c, (uintptr_t)((char*)p - c->start));
    if (c->state[slot] != USED) return;
    if (c->cls < 0) { /* a big object's region goes back at the next collection */
        c->state[slot] = FREE;
        return;
    }
    c->state[slot] = LISTED;
    void** list = &free_lists[c->atomic][c->cls];
    *(void**)p = *list;
    *list = p;
}

void zyn_gc_root(void* p, size_t size) {
    bool locked = multi;
    if (locked) raw_lock(&world);
    if (nroots == roots_cap) {
        roots_cap = roots_cap == 0 ? 256 : roots_cap * 2;
        roots = raw_grow(roots, sizeof(Root) * roots_cap);
    }
    roots[nroots].p = p;
    roots[nroots].size = size;
    nroots++;
    if (locked) zyn_mutex_unlock(&world);
}

void zyn_gc_set_stack_base(void* base) {
    main_thread.stack_base = base;
    self = &main_thread;
}

int64_t zyn_gc_collections(void) { return collections; }

/* The bytes this thread has allocated so far */
int64_t zyn_gc_allocated(void) {
    if (!multi) return (int64_t)(allocated_alone + allocated_since);
    return self == NULL ? 0 : (int64_t)(self->total + self->allocated);
}

/* The bytes in use, after a collection; or, if the whole heap is at most [enough] bytes, its size */
int64_t zyn_gc_in_use(int64_t enough) {
    if ((int64_t)heap_bytes <= enough) return (int64_t)heap_bytes;
    zyn_gc_collect();
    return (int64_t)live_bytes;
}
