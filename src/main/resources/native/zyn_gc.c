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
 */
#include "zyn.h"

#include <setjmp.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#ifdef _WIN32
#include <malloc.h>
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
} Chunk;

static const size_t class_sizes[] = {
    16, 32, 48, 64, 80, 96, 128, 160, 192, 256, 320, 384, 512, 640, 768, 1024, 1280, 1536, 2048,
    2560, 3072, 4096, 5120, 6144, 8192, 10240, 12288, 16384, 20480, 24576, 32768,
};
#define NCLASSES ((int)(sizeof class_sizes / sizeof class_sizes[0]))

/* Free slots of each class, linked through their first word; [1] for atomic objects */
static void* free_lists[2][NCLASSES];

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

static char* stack_base;
static size_t allocated_since;  /* bytes allocated since the last collection */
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

/* Not inlined, so the caller's registers (saved by setjmp) are on the stack above this frame */
__attribute__((noinline)) static void mark_roots(void) {
    char here;
    char* top = &here;
    if (stack_base != NULL) {
        if (top < stack_base) scan(top, stack_base);
        else scan(stack_base, top);
    }
    drain();
    for (size_t i = 0; i < nroots; i++) {
        scan(roots[i].p, (char*)roots[i].p + roots[i].size);
        drain();
    }
}

/* ---- Sweeping ---- */

static void sweep(void) {
    memset(free_lists, 0, sizeof free_lists);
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
        if (live == 0 && (c->cls < 0 || ++empty_small > 8)) {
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
        void** list = &free_lists[c->atomic][c->cls];
        for (size_t s = c->count; s-- > 0;) {
            if (c->state[s] != FREE) continue;
            void* slot = c->start + s * c->size;
            *(void**)slot = *list;
            *list = slot;
        }
    }
}

void zyn_gc_collect(void) {
    jmp_buf registers;
    setjmp(registers); /* puts the registers on the stack, where mark_roots finds them */
    mark_roots();
    sweep();
    collections++;
    allocated_since = 0;
    threshold = live_bytes > min_threshold ? live_bytes : min_threshold;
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

static void* allocate(size_t size, bool atomic) {
    if (!started) start();
    if (size == 0) size = 1;
    if (allocated_since >= threshold && stack_base != NULL) zyn_gc_collect();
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
    Chunk* c = table_get(SEGMENT(p));
    c->state[((char*)p - c->start) / c->size] = USED;
    allocated_since += class_sizes[cls];
    memset(p, 0, class_sizes[cls]);
    return p;
}

void* zyn_alloc(size_t size) { return allocate(size, false); }
void* zyn_alloc_atomic(size_t size) { return allocate(size, true); }

void zyn_free(void* p) {
    if (p == NULL) return;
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
    if (nroots == roots_cap) {
        roots_cap = roots_cap == 0 ? 256 : roots_cap * 2;
        roots = raw_grow(roots, sizeof(Root) * roots_cap);
    }
    roots[nroots].p = p;
    roots[nroots].size = size;
    nroots++;
}

void zyn_gc_set_stack_base(void* base) { stack_base = base; }

int64_t zyn_gc_collections(void) { return collections; }
