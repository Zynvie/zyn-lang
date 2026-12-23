/*
 * The Zyn native runtime: what compiled Zyn programs use when built with `zyn build --native`.
 * It mirrors the interpreter and the JVM runtime, so programs behave the same everywhere.
 *
 * Memory: zyn_alloc'd memory is freed by the garbage collector (zyn_gc.c) once nothing points to it.
 */
#ifndef ZYN_H
#define ZYN_H

#include <setjmp.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <math.h>

typedef uint8_t ZynUnit;

/** An immutable UTF-8 string. */
typedef struct ZynString {
    int64_t len;          /* bytes (UTF-8), not counting the closing 0 */
    int64_t chars;        /* characters, or -1 until counted */
    /* The last character looked up by index and its byte offset, as index << 32 | offset: walking a string with
       s[i], s[i + 1], ... is then quick even when it isn't all ASCII. One word, so threads can share it. */
    uint64_t seen;
    char data[];
} ZynString;

extern const char* zyn_file;
/** The program's files (the main file first): an error's line says which one it's in. */
extern const char* const* zyn_files;
extern int zyn_nfiles;
/** How deep the calls on this thread are nested */
extern _Thread_local int64_t zyn_depth;

/** Line numbers of imported files are file * ZYN_FILE_LINES + line, so errors can name the file. */
#define ZYN_FILE_LINES 1000000

/**
 * A function running, for a runtime error's stack trace: its name, and the line it's at (of the call it's in, set
 * just before the call). Each thread has a chain of them, innermost first; the first is the top level.
 */
typedef struct ZynFrame {
    const char* name;
    int line;
    struct ZynFrame* prev;
} ZynFrame;
extern _Thread_local ZynFrame* zyn_top;
/** Where each file is, to show an error's line of code (NULL: the names in zyn_files, from where it runs) */
extern const char* const* zyn_file_paths;
/** Traces show the standard library's frames too (zyn build --full-trace, or ZYN_FULL_TRACE=1) */
extern bool zyn_full_trace;
/** The objects being shown on this thread, innermost first, so that one inside itself isn't shown forever */
typedef struct ZynShowing {
    const void* object;
    const struct ZynShowing* outer;
} ZynShowing;
extern _Thread_local const ZynShowing* zyn_showing;
/** zyn run --trace: the call this thread is in (0: none), and what shows the trace so far, before other output */
extern _Thread_local int64_t zyn_traced;
extern void (*zyn_show_trace)(int64_t now);

/* ---- zyn profile: see zyn_profile.c ---- */

/* A function that's running, in its caller's stack frame */
typedef struct ZynProfiled {
    struct ZynProfiled* outer;
    void* node;
    int fn;
} ZynProfiled;

extern bool zyn_profiling;
void zyn_profile_start(int functions);
void zyn_profile_enter(ZynProfiled* f, int fn);
void zyn_profile_leave(ZynProfiled* f);
ZynProfiled* zyn_profile_top(void);
void zyn_profile_back_to(ZynProfiled* f);
void zyn_profile_wait(bool starts);
void zyn_profile_code_starts(void);
void zyn_profile_thread_ends(void);
void zyn_trace_so_far(int64_t now);
/** The running function is at [line]: about to make a call */
static inline void zyn_at(int line) { zyn_top->line = line; }
#define ZYN_PUSH(frame, name) ZynFrame frame = {name, 0, zyn_top}; zyn_top = &frame
#define ZYN_POP(frame) zyn_top = frame.prev

#define ZYN_MAX_DEPTH 200000

_Noreturn void zyn_error(const char* kind, const char* message, int line);
/** An error that fails the running test, which runCatching doesn't catch. */
_Noreturn void zyn_test_error(const char* message, int line);
_Noreturn void zyn_overflow(int line);
_Noreturn void zyn_stack_overflow(int line);
_Noreturn void zyn_bad_shift(int64_t n, int line);

/* ---- Memory (zyn_gc.c) ---- */

/** Memory the garbage collector frees when nothing points to it any more. Starts zeroed. */
void* zyn_alloc(size_t size);
/** The same, for memory that holds no pointers (string bytes, numbers): the collector doesn't look inside. */
void* zyn_alloc_atomic(size_t size);
/** Frees memory right away, when the runtime knows nothing else points to it (a temporary buffer). */
void zyn_free(void* p);
/** Registers a global variable that may hold pointers into the heap. */
void zyn_gc_root(void* p, size_t size);
/** Where the program's stack starts: the collector looks for pointers between here and the current frame. */
void zyn_gc_set_stack_base(void* base);
void zyn_gc_collect(void);
int64_t zyn_gc_collections(void);
int64_t zyn_gc_allocated(void);
int64_t zyn_gc_in_use(int64_t enough);

/* ---- Threads (zyn_gc.c): tasks run at the same time and share the heap ----
 * A collection stops every thread first. Each one checks zyn_gc_stop at calls, loop iterations and allocations,
 * and waits there while a collection runs. A thread that waits for something else (a lock, a task, sleep, input)
 * runs that wait through zyn_blocking, so it doesn't hold up a collection.
 */
extern volatile int zyn_gc_stop;
void zyn_safepoint(void);
#define ZYN_POLL() do { if (__builtin_expect(zyn_gc_stop, 0)) zyn_safepoint(); } while (0)
/** Runs [wait] (which mustn't touch the heap) while the collector may run. */
void zyn_blocking(void (*wait)(void* arg), void* arg);
/**
 * The same as a pair, around a system call that may wait: between them, the thread mustn't allocate or read
 * pointers out of the heap (the collector may be running). zyn_park says whether it parked, for zyn_unpark.
 */
bool zyn_park(void);
void zyn_unpark(bool parked);
/** A thread for the collector to know about, made before it starts: the object [keep] points to stays alive until it ends. */
void* zyn_gc_thread_new(void* keep);
/** The first thing the new thread does, with where its stack starts */
void zyn_gc_thread_begin(void* thread, void* stack_base);
/** The last thing it does (or what the starter does if the thread couldn't start) */
void zyn_gc_thread_end(void* thread);

/** A mutex and a condition variable: pthreads, or SRWLOCK and CONDITION_VARIABLE on Windows */
typedef struct { _Alignas(16) unsigned char bytes[64]; } ZynMutex;
typedef struct { _Alignas(16) unsigned char bytes[64]; } ZynCond;
void zyn_mutex_init(ZynMutex* m);
/** Locks [m], letting the collector run while it waits: for a mutex held while allocating */
void zyn_mutex_lock(ZynMutex* m);
bool zyn_mutex_try_lock(ZynMutex* m);
void zyn_mutex_unlock(ZynMutex* m);
void zyn_cond_init(ZynCond* c);
/** Waits for a signal (unlocking [m] meanwhile), at most [millis] ms if that's 0 or more. False if it timed out. */
bool zyn_cond_wait(ZynCond* c, ZynMutex* m, int64_t millis);
void zyn_cond_signal(ZynCond* c, bool all);

/* ---- Int arithmetic: overflow and division by zero are errors ---- */

static inline int64_t zyn_add(int64_t a, int64_t b, int line) {
    int64_t r;
    if (__builtin_add_overflow(a, b, &r)) zyn_overflow(line);
    return r;
}
static inline int64_t zyn_sub(int64_t a, int64_t b, int line) {
    int64_t r;
    if (__builtin_sub_overflow(a, b, &r)) zyn_overflow(line);
    return r;
}
static inline int64_t zyn_mul(int64_t a, int64_t b, int line) {
    int64_t r;
    if (__builtin_mul_overflow(a, b, &r)) zyn_overflow(line);
    return r;
}
static inline int64_t zyn_div(int64_t a, int64_t b, int line) {
    if (b == 0) zyn_error("Runtime error", "Division by zero", line);
    if (a == INT64_MIN && b == -1) return INT64_MIN; /* like the JVM */
    return a / b;
}
static inline int64_t zyn_rem(int64_t a, int64_t b, int line) {
    if (b == 0) zyn_error("Runtime error", "Division by zero", line);
    if (b == -1) return 0;
    return a % b;
}
static inline int64_t zyn_neg(int64_t a, int line) {
    if (a == INT64_MIN) zyn_overflow(line);
    return -a;
}

/* Shifts: by 64 or more gives 0 (-1 for shr of a negative number), the same on every backend */
static inline int64_t zyn_shl(int64_t a, int64_t n, int line) {
    if (n < 0) zyn_bad_shift(n, line);
    return n >= 64 ? 0 : (int64_t)((uint64_t)a << n);
}
static inline int64_t zyn_shr(int64_t a, int64_t n, int line) {
    if (n < 0) zyn_bad_shift(n, line);
    if (n >= 64) return a < 0 ? -1 : 0;
    return a < 0 ? (int64_t)~(~(uint64_t)a >> n) : (int64_t)((uint64_t)a >> n);
}
static inline int64_t zyn_ushr(int64_t a, int64_t n, int line) {
    if (n < 0) zyn_bad_shift(n, line);
    return n >= 64 ? 0 : (int64_t)((uint64_t)a >> n);
}

/** Counts nested calls, so endless recursion gives a Zyn error instead of a crash. */
static inline void zyn_enter(int line) {
    ZYN_POLL();
    if (++zyn_depth > ZYN_MAX_DEPTH) zyn_stack_overflow(line);
}

/* ---- Strings ---- */

ZynString* zyn_string(const char* bytes, int64_t len);
/* Text from outside the program, which may not be UTF-8: a byte that isn't part of valid UTF-8 becomes U+FFFD */
ZynString* zyn_outside_text(const char* data, int64_t len);
ZynString* zyn_checked_text(ZynString* text);
/** A string literal, made once and kept in [cache]. */
ZynString* zyn_lit(ZynString** cache, const char* bytes, int64_t len);
ZynString* zyn_concat(ZynString* a, ZynString* b);
bool zyn_str_eq(ZynString* a, ZynString* b);
int zyn_str_cmp(ZynString* a, ZynString* b);

ZynString* zyn_str_int(int64_t n);
ZynString* zyn_str_float(double d);
ZynString* zyn_str_bool(bool b);
ZynString* zyn_str_char(uint32_t c);
ZynString* zyn_str_unit(void);

/**
 * Builds a string piece by piece, for "Hello {name}". The pieces go in a buffer that the thread keeps for this: a
 * builder that starts while another is being filled uses the part after it, and is done before the other goes on.
 */
typedef struct {
    int64_t start; /* where it starts in the thread's buffer */
    int64_t len;
} ZynBuilder;

void zyn_sb_init(ZynBuilder* sb);
void zyn_sb_add(ZynBuilder* sb, ZynString* s);
void zyn_sb_add_bytes(ZynBuilder* sb, const char* bytes, int64_t len);
ZynString* zyn_sb_done(ZynBuilder* sb);
/** The [n] strings of [parts] as one. */
ZynString* zyn_text(int n, ZynString** parts);
void zyn_scratch_free(void);

/* ---- Printing ---- */

void zyn_print(ZynString* s);
void zyn_println(ZynString* s);
void zyn_println_empty(void);

/** Keeps the command-line arguments, for args(). */
void zyn_set_args(int argc, char** argv);
/* The files of the program's resources/ folder, built into it (see readResource) */
typedef struct { const char* name; const unsigned char* data; int64_t size; } ZynResource;
void zyn_set_resources(const ZynResource* table, int count);

/** Runs the program on a thread with a big stack, and returns the exit code. */
int zyn_start(void (*run)(void));
/** For `zyn test`: runs [init] (imports and top-level variables), then each test, and prints the results. */
int zyn_start_tests(void (*init)(void), int64_t count, const char* const* names, void (*const* fns)(void), const char* file);
/* Functions that run before and after each test (beforeEach and afterEach blocks); either can be NULL */
void zyn_set_test_hooks(void (*before)(void), void (*after)(void));

/* ==== Values of any type ====
 * Lists, maps, nullable and generic values hold a ZynVal: a tag saying what it is, and the value.
 * (Like the JVM's boxed objects, but without allocating for numbers.)
 */

typedef enum { ZYN_NULL = 0, ZYN_UNIT, ZYN_INT, ZYN_FLOAT, ZYN_BOOL, ZYN_CHAR, ZYN_STRING, ZYN_LIST, ZYN_MAP, ZYN_RANGE, ZYN_FN, ZYN_CELL, ZYN_RECORD, ZYN_OBJECT, ZYN_SET, ZYN_BYTES } ZynTag;
/* An argument a call of a nested fn leaves out: the fn works out its default. Never a value a program can see */
#define ZYN_MISSING 255

/*
 * The tag is as wide as the value, though it needs only a byte: with padding after it, the C compiler may keep the
 * padding and the value together somewhere on the stack, at an address that isn't a multiple of 8, and the collector
 * wouldn't find the pointer there.
 */
typedef struct ZynVal {
    uint64_t tag;
    union {
        int64_t i;
        double f;
        bool b;
        uint32_t c;
        void* p;
    };
} ZynVal;

/**
 * [shared]: a loop goes over [items] as they are now, so changing one of them (and not just adding more) first needs
 * a copy: see zyn_list_own.
 */
typedef struct { int64_t len, cap; ZynVal* items; bool shared; } ZynList;
typedef struct { ZynVal key, value; uint32_t hash; bool removed; } ZynEntry;
/**
 * A map that keeps insertion order: entries in order, plus a hash index into them (NULL while there are few entries,
 * which are then looked through). [count] entries of the [len] there are haven't been removed.
 */
typedef struct { int64_t count, len, cap; ZynEntry* entries; int32_t* index; int64_t index_cap; } ZynMap;
typedef struct { int64_t first, last, step; } ZynRange;

/**
 * A function value: a lambda, a nested fn, or a fn used as a value. [call] gets the function itself
 * (to reach what it captured) and the arguments. [caps] holds captured values; a captured `var` is a
 * cell (tag ZYN_CELL), shared with the code around the lambda.
 */
typedef struct ZynFn {
    struct ZynVal (*call)(struct ZynFn* self, struct ZynVal* args);
    const char* name;
    int64_t ncaps;
    struct ZynVal* caps;
} ZynFn;

#define ZYN_NULLV ((ZynVal){.tag = ZYN_NULL})
#define ZYN_MISSINGV ((ZynVal){.tag = ZYN_MISSING})
static inline ZynVal zyn_v_int(int64_t x) { ZynVal v = {.tag = ZYN_INT}; v.i = x; return v; }
static inline ZynVal zyn_v_float(double x) { ZynVal v = {.tag = ZYN_FLOAT}; v.f = x; return v; }
static inline ZynVal zyn_v_bool(bool x) { ZynVal v = {.tag = ZYN_BOOL}; v.b = x; return v; }
static inline ZynVal zyn_v_char(uint32_t x) { ZynVal v = {.tag = ZYN_CHAR}; v.c = x; return v; }
static inline ZynVal zyn_v_str(ZynString* x) { ZynVal v = {.tag = ZYN_STRING}; v.p = x; return v; }
static inline ZynVal zyn_v_unit(void) { ZynVal v = {.tag = ZYN_UNIT}; v.i = 0; return v; }
static inline ZynVal zyn_v_list(ZynList* x) { ZynVal v = {.tag = ZYN_LIST}; v.p = x; return v; }
static inline ZynVal zyn_v_map(ZynMap* x) { ZynVal v = {.tag = ZYN_MAP}; v.p = x; return v; }
/** A set is a map whose values don't matter, with its own tag. */
static inline ZynVal zyn_v_set(ZynMap* x) { ZynVal v = {.tag = ZYN_SET}; v.p = x; return v; }
/** Bytes are kept like a string (length and data), with their own tag. They never change. */
static inline ZynVal zyn_v_bytes(ZynString* x) { ZynVal v = {.tag = ZYN_BYTES}; v.p = x; return v; }
static inline ZynVal zyn_v_range(ZynRange* x) { ZynVal v = {.tag = ZYN_RANGE}; v.p = x; return v; }
static inline ZynVal zyn_v_cell(ZynVal* x) { ZynVal v = {.tag = ZYN_CELL}; v.p = x; return v; }

/**
 * The layout of a data type, or of one enum variant: its type's name (Shape), its own name (Circle)
 * and its fields. Records with the same shape are the same kind of value.
 */
typedef struct ZynShape {
    const char* type_name;
    const char* name;
    int64_t nfields;
    const char* const* fields;
    bool is_variant;
    /** A toString() from the type's body, or NULL to print as Name(field=value, ...). */
    ZynVal (*to_string)(ZynVal self, ZynVal* args);
    /** The type's own compareTo(other), used for sorting, or NULL. */
    ZynVal (*compare)(ZynVal self, ZynVal* args);
} ZynShape;

/** A value of a data type (User("Ada", 36)) or an enum variant (Circle(2.0), Red). Never changes. */
typedef struct ZynRecord {
    const ZynShape* shape;
    ZynVal values[];
} ZynRecord;

ZynVal zyn_record(const ZynShape* shape, ZynVal* values);
static inline ZynVal zyn_field(ZynVal record, int64_t i) { return ((ZynRecord*)record.p)->values[i]; }
bool zyn_has_shape(ZynVal v, const ZynShape* shape);
/** `value is Int`, `value is User`, ... by Zyn type name. */
bool zyn_is_type(ZynVal v, const char* type, bool nullable);
/** For range patterns like 0..<13 or 'a'..'z'. */
bool zyn_in_range(ZynVal v, ZynVal start, ZynVal end, bool inclusive, int line);

/* ---- Objects of classes ----
 * Every method takes `this` and its arguments as ZynVals, and returns a ZynVal.
 * Each method name in the program has a slot number; a class's vtable says which function runs
 * for each slot (NULL where the class has no such method), so overriding works.
 */
typedef ZynVal (*ZynMethod)(ZynVal self, ZynVal* args);

typedef struct ZynClass {
    const char* name;
    /** Names of every class and interface it extends, directly or not (for `is`). */
    int64_t nsupers;
    const char* const* supers;
    /** All fields, the superclass's first: the layout of its objects, and how they print. */
    int64_t nfields;
    const char* const* fields;
    const ZynMethod* vtable;
    /** Its toString(), or NULL to print as Name(field=value, ...). */
    ZynMethod to_string;
    /** Its compareTo(other), used for sorting, or NULL. */
    ZynMethod compare;
} ZynClass;

typedef struct ZynObject {
    const ZynClass* klass;
    ZynVal fields[];
} ZynObject;

/** A new object with every field null (the constructor fills them in). */
ZynVal zyn_object(const ZynClass* klass);
static inline ZynVal zyn_oget(ZynVal obj, int64_t i) { return ((ZynObject*)obj.p)->fields[i]; }
static inline void zyn_oset(ZynVal obj, int64_t i, ZynVal value) { ((ZynObject*)obj.p)->fields[i] = value; }
/** Calls the method in [slot] of the object's class (a virtual call). */
ZynVal zyn_method(ZynVal self, int64_t slot, ZynVal* args, int line);
/** Calls a known method (for super.method()). Counts nested calls, like zyn_method. */
ZynVal zyn_invoke(ZynMethod m, ZynVal self, ZynVal* args, int line);

/** Makes a function value. [caps] is copied. */
ZynVal zyn_closure(ZynVal (*call)(ZynFn*, ZynVal*), const char* name, int64_t ncaps, ZynVal* caps);
/** Calls a function value. Counts nested calls, like fn calls do. */
ZynVal zyn_call(ZynVal f, ZynVal* args, int line);
/** A heap cell for a `var` that a lambda captures. */
ZynVal* zyn_cell(ZynVal initial);
_Noreturn void zyn_not_declared(const char* name, int line);
/** The cell of a variable that a nested fn uses, which the fn may be called before (its `let` fills in the cell). */
static inline ZynVal* zyn_ready(ZynVal* cell, const char* name, int line) {
    if (cell->tag == ZYN_MISSING) zyn_not_declared(name, line);
    return cell;
}
/** A property that may be used before its line in the constructor has run. */
static inline ZynVal* zyn_oready(ZynVal obj, int64_t i, const char* name, int line) {
    return zyn_ready(&((ZynObject*)obj.p)->fields[i], name, line);
}
/** For a top-level variable that a function may use before its line has run: [set] says whether it has. */
static inline void zyn_check_set(bool set, const char* name, int line) {
    if (!set) zyn_not_declared(name, line);
}

/** Runs a task's action on its thread: null, or its error's message, with the whole error in [*full] (malloc'd). */
char* zyn_run_task(ZynVal action, char** full);

/* ---- What catches errors ---- */

enum {
    ZYN_CATCHES,  /* runCatching: needs only the message */
    ZYN_TASK,     /* a task: its error is shown later */
    ZYN_TEST,     /* a test, which exit() makes fail too */
    ZYN_CLEANS_UP /* runs something, and lets what it caught go on: an error, or exit() */
};

typedef struct ZynCatcher {
    jmp_buf jump;
    struct ZynCatcher* outer;
    int kind;
    int64_t scratch; /* how much of the thread's string buffer was in use: an error can leave strings half built */
    const struct ZynShowing* showing;
    int64_t traced;
    struct ZynProfiled* profiled;
} ZynCatcher;

/* ---- defer ---- */

/* The `defer` blocks of a function that's running, which run when it ends, the last one first. They're closures, as an
   error may be what ends it: then the function's own variables can't be relied on */
typedef struct ZynDefers {
    ZynCatcher catcher;
    struct ZynDefer* last;
    int64_t depth;
    ZynFrame* top;
} ZynDefers;

void zyn_defers_begin(ZynDefers* d);
void zyn_defer(ZynDefers* d, ZynVal block);
/* At the function's end */
void zyn_defers_run(ZynDefers* d);
/* An error (or exit()) stopped the function: it goes on up once they've run */
_Noreturn void zyn_defers_failed(ZynDefers* d);

/* exit(): the defers of the functions running run first */
_Noreturn void zyn_exit(int code);
/** Waits for every task to end, when the program has: then stops it if a task failed and nothing awaited it. */
void zyn_tasks_wait_all(void);

/* ---- A program that takes over from the interpreter (zyn_takeover.c), and what zyn_system.c does for it ---- */

/** Called before the program ends: once everything has run, or an error or exit() ends it. NULL if there's nothing to do */
extern void (*zyn_before_end)(void);
/** Starts the program that takes over from this one: with this one's input and output, and [env] in its environment */
bool zyn_next_start(ZynList* command, ZynList* env);
/** Sends it something: false if it's gone */
bool zyn_next_write(const char* data, size_t n);
/** What it has sent, without waiting: 0 if there's nothing yet, -1 if it's gone */
long zyn_next_read(char* into, long n);
/** Its exit code, once it has ended */
int zyn_next_wait(void);
/** Lets go of it: then it ends */
void zyn_next_stop(void);
/** In that program: 0 if it runs on its own, 1 if there's a program to take over from, and -1 if that can't be reached */
int zyn_first_open(void);
/** Reads what the first program sent, waiting for some: 0 or less if it's gone */
long zyn_first_read(char* into, size_t n);
void zyn_first_write(const char* data, size_t n);
/** An environment variable, gone from the environment after this. NULL without one */
char* zyn_env_taken(const char* name);
/** What was read of the input but not used yet */
size_t zyn_input_left(const char** bytes, bool* ended);
void zyn_input_give(const char* bytes, size_t n, bool ended);

/* Unboxing. An Int stored where a Float is wanted still works, like on the JVM. */
static inline int64_t zyn_as_int(ZynVal v) { return v.tag == ZYN_FLOAT ? (int64_t)v.f : v.i; }
static inline double zyn_as_float(ZynVal v) { return v.tag == ZYN_INT ? (double)v.i : v.f; }
static inline bool zyn_as_bool(ZynVal v) { return v.b; }
static inline uint32_t zyn_as_char(ZynVal v) { return v.c; }
static inline ZynString* zyn_as_str(ZynVal v) { return (ZynString*)v.p; }
static inline bool zyn_is_null(ZynVal v) { return v.tag == ZYN_NULL; }

ZynString* zyn_to_str(ZynVal v);
bool zyn_eq(ZynVal a, ZynVal b);
int zyn_compare(ZynVal a, ZynVal b, int line);
const char* zyn_type_name(ZynVal v);
_Noreturn void zyn_cast_failed(ZynVal v, const char* type, int line);

/** A list of the [n] strings of [table], for a list literal with only strings. */
typedef struct { const char* bytes; int64_t len; } ZynText;
ZynVal zyn_list_texts(int64_t n, const ZynText* table);
ZynList* zyn_list_new(int64_t cap);
void zyn_list_push(ZynList* l, ZynVal v);
/** Call this before changing or removing items of a list (adding one with zyn_list_push needs nothing). */
void zyn_list_own(ZynList* l);
ZynVal zyn_list_lit(int64_t n, ZynVal* items);
ZynVal zyn_map_lit(int64_t n, ZynVal* keys_and_values);
ZynVal zyn_range(int64_t start, int64_t end, bool inclusive, int line);
ZynVal zyn_concat_lists(ZynVal a, ZynVal b);

ZynVal zyn_list_get(ZynVal list, int64_t index, int line);
void zyn_list_set(ZynVal list, int64_t index, ZynVal value, int line);
uint32_t zyn_char_at(ZynString* s, int64_t index, int line);
ZynVal zyn_map_get(ZynVal map, ZynVal key);
void zyn_map_put(ZynVal map, ZynVal key, ZynVal value);
ZynVal zyn_map_get_existing(ZynVal map, ZynVal key, int line);

int64_t zyn_size(ZynVal collection);
ZynVal zyn_indices(ZynVal list);
ZynVal zyn_string_indices(ZynString* s);
ZynVal zyn_keys(ZynVal map);
ZynVal zyn_set_new(void);
bool zyn_set_add(ZynVal set, ZynVal item);
bool zyn_map_has(ZynVal map, ZynVal key);
bool zyn_set_has(ZynVal set, ZynVal item);
bool zyn_set_remove(ZynVal set, ZynVal item);
ZynVal zyn_values(ZynVal map);
int64_t zyn_str_length(ZynString* s);

/** Goes through a list (a copy), range, string or map, for `for` loops. */
typedef struct {
    ZynVal* keys;
    union {
        ZynVal* values;
        ZynString* str; /* a string to go over (is_str), with [pos] the next byte */
    };
    int64_t len, pos;
    bool is_range, done, is_str;
    int64_t next, last, step;
} ZynIter;

void zyn_iter_init(ZynIter* it, ZynVal v, int line);
void zyn_iter_init_str(ZynIter* it, ZynString* s);
bool zyn_iter_next(ZynIter* it, ZynVal* key, ZynVal* value);

/* ==== The standard library ====
 * Named zs_<prefix>_<name>__<parameter kinds>, with the kinds i Int, f Float, b Bool, c Char,
 * s String, v any other value, V vararg. The receiver comes first and the line last.
 */
#include "zyn_std.h"

#endif
