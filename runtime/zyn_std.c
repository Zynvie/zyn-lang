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
    return zyn_list_lit(l->len, l->items).p;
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

/** How to compare while sorting. (Not kept in variables of the thread: a compareTo may itself sort something.) */
typedef struct {
    int line;
    bool descending;
} SortOrder;

static int cmp(ZynVal a, ZynVal b, SortOrder order) {
    int c = zyn_compare(a, b, order.line);
    return order.descending ? -c : c;
}

/** Stable merge sort, like Java's List.sort. */
static void merge_sort(ZynVal* a, ZynVal* tmp, int64_t n, SortOrder order) {
    if (n < 2) return;
    int64_t mid = n / 2;
    merge_sort(a, tmp, mid, order);
    merge_sort(a + mid, tmp, n - mid, order);
    int64_t i = 0, j = mid, k = 0;
    while (i < mid && j < n) tmp[k++] = cmp(a[j], a[i], order) < 0 ? a[j++] : a[i++];
    while (i < mid) tmp[k++] = a[i++];
    while (j < n) tmp[k++] = a[j++];
    memcpy(a, tmp, sizeof(ZynVal) * (size_t)n);
}

static ZynVal sorted(ZynVal seq, bool descending, int line) {
    ZynList* c = copy(items(seq));
    ZynVal* tmp = zyn_alloc(sizeof(ZynVal) * (size_t)(c->len + 1));
    merge_sort(c->items, tmp, c->len, (SortOrder){line, descending});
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
    for (int i = 1; i < program_argc; i++) zyn_list_push(l, zyn_v_str(zyn_outside_text(program_argv[i], (int64_t)strlen(program_argv[i]))));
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

int64_t zs_fn_floor__v(ZynVal x, int line) { return zs_float_toInt__(floor(zyn_as_float(x)), line); }
int64_t zs_fn_ceil__v(ZynVal x, int line) { return zs_float_toInt__(ceil(zyn_as_float(x)), line); }
/* Java's Math.round: halves round up (toward positive infinity) */
int64_t zs_fn_round__v(ZynVal x, int line) {
    double value = zyn_as_float(x), down = floor(value);
    /* (value + 0.5 would itself be rounded, up for 0.49999999999999994) */
    return zs_float_toInt__(value - down >= 0.5 ? down + 1 : down, line);
}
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
    zyn_list_own(l);
    memmove(l->items + index + 1, l->items + index, sizeof(ZynVal) * (size_t)(l->len - 1 - index));
    l->items[index] = item;
}

ZynVal zs_list_removeAt__i(ZynVal list, int64_t index, int line) {
    ZynVal removed = zyn_list_get(list, index, line); /* checks the index */
    ZynList* l = list.p;
    zyn_list_own(l);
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

void zs_list_clear__(ZynVal list, int line) {
    (void)line;
    ZynList* l = list.p;
    if (l->shared) {
        /* A loop goes over the items: the list starts again with others */
        l->items = NULL;
        l->cap = 0;
        l->shared = false;
    }
    l->len = 0;
}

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

ZynVal zs_fn___dataFields__vb(ZynVal value, bool plain, int line) {
    (void)line;
    if (value.tag != ZYN_RECORD) return ZYN_NULLV;
    const ZynShape* shape = ((ZynRecord*)value.p)->shape;
    if (shape->is_variant || (plain && (shape->to_string != NULL || strcmp(shape->type_name, "Pair") == 0))) return ZYN_NULLV;
    ZynVal map = zyn_map_lit(0, NULL);
    for (int64_t i = 0; i < shape->nfields; i++) {
        zyn_map_put(map, zyn_v_str(zyn_string(shape->fields[i], (int64_t)strlen(shape->fields[i]))), zyn_field(value, i));
    }
    return map;
}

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
    return zyn_map_has(map, key);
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

/* ---- Unicode tables (runtime/unicode/UnicodeTables.java writes them: don't change them here) ---- */
/* From Java 25.0.5.1: Character.isLetter, isDigit, isWhitespace, toUpperCase and
 * toLowerCase, and String.toUpperCase(Locale.ROOT) where one character becomes several */
enum { UNI_LETTER = 1, UNI_DIGIT = 2, UNI_SPACE = 4, UNI_CASED = 8, UNI_WORD = 16 };

/* From, to (both included), what they are */
static const uint32_t uni_props[][3] = {
    {0xAA, 0xAA, 25}, {0xB5, 0xB5, 25}, {0xBA, 0xBA, 25}, {0xC0, 0xD6, 25}, {0xD8, 0xF6, 25}, {0xF8, 0x1BA, 25},
    {0x1BB, 0x1BB, 17}, {0x1BC, 0x1BF, 25}, {0x1C0, 0x1C3, 17}, {0x1C4, 0x293, 25}, {0x294, 0x294, 17},
    {0x295, 0x2B8, 25}, {0x2B9, 0x2BF, 17}, {0x2C0, 0x2C1, 25}, {0x2C6, 0x2D1, 17}, {0x2E0, 0x2E4, 25},
    {0x2EC, 0x2EC, 17}, {0x2EE, 0x2EE, 17}, {0x300, 0x344, 16}, {0x345, 0x345, 24}, {0x346, 0x36F, 16},
    {0x370, 0x373, 25}, {0x374, 0x374, 17}, {0x376, 0x377, 25}, {0x37A, 0x37D, 25}, {0x37F, 0x37F, 25},
    {0x386, 0x386, 25}, {0x388, 0x38A, 25}, {0x38C, 0x38C, 25}, {0x38E, 0x3A1, 25}, {0x3A3, 0x3F5, 25},
    {0x3F7, 0x481, 25}, {0x483, 0x489, 16}, {0x48A, 0x52F, 25}, {0x531, 0x556, 25}, {0x559, 0x559, 17},
    {0x560, 0x588, 25}, {0x591, 0x5BD, 16}, {0x5BF, 0x5BF, 16}, {0x5C1, 0x5C2, 16}, {0x5C4, 0x5C5, 16},
    {0x5C7, 0x5C7, 16}, {0x5D0, 0x5EA, 17}, {0x5EF, 0x5F2, 17}, {0x610, 0x61A, 16}, {0x620, 0x64A, 17},
    {0x64B, 0x65F, 16}, {0x660, 0x669, 18}, {0x66E, 0x66F, 17}, {0x670, 0x670, 16}, {0x671, 0x6D3, 17},
    {0x6D5, 0x6D5, 17}, {0x6D6, 0x6DC, 16}, {0x6DF, 0x6E4, 16}, {0x6E5, 0x6E6, 17}, {0x6E7, 0x6E8, 16},
    {0x6EA, 0x6ED, 16}, {0x6EE, 0x6EF, 17}, {0x6F0, 0x6F9, 18}, {0x6FA, 0x6FC, 17}, {0x6FF, 0x6FF, 17},
    {0x710, 0x710, 17}, {0x711, 0x711, 16}, {0x712, 0x72F, 17}, {0x730, 0x74A, 16}, {0x74D, 0x7A5, 17},
    {0x7A6, 0x7B0, 16}, {0x7B1, 0x7B1, 17}, {0x7C0, 0x7C9, 18}, {0x7CA, 0x7EA, 17}, {0x7EB, 0x7F3, 16},
    {0x7F4, 0x7F5, 17}, {0x7FA, 0x7FA, 17}, {0x7FD, 0x7FD, 16}, {0x800, 0x815, 17}, {0x816, 0x819, 16},
    {0x81A, 0x81A, 17}, {0x81B, 0x823, 16}, {0x824, 0x824, 17}, {0x825, 0x827, 16}, {0x828, 0x828, 17},
    {0x829, 0x82D, 16}, {0x840, 0x858, 17}, {0x859, 0x85B, 16}, {0x860, 0x86A, 17}, {0x870, 0x887, 17},
    {0x889, 0x88E, 17}, {0x897, 0x89F, 16}, {0x8A0, 0x8C9, 17}, {0x8CA, 0x8E1, 16}, {0x8E3, 0x903, 16},
    {0x904, 0x939, 17}, {0x93A, 0x93C, 16}, {0x93D, 0x93D, 17}, {0x93E, 0x94F, 16}, {0x950, 0x950, 17},
    {0x951, 0x957, 16}, {0x958, 0x961, 17}, {0x962, 0x963, 16}, {0x966, 0x96F, 18}, {0x971, 0x980, 17},
    {0x981, 0x983, 16}, {0x985, 0x98C, 17}, {0x98F, 0x990, 17}, {0x993, 0x9A8, 17}, {0x9AA, 0x9B0, 17},
    {0x9B2, 0x9B2, 17}, {0x9B6, 0x9B9, 17}, {0x9BC, 0x9BC, 16}, {0x9BD, 0x9BD, 17}, {0x9BE, 0x9C4, 16},
    {0x9C7, 0x9C8, 16}, {0x9CB, 0x9CD, 16}, {0x9CE, 0x9CE, 17}, {0x9D7, 0x9D7, 16}, {0x9DC, 0x9DD, 17},
    {0x9DF, 0x9E1, 17}, {0x9E2, 0x9E3, 16}, {0x9E6, 0x9EF, 18}, {0x9F0, 0x9F1, 17}, {0x9FC, 0x9FC, 17},
    {0x9FE, 0x9FE, 16}, {0xA01, 0xA03, 16}, {0xA05, 0xA0A, 17}, {0xA0F, 0xA10, 17}, {0xA13, 0xA28, 17},
    {0xA2A, 0xA30, 17}, {0xA32, 0xA33, 17}, {0xA35, 0xA36, 17}, {0xA38, 0xA39, 17}, {0xA3C, 0xA3C, 16},
    {0xA3E, 0xA42, 16}, {0xA47, 0xA48, 16}, {0xA4B, 0xA4D, 16}, {0xA51, 0xA51, 16}, {0xA59, 0xA5C, 17},
    {0xA5E, 0xA5E, 17}, {0xA66, 0xA6F, 18}, {0xA70, 0xA71, 16}, {0xA72, 0xA74, 17}, {0xA75, 0xA75, 16},
    {0xA81, 0xA83, 16}, {0xA85, 0xA8D, 17}, {0xA8F, 0xA91, 17}, {0xA93, 0xAA8, 17}, {0xAAA, 0xAB0, 17},
    {0xAB2, 0xAB3, 17}, {0xAB5, 0xAB9, 17}, {0xABC, 0xABC, 16}, {0xABD, 0xABD, 17}, {0xABE, 0xAC5, 16},
    {0xAC7, 0xAC9, 16}, {0xACB, 0xACD, 16}, {0xAD0, 0xAD0, 17}, {0xAE0, 0xAE1, 17}, {0xAE2, 0xAE3, 16},
    {0xAE6, 0xAEF, 18}, {0xAF9, 0xAF9, 17}, {0xAFA, 0xAFF, 16}, {0xB01, 0xB03, 16}, {0xB05, 0xB0C, 17},
    {0xB0F, 0xB10, 17}, {0xB13, 0xB28, 17}, {0xB2A, 0xB30, 17}, {0xB32, 0xB33, 17}, {0xB35, 0xB39, 17},
    {0xB3C, 0xB3C, 16}, {0xB3D, 0xB3D, 17}, {0xB3E, 0xB44, 16}, {0xB47, 0xB48, 16}, {0xB4B, 0xB4D, 16},
    {0xB55, 0xB57, 16}, {0xB5C, 0xB5D, 17}, {0xB5F, 0xB61, 17}, {0xB62, 0xB63, 16}, {0xB66, 0xB6F, 18},
    {0xB71, 0xB71, 17}, {0xB82, 0xB82, 16}, {0xB83, 0xB83, 17}, {0xB85, 0xB8A, 17}, {0xB8E, 0xB90, 17},
    {0xB92, 0xB95, 17}, {0xB99, 0xB9A, 17}, {0xB9C, 0xB9C, 17}, {0xB9E, 0xB9F, 17}, {0xBA3, 0xBA4, 17},
    {0xBA8, 0xBAA, 17}, {0xBAE, 0xBB9, 17}, {0xBBE, 0xBC2, 16}, {0xBC6, 0xBC8, 16}, {0xBCA, 0xBCD, 16},
    {0xBD0, 0xBD0, 17}, {0xBD7, 0xBD7, 16}, {0xBE6, 0xBEF, 18}, {0xC00, 0xC04, 16}, {0xC05, 0xC0C, 17},
    {0xC0E, 0xC10, 17}, {0xC12, 0xC28, 17}, {0xC2A, 0xC39, 17}, {0xC3C, 0xC3C, 16}, {0xC3D, 0xC3D, 17},
    {0xC3E, 0xC44, 16}, {0xC46, 0xC48, 16}, {0xC4A, 0xC4D, 16}, {0xC55, 0xC56, 16}, {0xC58, 0xC5A, 17},
    {0xC5D, 0xC5D, 17}, {0xC60, 0xC61, 17}, {0xC62, 0xC63, 16}, {0xC66, 0xC6F, 18}, {0xC80, 0xC80, 17},
    {0xC81, 0xC83, 16}, {0xC85, 0xC8C, 17}, {0xC8E, 0xC90, 17}, {0xC92, 0xCA8, 17}, {0xCAA, 0xCB3, 17},
    {0xCB5, 0xCB9, 17}, {0xCBC, 0xCBC, 16}, {0xCBD, 0xCBD, 17}, {0xCBE, 0xCC4, 16}, {0xCC6, 0xCC8, 16},
    {0xCCA, 0xCCD, 16}, {0xCD5, 0xCD6, 16}, {0xCDD, 0xCDE, 17}, {0xCE0, 0xCE1, 17}, {0xCE2, 0xCE3, 16},
    {0xCE6, 0xCEF, 18}, {0xCF1, 0xCF2, 17}, {0xCF3, 0xCF3, 16}, {0xD00, 0xD03, 16}, {0xD04, 0xD0C, 17},
    {0xD0E, 0xD10, 17}, {0xD12, 0xD3A, 17}, {0xD3B, 0xD3C, 16}, {0xD3D, 0xD3D, 17}, {0xD3E, 0xD44, 16},
    {0xD46, 0xD48, 16}, {0xD4A, 0xD4D, 16}, {0xD4E, 0xD4E, 17}, {0xD54, 0xD56, 17}, {0xD57, 0xD57, 16},
    {0xD5F, 0xD61, 17}, {0xD62, 0xD63, 16}, {0xD66, 0xD6F, 18}, {0xD7A, 0xD7F, 17}, {0xD81, 0xD83, 16},
    {0xD85, 0xD96, 17}, {0xD9A, 0xDB1, 17}, {0xDB3, 0xDBB, 17}, {0xDBD, 0xDBD, 17}, {0xDC0, 0xDC6, 17},
    {0xDCA, 0xDCA, 16}, {0xDCF, 0xDD4, 16}, {0xDD6, 0xDD6, 16}, {0xDD8, 0xDDF, 16}, {0xDE6, 0xDEF, 18},
    {0xDF2, 0xDF3, 16}, {0xE01, 0xE30, 17}, {0xE31, 0xE31, 16}, {0xE32, 0xE33, 17}, {0xE34, 0xE3A, 16},
    {0xE40, 0xE46, 17}, {0xE47, 0xE4E, 16}, {0xE50, 0xE59, 18}, {0xE81, 0xE82, 17}, {0xE84, 0xE84, 17},
    {0xE86, 0xE8A, 17}, {0xE8C, 0xEA3, 17}, {0xEA5, 0xEA5, 17}, {0xEA7, 0xEB0, 17}, {0xEB1, 0xEB1, 16},
    {0xEB2, 0xEB3, 17}, {0xEB4, 0xEBC, 16}, {0xEBD, 0xEBD, 17}, {0xEC0, 0xEC4, 17}, {0xEC6, 0xEC6, 17},
    {0xEC8, 0xECE, 16}, {0xED0, 0xED9, 18}, {0xEDC, 0xEDF, 17}, {0xF00, 0xF00, 17}, {0xF18, 0xF19, 16},
    {0xF20, 0xF29, 18}, {0xF35, 0xF35, 16}, {0xF37, 0xF37, 16}, {0xF39, 0xF39, 16}, {0xF3E, 0xF3F, 16},
    {0xF40, 0xF47, 17}, {0xF49, 0xF6C, 17}, {0xF71, 0xF84, 16}, {0xF86, 0xF87, 16}, {0xF88, 0xF8C, 17},
    {0xF8D, 0xF97, 16}, {0xF99, 0xFBC, 16}, {0xFC6, 0xFC6, 16}, {0x1000, 0x102A, 17}, {0x102B, 0x103E, 16},
    {0x103F, 0x103F, 17}, {0x1040, 0x1049, 18}, {0x1050, 0x1055, 17}, {0x1056, 0x1059, 16}, {0x105A, 0x105D, 17},
    {0x105E, 0x1060, 16}, {0x1061, 0x1061, 17}, {0x1062, 0x1064, 16}, {0x1065, 0x1066, 17}, {0x1067, 0x106D, 16},
    {0x106E, 0x1070, 17}, {0x1071, 0x1074, 16}, {0x1075, 0x1081, 17}, {0x1082, 0x108D, 16}, {0x108E, 0x108E, 17},
    {0x108F, 0x108F, 16}, {0x1090, 0x1099, 18}, {0x109A, 0x109D, 16}, {0x10A0, 0x10C5, 25}, {0x10C7, 0x10C7, 25},
    {0x10CD, 0x10CD, 25}, {0x10D0, 0x10FA, 25}, {0x10FC, 0x10FF, 25}, {0x1100, 0x1248, 17}, {0x124A, 0x124D, 17},
    {0x1250, 0x1256, 17}, {0x1258, 0x1258, 17}, {0x125A, 0x125D, 17}, {0x1260, 0x1288, 17}, {0x128A, 0x128D, 17},
    {0x1290, 0x12B0, 17}, {0x12B2, 0x12B5, 17}, {0x12B8, 0x12BE, 17}, {0x12C0, 0x12C0, 17}, {0x12C2, 0x12C5, 17},
    {0x12C8, 0x12D6, 17}, {0x12D8, 0x1310, 17}, {0x1312, 0x1315, 17}, {0x1318, 0x135A, 17}, {0x135D, 0x135F, 16},
    {0x1380, 0x138F, 17}, {0x13A0, 0x13F5, 25}, {0x13F8, 0x13FD, 25}, {0x1401, 0x166C, 17}, {0x166F, 0x167F, 17},
    {0x1680, 0x1680, 4}, {0x1681, 0x169A, 17}, {0x16A0, 0x16EA, 17}, {0x16F1, 0x16F8, 17}, {0x1700, 0x1711, 17},
    {0x1712, 0x1715, 16}, {0x171F, 0x1731, 17}, {0x1732, 0x1734, 16}, {0x1740, 0x1751, 17}, {0x1752, 0x1753, 16},
    {0x1760, 0x176C, 17}, {0x176E, 0x1770, 17}, {0x1772, 0x1773, 16}, {0x1780, 0x17B3, 17}, {0x17B4, 0x17D3, 16},
    {0x17D7, 0x17D7, 17}, {0x17DC, 0x17DC, 17}, {0x17DD, 0x17DD, 16}, {0x17E0, 0x17E9, 18}, {0x180B, 0x180D, 16},
    {0x180F, 0x180F, 16}, {0x1810, 0x1819, 18}, {0x1820, 0x1878, 17}, {0x1880, 0x1884, 17}, {0x1885, 0x1886, 16},
    {0x1887, 0x18A8, 17}, {0x18A9, 0x18A9, 16}, {0x18AA, 0x18AA, 17}, {0x18B0, 0x18F5, 17}, {0x1900, 0x191E, 17},
    {0x1920, 0x192B, 16}, {0x1930, 0x193B, 16}, {0x1946, 0x194F, 18}, {0x1950, 0x196D, 17}, {0x1970, 0x1974, 17},
    {0x1980, 0x19AB, 17}, {0x19B0, 0x19C9, 17}, {0x19D0, 0x19D9, 18}, {0x1A00, 0x1A16, 17}, {0x1A17, 0x1A1B, 16},
    {0x1A20, 0x1A54, 17}, {0x1A55, 0x1A5E, 16}, {0x1A60, 0x1A7C, 16}, {0x1A7F, 0x1A7F, 16}, {0x1A80, 0x1A89, 18},
    {0x1A90, 0x1A99, 18}, {0x1AA7, 0x1AA7, 17}, {0x1AB0, 0x1ACE, 16}, {0x1B00, 0x1B04, 16}, {0x1B05, 0x1B33, 17},
    {0x1B34, 0x1B44, 16}, {0x1B45, 0x1B4C, 17}, {0x1B50, 0x1B59, 18}, {0x1B6B, 0x1B73, 16}, {0x1B80, 0x1B82, 16},
    {0x1B83, 0x1BA0, 17}, {0x1BA1, 0x1BAD, 16}, {0x1BAE, 0x1BAF, 17}, {0x1BB0, 0x1BB9, 18}, {0x1BBA, 0x1BE5, 17},
    {0x1BE6, 0x1BF3, 16}, {0x1C00, 0x1C23, 17}, {0x1C24, 0x1C37, 16}, {0x1C40, 0x1C49, 18}, {0x1C4D, 0x1C4F, 17},
    {0x1C50, 0x1C59, 18}, {0x1C5A, 0x1C7D, 17}, {0x1C80, 0x1C8A, 25}, {0x1C90, 0x1CBA, 25}, {0x1CBD, 0x1CBF, 25},
    {0x1CD0, 0x1CD2, 16}, {0x1CD4, 0x1CE8, 16}, {0x1CE9, 0x1CEC, 17}, {0x1CED, 0x1CED, 16}, {0x1CEE, 0x1CF3, 17},
    {0x1CF4, 0x1CF4, 16}, {0x1CF5, 0x1CF6, 17}, {0x1CF7, 0x1CF9, 16}, {0x1CFA, 0x1CFA, 17}, {0x1D00, 0x1DBF, 25},
    {0x1DC0, 0x1DFF, 16}, {0x1E00, 0x1F15, 25}, {0x1F18, 0x1F1D, 25}, {0x1F20, 0x1F45, 25}, {0x1F48, 0x1F4D, 25},
    {0x1F50, 0x1F57, 25}, {0x1F59, 0x1F59, 25}, {0x1F5B, 0x1F5B, 25}, {0x1F5D, 0x1F5D, 25}, {0x1F5F, 0x1F7D, 25},
    {0x1F80, 0x1FB4, 25}, {0x1FB6, 0x1FBC, 25}, {0x1FBE, 0x1FBE, 25}, {0x1FC2, 0x1FC4, 25}, {0x1FC6, 0x1FCC, 25},
    {0x1FD0, 0x1FD3, 25}, {0x1FD6, 0x1FDB, 25}, {0x1FE0, 0x1FEC, 25}, {0x1FF2, 0x1FF4, 25}, {0x1FF6, 0x1FFC, 25},
    {0x2000, 0x2006, 4}, {0x2008, 0x200A, 4}, {0x2028, 0x2029, 4}, {0x205F, 0x205F, 4}, {0x2071, 0x2071, 25},
    {0x207F, 0x207F, 25}, {0x2090, 0x209C, 25}, {0x20D0, 0x20F0, 16}, {0x2102, 0x2102, 25}, {0x2107, 0x2107, 25},
    {0x210A, 0x2113, 25}, {0x2115, 0x2115, 25}, {0x2119, 0x211D, 25}, {0x2124, 0x2124, 25}, {0x2126, 0x2126, 25},
    {0x2128, 0x2128, 25}, {0x212A, 0x212D, 25}, {0x212F, 0x2134, 25}, {0x2135, 0x2138, 17}, {0x2139, 0x2139, 25},
    {0x213C, 0x213F, 25}, {0x2145, 0x2149, 25}, {0x214E, 0x214E, 25}, {0x2160, 0x217F, 8}, {0x2183, 0x2184, 25},
    {0x24B6, 0x24E9, 8}, {0x2C00, 0x2CE4, 25}, {0x2CEB, 0x2CEE, 25}, {0x2CEF, 0x2CF1, 16}, {0x2CF2, 0x2CF3, 25},
    {0x2D00, 0x2D25, 25}, {0x2D27, 0x2D27, 25}, {0x2D2D, 0x2D2D, 25}, {0x2D30, 0x2D67, 17}, {0x2D6F, 0x2D6F, 17},
    {0x2D7F, 0x2D7F, 16}, {0x2D80, 0x2D96, 17}, {0x2DA0, 0x2DA6, 17}, {0x2DA8, 0x2DAE, 17}, {0x2DB0, 0x2DB6, 17},
    {0x2DB8, 0x2DBE, 17}, {0x2DC0, 0x2DC6, 17}, {0x2DC8, 0x2DCE, 17}, {0x2DD0, 0x2DD6, 17}, {0x2DD8, 0x2DDE, 17},
    {0x2DE0, 0x2DFF, 16}, {0x2E2F, 0x2E2F, 17}, {0x3000, 0x3000, 4}, {0x3005, 0x3006, 17}, {0x302A, 0x302F, 16},
    {0x3031, 0x3035, 17}, {0x303B, 0x303C, 17}, {0x3041, 0x3096, 17}, {0x3099, 0x309A, 16}, {0x309D, 0x309F, 17},
    {0x30A1, 0x30FA, 17}, {0x30FC, 0x30FF, 17}, {0x3105, 0x312F, 17}, {0x3131, 0x318E, 17}, {0x31A0, 0x31BF, 17},
    {0x31F0, 0x31FF, 17}, {0x3400, 0x4DBF, 17}, {0x4E00, 0xA48C, 17}, {0xA4D0, 0xA4FD, 17}, {0xA500, 0xA60C, 17},
    {0xA610, 0xA61F, 17}, {0xA620, 0xA629, 18}, {0xA62A, 0xA62B, 17}, {0xA640, 0xA66D, 25}, {0xA66E, 0xA66E, 17},
    {0xA66F, 0xA672, 16}, {0xA674, 0xA67D, 16}, {0xA67F, 0xA67F, 17}, {0xA680, 0xA69D, 25}, {0xA69E, 0xA69F, 16},
    {0xA6A0, 0xA6E5, 17}, {0xA6F0, 0xA6F1, 16}, {0xA717, 0xA71F, 17}, {0xA722, 0xA787, 25}, {0xA788, 0xA788, 17},
    {0xA78B, 0xA78E, 25}, {0xA78F, 0xA78F, 17}, {0xA790, 0xA7CD, 25}, {0xA7D0, 0xA7D1, 25}, {0xA7D3, 0xA7D3, 25},
    {0xA7D5, 0xA7DC, 25}, {0xA7F2, 0xA7F6, 25}, {0xA7F7, 0xA7F7, 17}, {0xA7F8, 0xA7FA, 25}, {0xA7FB, 0xA801, 17},
    {0xA802, 0xA802, 16}, {0xA803, 0xA805, 17}, {0xA806, 0xA806, 16}, {0xA807, 0xA80A, 17}, {0xA80B, 0xA80B, 16},
    {0xA80C, 0xA822, 17}, {0xA823, 0xA827, 16}, {0xA82C, 0xA82C, 16}, {0xA840, 0xA873, 17}, {0xA880, 0xA881, 16},
    {0xA882, 0xA8B3, 17}, {0xA8B4, 0xA8C5, 16}, {0xA8D0, 0xA8D9, 18}, {0xA8E0, 0xA8F1, 16}, {0xA8F2, 0xA8F7, 17},
    {0xA8FB, 0xA8FB, 17}, {0xA8FD, 0xA8FE, 17}, {0xA8FF, 0xA8FF, 16}, {0xA900, 0xA909, 18}, {0xA90A, 0xA925, 17},
    {0xA926, 0xA92D, 16}, {0xA930, 0xA946, 17}, {0xA947, 0xA953, 16}, {0xA960, 0xA97C, 17}, {0xA980, 0xA983, 16},
    {0xA984, 0xA9B2, 17}, {0xA9B3, 0xA9C0, 16}, {0xA9CF, 0xA9CF, 17}, {0xA9D0, 0xA9D9, 18}, {0xA9E0, 0xA9E4, 17},
    {0xA9E5, 0xA9E5, 16}, {0xA9E6, 0xA9EF, 17}, {0xA9F0, 0xA9F9, 18}, {0xA9FA, 0xA9FE, 17}, {0xAA00, 0xAA28, 17},
    {0xAA29, 0xAA36, 16}, {0xAA40, 0xAA42, 17}, {0xAA43, 0xAA43, 16}, {0xAA44, 0xAA4B, 17}, {0xAA4C, 0xAA4D, 16},
    {0xAA50, 0xAA59, 18}, {0xAA60, 0xAA76, 17}, {0xAA7A, 0xAA7A, 17}, {0xAA7B, 0xAA7D, 16}, {0xAA7E, 0xAAAF, 17},
    {0xAAB0, 0xAAB0, 16}, {0xAAB1, 0xAAB1, 17}, {0xAAB2, 0xAAB4, 16}, {0xAAB5, 0xAAB6, 17}, {0xAAB7, 0xAAB8, 16},
    {0xAAB9, 0xAABD, 17}, {0xAABE, 0xAABF, 16}, {0xAAC0, 0xAAC0, 17}, {0xAAC1, 0xAAC1, 16}, {0xAAC2, 0xAAC2, 17},
    {0xAADB, 0xAADD, 17}, {0xAAE0, 0xAAEA, 17}, {0xAAEB, 0xAAEF, 16}, {0xAAF2, 0xAAF4, 17}, {0xAAF5, 0xAAF6, 16},
    {0xAB01, 0xAB06, 17}, {0xAB09, 0xAB0E, 17}, {0xAB11, 0xAB16, 17}, {0xAB20, 0xAB26, 17}, {0xAB28, 0xAB2E, 17},
    {0xAB30, 0xAB5A, 25}, {0xAB5C, 0xAB69, 25}, {0xAB70, 0xABBF, 25}, {0xABC0, 0xABE2, 17}, {0xABE3, 0xABEA, 16},
    {0xABEC, 0xABED, 16}, {0xABF0, 0xABF9, 18}, {0xAC00, 0xD7A3, 17}, {0xD7B0, 0xD7C6, 17}, {0xD7CB, 0xD7FB, 17},
    {0xF900, 0xFA6D, 17}, {0xFA70, 0xFAD9, 17}, {0xFB00, 0xFB06, 25}, {0xFB13, 0xFB17, 25}, {0xFB1D, 0xFB1D, 17},
    {0xFB1E, 0xFB1E, 16}, {0xFB1F, 0xFB28, 17}, {0xFB2A, 0xFB36, 17}, {0xFB38, 0xFB3C, 17}, {0xFB3E, 0xFB3E, 17},
    {0xFB40, 0xFB41, 17}, {0xFB43, 0xFB44, 17}, {0xFB46, 0xFBB1, 17}, {0xFBD3, 0xFD3D, 17}, {0xFD50, 0xFD8F, 17},
    {0xFD92, 0xFDC7, 17}, {0xFDF0, 0xFDFB, 17}, {0xFE00, 0xFE0F, 16}, {0xFE20, 0xFE2F, 16}, {0xFE70, 0xFE74, 17},
    {0xFE76, 0xFEFC, 17}, {0xFF10, 0xFF19, 18}, {0xFF21, 0xFF3A, 25}, {0xFF41, 0xFF5A, 25}, {0xFF66, 0xFFBE, 17},
    {0xFFC2, 0xFFC7, 17}, {0xFFCA, 0xFFCF, 17}, {0xFFD2, 0xFFD7, 17}, {0xFFDA, 0xFFDC, 17}, {0x10000, 0x1000B, 17},
    {0x1000D, 0x10026, 17}, {0x10028, 0x1003A, 17}, {0x1003C, 0x1003D, 17}, {0x1003F, 0x1004D, 17},
    {0x10050, 0x1005D, 17}, {0x10080, 0x100FA, 17}, {0x101FD, 0x101FD, 16}, {0x10280, 0x1029C, 17},
    {0x102A0, 0x102D0, 17}, {0x102E0, 0x102E0, 16}, {0x10300, 0x1031F, 17}, {0x1032D, 0x10340, 17},
    {0x10342, 0x10349, 17}, {0x10350, 0x10375, 17}, {0x10376, 0x1037A, 16}, {0x10380, 0x1039D, 17},
    {0x103A0, 0x103C3, 17}, {0x103C8, 0x103CF, 17}, {0x10400, 0x1044F, 25}, {0x10450, 0x1049D, 17},
    {0x104A0, 0x104A9, 18}, {0x104B0, 0x104D3, 25}, {0x104D8, 0x104FB, 25}, {0x10500, 0x10527, 17},
    {0x10530, 0x10563, 17}, {0x10570, 0x1057A, 25}, {0x1057C, 0x1058A, 25}, {0x1058C, 0x10592, 25},
    {0x10594, 0x10595, 25}, {0x10597, 0x105A1, 25}, {0x105A3, 0x105B1, 25}, {0x105B3, 0x105B9, 25},
    {0x105BB, 0x105BC, 25}, {0x105C0, 0x105F3, 17}, {0x10600, 0x10736, 17}, {0x10740, 0x10755, 17},
    {0x10760, 0x10767, 17}, {0x10780, 0x10780, 25}, {0x10781, 0x10782, 17}, {0x10783, 0x10785, 25},
    {0x10787, 0x107B0, 25}, {0x107B2, 0x107BA, 25}, {0x10800, 0x10805, 17}, {0x10808, 0x10808, 17},
    {0x1080A, 0x10835, 17}, {0x10837, 0x10838, 17}, {0x1083C, 0x1083C, 17}, {0x1083F, 0x10855, 17},
    {0x10860, 0x10876, 17}, {0x10880, 0x1089E, 17}, {0x108E0, 0x108F2, 17}, {0x108F4, 0x108F5, 17},
    {0x10900, 0x10915, 17}, {0x10920, 0x10939, 17}, {0x10980, 0x109B7, 17}, {0x109BE, 0x109BF, 17},
    {0x10A00, 0x10A00, 17}, {0x10A01, 0x10A03, 16}, {0x10A05, 0x10A06, 16}, {0x10A0C, 0x10A0F, 16},
    {0x10A10, 0x10A13, 17}, {0x10A15, 0x10A17, 17}, {0x10A19, 0x10A35, 17}, {0x10A38, 0x10A3A, 16},
    {0x10A3F, 0x10A3F, 16}, {0x10A60, 0x10A7C, 17}, {0x10A80, 0x10A9C, 17}, {0x10AC0, 0x10AC7, 17},
    {0x10AC9, 0x10AE4, 17}, {0x10AE5, 0x10AE6, 16}, {0x10B00, 0x10B35, 17}, {0x10B40, 0x10B55, 17},
    {0x10B60, 0x10B72, 17}, {0x10B80, 0x10B91, 17}, {0x10C00, 0x10C48, 17}, {0x10C80, 0x10CB2, 25},
    {0x10CC0, 0x10CF2, 25}, {0x10D00, 0x10D23, 17}, {0x10D24, 0x10D27, 16}, {0x10D30, 0x10D39, 18},
    {0x10D40, 0x10D49, 18}, {0x10D4A, 0x10D4F, 17}, {0x10D50, 0x10D65, 25}, {0x10D69, 0x10D6D, 16},
    {0x10D6F, 0x10D6F, 17}, {0x10D70, 0x10D85, 25}, {0x10E80, 0x10EA9, 17}, {0x10EAB, 0x10EAC, 16},
    {0x10EB0, 0x10EB1, 17}, {0x10EC2, 0x10EC4, 17}, {0x10EFC, 0x10EFF, 16}, {0x10F00, 0x10F1C, 17},
    {0x10F27, 0x10F27, 17}, {0x10F30, 0x10F45, 17}, {0x10F46, 0x10F50, 16}, {0x10F70, 0x10F81, 17},
    {0x10F82, 0x10F85, 16}, {0x10FB0, 0x10FC4, 17}, {0x10FE0, 0x10FF6, 17}, {0x11000, 0x11002, 16},
    {0x11003, 0x11037, 17}, {0x11038, 0x11046, 16}, {0x11066, 0x1106F, 18}, {0x11070, 0x11070, 16},
    {0x11071, 0x11072, 17}, {0x11073, 0x11074, 16}, {0x11075, 0x11075, 17}, {0x1107F, 0x11082, 16},
    {0x11083, 0x110AF, 17}, {0x110B0, 0x110BA, 16}, {0x110C2, 0x110C2, 16}, {0x110D0, 0x110E8, 17},
    {0x110F0, 0x110F9, 18}, {0x11100, 0x11102, 16}, {0x11103, 0x11126, 17}, {0x11127, 0x11134, 16},
    {0x11136, 0x1113F, 18}, {0x11144, 0x11144, 17}, {0x11145, 0x11146, 16}, {0x11147, 0x11147, 17},
    {0x11150, 0x11172, 17}, {0x11173, 0x11173, 16}, {0x11176, 0x11176, 17}, {0x11180, 0x11182, 16},
    {0x11183, 0x111B2, 17}, {0x111B3, 0x111C0, 16}, {0x111C1, 0x111C4, 17}, {0x111C9, 0x111CC, 16},
    {0x111CE, 0x111CF, 16}, {0x111D0, 0x111D9, 18}, {0x111DA, 0x111DA, 17}, {0x111DC, 0x111DC, 17},
    {0x11200, 0x11211, 17}, {0x11213, 0x1122B, 17}, {0x1122C, 0x11237, 16}, {0x1123E, 0x1123E, 16},
    {0x1123F, 0x11240, 17}, {0x11241, 0x11241, 16}, {0x11280, 0x11286, 17}, {0x11288, 0x11288, 17},
    {0x1128A, 0x1128D, 17}, {0x1128F, 0x1129D, 17}, {0x1129F, 0x112A8, 17}, {0x112B0, 0x112DE, 17},
    {0x112DF, 0x112EA, 16}, {0x112F0, 0x112F9, 18}, {0x11300, 0x11303, 16}, {0x11305, 0x1130C, 17},
    {0x1130F, 0x11310, 17}, {0x11313, 0x11328, 17}, {0x1132A, 0x11330, 17}, {0x11332, 0x11333, 17},
    {0x11335, 0x11339, 17}, {0x1133B, 0x1133C, 16}, {0x1133D, 0x1133D, 17}, {0x1133E, 0x11344, 16},
    {0x11347, 0x11348, 16}, {0x1134B, 0x1134D, 16}, {0x11350, 0x11350, 17}, {0x11357, 0x11357, 16},
    {0x1135D, 0x11361, 17}, {0x11362, 0x11363, 16}, {0x11366, 0x1136C, 16}, {0x11370, 0x11374, 16},
    {0x11380, 0x11389, 17}, {0x1138B, 0x1138B, 17}, {0x1138E, 0x1138E, 17}, {0x11390, 0x113B5, 17},
    {0x113B7, 0x113B7, 17}, {0x113B8, 0x113C0, 16}, {0x113C2, 0x113C2, 16}, {0x113C5, 0x113C5, 16},
    {0x113C7, 0x113CA, 16}, {0x113CC, 0x113D0, 16}, {0x113D1, 0x113D1, 17}, {0x113D2, 0x113D2, 16},
    {0x113D3, 0x113D3, 17}, {0x113E1, 0x113E2, 16}, {0x11400, 0x11434, 17}, {0x11435, 0x11446, 16},
    {0x11447, 0x1144A, 17}, {0x11450, 0x11459, 18}, {0x1145E, 0x1145E, 16}, {0x1145F, 0x11461, 17},
    {0x11480, 0x114AF, 17}, {0x114B0, 0x114C3, 16}, {0x114C4, 0x114C5, 17}, {0x114C7, 0x114C7, 17},
    {0x114D0, 0x114D9, 18}, {0x11580, 0x115AE, 17}, {0x115AF, 0x115B5, 16}, {0x115B8, 0x115C0, 16},
    {0x115D8, 0x115DB, 17}, {0x115DC, 0x115DD, 16}, {0x11600, 0x1162F, 17}, {0x11630, 0x11640, 16},
    {0x11644, 0x11644, 17}, {0x11650, 0x11659, 18}, {0x11680, 0x116AA, 17}, {0x116AB, 0x116B7, 16},
    {0x116B8, 0x116B8, 17}, {0x116C0, 0x116C9, 18}, {0x116D0, 0x116E3, 18}, {0x11700, 0x1171A, 17},
    {0x1171D, 0x1172B, 16}, {0x11730, 0x11739, 18}, {0x11740, 0x11746, 17}, {0x11800, 0x1182B, 17},
    {0x1182C, 0x1183A, 16}, {0x118A0, 0x118DF, 25}, {0x118E0, 0x118E9, 18}, {0x118FF, 0x11906, 17},
    {0x11909, 0x11909, 17}, {0x1190C, 0x11913, 17}, {0x11915, 0x11916, 17}, {0x11918, 0x1192F, 17},
    {0x11930, 0x11935, 16}, {0x11937, 0x11938, 16}, {0x1193B, 0x1193E, 16}, {0x1193F, 0x1193F, 17},
    {0x11940, 0x11940, 16}, {0x11941, 0x11941, 17}, {0x11942, 0x11943, 16}, {0x11950, 0x11959, 18},
    {0x119A0, 0x119A7, 17}, {0x119AA, 0x119D0, 17}, {0x119D1, 0x119D7, 16}, {0x119DA, 0x119E0, 16},
    {0x119E1, 0x119E1, 17}, {0x119E3, 0x119E3, 17}, {0x119E4, 0x119E4, 16}, {0x11A00, 0x11A00, 17},
    {0x11A01, 0x11A0A, 16}, {0x11A0B, 0x11A32, 17}, {0x11A33, 0x11A39, 16}, {0x11A3A, 0x11A3A, 17},
    {0x11A3B, 0x11A3E, 16}, {0x11A47, 0x11A47, 16}, {0x11A50, 0x11A50, 17}, {0x11A51, 0x11A5B, 16},
    {0x11A5C, 0x11A89, 17}, {0x11A8A, 0x11A99, 16}, {0x11A9D, 0x11A9D, 17}, {0x11AB0, 0x11AF8, 17},
    {0x11BC0, 0x11BE0, 17}, {0x11BF0, 0x11BF9, 18}, {0x11C00, 0x11C08, 17}, {0x11C0A, 0x11C2E, 17},
    {0x11C2F, 0x11C36, 16}, {0x11C38, 0x11C3F, 16}, {0x11C40, 0x11C40, 17}, {0x11C50, 0x11C59, 18},
    {0x11C72, 0x11C8F, 17}, {0x11C92, 0x11CA7, 16}, {0x11CA9, 0x11CB6, 16}, {0x11D00, 0x11D06, 17},
    {0x11D08, 0x11D09, 17}, {0x11D0B, 0x11D30, 17}, {0x11D31, 0x11D36, 16}, {0x11D3A, 0x11D3A, 16},
    {0x11D3C, 0x11D3D, 16}, {0x11D3F, 0x11D45, 16}, {0x11D46, 0x11D46, 17}, {0x11D47, 0x11D47, 16},
    {0x11D50, 0x11D59, 18}, {0x11D60, 0x11D65, 17}, {0x11D67, 0x11D68, 17}, {0x11D6A, 0x11D89, 17},
    {0x11D8A, 0x11D8E, 16}, {0x11D90, 0x11D91, 16}, {0x11D93, 0x11D97, 16}, {0x11D98, 0x11D98, 17},
    {0x11DA0, 0x11DA9, 18}, {0x11EE0, 0x11EF2, 17}, {0x11EF3, 0x11EF6, 16}, {0x11F00, 0x11F01, 16},
    {0x11F02, 0x11F02, 17}, {0x11F03, 0x11F03, 16}, {0x11F04, 0x11F10, 17}, {0x11F12, 0x11F33, 17},
    {0x11F34, 0x11F3A, 16}, {0x11F3E, 0x11F42, 16}, {0x11F50, 0x11F59, 18}, {0x11F5A, 0x11F5A, 16},
    {0x11FB0, 0x11FB0, 17}, {0x12000, 0x12399, 17}, {0x12480, 0x12543, 17}, {0x12F90, 0x12FF0, 17},
    {0x13000, 0x1342F, 17}, {0x13440, 0x13440, 16}, {0x13441, 0x13446, 17}, {0x13447, 0x13455, 16},
    {0x13460, 0x143FA, 17}, {0x14400, 0x14646, 17}, {0x16100, 0x1611D, 17}, {0x1611E, 0x1612F, 16},
    {0x16130, 0x16139, 18}, {0x16800, 0x16A38, 17}, {0x16A40, 0x16A5E, 17}, {0x16A60, 0x16A69, 18},
    {0x16A70, 0x16ABE, 17}, {0x16AC0, 0x16AC9, 18}, {0x16AD0, 0x16AED, 17}, {0x16AF0, 0x16AF4, 16},
    {0x16B00, 0x16B2F, 17}, {0x16B30, 0x16B36, 16}, {0x16B40, 0x16B43, 17}, {0x16B50, 0x16B59, 18},
    {0x16B63, 0x16B77, 17}, {0x16B7D, 0x16B8F, 17}, {0x16D40, 0x16D6C, 17}, {0x16D70, 0x16D79, 18},
    {0x16E40, 0x16E7F, 25}, {0x16F00, 0x16F4A, 17}, {0x16F4F, 0x16F4F, 16}, {0x16F50, 0x16F50, 17},
    {0x16F51, 0x16F87, 16}, {0x16F8F, 0x16F92, 16}, {0x16F93, 0x16F9F, 17}, {0x16FE0, 0x16FE1, 17},
    {0x16FE3, 0x16FE3, 17}, {0x16FE4, 0x16FE4, 16}, {0x16FF0, 0x16FF1, 16}, {0x17000, 0x187F7, 17},
    {0x18800, 0x18CD5, 17}, {0x18CFF, 0x18D08, 17}, {0x1AFF0, 0x1AFF3, 17}, {0x1AFF5, 0x1AFFB, 17},
    {0x1AFFD, 0x1AFFE, 17}, {0x1B000, 0x1B122, 17}, {0x1B132, 0x1B132, 17}, {0x1B150, 0x1B152, 17},
    {0x1B155, 0x1B155, 17}, {0x1B164, 0x1B167, 17}, {0x1B170, 0x1B2FB, 17}, {0x1BC00, 0x1BC6A, 17},
    {0x1BC70, 0x1BC7C, 17}, {0x1BC80, 0x1BC88, 17}, {0x1BC90, 0x1BC99, 17}, {0x1BC9D, 0x1BC9E, 16},
    {0x1CCF0, 0x1CCF9, 18}, {0x1CF00, 0x1CF2D, 16}, {0x1CF30, 0x1CF46, 16}, {0x1D165, 0x1D169, 16},
    {0x1D16D, 0x1D172, 16}, {0x1D17B, 0x1D182, 16}, {0x1D185, 0x1D18B, 16}, {0x1D1AA, 0x1D1AD, 16},
    {0x1D242, 0x1D244, 16}, {0x1D400, 0x1D454, 25}, {0x1D456, 0x1D49C, 25}, {0x1D49E, 0x1D49F, 25},
    {0x1D4A2, 0x1D4A2, 25}, {0x1D4A5, 0x1D4A6, 25}, {0x1D4A9, 0x1D4AC, 25}, {0x1D4AE, 0x1D4B9, 25},
    {0x1D4BB, 0x1D4BB, 25}, {0x1D4BD, 0x1D4C3, 25}, {0x1D4C5, 0x1D505, 25}, {0x1D507, 0x1D50A, 25},
    {0x1D50D, 0x1D514, 25}, {0x1D516, 0x1D51C, 25}, {0x1D51E, 0x1D539, 25}, {0x1D53B, 0x1D53E, 25},
    {0x1D540, 0x1D544, 25}, {0x1D546, 0x1D546, 25}, {0x1D54A, 0x1D550, 25}, {0x1D552, 0x1D6A5, 25},
    {0x1D6A8, 0x1D6C0, 25}, {0x1D6C2, 0x1D6DA, 25}, {0x1D6DC, 0x1D6FA, 25}, {0x1D6FC, 0x1D714, 25},
    {0x1D716, 0x1D734, 25}, {0x1D736, 0x1D74E, 25}, {0x1D750, 0x1D76E, 25}, {0x1D770, 0x1D788, 25},
    {0x1D78A, 0x1D7A8, 25}, {0x1D7AA, 0x1D7C2, 25}, {0x1D7C4, 0x1D7CB, 25}, {0x1D7CE, 0x1D7FF, 18},
    {0x1DA00, 0x1DA36, 16}, {0x1DA3B, 0x1DA6C, 16}, {0x1DA75, 0x1DA75, 16}, {0x1DA84, 0x1DA84, 16},
    {0x1DA9B, 0x1DA9F, 16}, {0x1DAA1, 0x1DAAF, 16}, {0x1DF00, 0x1DF09, 25}, {0x1DF0A, 0x1DF0A, 17},
    {0x1DF0B, 0x1DF1E, 25}, {0x1DF25, 0x1DF2A, 25}, {0x1E000, 0x1E006, 16}, {0x1E008, 0x1E018, 16},
    {0x1E01B, 0x1E021, 16}, {0x1E023, 0x1E024, 16}, {0x1E026, 0x1E02A, 16}, {0x1E030, 0x1E06D, 25},
    {0x1E08F, 0x1E08F, 16}, {0x1E100, 0x1E12C, 17}, {0x1E130, 0x1E136, 16}, {0x1E137, 0x1E13D, 17},
    {0x1E140, 0x1E149, 18}, {0x1E14E, 0x1E14E, 17}, {0x1E290, 0x1E2AD, 17}, {0x1E2AE, 0x1E2AE, 16},
    {0x1E2C0, 0x1E2EB, 17}, {0x1E2EC, 0x1E2EF, 16}, {0x1E2F0, 0x1E2F9, 18}, {0x1E4D0, 0x1E4EB, 17},
    {0x1E4EC, 0x1E4EF, 16}, {0x1E4F0, 0x1E4F9, 18}, {0x1E5D0, 0x1E5ED, 17}, {0x1E5EE, 0x1E5EF, 16},
    {0x1E5F0, 0x1E5F0, 17}, {0x1E5F1, 0x1E5FA, 18}, {0x1E7E0, 0x1E7E6, 17}, {0x1E7E8, 0x1E7EB, 17},
    {0x1E7ED, 0x1E7EE, 17}, {0x1E7F0, 0x1E7FE, 17}, {0x1E800, 0x1E8C4, 17}, {0x1E8D0, 0x1E8D6, 16},
    {0x1E900, 0x1E943, 25}, {0x1E944, 0x1E94A, 16}, {0x1E94B, 0x1E94B, 17}, {0x1E950, 0x1E959, 18},
    {0x1EE00, 0x1EE03, 17}, {0x1EE05, 0x1EE1F, 17}, {0x1EE21, 0x1EE22, 17}, {0x1EE24, 0x1EE24, 17},
    {0x1EE27, 0x1EE27, 17}, {0x1EE29, 0x1EE32, 17}, {0x1EE34, 0x1EE37, 17}, {0x1EE39, 0x1EE39, 17},
    {0x1EE3B, 0x1EE3B, 17}, {0x1EE42, 0x1EE42, 17}, {0x1EE47, 0x1EE47, 17}, {0x1EE49, 0x1EE49, 17},
    {0x1EE4B, 0x1EE4B, 17}, {0x1EE4D, 0x1EE4F, 17}, {0x1EE51, 0x1EE52, 17}, {0x1EE54, 0x1EE54, 17},
    {0x1EE57, 0x1EE57, 17}, {0x1EE59, 0x1EE59, 17}, {0x1EE5B, 0x1EE5B, 17}, {0x1EE5D, 0x1EE5D, 17},
    {0x1EE5F, 0x1EE5F, 17}, {0x1EE61, 0x1EE62, 17}, {0x1EE64, 0x1EE64, 17}, {0x1EE67, 0x1EE6A, 17},
    {0x1EE6C, 0x1EE72, 17}, {0x1EE74, 0x1EE77, 17}, {0x1EE79, 0x1EE7C, 17}, {0x1EE7E, 0x1EE7E, 17},
    {0x1EE80, 0x1EE89, 17}, {0x1EE8B, 0x1EE9B, 17}, {0x1EEA1, 0x1EEA3, 17}, {0x1EEA5, 0x1EEA9, 17},
    {0x1EEAB, 0x1EEBB, 17}, {0x1F130, 0x1F149, 8}, {0x1F150, 0x1F169, 8}, {0x1F170, 0x1F189, 8},
    {0x1FBF0, 0x1FBF9, 18}, {0x20000, 0x2A6DF, 17}, {0x2A700, 0x2B739, 17}, {0x2B740, 0x2B81D, 17},
    {0x2B820, 0x2CEA1, 17}, {0x2CEB0, 0x2EBE0, 17}, {0x2EBF0, 0x2EE5D, 17}, {0x2F800, 0x2FA1D, 17},
    {0x30000, 0x3134A, 17}, {0x31350, 0x323AF, 17}, {0xE0100, 0xE01EF, 16},
};

/* First, how many, what's added, the step between them */
static const int32_t uni_upper[][4] = {
    {0xB5, 1, 743, 1}, {0xE0, 23, -32, 1}, {0xF8, 7, -32, 1}, {0xFF, 1, 121, 1}, {0x101, 24, -1, 2},
    {0x131, 1, -232, 1}, {0x133, 3, -1, 2}, {0x13A, 8, -1, 2}, {0x14B, 23, -1, 2}, {0x17A, 3, -1, 2},
    {0x17F, 1, -300, 1}, {0x180, 1, 195, 1}, {0x183, 2, -1, 2}, {0x188, 1, -1, 1}, {0x18C, 1, -1, 1},
    {0x192, 1, -1, 1}, {0x195, 1, 97, 1}, {0x199, 1, -1, 1}, {0x19A, 1, 163, 1}, {0x19B, 1, 42561, 1},
    {0x19E, 1, 130, 1}, {0x1A1, 3, -1, 2}, {0x1A8, 1, -1, 1}, {0x1AD, 1, -1, 1}, {0x1B0, 1, -1, 1}, {0x1B4, 2, -1, 2},
    {0x1B9, 1, -1, 1}, {0x1BD, 1, -1, 1}, {0x1BF, 1, 56, 1}, {0x1C5, 1, -1, 1}, {0x1C6, 1, -2, 1}, {0x1C8, 1, -1, 1},
    {0x1C9, 1, -2, 1}, {0x1CB, 1, -1, 1}, {0x1CC, 1, -2, 1}, {0x1CE, 8, -1, 2}, {0x1DD, 1, -79, 1}, {0x1DF, 9, -1, 2},
    {0x1F2, 1, -1, 1}, {0x1F3, 1, -2, 1}, {0x1F5, 1, -1, 1}, {0x1F9, 20, -1, 2}, {0x223, 9, -1, 2}, {0x23C, 1, -1, 1},
    {0x23F, 2, 10815, 1}, {0x242, 1, -1, 1}, {0x247, 5, -1, 2}, {0x250, 1, 10783, 1}, {0x251, 1, 10780, 1},
    {0x252, 1, 10782, 1}, {0x253, 1, -210, 1}, {0x254, 1, -206, 1}, {0x256, 2, -205, 1}, {0x259, 1, -202, 1},
    {0x25B, 1, -203, 1}, {0x25C, 1, 42319, 1}, {0x260, 1, -205, 1}, {0x261, 1, 42315, 1}, {0x263, 1, -207, 1},
    {0x264, 1, 42343, 1}, {0x265, 1, 42280, 1}, {0x266, 1, 42308, 1}, {0x268, 1, -209, 1}, {0x269, 1, -211, 1},
    {0x26A, 1, 42308, 1}, {0x26B, 1, 10743, 1}, {0x26C, 1, 42305, 1}, {0x26F, 1, -211, 1}, {0x271, 1, 10749, 1},
    {0x272, 1, -213, 1}, {0x275, 1, -214, 1}, {0x27D, 1, 10727, 1}, {0x280, 1, -218, 1}, {0x282, 1, 42307, 1},
    {0x283, 1, -218, 1}, {0x287, 1, 42282, 1}, {0x288, 1, -218, 1}, {0x289, 1, -69, 1}, {0x28A, 2, -217, 1},
    {0x28C, 1, -71, 1}, {0x292, 1, -219, 1}, {0x29D, 1, 42261, 1}, {0x29E, 1, 42258, 1}, {0x345, 1, 84, 1},
    {0x371, 2, -1, 2}, {0x377, 1, -1, 1}, {0x37B, 3, 130, 1}, {0x3AC, 1, -38, 1}, {0x3AD, 3, -37, 1},
    {0x3B1, 17, -32, 1}, {0x3C2, 1, -31, 1}, {0x3C3, 9, -32, 1}, {0x3CC, 1, -64, 1}, {0x3CD, 2, -63, 1},
    {0x3D0, 1, -62, 1}, {0x3D1, 1, -57, 1}, {0x3D5, 1, -47, 1}, {0x3D6, 1, -54, 1}, {0x3D7, 1, -8, 1},
    {0x3D9, 12, -1, 2}, {0x3F0, 1, -86, 1}, {0x3F1, 1, -80, 1}, {0x3F2, 1, 7, 1}, {0x3F3, 1, -116, 1},
    {0x3F5, 1, -96, 1}, {0x3F8, 1, -1, 1}, {0x3FB, 1, -1, 1}, {0x430, 32, -32, 1}, {0x450, 16, -80, 1},
    {0x461, 17, -1, 2}, {0x48B, 27, -1, 2}, {0x4C2, 7, -1, 2}, {0x4CF, 1, -15, 1}, {0x4D1, 48, -1, 2},
    {0x561, 38, -48, 1}, {0x10D0, 43, 3008, 1}, {0x10FD, 3, 3008, 1}, {0x13F8, 6, -8, 1}, {0x1C80, 1, -6254, 1},
    {0x1C81, 1, -6253, 1}, {0x1C82, 1, -6244, 1}, {0x1C83, 2, -6242, 1}, {0x1C85, 1, -6243, 1}, {0x1C86, 1, -6236, 1},
    {0x1C87, 1, -6181, 1}, {0x1C88, 1, 35266, 1}, {0x1C8A, 1, -1, 1}, {0x1D79, 1, 35332, 1}, {0x1D7D, 1, 3814, 1},
    {0x1D8E, 1, 35384, 1}, {0x1E01, 75, -1, 2}, {0x1E9B, 1, -59, 1}, {0x1EA1, 48, -1, 2}, {0x1F00, 8, 8, 1},
    {0x1F10, 6, 8, 1}, {0x1F20, 8, 8, 1}, {0x1F30, 8, 8, 1}, {0x1F40, 6, 8, 1}, {0x1F51, 4, 8, 2}, {0x1F60, 8, 8, 1},
    {0x1F70, 2, 74, 1}, {0x1F72, 4, 86, 1}, {0x1F76, 2, 100, 1}, {0x1F78, 2, 128, 1}, {0x1F7A, 2, 112, 1},
    {0x1F7C, 2, 126, 1}, {0x1F80, 8, 8, 1}, {0x1F90, 8, 8, 1}, {0x1FA0, 8, 8, 1}, {0x1FB0, 2, 8, 1},
    {0x1FB3, 1, 9, 1}, {0x1FBE, 1, -7205, 1}, {0x1FC3, 1, 9, 1}, {0x1FD0, 2, 8, 1}, {0x1FE0, 2, 8, 1},
    {0x1FE5, 1, 7, 1}, {0x1FF3, 1, 9, 1}, {0x214E, 1, -28, 1}, {0x2170, 16, -16, 1}, {0x2184, 1, -1, 1},
    {0x24D0, 26, -26, 1}, {0x2C30, 48, -48, 1}, {0x2C61, 1, -1, 1}, {0x2C65, 1, -10795, 1}, {0x2C66, 1, -10792, 1},
    {0x2C68, 3, -1, 2}, {0x2C73, 1, -1, 1}, {0x2C76, 1, -1, 1}, {0x2C81, 50, -1, 2}, {0x2CEC, 2, -1, 2},
    {0x2CF3, 1, -1, 1}, {0x2D00, 38, -7264, 1}, {0x2D27, 1, -7264, 1}, {0x2D2D, 1, -7264, 1}, {0xA641, 23, -1, 2},
    {0xA681, 14, -1, 2}, {0xA723, 7, -1, 2}, {0xA733, 31, -1, 2}, {0xA77A, 2, -1, 2}, {0xA77F, 5, -1, 2},
    {0xA78C, 1, -1, 1}, {0xA791, 2, -1, 2}, {0xA794, 1, 48, 1}, {0xA797, 10, -1, 2}, {0xA7B5, 8, -1, 2},
    {0xA7C8, 2, -1, 2}, {0xA7CD, 1, -1, 1}, {0xA7D1, 1, -1, 1}, {0xA7D7, 3, -1, 2}, {0xA7F6, 1, -1, 1},
    {0xAB53, 1, -928, 1}, {0xAB70, 80, -38864, 1}, {0xFF41, 26, -32, 1}, {0x10428, 40, -40, 1}, {0x104D8, 36, -40, 1},
    {0x10597, 11, -39, 1}, {0x105A3, 15, -39, 1}, {0x105B3, 7, -39, 1}, {0x105BB, 2, -39, 1}, {0x10CC0, 51, -64, 1},
    {0x10D70, 22, -32, 1}, {0x118C0, 32, -32, 1}, {0x16E60, 32, -32, 1}, {0x1E922, 34, -34, 1},
};

/* First, how many, what's added, the step between them */
static const int32_t uni_lower[][4] = {
    {0xC0, 23, 32, 1}, {0xD8, 7, 32, 1}, {0x100, 24, 1, 2}, {0x130, 1, -199, 1}, {0x132, 3, 1, 2}, {0x139, 8, 1, 2},
    {0x14A, 23, 1, 2}, {0x178, 1, -121, 1}, {0x179, 3, 1, 2}, {0x181, 1, 210, 1}, {0x182, 2, 1, 2},
    {0x186, 1, 206, 1}, {0x187, 1, 1, 1}, {0x189, 2, 205, 1}, {0x18B, 1, 1, 1}, {0x18E, 1, 79, 1}, {0x18F, 1, 202, 1},
    {0x190, 1, 203, 1}, {0x191, 1, 1, 1}, {0x193, 1, 205, 1}, {0x194, 1, 207, 1}, {0x196, 1, 211, 1},
    {0x197, 1, 209, 1}, {0x198, 1, 1, 1}, {0x19C, 1, 211, 1}, {0x19D, 1, 213, 1}, {0x19F, 1, 214, 1},
    {0x1A0, 3, 1, 2}, {0x1A6, 1, 218, 1}, {0x1A7, 1, 1, 1}, {0x1A9, 1, 218, 1}, {0x1AC, 1, 1, 1}, {0x1AE, 1, 218, 1},
    {0x1AF, 1, 1, 1}, {0x1B1, 2, 217, 1}, {0x1B3, 2, 1, 2}, {0x1B7, 1, 219, 1}, {0x1B8, 1, 1, 1}, {0x1BC, 1, 1, 1},
    {0x1C4, 1, 2, 1}, {0x1C5, 1, 1, 1}, {0x1C7, 1, 2, 1}, {0x1C8, 1, 1, 1}, {0x1CA, 1, 2, 1}, {0x1CB, 9, 1, 2},
    {0x1DE, 9, 1, 2}, {0x1F1, 1, 2, 1}, {0x1F2, 2, 1, 2}, {0x1F6, 1, -97, 1}, {0x1F7, 1, -56, 1}, {0x1F8, 20, 1, 2},
    {0x220, 1, -130, 1}, {0x222, 9, 1, 2}, {0x23A, 1, 10795, 1}, {0x23B, 1, 1, 1}, {0x23D, 1, -163, 1},
    {0x23E, 1, 10792, 1}, {0x241, 1, 1, 1}, {0x243, 1, -195, 1}, {0x244, 1, 69, 1}, {0x245, 1, 71, 1},
    {0x246, 5, 1, 2}, {0x370, 2, 1, 2}, {0x376, 1, 1, 1}, {0x37F, 1, 116, 1}, {0x386, 1, 38, 1}, {0x388, 3, 37, 1},
    {0x38C, 1, 64, 1}, {0x38E, 2, 63, 1}, {0x391, 17, 32, 1}, {0x3A3, 9, 32, 1}, {0x3CF, 1, 8, 1}, {0x3D8, 12, 1, 2},
    {0x3F4, 1, -60, 1}, {0x3F7, 1, 1, 1}, {0x3F9, 1, -7, 1}, {0x3FA, 1, 1, 1}, {0x3FD, 3, -130, 1},
    {0x400, 16, 80, 1}, {0x410, 32, 32, 1}, {0x460, 17, 1, 2}, {0x48A, 27, 1, 2}, {0x4C0, 1, 15, 1}, {0x4C1, 7, 1, 2},
    {0x4D0, 48, 1, 2}, {0x531, 38, 48, 1}, {0x10A0, 38, 7264, 1}, {0x10C7, 1, 7264, 1}, {0x10CD, 1, 7264, 1},
    {0x13A0, 80, 38864, 1}, {0x13F0, 6, 8, 1}, {0x1C89, 1, 1, 1}, {0x1C90, 43, -3008, 1}, {0x1CBD, 3, -3008, 1},
    {0x1E00, 75, 1, 2}, {0x1E9E, 1, -7615, 1}, {0x1EA0, 48, 1, 2}, {0x1F08, 8, -8, 1}, {0x1F18, 6, -8, 1},
    {0x1F28, 8, -8, 1}, {0x1F38, 8, -8, 1}, {0x1F48, 6, -8, 1}, {0x1F59, 4, -8, 2}, {0x1F68, 8, -8, 1},
    {0x1F88, 8, -8, 1}, {0x1F98, 8, -8, 1}, {0x1FA8, 8, -8, 1}, {0x1FB8, 2, -8, 1}, {0x1FBA, 2, -74, 1},
    {0x1FBC, 1, -9, 1}, {0x1FC8, 4, -86, 1}, {0x1FCC, 1, -9, 1}, {0x1FD8, 2, -8, 1}, {0x1FDA, 2, -100, 1},
    {0x1FE8, 2, -8, 1}, {0x1FEA, 2, -112, 1}, {0x1FEC, 1, -7, 1}, {0x1FF8, 2, -128, 1}, {0x1FFA, 2, -126, 1},
    {0x1FFC, 1, -9, 1}, {0x2126, 1, -7517, 1}, {0x212A, 1, -8383, 1}, {0x212B, 1, -8262, 1}, {0x2132, 1, 28, 1},
    {0x2160, 16, 16, 1}, {0x2183, 1, 1, 1}, {0x24B6, 26, 26, 1}, {0x2C00, 48, 48, 1}, {0x2C60, 1, 1, 1},
    {0x2C62, 1, -10743, 1}, {0x2C63, 1, -3814, 1}, {0x2C64, 1, -10727, 1}, {0x2C67, 3, 1, 2}, {0x2C6D, 1, -10780, 1},
    {0x2C6E, 1, -10749, 1}, {0x2C6F, 1, -10783, 1}, {0x2C70, 1, -10782, 1}, {0x2C72, 1, 1, 1}, {0x2C75, 1, 1, 1},
    {0x2C7E, 2, -10815, 1}, {0x2C80, 50, 1, 2}, {0x2CEB, 2, 1, 2}, {0x2CF2, 1, 1, 1}, {0xA640, 23, 1, 2},
    {0xA680, 14, 1, 2}, {0xA722, 7, 1, 2}, {0xA732, 31, 1, 2}, {0xA779, 2, 1, 2}, {0xA77D, 1, -35332, 1},
    {0xA77E, 5, 1, 2}, {0xA78B, 1, 1, 1}, {0xA78D, 1, -42280, 1}, {0xA790, 2, 1, 2}, {0xA796, 10, 1, 2},
    {0xA7AA, 1, -42308, 1}, {0xA7AB, 1, -42319, 1}, {0xA7AC, 1, -42315, 1}, {0xA7AD, 1, -42305, 1},
    {0xA7AE, 1, -42308, 1}, {0xA7B0, 1, -42258, 1}, {0xA7B1, 1, -42282, 1}, {0xA7B2, 1, -42261, 1},
    {0xA7B3, 1, 928, 1}, {0xA7B4, 8, 1, 2}, {0xA7C4, 1, -48, 1}, {0xA7C5, 1, -42307, 1}, {0xA7C6, 1, -35384, 1},
    {0xA7C7, 2, 1, 2}, {0xA7CB, 1, -42343, 1}, {0xA7CC, 1, 1, 1}, {0xA7D0, 1, 1, 1}, {0xA7D6, 3, 1, 2},
    {0xA7DC, 1, -42561, 1}, {0xA7F5, 1, 1, 1}, {0xFF21, 26, 32, 1}, {0x10400, 40, 40, 1}, {0x104B0, 36, 40, 1},
    {0x10570, 11, 39, 1}, {0x1057C, 15, 39, 1}, {0x1058C, 7, 39, 1}, {0x10594, 2, 39, 1}, {0x10C80, 51, 64, 1},
    {0x10D50, 22, 32, 1}, {0x118A0, 32, 32, 1}, {0x16E40, 32, 32, 1}, {0x1E900, 34, 34, 1},
};

/* Characters that become several: the character, then what it becomes (0 after the last) */
static const uint32_t uni_upper_full[][4] = {
    {0xDF, 0x53, 0x53, 0x0}, {0x149, 0x2BC, 0x4E, 0x0}, {0x1F0, 0x4A, 0x30C, 0x0}, {0x390, 0x399, 0x308, 0x301},
    {0x3B0, 0x3A5, 0x308, 0x301}, {0x587, 0x535, 0x552, 0x0}, {0x1E96, 0x48, 0x331, 0x0}, {0x1E97, 0x54, 0x308, 0x0},
    {0x1E98, 0x57, 0x30A, 0x0}, {0x1E99, 0x59, 0x30A, 0x0}, {0x1E9A, 0x41, 0x2BE, 0x0}, {0x1F50, 0x3A5, 0x313, 0x0},
    {0x1F52, 0x3A5, 0x313, 0x300}, {0x1F54, 0x3A5, 0x313, 0x301}, {0x1F56, 0x3A5, 0x313, 0x342},
    {0x1F80, 0x1F08, 0x399, 0x0}, {0x1F81, 0x1F09, 0x399, 0x0}, {0x1F82, 0x1F0A, 0x399, 0x0},
    {0x1F83, 0x1F0B, 0x399, 0x0}, {0x1F84, 0x1F0C, 0x399, 0x0}, {0x1F85, 0x1F0D, 0x399, 0x0},
    {0x1F86, 0x1F0E, 0x399, 0x0}, {0x1F87, 0x1F0F, 0x399, 0x0}, {0x1F88, 0x1F08, 0x399, 0x0},
    {0x1F89, 0x1F09, 0x399, 0x0}, {0x1F8A, 0x1F0A, 0x399, 0x0}, {0x1F8B, 0x1F0B, 0x399, 0x0},
    {0x1F8C, 0x1F0C, 0x399, 0x0}, {0x1F8D, 0x1F0D, 0x399, 0x0}, {0x1F8E, 0x1F0E, 0x399, 0x0},
    {0x1F8F, 0x1F0F, 0x399, 0x0}, {0x1F90, 0x1F28, 0x399, 0x0}, {0x1F91, 0x1F29, 0x399, 0x0},
    {0x1F92, 0x1F2A, 0x399, 0x0}, {0x1F93, 0x1F2B, 0x399, 0x0}, {0x1F94, 0x1F2C, 0x399, 0x0},
    {0x1F95, 0x1F2D, 0x399, 0x0}, {0x1F96, 0x1F2E, 0x399, 0x0}, {0x1F97, 0x1F2F, 0x399, 0x0},
    {0x1F98, 0x1F28, 0x399, 0x0}, {0x1F99, 0x1F29, 0x399, 0x0}, {0x1F9A, 0x1F2A, 0x399, 0x0},
    {0x1F9B, 0x1F2B, 0x399, 0x0}, {0x1F9C, 0x1F2C, 0x399, 0x0}, {0x1F9D, 0x1F2D, 0x399, 0x0},
    {0x1F9E, 0x1F2E, 0x399, 0x0}, {0x1F9F, 0x1F2F, 0x399, 0x0}, {0x1FA0, 0x1F68, 0x399, 0x0},
    {0x1FA1, 0x1F69, 0x399, 0x0}, {0x1FA2, 0x1F6A, 0x399, 0x0}, {0x1FA3, 0x1F6B, 0x399, 0x0},
    {0x1FA4, 0x1F6C, 0x399, 0x0}, {0x1FA5, 0x1F6D, 0x399, 0x0}, {0x1FA6, 0x1F6E, 0x399, 0x0},
    {0x1FA7, 0x1F6F, 0x399, 0x0}, {0x1FA8, 0x1F68, 0x399, 0x0}, {0x1FA9, 0x1F69, 0x399, 0x0},
    {0x1FAA, 0x1F6A, 0x399, 0x0}, {0x1FAB, 0x1F6B, 0x399, 0x0}, {0x1FAC, 0x1F6C, 0x399, 0x0},
    {0x1FAD, 0x1F6D, 0x399, 0x0}, {0x1FAE, 0x1F6E, 0x399, 0x0}, {0x1FAF, 0x1F6F, 0x399, 0x0},
    {0x1FB2, 0x1FBA, 0x399, 0x0}, {0x1FB3, 0x391, 0x399, 0x0}, {0x1FB4, 0x386, 0x399, 0x0},
    {0x1FB6, 0x391, 0x342, 0x0}, {0x1FB7, 0x391, 0x342, 0x399}, {0x1FBC, 0x391, 0x399, 0x0},
    {0x1FC2, 0x1FCA, 0x399, 0x0}, {0x1FC3, 0x397, 0x399, 0x0}, {0x1FC4, 0x389, 0x399, 0x0},
    {0x1FC6, 0x397, 0x342, 0x0}, {0x1FC7, 0x397, 0x342, 0x399}, {0x1FCC, 0x397, 0x399, 0x0},
    {0x1FD2, 0x399, 0x308, 0x300}, {0x1FD3, 0x399, 0x308, 0x301}, {0x1FD6, 0x399, 0x342, 0x0},
    {0x1FD7, 0x399, 0x308, 0x342}, {0x1FE2, 0x3A5, 0x308, 0x300}, {0x1FE3, 0x3A5, 0x308, 0x301},
    {0x1FE4, 0x3A1, 0x313, 0x0}, {0x1FE6, 0x3A5, 0x342, 0x0}, {0x1FE7, 0x3A5, 0x308, 0x342},
    {0x1FF2, 0x1FFA, 0x399, 0x0}, {0x1FF3, 0x3A9, 0x399, 0x0}, {0x1FF4, 0x38F, 0x399, 0x0},
    {0x1FF6, 0x3A9, 0x342, 0x0}, {0x1FF7, 0x3A9, 0x342, 0x399}, {0x1FFC, 0x3A9, 0x399, 0x0},
    {0xFB00, 0x46, 0x46, 0x0}, {0xFB01, 0x46, 0x49, 0x0}, {0xFB02, 0x46, 0x4C, 0x0}, {0xFB03, 0x46, 0x46, 0x49},
    {0xFB04, 0x46, 0x46, 0x4C}, {0xFB05, 0x53, 0x54, 0x0}, {0xFB06, 0x53, 0x54, 0x0}, {0xFB13, 0x544, 0x546, 0x0},
    {0xFB14, 0x544, 0x535, 0x0}, {0xFB15, 0x544, 0x53B, 0x0}, {0xFB16, 0x54E, 0x546, 0x0},
    {0xFB17, 0x544, 0x53D, 0x0},
};

/* Characters that become several: the character, then what it becomes (0 after the last) */
static const uint32_t uni_lower_full[][4] = {
    {0x130, 0x69, 0x307, 0x0},
};

/* ---- End of the Unicode tables ---- */

/* What a character is (UNI_LETTER, ...): ASCII here, the rest from uni_props */
static int uni_props_of(uint32_t c) {
    if (c < 0x80) {
        if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')) return UNI_LETTER | UNI_CASED | UNI_WORD;
        if (c >= '0' && c <= '9') return UNI_DIGIT | UNI_WORD;
        if (c == ' ' || (c >= 0x09 && c <= 0x0D) || (c >= 0x1C && c <= 0x1F)) return UNI_SPACE;
        return 0;
    }
    size_t lo = 0, hi = sizeof uni_props / sizeof uni_props[0];
    while (lo < hi) {
        size_t mid = (lo + hi) / 2;
        if (c < uni_props[mid][0]) hi = mid;
        else if (c > uni_props[mid][1]) lo = mid + 1;
        else return (int)uni_props[mid][2];
    }
    return 0;
}

/* A character's simple upper or lower case, from a table of runs (uni_upper or uni_lower) */
static uint32_t uni_map(const int32_t (*runs)[4], size_t n, uint32_t c) {
    size_t lo = 0, hi = n;
    while (lo < hi) {
        size_t mid = (lo + hi) / 2;
        if ((int64_t)c < runs[mid][0]) hi = mid; else lo = mid + 1;
    }
    if (lo == 0) return c;
    const int32_t* run = runs[lo - 1];
    int64_t offset = (int64_t)c - run[0];
    if (offset % run[3] == 0 && offset / run[3] < run[1]) return (uint32_t)((int64_t)c + run[2]);
    return c;
}

static uint32_t upper(uint32_t c) {
    if (c < 0x80) return c >= 'a' && c <= 'z' ? c - 32 : c;
    return uni_map(uni_upper, sizeof uni_upper / sizeof uni_upper[0], c);
}

static uint32_t lower(uint32_t c) {
    if (c < 0x80) return c >= 'A' && c <= 'Z' ? c + 32 : c;
    return uni_map(uni_lower, sizeof uni_lower / sizeof uni_lower[0], c);
}

/* What a character becomes if it's one that becomes several (ß → SS), or NULL */
static const uint32_t* uni_full(const uint32_t (*table)[4], size_t n, uint32_t c) {
    size_t lo = 0, hi = n;
    while (lo < hi) {
        size_t mid = (lo + hi) / 2;
        if (c < table[mid][0]) hi = mid;
        else if (c > table[mid][0]) lo = mid + 1;
        else return table[mid];
    }
    return NULL;
}

static void add_full(ZynBuilder* sb, const uint32_t* full) {
    for (int i = 1; i < 4 && full[i] != 0; i++) zyn_sb_add(sb, zyn_str_char(full[i]));
}

/* Upper case as Java's toUpperCase(Locale.ROOT) does it: ß becomes SS */
ZynString* zs_string_uppercase__(ZynString* s, int line) {
    (void)line;
    ZynBuilder sb;
    zyn_sb_init(&sb);
    int64_t pos = 0;
    while (pos < s->len) {
        uint32_t c = zyn_utf8_next(s, &pos);
        const uint32_t* full = c < 0x80 ? NULL : uni_full(uni_upper_full, sizeof uni_upper_full / sizeof uni_upper_full[0], c);
        if (full != NULL) add_full(&sb, full); else zyn_sb_add(&sb, zyn_str_char(upper(c)));
    }
    return zyn_sb_done(&sb);
}

/* Σ at the end of a word is ς: a cased letter comes before it in the word, and none after it */
static bool final_sigma(const uint32_t* cs, int64_t n, int64_t i) {
    bool cased_before = false;
    for (int64_t j = i - 1; j >= 0 && (uni_props_of(cs[j]) & UNI_WORD); j--) {
        if (uni_props_of(cs[j]) & UNI_CASED) { cased_before = true; break; }
    }
    if (!cased_before) return false;
    for (int64_t j = i + 1; j < n && (uni_props_of(cs[j]) & UNI_WORD); j++) {
        if (uni_props_of(cs[j]) & UNI_CASED) return false;
    }
    return true;
}

/* Lower case as Java's toLowerCase(Locale.ROOT) does it, with the final sigma (ΟΔΟΣ → οδος) */
ZynString* zs_string_lowercase__(ZynString* s, int line) {
    int64_t n = 0, pos = 0;
    uint32_t* cs = malloc(sizeof(uint32_t) * (size_t)(s->len + 1));
    if (cs == NULL) zyn_error("Runtime error", "out of memory", line);
    while (pos < s->len) cs[n++] = zyn_utf8_next(s, &pos);
    ZynBuilder sb;
    zyn_sb_init(&sb);
    for (int64_t i = 0; i < n; i++) {
        uint32_t c = cs[i];
        const uint32_t* full = c < 0x80 ? NULL : uni_full(uni_lower_full, sizeof uni_lower_full / sizeof uni_lower_full[0], c);
        if (c == 0x3A3 && final_sigma(cs, n, i)) zyn_sb_add(&sb, zyn_str_char(0x3C2));
        else if (full != NULL) add_full(&sb, full);
        else zyn_sb_add(&sb, zyn_str_char(lower(c)));
    }
    free(cs);
    return zyn_sb_done(&sb);
}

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

bool zs_char_isDigit__(uint32_t c, int line) { (void)line; return (uni_props_of(c) & UNI_DIGIT) != 0; }
bool zs_char_isLetter__(uint32_t c, int line) { (void)line; return (uni_props_of(c) & UNI_LETTER) != 0; }
bool zs_char_isWhitespace__(uint32_t c, int line) { (void)line; return (uni_props_of(c) & UNI_SPACE) != 0; }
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
static void merge_pairs(ZynVal* a, ZynVal* tmp, int64_t n, SortOrder order) {
    if (n < 2) return;
    int64_t mid = n / 2;
    merge_pairs(a, tmp, mid, order);
    merge_pairs(a + mid, tmp, n - mid, order);
    int64_t i = 0, j = mid, k = 0;
    while (i < mid && j < n) {
        ZynVal ka = ((ZynList*)a[i].p)->items[0];
        ZynVal kb = ((ZynList*)a[j].p)->items[0];
        tmp[k++] = cmp(kb, ka, order) < 0 ? a[j++] : a[i++];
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
    merge_pairs(pairs, tmp, l->len, (SortOrder){line, descending});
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

ZynVal zs_fn___bytesMask__vv(ZynVal bytes, ZynVal key, int line) {
    (void)line;
    ZynString* from = bytes.p;
    ZynString* k = key.p;
    ZynString* out = bytes_new(from->len);
    for (int64_t i = 0; i < from->len; i++) out->data[i] = (char)(from->data[i] ^ (k->len == 0 ? 0 : k->data[i % k->len]));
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

/* How many of the bytes at [p] (n left), which aren't a valid sequence, become one U+FFFD: a character's start that's cut
   short counts as one, as on the JVM */
static int utf8_bad_length(const uint8_t* p, int64_t n) {
    uint8_t c = p[0];
    int len = c >= 0xC2 && c <= 0xDF ? 2 : c >= 0xE0 && c <= 0xEF ? 3 : c >= 0xF0 && c <= 0xF4 ? 4 : 1;
    if (len < 3 || n < 2 || (p[1] & 0xC0) != 0x80) return 1;
    if ((c == 0xE0 && p[1] < 0xA0) || (c == 0xF0 && p[1] < 0x90) || (c == 0xF4 && p[1] > 0x8F)) return 1;
    int i = 2;
    while (i < len && i < n && (p[i] & 0xC0) == 0x80) i++;
    return i;
}

/* How many of the [len] bytes at [data] are valid UTF-8 text, from the start */
static int64_t utf8_valid_until(const char* data, int64_t len) {
    const uint8_t* p = (const uint8_t*)data;
    int64_t i = 0;
    while (i < len) {
        uint64_t eight;
        if (i + 8 <= len && (memcpy(&eight, p + i, 8), (eight & 0x8080808080808080ULL) == 0)) {
            i += 8;
            continue;
        }
        int n = utf8_valid_at(p + i, len - i);
        if (n == 0) return i;
        i += n;
    }
    return len;
}

/* The bytes as UTF-8 text. A byte that isn't part of valid UTF-8 becomes U+FFFD, like the JVM does */
ZynString* zyn_outside_text(const char* data, int64_t len) {
    int64_t valid = utf8_valid_until(data, len);
    if (valid == len) return zyn_string(data, len);
    ZynBuilder sb;
    zyn_sb_init(&sb);
    while (len > 0) {
        zyn_sb_add_bytes(&sb, data, valid);
        if (valid < len) {
            zyn_sb_add_bytes(&sb, "\xEF\xBF\xBD", 3);
            valid += utf8_bad_length((const uint8_t*)data + valid, len - valid);
        }
        data += valid;
        len -= valid;
        valid = utf8_valid_until(data, len);
    }
    return zyn_sb_done(&sb);
}

ZynString* zyn_checked_text(ZynString* text) {
    return utf8_valid_until(text->data, text->len) == text->len ? text : zyn_outside_text(text->data, text->len);
}

ZynString* zs_fn___bytesToString__v(ZynVal bytes, int line) {
    (void)line;
    ZynString* b = bytes.p;
    return zyn_outside_text(b->data, b->len);
}

ZynVal zs_fn___bytesToList__v(ZynVal bytes, int line) {
    (void)line;
    ZynString* b = bytes.p;
    ZynList* l = zyn_list_new(b->len);
    for (int64_t i = 0; i < b->len; i++) zyn_list_push(l, zyn_v_int((uint8_t)b->data[i]));
    return zyn_v_list(l);
}

/* ---- Regexes: only zyn run has them built in (see lib/std/regex.zyn) ---- */

ZynVal zs_fn___hostRegex__sbb(ZynString* pattern, bool ignore_case, bool multiline, int line) {
    (void)pattern; (void)ignore_case; (void)multiline; (void)line;
    return ZYN_NULLV;
}

ZynVal zs_fn___hostRegexFind__sbbsib(ZynString* pattern, bool ignore_case, bool multiline, ZynString* text, int64_t start, bool whole, int line) {
    (void)pattern; (void)ignore_case; (void)multiline; (void)text; (void)start; (void)whole; (void)line;
    return ZYN_NULLV;
}
