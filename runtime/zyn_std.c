/* The standard library for native programs. It mirrors Std.java and the interpreter: same results, same errors. */
#include "zyn.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#ifdef _WIN32
#include <windows.h>
#include <wchar.h>
#endif

uint32_t zyn_utf8_next(ZynString* s, int64_t* pos);
int64_t zyn_utf8_offset(ZynString* s, int64_t index);
ZynVal zyn_map_new_value(void);
ZynVal zyn_map_remove(ZynVal map, ZynVal key);
void zyn_map_clear(ZynVal map);
ZynVal zyn_map_copy(ZynVal map);

/* ---- Helpers ---- */

/** The items of a list or range. Lists are returned as they are; don't change them. */
static ZynList* items(ZynVal seq) {
    if (seq.tag == ZYN_LIST) return seq.p;
    ZynList* l = zyn_list_new(8);
    ZynIter it;
    zyn_iter_init(&it, seq, 0);
    ZynVal v;
    while (zyn_iter_next(&it, NULL, &v)) zyn_list_push(l, v);
    return l;
}

static ZynList* copy(ZynList* l) {
    ZynList* c = zyn_list_new(l->len);
    for (int64_t i = 0; i < l->len; i++) zyn_list_push(c, l->items[i]);
    return c;
}

_Noreturn static void fail(const char* message, int line) { zyn_error("Runtime error", message, line); }
static void check_radix(int64_t radix, int line);

static void require_not_empty(ZynList* l, const char* name, int line) {
    if (l->len == 0) {
        char msg[100];
        snprintf(msg, sizeof msg, "'%s' was called on an empty list", name);
        fail(msg, line);
    }
}

static int64_t count_arg(int64_t n, const char* name, int line) {
    if (n < 0) {
        char msg[120];
        snprintf(msg, sizeof msg, "'%s' needs a count of 0 or more, but got %lld", name, (long long)n);
        fail(msg, line);
    }
    return n;
}

static ZynString* cstr(const char* s) { return zyn_string(s, (int64_t)strlen(s)); }

/** Stable merge sort, like Java's List.sort. */
static _Thread_local int sort_line;
static _Thread_local bool sort_descending;

static int cmp(ZynVal a, ZynVal b) {
    int c = zyn_compare(a, b, sort_line);
    return sort_descending ? -c : c;
}

static void merge_sort(ZynVal* a, ZynVal* tmp, int64_t n) {
    if (n < 2) return;
    int64_t mid = n / 2;
    merge_sort(a, tmp, mid);
    merge_sort(a + mid, tmp, n - mid);
    int64_t i = 0, j = mid, k = 0;
    while (i < mid && j < n) tmp[k++] = cmp(a[j], a[i]) < 0 ? a[j++] : a[i++];
    while (i < mid) tmp[k++] = a[i++];
    while (j < n) tmp[k++] = a[j++];
    memcpy(a, tmp, sizeof(ZynVal) * (size_t)n);
}

static ZynVal sorted(ZynVal seq, bool descending, int line) {
    ZynList* c = copy(items(seq));
    ZynVal* tmp = zyn_alloc(sizeof(ZynVal) * (size_t)(c->len + 1));
    sort_line = line;
    sort_descending = descending;
    merge_sort(c->items, tmp, c->len);
    zyn_free(tmp);
    return zyn_v_list(c);
}

/* ---- Plain functions ---- */

_Noreturn void zs_fn_panic__s(ZynString* message, int line) { zyn_error("Panic", message->data, line); }

void zs_fn_assert__b(bool condition, int line) {
    if (!condition) zyn_error("Assertion failed", "the condition was false", line);
}

void zs_fn_assert__bs(bool condition, ZynString* message, int line) {
    if (!condition) zyn_error("Assertion failed", message->data, line);
}

static void add_quoted(ZynBuilder* sb, ZynVal v) {
    if (v.tag == ZYN_STRING) {
        zyn_sb_add_bytes(sb, "\"", 1);
        zyn_sb_add(sb, v.p);
        zyn_sb_add_bytes(sb, "\"", 1);
    } else {
        zyn_sb_add(sb, zyn_to_str(v));
    }
}

void zs_fn_assertEq__vv(ZynVal actual, ZynVal expected, int line) {
    if (zyn_eq(actual, expected)) return;
    ZynBuilder sb;
    zyn_sb_init(&sb);
    zyn_sb_add_bytes(&sb, "expected ", 9);
    add_quoted(&sb, expected);
    zyn_sb_add_bytes(&sb, ", but got ", 10);
    add_quoted(&sb, actual);
    zyn_error("Assertion failed", zyn_sb_done(&sb)->data, line);
}

ZynVal zs_fn_listOf__V(int64_t n, ZynVal* xs, int line) { (void)line; return zyn_list_lit(n, xs); }

/* ---- Command-line arguments ---- */

static int program_argc;
static char** program_argv;

#ifdef _WIN32
/* Windows gives main() its arguments in the ANSI code page, which mangles letters like ü. The command line itself is
 * UTF-16: it's split here as the C runtime splits it, and each argument made UTF-8 */
static char* utf8_of(const wchar_t* w, int n) {
    int size = WideCharToMultiByte(CP_UTF8, 0, w, n, NULL, 0, NULL, NULL);
    char* out = malloc((size_t)size + 1);
    WideCharToMultiByte(CP_UTF8, 0, w, n, out, size, NULL, NULL);
    out[size] = 0;
    return out;
}

static void windows_args(void) {
    const wchar_t* p = GetCommandLineW();
    size_t cap = 8;
    char** args = malloc(sizeof(char*) * cap);
    int count = 0;
    wchar_t* buf = malloc(sizeof(wchar_t) * (wcslen(p) + 1));
    /* The program's name: up to the closing quote, or the first space */
    int n = 0;
    if (*p == L'"') {
        p++;
        while (*p && *p != L'"') buf[n++] = *p++;
        if (*p) p++;
    } else {
        while (*p && *p != L' ' && *p != L'\t') buf[n++] = *p++;
    }
    args[count++] = utf8_of(buf, n);
    for (;;) {
        while (*p == L' ' || *p == L'\t') p++;
        if (!*p) break;
        n = 0;
        bool quoted = false;
        while (*p && (quoted || (*p != L' ' && *p != L'\t'))) {
            if (*p == L'\\') {
                /* Backslashes are themselves, unless a quote follows: then each pair is one, and an odd one makes the
                 * quote a quote character */
                int slashes = 0;
                while (*p == L'\\') { slashes++; p++; }
                if (*p == L'"') {
                    for (int i = 0; i < slashes / 2; i++) buf[n++] = L'\\';
                    if (slashes % 2) { buf[n++] = L'"'; p++; }
                } else {
                    for (int i = 0; i < slashes; i++) buf[n++] = L'\\';
                }
            } else if (*p == L'"') {
                if (quoted && p[1] == L'"') { buf[n++] = L'"'; p += 2; }
                else { quoted = !quoted; p++; }
            } else {
                buf[n++] = *p++;
            }
        }
        if ((size_t)count + 1 >= cap) { cap *= 2; args = realloc(args, sizeof(char*) * cap); }
        args[count++] = utf8_of(buf, n);
    }
    free(buf);
    args[count] = NULL;
    program_argc = count;
    program_argv = args;
}
#endif

void zyn_set_args(int argc, char** argv) {
    program_argc = argc;
    program_argv = argv;
#ifdef _WIN32
    windows_args();
#endif
}

/** The arguments after the program's own name, as a read-only list of strings. */
ZynVal zs_fn_args__(int line) {
    (void)line;
    ZynList* l = zyn_list_new(program_argc);
    for (int i = 1; i < program_argc; i++) zyn_list_push(l, zyn_v_str(zyn_string(program_argv[i], (int64_t)strlen(program_argv[i]))));
    return zyn_v_list(l);
}
ZynVal zs_fn_mutableListOf__V(int64_t n, ZynVal* xs, int line) { (void)line; return zyn_list_lit(n, xs); }
ZynVal zs_fn_mutableMapOf__(int line) { (void)line; return zyn_map_new_value(); }

ZynVal zs_fn_setOf__V(int64_t n, ZynVal* xs, int line) {
    (void)line;
    ZynVal s = zyn_set_new();
    for (int64_t i = 0; i < n; i++) zyn_set_add(s, xs[i]);
    return s;
}

ZynVal zs_fn_mutableSetOf__V(int64_t n, ZynVal* xs, int line) { return zs_fn_setOf__V(n, xs, line); }
double zs_fn_sqrt__v(ZynVal x, int line) { (void)line; return sqrt(zyn_as_float(x)); }
double zs_fn_pow__vv(ZynVal b, ZynVal e, int line) { (void)line; return pow(zyn_as_float(b), zyn_as_float(e)); }
double zs_fn_sin__v(ZynVal x, int line) { (void)line; return sin(zyn_as_float(x)); }
double zs_fn_cos__v(ZynVal x, int line) { (void)line; return cos(zyn_as_float(x)); }
double zs_fn_tan__v(ZynVal x, int line) { (void)line; return tan(zyn_as_float(x)); }
double zs_fn_asin__v(ZynVal x, int line) { (void)line; return asin(zyn_as_float(x)); }
double zs_fn_acos__v(ZynVal x, int line) { (void)line; return acos(zyn_as_float(x)); }
double zs_fn_atan__v(ZynVal x, int line) { (void)line; return atan(zyn_as_float(x)); }
double zs_fn_log__v(ZynVal x, int line) { (void)line; return log(zyn_as_float(x)); }
double zs_fn_log10__v(ZynVal x, int line) { (void)line; return log10(zyn_as_float(x)); }
double zs_fn_exp__v(ZynVal x, int line) { (void)line; return exp(zyn_as_float(x)); }
double zs_fn_atan2__vv(ZynVal y, ZynVal x, int line) { (void)line; return atan2(zyn_as_float(y), zyn_as_float(x)); }

ZynVal zs_fn_abs__v(ZynVal x, int line) {
    if (x.tag == ZYN_INT) {
        if (x.i == INT64_MIN) fail("Int overflow", line);
        return zyn_v_int(x.i < 0 ? -x.i : x.i);
    }
    return zyn_v_float(fabs(x.f));
}

int64_t zs_fn_floor__v(ZynVal x, int line) { (void)line; return (int64_t)floor(zyn_as_float(x)); }
int64_t zs_fn_ceil__v(ZynVal x, int line) { (void)line; return (int64_t)ceil(zyn_as_float(x)); }
/* Java's Math.round: halves round up (toward positive infinity) */
int64_t zs_fn_round__v(ZynVal x, int line) { (void)line; return (int64_t)floor(zyn_as_float(x) + 0.5); }
ZynVal zs_fn_minOf__vv(ZynVal a, ZynVal b, int line) { return zyn_compare(b, a, line) < 0 ? b : a; }
ZynVal zs_fn_maxOf__vv(ZynVal a, ZynVal b, int line) { return zyn_compare(b, a, line) > 0 ? b : a; }

/* ---- Lists and ranges ---- */

int64_t zs_seq_count__(ZynVal s, int line) { (void)line; return items(s)->len; }
bool zs_seq_any__(ZynVal s, int line) { (void)line; return items(s)->len > 0; }
bool zs_seq_none__(ZynVal s, int line) { (void)line; return items(s)->len == 0; }
bool zs_seq_isEmpty__(ZynVal s, int line) { (void)line; return items(s)->len == 0; }
bool zs_seq_isNotEmpty__(ZynVal s, int line) { (void)line; return items(s)->len > 0; }

ZynVal zs_seq_first__(ZynVal s, int line) {
    ZynList* l = items(s);
    require_not_empty(l, "first", line);
    return l->items[0];
}

ZynVal zs_seq_last__(ZynVal s, int line) {
    ZynList* l = items(s);
    require_not_empty(l, "last", line);
    return l->items[l->len - 1];
}

ZynVal zs_seq_firstOrNull__(ZynVal s, int line) {
    (void)line;
    ZynList* l = items(s);
    return l->len == 0 ? ZYN_NULLV : l->items[0];
}

ZynVal zs_seq_lastOrNull__(ZynVal s, int line) {
    (void)line;
    ZynList* l = items(s);
    return l->len == 0 ? ZYN_NULLV : l->items[l->len - 1];
}

ZynVal zs_seq_sum__(ZynVal s, int line) {
    ZynList* l = items(s);
    bool all_ints = true;
    for (int64_t i = 0; i < l->len; i++) if (l->items[i].tag != ZYN_INT) all_ints = false;
    if (all_ints) {
        int64_t total = 0;
        for (int64_t i = 0; i < l->len; i++) {
            if (__builtin_add_overflow(total, l->items[i].i, &total)) fail("Int overflow in sum", line);
        }
        return zyn_v_int(total);
    }
    double total = 0;
    for (int64_t i = 0; i < l->len; i++) total += zyn_as_float(l->items[i]);
    return zyn_v_float(total);
}

double zs_seq_average__(ZynVal s, int line) {
    ZynList* l = items(s);
    require_not_empty(l, "average", line);
    double total = 0;
    for (int64_t i = 0; i < l->len; i++) total += zyn_as_float(l->items[i]);
    return total / (double)l->len;
}

ZynVal zs_seq_minOrNull__(ZynVal s, int line) {
    ZynList* l = items(s);
    if (l->len == 0) return ZYN_NULLV;
    ZynVal best = l->items[0];
    for (int64_t i = 1; i < l->len; i++) if (zyn_compare(l->items[i], best, line) < 0) best = l->items[i];
    return best;
}

ZynVal zs_seq_maxOrNull__(ZynVal s, int line) {
    ZynList* l = items(s);
    if (l->len == 0) return ZYN_NULLV;
    ZynVal best = l->items[0];
    for (int64_t i = 1; i < l->len; i++) if (zyn_compare(l->items[i], best, line) > 0) best = l->items[i];
    return best;
}

ZynVal zs_seq_min__(ZynVal s, int line) {
    require_not_empty(items(s), "min", line);
    return zs_seq_minOrNull__(s, line);
}

ZynVal zs_seq_max__(ZynVal s, int line) {
    require_not_empty(items(s), "max", line);
    return zs_seq_maxOrNull__(s, line);
}

ZynVal zs_seq_sorted__(ZynVal s, int line) { return sorted(s, false, line); }
ZynVal zs_seq_sortedDescending__(ZynVal s, int line) { return sorted(s, true, line); }

ZynVal zs_seq_take__i(ZynVal s, int64_t n, int line) {
    ZynList* l = items(s);
    int64_t k = count_arg(n, "take", line);
    if (k > l->len) k = l->len;
    return zyn_list_lit(k, l->items);
}

ZynVal zs_seq_drop__i(ZynVal s, int64_t n, int line) {
    ZynList* l = items(s);
    int64_t k = count_arg(n, "drop", line);
    if (k > l->len) k = l->len;
    return zyn_list_lit(l->len - k, l->items + k);
}

ZynVal zs_seq_chunked__i(ZynVal s, int64_t size, int line) {
    if (size <= 0) fail("chunked needs a size above 0", line);
    ZynList* l = items(s);
    ZynList* result = zyn_list_new(8);
    for (int64_t i = 0; i < l->len; i += size) {
        int64_t n = l->len - i < size ? l->len - i : size;
        zyn_list_push(result, zyn_list_lit(n, l->items + i));
    }
    return zyn_v_list(result);
}

ZynVal zs_seq_distinct__(ZynVal s, int line) {
    (void)line;
    ZynList* l = items(s);
    ZynVal seen = zyn_map_new_value();
    ZynList* result = zyn_list_new(l->len);
    for (int64_t i = 0; i < l->len; i++) {
        if (zyn_map_get(seen, l->items[i]).tag == ZYN_NULL) {
            zyn_map_put(seen, l->items[i], zyn_v_bool(true));
            zyn_list_push(result, l->items[i]);
        }
    }
    return zyn_v_list(result);
}

ZynString* zs_seq_joinToString__s(ZynVal s, ZynString* separator, int line) {
    (void)line;
    ZynList* l = items(s);
    ZynBuilder sb;
    zyn_sb_init(&sb);
    for (int64_t i = 0; i < l->len; i++) {
        if (i > 0) zyn_sb_add(&sb, separator);
        zyn_sb_add(&sb, zyn_to_str(l->items[i]));
    }
    return zyn_sb_done(&sb);
}

ZynString* zs_seq_joinToString__(ZynVal s, int line) { return zs_seq_joinToString__s(s, cstr(", "), line); }
ZynVal zs_seq_toList__(ZynVal s, int line) { (void)line; return zyn_v_list(copy(items(s))); }
ZynVal zs_seq_toMutableList__(ZynVal s, int line) { (void)line; return zyn_v_list(copy(items(s))); }

ZynVal zs_seq_toSet__(ZynVal s, int line) {
    ZynList* l = items(s);
    return zs_fn_setOf__V(l->len, l->items, line);
}

ZynVal zs_seq_toMutableSet__(ZynVal s, int line) { return zs_seq_toSet__(s, line); }

/* ---- Sets ---- */

bool zs_set_contains__v(ZynVal set, ZynVal item, int line) { (void)line; return zyn_set_has(set, item); }

ZynVal zs_set_union__v(ZynVal set, ZynVal other, int line) {
    ZynVal result = zs_seq_toSet__(set, line);
    ZynList* l = items(other);
    for (int64_t i = 0; i < l->len; i++) zyn_set_add(result, l->items[i]);
    return result;
}

ZynVal zs_set_intersect__v(ZynVal set, ZynVal other, int line) {
    ZynVal keep = zs_seq_toSet__(other, line);
    ZynVal result = zyn_set_new();
    ZynList* l = items(set);
    for (int64_t i = 0; i < l->len; i++) if (zyn_set_has(keep, l->items[i])) zyn_set_add(result, l->items[i]);
    return result;
}

ZynVal zs_set_subtract__v(ZynVal set, ZynVal other, int line) {
    ZynVal drop = zs_seq_toSet__(other, line);
    ZynVal result = zyn_set_new();
    ZynList* l = items(set);
    for (int64_t i = 0; i < l->len; i++) if (!zyn_set_has(drop, l->items[i])) zyn_set_add(result, l->items[i]);
    return result;
}

bool zs_set_add__v(ZynVal set, ZynVal item, int line) { (void)line; return zyn_set_add(set, item); }

void zs_set_addAll__v(ZynVal set, ZynVal xs, int line) {
    (void)line;
    ZynList* l = items(xs);
    for (int64_t i = 0; i < l->len; i++) zyn_set_add(set, l->items[i]);
}

bool zs_set_remove__v(ZynVal set, ZynVal item, int line) { (void)line; return zyn_set_remove(set, item); }
void zs_set_clear__(ZynVal set, int line) { (void)line; zyn_map_clear(set); }

int64_t zs_list_indexOf__v(ZynVal list, ZynVal item, int line) {
    (void)line;
    ZynList* l = list.p;
    for (int64_t i = 0; i < l->len; i++) {
        /* Strict, like Java's equals: 1 and 1.0 differ */
        if (l->items[i].tag == item.tag && zyn_eq(l->items[i], item)) return i;
    }
    return -1;
}

bool zs_list_contains__v(ZynVal list, ZynVal item, int line) { return zs_list_indexOf__v(list, item, line) >= 0; }

ZynVal zs_list_reversed__(ZynVal list, int line) {
    (void)line;
    ZynList* l = list.p;
    ZynList* r = zyn_list_new(l->len);
    for (int64_t i = l->len - 1; i >= 0; i--) zyn_list_push(r, l->items[i]);
    return zyn_v_list(r);
}

ZynVal zs_list_flatten__(ZynVal list, int line) {
    (void)line;
    ZynList* l = list.p;
    ZynList* r = zyn_list_new(l->len);
    for (int64_t i = 0; i < l->len; i++) {
        ZynList* inner = l->items[i].p;
        for (int64_t j = 0; j < inner->len; j++) zyn_list_push(r, inner->items[j]);
    }
    return zyn_v_list(r);
}

void zs_list_add__v(ZynVal list, ZynVal item, int line) { (void)line; zyn_list_push(list.p, item); }

void zs_list_addAll__v(ZynVal list, ZynVal more, int line) {
    (void)line;
    ZynList* m = copy(more.p); /* copy first, in case a list is added to itself */
    for (int64_t i = 0; i < m->len; i++) zyn_list_push(list.p, m->items[i]);
}

void zs_list_insert__iv(ZynVal list, int64_t index, ZynVal item, int line) {
    ZynList* l = list.p;
    if (index < 0 || index > l->len) {
        char msg[160];
        snprintf(msg, sizeof msg, "Index %lld is out of bounds for inserting into a List of size %lld", (long long)index, (long long)l->len);
        fail(msg, line);
    }
    zyn_list_push(l, item);
    memmove(l->items + index + 1, l->items + index, sizeof(ZynVal) * (size_t)(l->len - 1 - index));
    l->items[index] = item;
}

ZynVal zs_list_removeAt__i(ZynVal list, int64_t index, int line) {
    ZynVal removed = zyn_list_get(list, index, line); /* checks the index */
    ZynList* l = list.p;
    memmove(l->items + index, l->items + index + 1, sizeof(ZynVal) * (size_t)(l->len - 1 - index));
    l->len--;
    return removed;
}

bool zs_list_remove__v(ZynVal list, ZynVal item, int line) {
    int64_t i = zs_list_indexOf__v(list, item, line);
    if (i < 0) return false;
    zs_list_removeAt__i(list, i, line);
    return true;
}

void zs_list_clear__(ZynVal list, int line) { (void)line; ((ZynList*)list.p)->len = 0; }

/* ---- Ranges ---- */

bool zs_range_contains__i(ZynVal range, int64_t x, int line) {
    (void)line;
    ZynRange* r = range.p;
    bool in_bounds = r->step > 0 ? (x >= r->first && x <= r->last) : (x <= r->first && x >= r->last);
    return in_bounds && (x - r->first) % r->step == 0;
}

ZynVal zs_range_reversed__(ZynVal range, int line) {
    (void)line;
    ZynRange* r = range.p;
    ZynRange* n = zyn_alloc_atomic(sizeof(ZynRange));
    *n = (ZynRange){r->last, r->first, -r->step};
    return zyn_v_range(n);
}

ZynVal zs_range_step__i(ZynVal range, int64_t step, int line) {
    if (step <= 0) {
        char msg[80];
        snprintf(msg, sizeof msg, "step must be positive, but got %lld", (long long)step);
        fail(msg, line);
    }
    ZynRange* r = range.p;
    ZynRange* n = zyn_alloc_atomic(sizeof(ZynRange));
    *n = (ZynRange){r->first, r->last, r->step > 0 ? step : -step};
    return zyn_v_range(n);
}

/* The parts of a range, for std.random */
int64_t zs_fn___rangeFirst__v(ZynVal range, int line) { (void)line; return ((ZynRange*)range.p)->first; }
int64_t zs_fn___rangeLast__v(ZynVal range, int line) { (void)line; return ((ZynRange*)range.p)->last; }
int64_t zs_fn___rangeStep__v(ZynVal range, int line) { (void)line; return ((ZynRange*)range.p)->step; }

/* ---- Random numbers ---- */

/* The n-th number (from 0) of the SplitMix64 sequence that starts at seed. Unsigned math, so it wraps
   instead of overflowing, and every backend gives the same numbers. */
int64_t zs_fn___splitMix__ii(int64_t seed, int64_t n, int line) {
    (void)line;
    uint64_t z = (uint64_t)seed + ((uint64_t)n + 1) * 0x9E3779B97F4A7C15ULL;
    z = (z ^ (z >> 30)) * 0xBF58476D1CE4E5B9ULL;
    z = (z ^ (z >> 27)) * 0x94D049BB133111EBULL;
    return (int64_t)(z ^ (z >> 31));
}

/* ---- Maps ---- */

bool zs_map_containsKey__v(ZynVal map, ZynVal key, int line) {
    (void)line;
    ZynMap* m = map.p;
    for (int64_t i = 0; i < m->len; i++) {
        if (!m->entries[i].removed && m->entries[i].key.tag == key.tag && zyn_eq(m->entries[i].key, key)) return true;
    }
    return false;
}

bool zs_map_contains__v(ZynVal map, ZynVal key, int line) { return zs_map_containsKey__v(map, key, line); }

ZynVal zs_map_getOrDefault__vv(ZynVal map, ZynVal key, ZynVal fallback, int line) {
    (void)line;
    ZynVal v = zyn_map_get(map, key);
    return v.tag == ZYN_NULL ? fallback : v;
}

bool zs_map_isEmpty__(ZynVal map, int line) { (void)line; return ((ZynMap*)map.p)->count == 0; }
bool zs_map_isNotEmpty__(ZynVal map, int line) { (void)line; return ((ZynMap*)map.p)->count > 0; }
ZynVal zs_map_toMutableMap__(ZynVal map, int line) { (void)line; return zyn_map_copy(map); }
int64_t zs_map_count__(ZynVal map, int line) { (void)line; return ((ZynMap*)map.p)->count; }
ZynVal zs_map_remove__v(ZynVal map, ZynVal key, int line) { (void)line; return zyn_map_remove(map, key); }
void zs_map_clear__(ZynVal map, int line) { (void)line; zyn_map_clear(map); }

/* ---- Strings ---- */

ZynVal zs_string_toList__(ZynString* s, int line) {
    (void)line;
    ZynList* l = zyn_list_new(s->len);
    int64_t pos = 0;
    while (pos < s->len) zyn_list_push(l, zyn_v_char(zyn_utf8_next(s, &pos)));
    return zyn_v_list(l);
}

ZynVal zs_string_toMutableList__(ZynString* s, int line) { return zs_string_toList__(s, line); }

/* Upper and lower case for ASCII and Latin-1 letters (é → É) */
static uint32_t upper(uint32_t c) {
    if (c >= 'a' && c <= 'z') return c - 32;
    if (c >= 0xE0 && c <= 0xFE && c != 0xF7) return c - 32;
    return c;
}

static uint32_t lower(uint32_t c) {
    if (c >= 'A' && c <= 'Z') return c + 32;
    if (c >= 0xC0 && c <= 0xDE && c != 0xD7) return c + 32;
    return c;
}

static ZynString* map_chars(ZynString* s, uint32_t (*f)(uint32_t)) {
    ZynBuilder sb;
    zyn_sb_init(&sb);
    int64_t pos = 0;
    while (pos < s->len) zyn_sb_add(&sb, zyn_str_char(f(zyn_utf8_next(s, &pos))));
    return zyn_sb_done(&sb);
}

ZynString* zs_string_uppercase__(ZynString* s, int line) { (void)line; return map_chars(s, upper); }
ZynString* zs_string_lowercase__(ZynString* s, int line) { (void)line; return map_chars(s, lower); }

ZynString* zs_string_trim__(ZynString* s, int line) {
    (void)line;
    int64_t a = 0, b = s->len;
    while (a < b && (unsigned char)s->data[a] <= ' ') a++;
    while (b > a && (unsigned char)s->data[b - 1] <= ' ') b--;
    return zyn_string(s->data + a, b - a);
}

ZynString* zs_string_trimStart__(ZynString* s, int line) {
    (void)line;
    int64_t a = 0;
    while (a < s->len && (unsigned char)s->data[a] <= ' ') a++;
    return zyn_string(s->data + a, s->len - a);
}

ZynString* zs_string_trimEnd__(ZynString* s, int line) {
    (void)line;
    int64_t b = s->len;
    while (b > 0 && (unsigned char)s->data[b - 1] <= ' ') b--;
    return zyn_string(s->data, b);
}

bool zs_string_isEmpty__(ZynString* s, int line) { (void)line; return s->len == 0; }
bool zs_string_isNotEmpty__(ZynString* s, int line) { (void)line; return s->len > 0; }

bool zs_string_isBlank__(ZynString* s, int line) {
    (void)line;
    for (int64_t i = 0; i < s->len; i++) if ((unsigned char)s->data[i] > ' ') return false;
    return true;
}

int64_t zs_string_utf8Size__(ZynString* s, int line) {
    (void)line;
    return s->len;
}

/** The byte position of [text] in [s] at or after [from], or -1. */
static int64_t find(ZynString* s, ZynString* text, int64_t from) {
    if (text->len == 0) return from <= s->len ? from : -1;
    for (int64_t i = from; i + text->len <= s->len; i++) {
        if (memcmp(s->data + i, text->data, (size_t)text->len) == 0) return i;
    }
    return -1;
}

/* The character index of byte [byte] (where a character starts). It counts from the last lookup when that's
   before it (see zyn_utf8_offset), so searching a long string piece by piece stays quick */
static int64_t char_index_of_byte(ZynString* s, int64_t byte) {
    if (zyn_str_length(s) == s->len) return byte;
    int64_t n = 0, i = 0;
    uint64_t seen = __atomic_load_n(&s->seen, __ATOMIC_RELAXED);
    int64_t seen_index = (int64_t)(seen >> 32), seen_pos = (int64_t)(seen & 0xFFFFFFFF);
    if (seen_pos <= byte) { n = seen_index; i = seen_pos; }
    for (; i < byte; i++) if (((unsigned char)s->data[i] & 0xC0) != 0x80) n++;
    if (n <= 0xFFFFFFFF && byte <= 0xFFFFFFFF) __atomic_store_n(&s->seen, (uint64_t)n << 32 | (uint64_t)byte, __ATOMIC_RELAXED);
    return n;
}

bool zs_string_contains__s(ZynString* s, ZynString* t, int line) { (void)line; return find(s, t, 0) >= 0; }
bool zs_string_contains__c(ZynString* s, uint32_t c, int line) { (void)line; return find(s, zyn_str_char(c), 0) >= 0; }

bool zs_string_startsWith__s(ZynString* s, ZynString* p, int line) {
    (void)line;
    return p->len <= s->len && memcmp(s->data, p->data, (size_t)p->len) == 0;
}

bool zs_string_endsWith__s(ZynString* s, ZynString* p, int line) {
    (void)line;
    return p->len <= s->len && memcmp(s->data + s->len - p->len, p->data, (size_t)p->len) == 0;
}

int64_t zs_string_indexOf__s(ZynString* s, ZynString* t, int line) {
    (void)line;
    int64_t b = find(s, t, 0);
    return b < 0 ? -1 : char_index_of_byte(s, b);
}

/* Like Java's indexOf(text, from): a [from] before the start searches from the start, one past the end finds nothing */
int64_t zs_string_indexOf__si(ZynString* s, ZynString* t, int64_t from, int line) {
    (void)line;
    int64_t length = zyn_str_length(s);
    if (from < 0) from = 0;
    if (from > length) from = length;
    int64_t b = find(s, t, zyn_utf8_offset(s, from));
    return b < 0 ? -1 : char_index_of_byte(s, b);
}

int64_t zs_string_lastIndexOf__s(ZynString* s, ZynString* t, int line) {
    (void)line;
    for (int64_t i = s->len - t->len; i >= 0; i--) {
        if (((unsigned char)s->data[i] & 0xC0) == 0x80) continue;
        if (memcmp(s->data + i, t->data, (size_t)t->len) == 0) return char_index_of_byte(s, i);
    }
    return -1;
}

ZynVal zs_string_split__s(ZynString* s, ZynString* sep, int line) {
    (void)line;
    ZynList* parts = zyn_list_new(4);
    if (sep->len == 0) {
        /* Like Kotlin: an empty separator splits between every character, with empty ends */
        zyn_list_push(parts, zyn_v_str(zyn_string("", 0)));
        int64_t pos = 0;
        while (pos < s->len) zyn_list_push(parts, zyn_v_str(zyn_str_char(zyn_utf8_next(s, &pos))));
        zyn_list_push(parts, zyn_v_str(zyn_string("", 0)));
        return zyn_v_list(parts);
    }
    int64_t start = 0, at;
    while ((at = find(s, sep, start)) >= 0) {
        zyn_list_push(parts, zyn_v_str(zyn_string(s->data + start, at - start)));
        start = at + sep->len;
    }
    zyn_list_push(parts, zyn_v_str(zyn_string(s->data + start, s->len - start)));
    return zyn_v_list(parts);
}

ZynVal zs_string_lines__(ZynString* s, int line) {
    (void)line;
    ZynList* parts = zyn_list_new(4);
    int64_t start = 0;
    for (int64_t i = 0; i < s->len; i++) {
        if (s->data[i] == '\n' || s->data[i] == '\r') {
            zyn_list_push(parts, zyn_v_str(zyn_string(s->data + start, i - start)));
            if (s->data[i] == '\r' && i + 1 < s->len && s->data[i + 1] == '\n') i++;
            start = i + 1;
        }
    }
    zyn_list_push(parts, zyn_v_str(zyn_string(s->data + start, s->len - start)));
    return zyn_v_list(parts);
}

ZynString* zs_string_replace__ss(ZynString* s, ZynString* old, ZynString* rep, int line) {
    (void)line;
    ZynBuilder sb;
    zyn_sb_init(&sb);
    if (old->len == 0) {
        /* Like Java: insert between every character */
        int64_t pos = 0;
        zyn_sb_add(&sb, rep);
        while (pos < s->len) {
            int64_t before = pos;
            zyn_utf8_next(s, &pos);
            zyn_sb_add_bytes(&sb, s->data + before, pos - before);
            zyn_sb_add(&sb, rep);
        }
        return zyn_sb_done(&sb);
    }
    int64_t start = 0, at;
    while ((at = find(s, old, start)) >= 0) {
        zyn_sb_add_bytes(&sb, s->data + start, at - start);
        zyn_sb_add(&sb, rep);
        start = at + old->len;
    }
    zyn_sb_add_bytes(&sb, s->data + start, s->len - start);
    return zyn_sb_done(&sb);
}

ZynString* zs_string_reversed__(ZynString* s, int line) {
    (void)line;
    ZynVal chars = zs_string_toList__(s, line);
    ZynList* l = chars.p;
    ZynBuilder sb;
    zyn_sb_init(&sb);
    for (int64_t i = l->len - 1; i >= 0; i--) zyn_sb_add(&sb, zyn_str_char(l->items[i].c));
    return zyn_sb_done(&sb);
}

ZynString* zs_string_repeat__i(ZynString* s, int64_t times, int line) {
    int64_t n = count_arg(times, "repeat", line);
    ZynBuilder sb;
    zyn_sb_init(&sb);
    for (int64_t i = 0; i < n; i++) zyn_sb_add(&sb, s);
    return zyn_sb_done(&sb);
}

ZynString* zs_string_substring__ii(ZynString* s, int64_t start, int64_t end, int line) {
    int64_t length = zyn_str_length(s);
    if (start < 0 || end > length || start > end) {
        char msg[160];
        snprintf(msg, sizeof msg, "substring(%lld, %lld) is out of bounds for a String of length %lld",
                 (long long)start, (long long)end, (long long)length);
        fail(msg, line);
    }
    int64_t a = zyn_utf8_offset(s, start);
    int64_t b = zyn_utf8_offset(s, end);
    return zyn_string(s->data + a, b - a);
}

ZynString* zs_string_substring__i(ZynString* s, int64_t start, int line) {
    return zs_string_substring__ii(s, start, zyn_str_length(s), line);
}

ZynVal zs_string_toIntOrNull__(ZynString* s, int line) {
    ZynString* t = zs_string_trim__(s, line);
    int64_t i = 0;
    bool negative = false;
    if (t->len == 0) return ZYN_NULLV;
    if (t->data[0] == '-' || t->data[0] == '+') {
        negative = t->data[0] == '-';
        i = 1;
    }
    if (i == t->len) return ZYN_NULLV;
    int64_t value = 0;
    for (; i < t->len; i++) {
        char c = t->data[i];
        if (c < '0' || c > '9') return ZYN_NULLV;
        /* Build it negatively, so the smallest Int fits */
        if (__builtin_mul_overflow(value, 10, &value) || __builtin_sub_overflow(value, c - '0', &value)) return ZYN_NULLV;
    }
    if (!negative) {
        if (value == INT64_MIN) return ZYN_NULLV;
        value = -value;
    }
    return zyn_v_int(value);
}

/* Like Java's Long.parseLong(s, radix): an optional sign, then digits of the base, letters in either case */
ZynVal zs_string_toIntOrNull__i(ZynString* s, int64_t radix, int line) {
    check_radix(radix, line);
    ZynString* t = zs_string_trim__(s, line);
    int64_t i = 0;
    bool negative = false;
    if (t->len == 0) return ZYN_NULLV;
    if (t->data[0] == '-' || t->data[0] == '+') {
        negative = t->data[0] == '-';
        i = 1;
    }
    if (i == t->len) return ZYN_NULLV;
    int64_t value = 0;
    for (; i < t->len; i++) {
        char c = t->data[i];
        int d = c >= '0' && c <= '9' ? c - '0' : c >= 'a' && c <= 'z' ? c - 'a' + 10 : c >= 'A' && c <= 'Z' ? c - 'A' + 10 : 99;
        if (d >= radix) return ZYN_NULLV;
        if (__builtin_mul_overflow(value, radix, &value) || __builtin_sub_overflow(value, d, &value)) return ZYN_NULLV;
    }
    if (!negative) {
        if (value == INT64_MIN) return ZYN_NULLV;
        value = -value;
    }
    return zyn_v_int(value);
}

ZynVal zs_string_toFloatOrNull__(ZynString* s, int line) {
    ZynString* t = zs_string_trim__(s, line);
    if (t->len == 0) return ZYN_NULLV;
    const char* d = t->data;
    /* Only Java's spellings of the special values */
    if (strcmp(d, "NaN") == 0) return zyn_v_float(NAN);
    if (strcmp(d, "Infinity") == 0 || strcmp(d, "+Infinity") == 0) return zyn_v_float(INFINITY);
    if (strcmp(d, "-Infinity") == 0) return zyn_v_float(-INFINITY);
    for (int64_t i = 0; i < t->len; i++) {
        char c = d[i];
        bool ok = (c >= '0' && c <= '9') || c == '.' || c == 'e' || c == 'E' || c == '+' || c == '-';
        if (!ok) return ZYN_NULLV;
    }
    char* end;
    double v = strtod(d, &end);
    if (end != d + t->len) return ZYN_NULLV;
    return zyn_v_float(v);
}

/* ---- Characters and numbers ---- */

bool zs_char_isDigit__(uint32_t c, int line) { (void)line; return c >= '0' && c <= '9'; }

/* The letters of the scripts in common use, from, to (both included) */
static const uint32_t letter_ranges[][2] = {
    {0xAA, 0xAA}, {0xB5, 0xB5}, {0xBA, 0xBA}, {0xC0, 0xD6}, {0xD8, 0xF6}, {0xF8, 0x2AF},   /* Latin, IPA */
    {0x370, 0x374}, {0x376, 0x37D}, {0x37F, 0x37F}, {0x386, 0x386}, {0x388, 0x3FF},       /* Greek */
    {0x400, 0x481}, {0x48A, 0x52F},                                                       /* Cyrillic */
    {0x531, 0x556}, {0x560, 0x588},                                                       /* Armenian */
    {0x5D0, 0x5EA}, {0x5EF, 0x5F2},                                                       /* Hebrew */
    {0x620, 0x64A}, {0x66E, 0x66F}, {0x671, 0x6D3}, {0x6D5, 0x6D5}, {0x6FA, 0x6FC},       /* Arabic */
    {0x904, 0x939}, {0x93D, 0x93D}, {0x950, 0x950}, {0x958, 0x961}, {0x971, 0x980},       /* Devanagari */
    {0x985, 0x9B9}, {0xA05, 0xA39}, {0xA85, 0xAB9}, {0xB05, 0xB39}, {0xB85, 0xBB9},       /* Bengali to Tamil */
    {0xC05, 0xC39}, {0xC85, 0xCB9}, {0xD05, 0xD3A}, {0xD85, 0xDC6},                       /* Telugu to Sinhala */
    {0xE01, 0xE30}, {0xE32, 0xE33}, {0xE40, 0xE46}, {0xE81, 0xEB0}, {0xEB2, 0xEB3},       /* Thai, Lao */
    {0xF40, 0xF6C}, {0x1000, 0x102A}, {0x10A0, 0x10FF}, {0x1100, 0x1248},                 /* Tibetan, Myanmar, Georgian, Hangul Jamo, Ethiopic */
    {0x1250, 0x135A}, {0x13A0, 0x13F5}, {0x1780, 0x17B3}, {0x1820, 0x1878},               /* Ethiopic, Cherokee, Khmer, Mongolian */
    {0x1E00, 0x1F15}, {0x1F18, 0x1F1D}, {0x1F20, 0x1F45}, {0x1F48, 0x1F4D}, {0x1F50, 0x1F7D}, /* Latin and Greek extended */
    {0x1F80, 0x1FB4}, {0x1FB6, 0x1FBC}, {0x1FC2, 0x1FC4}, {0x1FC6, 0x1FCC}, {0x1FD0, 0x1FDB},
    {0x1FE0, 0x1FEC}, {0x1FF2, 0x1FF4}, {0x1FF6, 0x1FFC}, {0x2C00, 0x2CE4}, {0x2D00, 0x2D25},
    {0x3041, 0x3096}, {0x309D, 0x309F}, {0x30A1, 0x30FA}, {0x30FC, 0x30FF},               /* Hiragana, Katakana */
    {0x3105, 0x312F}, {0x3131, 0x318E}, {0x3400, 0x4DBF}, {0x4E00, 0x9FFF},               /* Bopomofo, Hangul, CJK */
    {0xA000, 0xA48C}, {0xA640, 0xA66E}, {0xA722, 0xA788}, {0xAC00, 0xD7A3},               /* Yi, Cyrillic and Latin extended, Hangul */
    {0xF900, 0xFAFF}, {0xFB00, 0xFB06}, {0xFF21, 0xFF3A}, {0xFF41, 0xFF5A}, {0xFF66, 0xFFDC},
    {0x20000, 0x2FA1F},                                                                   /* CJK extensions */
};

bool zs_char_isLetter__(uint32_t c, int line) {
    (void)line;
    if (c < 0x80) return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
    size_t lo = 0, hi = sizeof letter_ranges / sizeof letter_ranges[0];
    while (lo < hi) {
        size_t mid = (lo + hi) / 2;
        if (c < letter_ranges[mid][0]) hi = mid;
        else if (c > letter_ranges[mid][1]) lo = mid + 1;
        else return true;
    }
    return false;
}

bool zs_char_isWhitespace__(uint32_t c, int line) {
    (void)line;
    return c == ' ' || (c >= 0x09 && c <= 0x0D) || (c >= 0x1C && c <= 0x1F);
}

uint32_t zs_char_uppercase__(uint32_t c, int line) { (void)line; return upper(c); }
uint32_t zs_char_lowercase__(uint32_t c, int line) { (void)line; return lower(c); }
ZynString* zs_char_toString__(uint32_t c, int line) { (void)line; return zyn_str_char(c); }
double zs_int_toFloat__(int64_t n, int line) { (void)line; return (double)n; }
ZynString* zs_int_toString__(int64_t n, int line) { (void)line; return zyn_str_int(n); }

static void check_radix(int64_t radix, int line) {
    if (radix < 2 || radix > 36) {
        char msg[80];
        snprintf(msg, sizeof msg, "The radix must be from 2 to 36, but got %lld", (long long)radix);
        fail(msg, line);
    }
}

/* Digits for base 2 to 36, with a - for negative numbers: 255.toString(16) is "ff", -255 gives "-ff" */
ZynString* zs_int_toString__i(int64_t n, int64_t radix, int line) {
    check_radix(radix, line);
    char buf[72];
    int at = (int)sizeof buf;
    uint64_t m = n < 0 ? (uint64_t)0 - (uint64_t)n : (uint64_t)n;
    do {
        buf[--at] = "0123456789abcdefghijklmnopqrstuvwxyz"[m % (uint64_t)radix];
        m /= (uint64_t)radix;
    } while (m > 0);
    if (n < 0) buf[--at] = '-';
    return zyn_string(buf + at, (int64_t)sizeof buf - at);
}

int64_t zs_int_inv__(int64_t n, int line) { (void)line; return ~n; }
int64_t zs_int_countOneBits__(int64_t n, int line) { (void)line; return __builtin_popcountll((uint64_t)n); }
int64_t zs_int_countLeadingZeroBits__(int64_t n, int line) { (void)line; return n == 0 ? 64 : __builtin_clzll((uint64_t)n); }
int64_t zs_int_countTrailingZeroBits__(int64_t n, int line) { (void)line; return n == 0 ? 64 : __builtin_ctzll((uint64_t)n); }
int64_t zs_int_wrappingAdd__i(int64_t a, int64_t b, int line) { (void)line; return (int64_t)((uint64_t)a + (uint64_t)b); }
int64_t zs_int_wrappingSub__i(int64_t a, int64_t b, int line) { (void)line; return (int64_t)((uint64_t)a - (uint64_t)b); }
int64_t zs_int_wrappingMul__i(int64_t a, int64_t b, int line) { (void)line; return (int64_t)((uint64_t)a * (uint64_t)b); }

int64_t zs_float_toInt__(double x, int line) {
    (void)line;
    /* Like the JVM: NaN becomes 0, and too-big values stop at the largest Int */
    if (isnan(x)) return 0;
    if (x >= 9223372036854775807.0) return INT64_MAX;
    if (x <= -9223372036854775808.0) return INT64_MIN;
    return (int64_t)x;
}

ZynString* zs_float_toString__(double x, int line) { (void)line; return zyn_str_float(x); }
ZynString* zs_bool_toString__(bool b, int line) { (void)line; return zyn_str_bool(b); }

/* ---- Functions that take functions ---- */

static ZynVal call1(ZynVal f, ZynVal a, int line) { return zyn_call(f, &a, line); }
static ZynVal call2(ZynVal f, ZynVal a, ZynVal b, int line) {
    ZynVal args[2] = {a, b};
    return zyn_call(f, args, line);
}

ZynVal zs_seq_map__v(ZynVal s, ZynVal f, int line) {
    ZynList* l = items(s);
    ZynList* r = zyn_list_new(l->len);
    for (int64_t i = 0; i < l->len; i++) zyn_list_push(r, call1(f, l->items[i], line));
    return zyn_v_list(r);
}

ZynVal zs_seq_mapIndexed__v(ZynVal s, ZynVal f, int line) {
    ZynList* l = items(s);
    ZynList* r = zyn_list_new(l->len);
    for (int64_t i = 0; i < l->len; i++) zyn_list_push(r, call2(f, zyn_v_int(i), l->items[i], line));
    return zyn_v_list(r);
}

ZynVal zs_seq_flatMap__v(ZynVal s, ZynVal f, int line) {
    ZynList* l = items(s);
    ZynList* r = zyn_list_new(l->len);
    for (int64_t i = 0; i < l->len; i++) {
        ZynList* inner = call1(f, l->items[i], line).p;
        for (int64_t j = 0; j < inner->len; j++) zyn_list_push(r, inner->items[j]);
    }
    return zyn_v_list(r);
}

ZynVal zs_seq_filter__v(ZynVal s, ZynVal f, int line) {
    ZynList* l = items(s);
    ZynList* r = zyn_list_new(l->len);
    for (int64_t i = 0; i < l->len; i++) if (call1(f, l->items[i], line).b) zyn_list_push(r, l->items[i]);
    return zyn_v_list(r);
}

void zs_seq_forEach__v(ZynVal s, ZynVal f, int line) {
    ZynList* l = copy(items(s));
    for (int64_t i = 0; i < l->len; i++) call1(f, l->items[i], line);
}

int64_t zs_seq_count__v(ZynVal s, ZynVal f, int line) {
    ZynList* l = items(s);
    int64_t n = 0;
    for (int64_t i = 0; i < l->len; i++) if (call1(f, l->items[i], line).b) n++;
    return n;
}

bool zs_seq_any__v(ZynVal s, ZynVal f, int line) {
    ZynList* l = items(s);
    for (int64_t i = 0; i < l->len; i++) if (call1(f, l->items[i], line).b) return true;
    return false;
}

bool zs_seq_all__v(ZynVal s, ZynVal f, int line) {
    ZynList* l = items(s);
    for (int64_t i = 0; i < l->len; i++) if (!call1(f, l->items[i], line).b) return false;
    return true;
}

bool zs_seq_none__v(ZynVal s, ZynVal f, int line) { return !zs_seq_any__v(s, f, line); }

ZynVal zs_seq_find__v(ZynVal s, ZynVal f, int line) {
    ZynList* l = items(s);
    for (int64_t i = 0; i < l->len; i++) if (call1(f, l->items[i], line).b) return l->items[i];
    return ZYN_NULLV;
}

ZynVal zs_seq_first__v(ZynVal s, ZynVal f, int line) {
    ZynList* l = items(s);
    for (int64_t i = 0; i < l->len; i++) if (call1(f, l->items[i], line).b) return l->items[i];
    fail("'first' found no matching item", line);
}

ZynVal zs_seq_last__v(ZynVal s, ZynVal f, int line) {
    ZynList* l = items(s);
    for (int64_t i = l->len - 1; i >= 0; i--) if (call1(f, l->items[i], line).b) return l->items[i];
    fail("'last' found no matching item", line);
}

ZynVal zs_seq_sumOf__v(ZynVal s, ZynVal f, int line) { return zs_seq_sum__(zs_seq_map__v(s, f, line), line); }

static ZynVal best_by(ZynVal s, ZynVal f, const char* name, bool max, bool or_null, int line) {
    ZynList* l = items(s);
    if (l->len == 0) {
        if (or_null) return ZYN_NULLV;
        require_not_empty(l, name, line);
    }
    ZynVal best = l->items[0];
    ZynVal best_key = call1(f, best, line);
    for (int64_t i = 1; i < l->len; i++) {
        ZynVal key = call1(f, l->items[i], line);
        int c = zyn_compare(key, best_key, line);
        if (max ? c > 0 : c < 0) {
            best = l->items[i];
            best_key = key;
        }
    }
    return best;
}

ZynVal zs_seq_minBy__v(ZynVal s, ZynVal f, int line) { return best_by(s, f, "minBy", false, false, line); }
ZynVal zs_seq_maxBy__v(ZynVal s, ZynVal f, int line) { return best_by(s, f, "maxBy", true, false, line); }
ZynVal zs_seq_minByOrNull__v(ZynVal s, ZynVal f, int line) { return best_by(s, f, "minByOrNull", false, true, line); }
ZynVal zs_seq_maxByOrNull__v(ZynVal s, ZynVal f, int line) { return best_by(s, f, "maxByOrNull", true, true, line); }

/* Sorting by a key: sort (key, item) pairs, stored as 2-item lists, by their keys */
static _Thread_local int pair_cmp_line;
static _Thread_local bool pair_descending;

static void merge_pairs(ZynVal* a, ZynVal* tmp, int64_t n) {
    if (n < 2) return;
    int64_t mid = n / 2;
    merge_pairs(a, tmp, mid);
    merge_pairs(a + mid, tmp, n - mid);
    int64_t i = 0, j = mid, k = 0;
    while (i < mid && j < n) {
        ZynVal ka = ((ZynList*)a[i].p)->items[0];
        ZynVal kb = ((ZynList*)a[j].p)->items[0];
        int c = zyn_compare(kb, ka, pair_cmp_line);
        if (pair_descending) c = -c;
        tmp[k++] = c < 0 ? a[j++] : a[i++];
    }
    while (i < mid) tmp[k++] = a[i++];
    while (j < n) tmp[k++] = a[j++];
    memcpy(a, tmp, sizeof(ZynVal) * (size_t)n);
}

static ZynVal sorted_by(ZynVal s, ZynVal f, bool descending, int line) {
    ZynList* l = items(s);
    ZynVal* pairs = zyn_alloc(sizeof(ZynVal) * (size_t)(l->len + 1));
    ZynVal* tmp = zyn_alloc(sizeof(ZynVal) * (size_t)(l->len + 1));
    for (int64_t i = 0; i < l->len; i++) {
        ZynVal pair[2] = {call1(f, l->items[i], line), l->items[i]};
        pairs[i] = zyn_list_lit(2, pair);
    }
    pair_cmp_line = line;
    pair_descending = descending;
    merge_pairs(pairs, tmp, l->len);
    ZynList* r = zyn_list_new(l->len);
    for (int64_t i = 0; i < l->len; i++) zyn_list_push(r, ((ZynList*)pairs[i].p)->items[1]);
    zyn_free(pairs);
    zyn_free(tmp);
    return zyn_v_list(r);
}

ZynVal zs_seq_sortedBy__v(ZynVal s, ZynVal f, int line) { return sorted_by(s, f, false, line); }
ZynVal zs_seq_sortedByDescending__v(ZynVal s, ZynVal f, int line) { return sorted_by(s, f, true, line); }

ZynString* zs_seq_joinToString__sv(ZynVal s, ZynString* separator, ZynVal transform, int line) {
    ZynList* l = items(s);
    ZynBuilder sb;
    zyn_sb_init(&sb);
    for (int64_t i = 0; i < l->len; i++) {
        if (i > 0) zyn_sb_add(&sb, separator);
        zyn_sb_add(&sb, zyn_to_str(call1(transform, l->items[i], line)));
    }
    return zyn_sb_done(&sb);
}

ZynVal zs_seq_fold__vv(ZynVal s, ZynVal initial, ZynVal f, int line) {
    ZynList* l = items(s);
    ZynVal acc = initial;
    for (int64_t i = 0; i < l->len; i++) acc = call2(f, acc, l->items[i], line);
    return acc;
}

ZynVal zs_seq_reduce__v(ZynVal s, ZynVal f, int line) {
    ZynList* l = items(s);
    require_not_empty(l, "reduce", line);
    ZynVal acc = l->items[0];
    for (int64_t i = 1; i < l->len; i++) acc = call2(f, acc, l->items[i], line);
    return acc;
}

ZynVal zs_seq_groupBy__v(ZynVal s, ZynVal f, int line) {
    ZynList* l = items(s);
    ZynVal groups = zyn_map_new_value();
    for (int64_t i = 0; i < l->len; i++) {
        ZynVal key = call1(f, l->items[i], line);
        ZynVal group = zyn_map_get(groups, key);
        if (group.tag == ZYN_NULL) {
            group = zyn_v_list(zyn_list_new(4));
            zyn_map_put(groups, key, group);
        }
        zyn_list_push(group.p, l->items[i]);
    }
    return groups;
}

void zs_map_forEach__v(ZynVal map, ZynVal f, int line) {
    ZynIter it;
    zyn_iter_init(&it, map, line);
    ZynVal k, v;
    while (zyn_iter_next(&it, &k, &v)) call2(f, k, v, line);
}

ZynVal zs_map_map__v(ZynVal map, ZynVal f, int line) {
    ZynList* r = zyn_list_new(8);
    ZynIter it;
    zyn_iter_init(&it, map, line);
    ZynVal k, v;
    while (zyn_iter_next(&it, &k, &v)) zyn_list_push(r, call2(f, k, v, line));
    return zyn_v_list(r);
}

ZynVal zs_map_filter__v(ZynVal map, ZynVal f, int line) {
    ZynVal r = zyn_map_new_value();
    ZynIter it;
    zyn_iter_init(&it, map, line);
    ZynVal k, v;
    while (zyn_iter_next(&it, &k, &v)) if (call2(f, k, v, line).b) zyn_map_put(r, k, v);
    return r;
}

int64_t zs_map_count__v(ZynVal map, ZynVal f, int line) {
    int64_t n = 0;
    ZynIter it;
    zyn_iter_init(&it, map, line);
    ZynVal k, v;
    while (zyn_iter_next(&it, &k, &v)) if (call2(f, k, v, line).b) n++;
    return n;
}

bool zs_map_any__v(ZynVal map, ZynVal f, int line) { return zs_map_count__v(map, f, line) > 0; }

bool zs_map_all__v(ZynVal map, ZynVal f, int line) {
    ZynIter it;
    zyn_iter_init(&it, map, line);
    ZynVal k, v;
    while (zyn_iter_next(&it, &k, &v)) if (!call2(f, k, v, line).b) return false;
    return true;
}

void zs_int_repeat__v(int64_t times, ZynVal f, int line) {
    for (int64_t i = 0; i < times; i++) call1(f, zyn_v_int(i), line);
}

/* ---- Bytes ---- */

static ZynString* bytes_new(int64_t len) {
    ZynString* b = zyn_alloc_atomic(sizeof(ZynString) + (size_t)len + 1);
    b->len = len;
    b->chars = -1;
    b->seen = 0;
    b->data[len] = '\0';
    return b;
}

ZynVal zs_fn___bytesOf__v(ZynVal values, int line) {
    ZynList* l = items(values);
    ZynString* b = bytes_new(l->len);
    for (int64_t i = 0; i < l->len; i++) {
        int64_t x = zyn_as_int(l->items[i]);
        if (x < -128 || x > 255) {
            char msg[96];
            snprintf(msg, sizeof msg, "%lld doesn't fit in a byte (0 to 255, or -128 to 127)", (long long)x);
            zyn_error("Runtime error", msg, line);
        }
        b->data[i] = (char)(uint8_t)x;
    }
    return zyn_v_bytes(b);
}

ZynVal zs_fn___bytesFromString__s(ZynString* text, int line) {
    (void)line;
    ZynString* b = bytes_new(text->len);
    memcpy(b->data, text->data, (size_t)text->len);
    return zyn_v_bytes(b);
}

int64_t zs_fn___bytesSize__v(ZynVal bytes, int line) {
    (void)line;
    return ((ZynString*)bytes.p)->len;
}

int64_t zs_fn___bytesGet__vi(ZynVal bytes, int64_t index, int line) {
    ZynString* b = bytes.p;
    if (index < 0 || index >= b->len) {
        char msg[128];
        snprintf(msg, sizeof msg, "Index %lld is out of bounds for Bytes of size %lld", (long long)index, (long long)b->len);
        zyn_error("Runtime error", msg, line);
    }
    return (uint8_t)b->data[index];
}

ZynVal zs_fn___bytesSlice__vii(ZynVal bytes, int64_t from, int64_t to, int line) {
    ZynString* b = bytes.p;
    if (from < 0 || to > b->len || from > to) {
        char msg[160];
        snprintf(msg, sizeof msg, "slice(%lld, %lld) is out of bounds for Bytes of size %lld", (long long)from, (long long)to, (long long)b->len);
        zyn_error("Runtime error", msg, line);
    }
    ZynString* out = bytes_new(to - from);
    memcpy(out->data, b->data + from, (size_t)(to - from));
    return zyn_v_bytes(out);
}

ZynVal zs_fn___bytesJoin__v(ZynVal parts, int line) {
    (void)line;
    ZynList* l = items(parts);
    int64_t total = 0;
    for (int64_t i = 0; i < l->len; i++) total += ((ZynString*)l->items[i].p)->len;
    ZynString* out = bytes_new(total);
    int64_t at = 0;
    for (int64_t i = 0; i < l->len; i++) {
        ZynString* part = l->items[i].p;
        memcpy(out->data + at, part->data, (size_t)part->len);
        at += part->len;
    }
    return zyn_v_bytes(out);
}

/* The length of the valid UTF-8 sequence at [p] (n bytes left), or 0 if it isn't one */
static int utf8_valid_at(const uint8_t* p, int64_t n) {
    uint8_t c = p[0];
    if (c < 0x80) return 1;
    int len;
    uint32_t cp;
    if (c >= 0xC2 && c <= 0xDF) { len = 2; cp = c & 0x1F; }
    else if (c >= 0xE0 && c <= 0xEF) { len = 3; cp = c & 0x0F; }
    else if (c >= 0xF0 && c <= 0xF4) { len = 4; cp = c & 0x07; }
    else return 0;
    if (n < len) return 0;
    for (int i = 1; i < len; i++) {
        if ((p[i] & 0xC0) != 0x80) return 0;
        cp = (cp << 6) | (p[i] & 0x3F);
    }
    if ((len == 3 && cp < 0x800) || (len == 4 && (cp < 0x10000 || cp > 0x10FFFF)) || (cp >= 0xD800 && cp <= 0xDFFF)) return 0;
    return len;
}

/* The bytes as UTF-8 text. A byte that isn't part of valid UTF-8 becomes U+FFFD, like the JVM does */
ZynString* zs_fn___bytesToString__v(ZynVal bytes, int line) {
    (void)line;
    ZynString* b = bytes.p;
    const uint8_t* p = (const uint8_t*)b->data;
    ZynBuilder sb;
    zyn_sb_init(&sb);
    int64_t start = 0;
    int64_t i = 0;
    while (i < b->len) {
        int len = utf8_valid_at(p + i, b->len - i);
        if (len > 0) {
            i += len;
            continue;
        }
        zyn_sb_add_bytes(&sb, b->data + start, i - start);
        zyn_sb_add_bytes(&sb, "\xEF\xBF\xBD", 3);
        i++;
        start = i;
    }
    zyn_sb_add_bytes(&sb, b->data + start, b->len - start);
    return zyn_sb_done(&sb);
}

ZynVal zs_fn___bytesToList__v(ZynVal bytes, int line) {
    (void)line;
    ZynString* b = bytes.p;
    ZynList* l = zyn_list_new(b->len);
    for (int64_t i = 0; i < b->len; i++) zyn_list_push(l, zyn_v_int((uint8_t)b->data[i]));
    return zyn_v_list(l);
}
