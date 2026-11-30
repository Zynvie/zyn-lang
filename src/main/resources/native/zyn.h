/*
 * The Zyn native runtime: what compiled Zyn programs use when built with `zyn build --native`.
 * It mirrors the interpreter and the JVM runtime, so programs behave the same everywhere.
 *
 * Memory: for now, memory is never freed (programs give it back when they exit).
 * A garbage collector comes in a later milestone.
 */
#ifndef ZYN_H
#define ZYN_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <math.h>

typedef uint8_t ZynUnit;

/** An immutable UTF-8 string. */
typedef struct ZynString {
    int64_t len;
    char data[];
} ZynString;

extern const char* zyn_file;
extern int64_t zyn_depth;

#define ZYN_MAX_DEPTH 200000

_Noreturn void zyn_error(const char* kind, const char* message, int line);
_Noreturn void zyn_overflow(int line);
_Noreturn void zyn_stack_overflow(int line);

void* zyn_alloc(size_t size);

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

/** Counts nested calls, so endless recursion gives a Zyn error instead of a crash. */
static inline void zyn_enter(int line) {
    if (++zyn_depth > ZYN_MAX_DEPTH) zyn_stack_overflow(line);
}

/* ---- Strings ---- */

ZynString* zyn_string(const char* bytes, int64_t len);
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

/** Builds a string piece by piece, for "Hello {name}". */
typedef struct {
    char* buf;
    int64_t len;
    int64_t cap;
} ZynBuilder;

void zyn_sb_init(ZynBuilder* sb);
void zyn_sb_add(ZynBuilder* sb, ZynString* s);
void zyn_sb_add_bytes(ZynBuilder* sb, const char* bytes, int64_t len);
ZynString* zyn_sb_done(ZynBuilder* sb);

/* ---- Printing ---- */

void zyn_print(ZynString* s);
void zyn_println(ZynString* s);
void zyn_println_empty(void);

/** Runs the program on a thread with a big stack, and returns the exit code. */
int zyn_start(void (*run)(void));

#endif
