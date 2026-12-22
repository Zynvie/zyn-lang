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
 * A big object gets a region of its own. Chunks and regions start at multiples of 256 KB, and a hash table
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
#define SEGMENT(p) ((uintptr_t)(p) & ~(CHUNK_SIZE - 1))
#define LARGE ((size_t)32 * 1024)

/* Slot states */
#define FREE 0
#define USED 1
#define MARKED 2

typedef struct Chunk {
    char* start;
    size_t size;   /* bytes per slot */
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

/* Free slots of each class, linked through their first word; [1] for atomic objects */
static void* free_lists[2][NCLASSES];
/* With threads, the sweep lists the chunks of each class with free slots instead, and a thread that needs slots
   takes a whole chunk: it can then go through the chunk without the lock */
static Chunk* partial[2][NCLASSES];
/* The chunk the last slot of each class came from: a free list's slots mostly come a chunk at a time. The sweep
   empties it, as it may delete the chunk */
static Chunk* last_chunk[2][NCLASSES];

static Chunk** chunks;
static size_t nchunks, chunks_cap;

/* Segment address → chunk: open addressing, rebuilt when chunks go away */
static uintptr_t* table_keys;
static Chunk** table_values;
static size_t table_cap, table_count;

/* Globals that may hold pointers, registered by the generated code */
typedef struct { void* p; size_t size; } Root;
static Root* roots;
static size_t nroots, roots_cap;

static size_t allocated_since;  /* bytes allocated since the last collection */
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

static size_t hash(uintptr_t key) { return (size_t)((key / CHUNK_SIZE) * 0x9E3779B97F4A7C15ULL); }

static void table_put(uintptr_t key, Chunk* c) {
    if ((table_count + 1) * 2 > table_cap) {
        size_t old_cap = table_cap;
        uintptr_t* old_keys = table_keys;
        Chunk** old_values = table_values;
        table_cap = table_cap == 0 ? 256 : table_cap * 2;
        table_keys = raw_alloc(sizeof(uintptr_t) * table_cap);
        table_values = raw_alloc(sizeof(Chunk*) * table_cap);
        memset(table_keys, 0, sizeof(uintptr_t) * table_cap);
        table_count = 0;
        for (size_t i = 0; i < old_cap; i++) if (old_keys[i] != 0) table_put(old_keys[i], old_values[i]);
        free(old_keys);
        free(old_values);
    }
    size_t i = hash(key) & (table_cap - 1);
    while (table_keys[i] != 0 && table_keys[i] != key) i = (i + 1) & (table_cap - 1);
    if (table_keys[i] == 0) table_count++;
    table_keys[i] = key;
    table_values[i] = c;
}

static Chunk* table_get(uintptr_t key) {
    if (table_cap == 0) return NULL;
    size_t i = hash(key) & (table_cap - 1);
    while (table_keys[i] != 0) {
        if (table_keys[i] == key) return table_values[i];
        i = (i + 1) & (table_cap - 1);
    }
    return NULL;
}

static void table_rebuild(void) {
    memset(table_keys, 0, sizeof(uintptr_t) * table_cap);
    table_count = 0;
    for (size_t i = 0; i < nchunks; i++) {
        Chunk* c = chunks[i];
        for (uintptr_t s = 0; s < c->region; s += CHUNK_SIZE) table_put((uintptr_t)c->start + s, c);
    }
}

/* ---- Chunks ---- */

static Chunk* new_chunk(size_t size, size_t count, size_t region, bool atomic, int cls) {
    Chunk* c = raw_alloc(sizeof(Chunk));
    c->start = region_alloc(region);
    c->size = size;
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
    for (uintptr_t s = 0; s < region; s += CHUNK_SIZE) table_put((uintptr_t)c->start + s, c);
    if ((uintptr_t)c->start < heap_lo) heap_lo = (uintptr_t)c->start;
    if ((uintptr_t)c->start + region > heap_hi) heap_hi = (uintptr_t)c->start + region;
    heap_bytes += region;
    if (heap_bytes > peak_heap_bytes) peak_heap_bytes = heap_bytes;
    return c;
}

static void delete_chunk(Chunk* c) {
    heap_bytes -= c->region;
    region_free(c->start);
    free(c->state);
    free(c);
}

/** Adds a new chunk's slots to its class's free list. */
static void fill_free_list(Chunk* c) {
    void** list = &free_lists[c->atomic][c->cls];
    for (size_t i = c->count; i-- > 0;) {
        void* slot = c->start + i * c->size;
        *(void**)slot = *list;
        *list = slot;
    }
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
    if (word < heap_lo || word >= heap_hi) return;
    Chunk* c = table_get(SEGMENT(word));
    if (c == NULL) return;
    uintptr_t offset = word - (uintptr_t)c->start;
    size_t slot = offset / c->size;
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

static void drain(void) {
    while (mark_len > 0) {
        mark_len--;
        Chunk* c = mark_chunks[mark_len];
        char* obj = c->start + mark_slots[mark_len] * c->size;
        scan(obj, obj + c->size);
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
    struct Thread* next;
} Thread;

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
    memset(last_chunk, 0, sizeof last_chunk);
    memset(partial, 0, sizeof partial);
    live_bytes = 0;
    size_t kept = 0;
    size_t empty_small = 0;
    for (size_t i = 0; i < nchunks; i++) {
        Chunk* c = chunks[i];
        size_t live = 0;
        for (size_t s = 0; s < c->count; s++) {
            if (c->state[s] == MARKED) {
                c->state[s] = USED;
                live++;
            } else {
                c->state[s] = FREE;
            }
        }
        c->live = live;
        live_bytes += live * c->size;
        /* Give empty chunks back to the system (keeping a few small ones for reuse) */
        if (live == 0 && (c->cls < 0 || ++empty_small > 32)) {
            delete_chunk(c);
            continue;
        }
        chunks[kept++] = c;
    }
    nchunks = kept;
    table_rebuild();
    for (size_t i = 0; i < nchunks; i++) {
        Chunk* c = chunks[i];
        if (c->cls < 0) continue;
        if (multi) {
            if (c->live < c->count) {
                c->next_partial = partial[c->atomic][c->cls];
                partial[c->atomic][c->cls] = c;
            }
            continue;
        }
        void** list = &free_lists[c->atomic][c->cls];
        for (size_t s = c->count; s-- > 0;) {
            if (c->state[s] != FREE) continue;
            void* slot = c->start + s * c->size;
            *(void**)slot = *list;
            *list = slot;
        }
    }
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
    if (!multi || self == NULL || self->stopped) return false;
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
    raw_lock(&world);
    while (zyn_gc_stop) raw_wait(&resume_cond, &world, -1);
    self->stopped = false;
    running++;
    zyn_mutex_unlock(&world);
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
    main_thread.allocated = 0;
    for (Thread* t = threads; t != NULL; t = t->next) {
        t->allocated = 0;
        memset(t->cache, 0, sizeof t->cache);
        memset(t->bump, 0, sizeof t->bump);
        memset(t->bump_end, 0, sizeof t->bump_end);
    }
    sweep();
    collections++;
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
}

static int class_of(size_t size) {
    for (int i = 0; i < NCLASSES; i++) if (class_sizes[i] >= size) return i;
    return -1;
}

static void* allocate_locked(size_t size, bool atomic);

/* About this many bytes of slots go into a thread's cache at a time */
#define CACHE_BATCH ((size_t)64 * 1024)

/*
 * Gives the thread slots of class [cls]: a chunk with free slots (*fresh is false) or a new chunk (*fresh is true),
 * for it to take slots from after the lock is let go; or NULL after moving slots from the free list (left from
 * before there were threads) into its cache. With the lock.
 */
static Chunk* refill(Thread* t, bool atomic, int cls, bool* fresh) {
    if (!started) start();
    allocated_since += t->allocated;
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
        if (c == NULL || (char*)p < c->start || (char*)p >= c->start + c->region) c = table_get(SEGMENT(p));
        c->state[((char*)p - c->start) / c->size] = USED;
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
    memset(p, 0, slot);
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
    void** list = &free_lists[atomic][cls];
    if (*list == NULL) {
        size_t slot = class_sizes[cls];
        fill_free_list(new_chunk(slot, CHUNK_SIZE / slot, CHUNK_SIZE, atomic, cls));
    }
    void* p = *list;
    *list = *(void**)p;
    Chunk* c = last_chunk[atomic][cls];
    if (c == NULL || (char*)p < c->start || (char*)p >= c->start + c->region) c = last_chunk[atomic][cls] = table_get(SEGMENT(p));
    c->state[((char*)p - c->start) / c->size] = USED;
    allocated_since += class_sizes[cls];
    memset(p, 0, class_sizes[cls]);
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
    Chunk* c = table_get(SEGMENT(p));
    if (c == NULL) return;
    size_t slot = ((char*)p - c->start) / c->size;
    if (c->state[slot] == FREE) return;
    c->state[slot] = FREE;
    if (c->cls < 0) return; /* a big object's region goes back at the next collection */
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
