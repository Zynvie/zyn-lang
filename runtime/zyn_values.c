/* Values of any type: lists, maps, ranges, printing, equality and loops. Mirrors zyn.runtime.Zyn (JVM). */
#include "zyn.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>

/* ---- UTF-8 helpers: Zyn indexes strings by character, not by byte ---- */

/** The number of characters (code points) in a string, counted once. */
int64_t zyn_str_length(ZynString* s) {
    if (s->chars >= 0) return s->chars;
    int64_t n = 0;
    for (int64_t i = 0; i < s->len; i++) {
        if (((unsigned char)s->data[i] & 0xC0) != 0x80) n++;
    }
    s->chars = n; /* threads may both count it: they get the same */
    return n;
}

/** Decodes one character at byte [*pos] and moves [*pos] past it. */
uint32_t zyn_utf8_next(ZynString* s, int64_t* pos) {
    unsigned char c = (unsigned char)s->data[*pos];
    uint32_t cp;
    int extra;
    if (c < 0x80) { cp = c; extra = 0; }
    else if ((c & 0xE0) == 0xC0) { cp = c & 0x1F; extra = 1; }
    else if ((c & 0xF0) == 0xE0) { cp = c & 0x0F; extra = 2; }
    else { cp = c & 0x07; extra = 3; }
    (*pos)++;
    for (int i = 0; i < extra && *pos < s->len; i++) {
        cp = (cp << 6) | ((unsigned char)s->data[*pos] & 0x3F);
        (*pos)++;
    }
    return cp;
}

/**
 * The byte offset of character number [index]. Quick for ASCII strings (character = byte), and near the last
 * lookup: it starts from there, going forward or back (a lexer's substring(start, here) looks back a little).
 */
int64_t zyn_utf8_offset(ZynString* s, int64_t index) {
    if (zyn_str_length(s) == s->len) return index < s->len ? index : s->len;
    int64_t i = 0, pos = 0;
    uint64_t seen = __atomic_load_n(&s->seen, __ATOMIC_RELAXED);
    int64_t seen_index = (int64_t)(seen >> 32), seen_pos = (int64_t)(seen & 0xFFFFFFFF);
    if (seen_index <= index) {
        i = seen_index;
        pos = seen_pos;
    } else if (seen_index - index < index) {
        /* Back from the last lookup: a character starts at each byte that isn't 10xxxxxx */
        i = seen_index;
        pos = seen_pos;
        while (i > index && pos > 0) {
            pos--;
            while (pos > 0 && ((unsigned char)s->data[pos] & 0xC0) == 0x80) pos--;
            i--;
        }
    }
    for (; i < index && pos < s->len; i++) zyn_utf8_next(s, &pos);
    if (i <= 0xFFFFFFFF && pos <= 0xFFFFFFFF) __atomic_store_n(&s->seen, (uint64_t)i << 32 | (uint64_t)pos, __ATOMIC_RELAXED);
    return pos;
}

/* ---- Creating ---- */

ZynList* zyn_list_new(int64_t cap) {
    ZynList* l = zyn_alloc(sizeof(ZynList));
    l->cap = cap;
    if (cap > 0) l->items = zyn_alloc(sizeof(ZynVal) * (size_t)cap);
    return l;
}

void zyn_list_push(ZynList* l, ZynVal v) {
    if (l->len == l->cap) {
        int64_t cap = l->cap < 4 ? 4 : l->cap * 2;
        ZynVal* bigger = zyn_alloc(sizeof(ZynVal) * (size_t)cap);
        if (l->len > 0) memcpy(bigger, l->items, sizeof(ZynVal) * (size_t)l->len);
        if (!l->shared) zyn_free(l->items);
        l->cap = cap;
        l->items = bigger;
        l->shared = false;
    }
    l->items[l->len++] = v;
}

void zyn_list_own(ZynList* l) {
    if (!l->shared) return;
    ZynVal* own = l->cap > 0 ? zyn_alloc(sizeof(ZynVal) * (size_t)l->cap) : NULL;
    if (l->len > 0) memcpy(own, l->items, sizeof(ZynVal) * (size_t)l->len);
    l->items = own;
    l->shared = false;
}

ZynVal zyn_list_lit(int64_t n, ZynVal* items) {
    ZynList* l = zyn_list_new(n);
    if (n > 0) memcpy(l->items, items, sizeof(ZynVal) * (size_t)n);
    l->len = n;
    return zyn_v_list(l);
}

ZynVal zyn_list_texts(int64_t n, const ZynText* table) {
    ZynList* l = zyn_list_new(n);
    for (int64_t i = 0; i < n; i++) l->items[l->len++] = zyn_v_str(zyn_string(table[i].bytes, table[i].len));
    return zyn_v_list(l);
}

static uint64_t hash_val(ZynVal v);
static bool key_eq(ZynVal a, ZynVal b);

/* Maps with more entries than this have an index */
#define SMALL_MAP 8

/** The hash as an entry keeps it: 32 bits, with every bit of [hash_val]'s in them. */
static inline uint32_t entry_hash(ZynVal key) {
    uint64_t h = hash_val(key);
    return (uint32_t)(h ^ (h >> 32));
}

static ZynMap* map_new(void) { return zyn_alloc(sizeof(ZynMap)); }

/** Makes the hash index again from the entries. */
static void map_index(ZynMap* m) {
    int64_t cap = m->index_cap < 32 ? 32 : m->index_cap;
    while (cap < m->len * 2 + 2) cap *= 2;
    if (m->index == NULL || cap != m->index_cap) {
        zyn_free(m->index);
        m->index = zyn_alloc_atomic(sizeof(int32_t) * (size_t)cap);
        m->index_cap = cap;
    }
    memset(m->index, 0xFF, sizeof(int32_t) * (size_t)cap); /* every one -1 */
    uint32_t mask = (uint32_t)(cap - 1);
    for (int64_t e = 0; e < m->len; e++) {
        uint32_t h = m->entries[e].hash & mask;
        while (m->index[h] != -1) h = (h + 1) & mask;
        m->index[h] = (int32_t)e;
    }
}

/** Drops the removed entries for good, keeping the order of the rest. */
static void map_compact(ZynMap* m) {
    int64_t w = 0;
    for (int64_t r = 0; r < m->len; r++) {
        if (!m->entries[r].removed) m->entries[w++] = m->entries[r];
    }
    /* Nothing left behind for the collector to keep alive */
    memset(m->entries + w, 0, sizeof(ZynEntry) * (size_t)(m->len - w));
    m->len = w;
    if (m->index != NULL) map_index(m);
}

/** The entry for [key], whose entry_hash is [hash], or -1. */
static int64_t map_find_hashed(ZynMap* m, ZynVal key, uint32_t hash) {
    if (m->index == NULL) {
        for (int64_t i = 0; i < m->len; i++) {
            ZynEntry* e = &m->entries[i];
            if (e->hash == hash && !e->removed && key_eq(e->key, key)) return i;
        }
        return -1;
    }
    uint32_t mask = (uint32_t)(m->index_cap - 1);
    uint32_t h = hash & mask;
    while (m->index[h] != -1) {
        ZynEntry* e = &m->entries[m->index[h]];
        if (e->hash == hash && !e->removed && key_eq(e->key, key)) return m->index[h];
        h = (h + 1) & mask;
    }
    return -1;
}

static int64_t map_find(ZynMap* m, ZynVal key) { return m->count == 0 ? -1 : map_find_hashed(m, key, entry_hash(key)); }

/** Adds an entry for a key that isn't there yet. */
static void map_add(ZynMap* m, ZynVal key, uint32_t hash, ZynVal value) {
    /* Full: room comes from the entries that were removed, if there are many, or else from a bigger array */
    if (m->len == m->cap && m->count < m->len - m->len / 4) map_compact(m);
    if (m->len == m->cap) {
        if (m->cap >= INT32_MAX / 2) zyn_error("Runtime error", "a map can't have this many entries", 0);
        m->cap = m->cap == 0 ? 4 : m->cap * 2;
        ZynEntry* bigger = zyn_alloc(sizeof(ZynEntry) * (size_t)m->cap);
        if (m->len > 0) memcpy(bigger, m->entries, sizeof(ZynEntry) * (size_t)m->len);
        zyn_free(m->entries);
        m->entries = bigger;
    }
    m->entries[m->len] = (ZynEntry){key, value, hash, false};
    m->len++;
    m->count++;
    if (m->index == NULL) {
        if (m->len > SMALL_MAP) map_index(m);
    } else if (m->len * 2 + 2 > m->index_cap) {
        map_index(m);
    } else {
        uint32_t mask = (uint32_t)(m->index_cap - 1);
        uint32_t h = hash & mask;
        while (m->index[h] != -1) h = (h + 1) & mask;
        m->index[h] = (int32_t)(m->len - 1);
    }
}

static void map_put(ZynMap* m, ZynVal key, ZynVal value) {
    uint32_t hash = entry_hash(key);
    int64_t found = map_find_hashed(m, key, hash);
    if (found >= 0) m->entries[found].value = value;
    else map_add(m, key, hash, value);
}

/** Removes the entry at [i]: it stays where it is, marked, until there are more removed entries than others. */
static void map_drop(ZynMap* m, int64_t i) {
    m->entries[i] = (ZynEntry){ZYN_NULLV, ZYN_NULLV, 0, true};
    m->count--;
    if (m->len > SMALL_MAP ? m->count < m->len / 2 : m->count == 0) map_compact(m);
}

ZynVal zyn_map_new_value(void) { return zyn_v_map(map_new()); }

ZynVal zyn_map_lit(int64_t n, ZynVal* kv) {
    ZynMap* m = map_new();
    for (int64_t i = 0; i < n; i++) map_put(m, kv[2 * i], kv[2 * i + 1]);
    return zyn_v_map(m);
}

ZynVal zyn_map_remove(ZynVal map, ZynVal key) {
    ZynMap* m = map.p;
    int64_t found = map_find(m, key);
    if (found < 0) return ZYN_NULLV;
    ZynVal old = m->entries[found].value;
    map_drop(m, found);
    return old;
}

void zyn_map_clear(ZynVal map) {
    ZynMap* m = map.p;
    memset(m, 0, sizeof *m);
}

/* ---- Sets ---- */

ZynVal zyn_set_new(void) { return zyn_v_set(map_new()); }

/** Adds [item]: false if it was already there. */
bool zyn_set_add(ZynVal set, ZynVal item) {
    ZynMap* m = set.p;
    uint32_t hash = entry_hash(item);
    if (map_find_hashed(m, item, hash) >= 0) return false;
    map_add(m, item, hash, zyn_v_bool(true));
    return true;
}

bool zyn_map_has(ZynVal map, ZynVal key) { return map_find(map.p, key) >= 0; }

bool zyn_set_has(ZynVal set, ZynVal item) { return map_find(set.p, item) >= 0; }

/** Removes [item]: false if it wasn't there. */
bool zyn_set_remove(ZynVal set, ZynVal item) {
    ZynMap* m = set.p;
    int64_t found = map_find(m, item);
    if (found < 0) return false;
    map_drop(m, found);
    return true;
}

ZynVal zyn_map_copy(ZynVal map) {
    ZynMap* src = map.p;
    ZynMap* m = map_new();
    if (src->count == 0) return zyn_v_map(m);
    m->cap = src->count;
    m->entries = zyn_alloc(sizeof(ZynEntry) * (size_t)m->cap);
    for (int64_t i = 0; i < src->len; i++) {
        if (!src->entries[i].removed) m->entries[m->len++] = src->entries[i];
    }
    m->count = m->len;
    if (m->len > SMALL_MAP) map_index(m);
    return zyn_v_map(m);
}

ZynVal zyn_range(int64_t start, int64_t end, bool inclusive, int line) {
    ZynRange* r = zyn_alloc_atomic(sizeof(ZynRange));
    r->first = start;
    r->last = inclusive ? end : zyn_sub(end, 1, line);
    r->step = 1;
    return zyn_v_range(r);
}

ZynVal zyn_closure(ZynVal (*call)(ZynFn*, ZynVal*), const char* name, int64_t ncaps, ZynVal* caps) {
    ZynFn* f = zyn_alloc(sizeof(ZynFn));
    f->call = call;
    f->name = name;
    f->ncaps = ncaps;
    f->caps = ncaps > 0 ? zyn_alloc(sizeof(ZynVal) * (size_t)ncaps) : NULL;
    if (ncaps > 0) memcpy(f->caps, caps, sizeof(ZynVal) * (size_t)ncaps);
    ZynVal v = {.tag = ZYN_FN};
    v.p = f;
    return v;
}

ZynVal zyn_record(const ZynShape* shape, ZynVal* values) {
    ZynRecord* r = zyn_alloc(sizeof(ZynRecord) + sizeof(ZynVal) * (size_t)shape->nfields);
    r->shape = shape;
    if (shape->nfields > 0) memcpy(r->values, values, sizeof(ZynVal) * (size_t)shape->nfields);
    ZynVal v = {.tag = ZYN_RECORD};
    v.p = r;
    return v;
}

ZynVal zyn_object(const ZynClass* klass) {
    ZynObject* o = zyn_alloc(sizeof(ZynObject) + sizeof(ZynVal) * (size_t)klass->nfields);
    o->klass = klass;
    for (int64_t i = 0; i < klass->nfields; i++) o->fields[i] = ZYN_NULLV;
    ZynVal v = {.tag = ZYN_OBJECT};
    v.p = o;
    return v;
}

ZynVal zyn_method(ZynVal self, int64_t slot, ZynVal* args, int line) {
    ZynMethod m = ((ZynObject*)self.p)->klass->vtable[slot];
    if (line != 0 && zyn_top != NULL) zyn_top->line = line;
    zyn_enter(line);
    ZynVal result = m(self, args);
    zyn_depth--;
    return result;
}

ZynVal zyn_invoke(ZynMethod m, ZynVal self, ZynVal* args, int line) {
    if (line != 0 && zyn_top != NULL) zyn_top->line = line;
    zyn_enter(line);
    ZynVal result = m(self, args);
    zyn_depth--;
    return result;
}

bool zyn_has_shape(ZynVal v, const ZynShape* shape) {
    return v.tag == ZYN_RECORD && ((ZynRecord*)v.p)->shape == shape;
}

bool zyn_is_type(ZynVal v, const char* type, bool nullable) {
    if (v.tag == ZYN_NULL) return nullable;
    if (strcmp(type, "Any") == 0) return true;
    switch (v.tag) {
        case ZYN_INT: return strcmp(type, "Int") == 0;
        case ZYN_FLOAT: return strcmp(type, "Float") == 0;
        case ZYN_BOOL: return strcmp(type, "Bool") == 0;
        case ZYN_CHAR: return strcmp(type, "Char") == 0;
        case ZYN_STRING: return strcmp(type, "String") == 0;
        case ZYN_UNIT: return strcmp(type, "Unit") == 0;
        case ZYN_LIST: return strcmp(type, "List") == 0 || strcmp(type, "MutableList") == 0;
        case ZYN_MAP: return strcmp(type, "Map") == 0 || strcmp(type, "MutableMap") == 0;
        case ZYN_SET: return strcmp(type, "Set") == 0 || strcmp(type, "MutableSet") == 0;
        case ZYN_BYTES: return strcmp(type, "Bytes") == 0;
        case ZYN_RANGE: return strcmp(type, "Range") == 0;
        case ZYN_RECORD: return strcmp(((ZynRecord*)v.p)->shape->type_name, type) == 0;
        case ZYN_OBJECT: {
            const ZynClass* k = ((ZynObject*)v.p)->klass;
            if (strcmp(k->name, type) == 0) return true;
            for (int64_t i = 0; i < k->nsupers; i++) if (strcmp(k->supers[i], type) == 0) return true;
            return false;
        }
        default: return false;
    }
}

bool zyn_in_range(ZynVal v, ZynVal start, ZynVal end, bool inclusive, int line) {
    bool numbers = (v.tag == ZYN_INT || v.tag == ZYN_FLOAT) && (start.tag == ZYN_INT || start.tag == ZYN_FLOAT);
    bool chars = v.tag == ZYN_CHAR && start.tag == ZYN_CHAR;
    if (!numbers && !chars) return false;
    if (zyn_compare(v, start, line) < 0) return false;
    int c = zyn_compare(v, end, line);
    return inclusive ? c <= 0 : c < 0;
}

ZynVal zyn_call(ZynVal f, ZynVal* args, int line) {
    if (line != 0 && zyn_top != NULL) zyn_top->line = line;
    zyn_enter(line);
    ZynFn* fn = f.p;
    ZynVal result = fn->call(fn, args);
    zyn_depth--;
    return result;
}

ZynVal* zyn_cell(ZynVal initial) {
    ZynVal* c = zyn_alloc(sizeof(ZynVal));
    *c = initial;
    return c;
}

ZynVal zyn_concat_lists(ZynVal a, ZynVal b) {
    ZynList* x = a.p;
    ZynList* y = b.p;
    ZynList* l = zyn_list_new(x->len + y->len);
    if (x->len > 0) memcpy(l->items, x->items, sizeof(ZynVal) * (size_t)x->len);
    if (y->len > 0) memcpy(l->items + x->len, y->items, sizeof(ZynVal) * (size_t)y->len);
    l->len = x->len + y->len;
    return zyn_v_list(l);
}

/* ---- Indexing ---- */

static void check_index(ZynList* l, int64_t index, int line) {
    if (index < 0 || index >= l->len) {
        char msg[160];
        snprintf(msg, sizeof msg, "Index %lld is out of bounds for a List of size %lld", (long long)index, (long long)l->len);
        zyn_error("Runtime error", msg, line);
    }
}

ZynVal zyn_list_get(ZynVal list, int64_t index, int line) {
    ZynList* l = list.p;
    check_index(l, index, line);
    return l->items[index];
}

void zyn_list_set(ZynVal list, int64_t index, ZynVal value, int line) {
    ZynList* l = list.p;
    check_index(l, index, line);
    zyn_list_own(l);
    l->items[index] = value;
}

uint32_t zyn_char_at(ZynString* s, int64_t index, int line) {
    int64_t length = zyn_str_length(s);
    if (index < 0 || index >= length) {
        char msg[160];
        snprintf(msg, sizeof msg, "Index %lld is out of bounds for a String of length %lld", (long long)index, (long long)length);
        zyn_error("Runtime error", msg, line);
    }
    int64_t pos = zyn_utf8_offset(s, index);
    return zyn_utf8_next(s, &pos);
}

ZynVal zyn_map_get(ZynVal map, ZynVal key) {
    ZynMap* m = map.p;
    int64_t found = map_find(m, key);
    return found < 0 ? ZYN_NULLV : m->entries[found].value;
}

void zyn_map_put(ZynVal map, ZynVal key, ZynVal value) { map_put(map.p, key, value); }

ZynVal zyn_map_get_existing(ZynVal map, ZynVal key, int line) {
    ZynVal v = zyn_map_get(map, key);
    if (v.tag == ZYN_NULL) {
        ZynBuilder sb;
        zyn_sb_init(&sb);
        zyn_sb_add_bytes(&sb, "Key ", 4);
        zyn_sb_add(&sb, zyn_to_str(key));
        zyn_sb_add_bytes(&sb, " is not in the map", 18);
        zyn_error("Runtime error", zyn_sb_done(&sb)->data, line);
    }
    return v;
}

/* ---- Properties ---- */

int64_t zyn_size(ZynVal c) {
    if (c.tag == ZYN_MAP || c.tag == ZYN_SET) return ((ZynMap*)c.p)->count;
    return ((ZynList*)c.p)->len;
}

ZynVal zyn_indices(ZynVal list) {
    ZynRange* r = zyn_alloc_atomic(sizeof(ZynRange));
    *r = (ZynRange){0, ((ZynList*)list.p)->len - 1, 1};
    return zyn_v_range(r);
}

ZynVal zyn_string_indices(ZynString* s) {
    ZynRange* r = zyn_alloc_atomic(sizeof(ZynRange));
    *r = (ZynRange){0, zyn_str_length(s) - 1, 1};
    return zyn_v_range(r);
}

ZynVal zyn_keys(ZynVal map) {
    ZynMap* m = map.p;
    ZynList* l = zyn_list_new(m->count);
    for (int64_t i = 0; i < m->len; i++) if (!m->entries[i].removed) zyn_list_push(l, m->entries[i].key);
    return zyn_v_list(l);
}

ZynVal zyn_values(ZynVal map) {
    ZynMap* m = map.p;
    ZynList* l = zyn_list_new(m->count);
    for (int64_t i = 0; i < m->len; i++) if (!m->entries[i].removed) zyn_list_push(l, m->entries[i].value);
    return zyn_v_list(l);
}

/* ---- Equality, hashing and comparing ---- */

/** Strict equality, used for map keys and list contents (like Java's equals: 1 and 1.0 differ). */
static bool key_eq(ZynVal a, ZynVal b) {
    if (a.tag != b.tag) return false;
    switch (a.tag) {
        case ZYN_NULL: case ZYN_UNIT: return true;
        case ZYN_INT: return a.i == b.i;
        case ZYN_FLOAT: return memcmp(&a.f, &b.f, sizeof(double)) == 0;
        case ZYN_BOOL: return a.b == b.b;
        case ZYN_CHAR: return a.c == b.c;
        case ZYN_STRING: return zyn_str_eq(a.p, b.p);
        case ZYN_LIST: {
            ZynList* x = a.p;
            ZynList* y = b.p;
            if (x->len != y->len) return false;
            for (int64_t i = 0; i < x->len; i++) if (!key_eq(x->items[i], y->items[i])) return false;
            return true;
        }
        case ZYN_MAP: {
            ZynMap* x = a.p;
            ZynMap* y = b.p;
            if (x->count != y->count) return false;
            for (int64_t i = 0; i < x->len; i++) {
                if (x->entries[i].removed) continue;
                int64_t f = map_find(y, x->entries[i].key);
                if (f < 0 || !key_eq(x->entries[i].value, y->entries[f].value)) return false;
            }
            return true;
        }
        case ZYN_BYTES: {
            ZynString* x = a.p;
            ZynString* y = b.p;
            return x->len == y->len && memcmp(x->data, y->data, (size_t)x->len) == 0;
        }
        case ZYN_SET: {
            ZynMap* x = a.p;
            ZynMap* y = b.p;
            if (x->count != y->count) return false;
            for (int64_t i = 0; i < x->len; i++) {
                if (!x->entries[i].removed && map_find(y, x->entries[i].key) < 0) return false;
            }
            return true;
        }
        case ZYN_RANGE: {
            ZynRange* x = a.p;
            ZynRange* y = b.p;
            return x->first == y->first && x->last == y->last && x->step == y->step;
        }
        case ZYN_FN: case ZYN_CELL: case ZYN_OBJECT: return a.p == b.p;
        case ZYN_RECORD: {
            ZynRecord* x = a.p;
            ZynRecord* y = b.p;
            if (x->shape != y->shape) return false;
            for (int64_t i = 0; i < x->shape->nfields; i++) if (!key_eq(x->values[i], y->values[i])) return false;
            return true;
        }
    }
    return false;
}

/** Zyn's ==: like strict equality, except numbers compare by value, so 1 == 1.0. */
bool zyn_eq(ZynVal a, ZynVal b) {
    bool an = a.tag == ZYN_INT || a.tag == ZYN_FLOAT;
    bool bn = b.tag == ZYN_INT || b.tag == ZYN_FLOAT;
    if (an && bn && (a.tag == ZYN_FLOAT || b.tag == ZYN_FLOAT)) return zyn_as_float(a) == zyn_as_float(b);
    return key_eq(a, b);
}

static uint64_t mix(uint64_t x) {
    x ^= x >> 33;
    x *= 0xff51afd7ed558ccdULL;
    x ^= x >> 33;
    return x;
}

static uint64_t hash_val(ZynVal v) {
    switch (v.tag) {
        case ZYN_INT: return mix((uint64_t)v.i);
        case ZYN_FLOAT: { uint64_t bits; memcpy(&bits, &v.f, 8); return mix(bits ^ 0x9e3779b97f4a7c15ULL); }
        case ZYN_BOOL: return v.b ? 1231 : 1237;
        case ZYN_CHAR: return mix(v.c + 77);
        case ZYN_STRING: {
            ZynString* s = v.p;
            /* Eight bytes at a time */
            uint64_t h = 1469598103934665603ULL ^ (uint64_t)s->len;
            int64_t i = 0;
            for (; i + 8 <= s->len; i += 8) {
                uint64_t word;
                memcpy(&word, s->data + i, 8);
                h = (h ^ word) * 0x9E3779B97F4A7C15ULL;
                h ^= h >> 32;
            }
            uint64_t rest = 0;
            memcpy(&rest, s->data + i, (size_t)(s->len - i));
            return mix(h ^ rest);
        }
        case ZYN_LIST: {
            ZynList* l = v.p;
            uint64_t h = 1;
            for (int64_t i = 0; i < l->len; i++) h = h * 31 + hash_val(l->items[i]);
            return mix(h);
        }
        case ZYN_BYTES: {
            ZynString* b = v.p;
            uint64_t h = 7;
            for (int64_t i = 0; i < b->len; i++) h = h * 31 + (uint8_t)b->data[i];
            return mix(h);
        }
        case ZYN_SET: {
            /* The same for the same items in any order */
            ZynMap* m = v.p;
            uint64_t h = 0;
            for (int64_t i = 0; i < m->len; i++) if (!m->entries[i].removed) h += hash_val(m->entries[i].key);
            return mix(h);
        }
        case ZYN_RANGE: {
            ZynRange* r = v.p;
            return mix((uint64_t)r->first * 31 + (uint64_t)r->last * 7 + (uint64_t)r->step);
        }
        case ZYN_RECORD: {
            ZynRecord* r = v.p;
            uint64_t h = (uint64_t)(uintptr_t)r->shape;
            for (int64_t i = 0; i < r->shape->nfields; i++) h = h * 31 + hash_val(r->values[i]);
            return mix(h);
        }
        case ZYN_OBJECT: case ZYN_FN: return mix((uint64_t)(uintptr_t)v.p);
        default: return (uint64_t)v.tag;
    }
}

/* A type's name for messages: Point, also for the Point another file declares (its name is Point@grid) */
static const char* shown_type_name(const char* name) {
    size_t n = strcspn(name, "@");
    if (name[n] == 0) return name;
    char* copy = zyn_alloc_atomic(n + 1);
    memcpy(copy, name, n);
    copy[n] = 0;
    return copy;
}

const char* zyn_type_name(ZynVal v) {
    switch (v.tag) {
        case ZYN_NULL: return "Null";
        case ZYN_UNIT: return "Unit";
        case ZYN_INT: return "Int";
        case ZYN_FLOAT: return "Float";
        case ZYN_BOOL: return "Bool";
        case ZYN_CHAR: return "Char";
        case ZYN_STRING: return "String";
        case ZYN_LIST: return "List";
        case ZYN_MAP: return "Map";
        case ZYN_SET: return "Set";
        case ZYN_BYTES: return "Bytes";
        case ZYN_RANGE: return "Range";
        case ZYN_FN: return "Function";
        case ZYN_CELL: return "Cell";
        case ZYN_RECORD: return shown_type_name(((ZynRecord*)v.p)->shape->type_name);
        case ZYN_OBJECT: return shown_type_name(((ZynObject*)v.p)->klass->name);
    }
    return "?";
}

/** `value as Type` when the value isn't one */
_Noreturn void zyn_cast_failed(ZynVal v, const char* type, int line) {
    char msg[300];
    snprintf(msg, sizeof msg, "Can't cast %s to %s", v.tag == ZYN_NULL ? "null" : zyn_type_name(v), type);
    zyn_error("Runtime error", msg, line);
}

/** Compares numbers, strings, chars, bools and values with a compareTo of their own: used by sorting, min and max. */
int zyn_compare(ZynVal a, ZynVal b, int line) {
    if (a.tag == ZYN_INT && b.tag == ZYN_INT) return a.i < b.i ? -1 : (a.i > b.i ? 1 : 0);
    bool an = a.tag == ZYN_INT || a.tag == ZYN_FLOAT;
    bool bn = b.tag == ZYN_INT || b.tag == ZYN_FLOAT;
    if (an && bn) {
        double x = zyn_as_float(a), y = zyn_as_float(b);
        return x < y ? -1 : (x > y ? 1 : 0);
    }
    if (a.tag == b.tag) {
        if (a.tag == ZYN_STRING) return zyn_str_cmp(a.p, b.p);
        if (a.tag == ZYN_CHAR) return a.c < b.c ? -1 : (a.c > b.c ? 1 : 0);
        if (a.tag == ZYN_BOOL) return (int)a.b - (int)b.b;
        ZynMethod own = NULL;
        if (a.tag == ZYN_RECORD) own = ((ZynRecord*)a.p)->shape->compare;
        if (a.tag == ZYN_OBJECT) own = ((ZynObject*)a.p)->klass->compare;
        if (own != NULL) {
            int64_t c = zyn_as_int(zyn_invoke(own, a, &b, line));
            return c < 0 ? -1 : (c > 0 ? 1 : 0);
        }
    }
    char msg[120];
    snprintf(msg, sizeof msg, "Cannot compare %s and %s", zyn_type_name(a), zyn_type_name(b));
    zyn_error("Runtime error", msg, line);
}

/* ---- Printing ---- */

static void add_val(ZynBuilder* sb, ZynVal v) {
    switch (v.tag) {
        case ZYN_NULL: zyn_sb_add_bytes(sb, "null", 4); return;
        case ZYN_UNIT: zyn_sb_add_bytes(sb, "Unit", 4); return;
        case ZYN_INT: zyn_sb_add(sb, zyn_str_int(v.i)); return;
        case ZYN_FLOAT: zyn_sb_add(sb, zyn_str_float(v.f)); return;
        case ZYN_BOOL: zyn_sb_add(sb, zyn_str_bool(v.b)); return;
        case ZYN_CHAR: zyn_sb_add(sb, zyn_str_char(v.c)); return;
        case ZYN_STRING: zyn_sb_add(sb, v.p); return;
        case ZYN_LIST: {
            ZynList* l = v.p;
            zyn_sb_add_bytes(sb, "[", 1);
            for (int64_t i = 0; i < l->len; i++) {
                if (i > 0) zyn_sb_add_bytes(sb, ", ", 2);
                add_val(sb, l->items[i]);
            }
            zyn_sb_add_bytes(sb, "]", 1);
            return;
        }
        case ZYN_MAP: {
            ZynMap* m = v.p;
            if (m->count == 0) { zyn_sb_add_bytes(sb, "[:]", 3); return; }
            zyn_sb_add_bytes(sb, "[", 1);
            bool first = true;
            for (int64_t i = 0; i < m->len; i++) {
                if (m->entries[i].removed) continue;
                if (!first) zyn_sb_add_bytes(sb, ", ", 2);
                first = false;
                add_val(sb, m->entries[i].key);
                zyn_sb_add_bytes(sb, ": ", 2);
                add_val(sb, m->entries[i].value);
            }
            zyn_sb_add_bytes(sb, "]", 1);
            return;
        }
        case ZYN_BYTES: {
            /* Bytes(68 69 ff) */
            ZynString* b = v.p;
            static const char hex[] = "0123456789abcdef";
            zyn_sb_add_bytes(sb, "Bytes(", 6);
            for (int64_t i = 0; i < b->len; i++) {
                uint8_t x = (uint8_t)b->data[i];
                char pair[3] = {' ', hex[x >> 4], hex[x & 15]};
                if (i == 0) zyn_sb_add_bytes(sb, pair + 1, 2);
                else zyn_sb_add_bytes(sb, pair, 3);
            }
            zyn_sb_add_bytes(sb, ")", 1);
            return;
        }
        case ZYN_SET: {
            ZynMap* m = v.p;
            zyn_sb_add_bytes(sb, "[", 1);
            bool first = true;
            for (int64_t i = 0; i < m->len; i++) {
                if (m->entries[i].removed) continue;
                if (!first) zyn_sb_add_bytes(sb, ", ", 2);
                first = false;
                add_val(sb, m->entries[i].key);
            }
            zyn_sb_add_bytes(sb, "]", 1);
            return;
        }
        case ZYN_RANGE: {
            ZynRange* r = v.p;
            char buf[96];
            int n = r->step == 1
                ? snprintf(buf, sizeof buf, "%lld..%lld", (long long)r->first, (long long)r->last)
                : snprintf(buf, sizeof buf, "%lld..%lld step %lld", (long long)r->first, (long long)r->last, (long long)r->step);
            zyn_sb_add_bytes(sb, buf, n);
            return;
        }
        case ZYN_FN: {
            ZynFn* f = v.p;
            if (strcmp(f->name, "<lambda>") == 0) {
                zyn_sb_add_bytes(sb, "<lambda>", 8);
            } else {
                zyn_sb_add_bytes(sb, "<fn ", 4);
                zyn_sb_add_bytes(sb, f->name, (int64_t)strlen(f->name));
                zyn_sb_add_bytes(sb, ">", 1);
            }
            return;
        }
        case ZYN_CELL: zyn_sb_add_bytes(sb, "<cell>", 6); return;
        case ZYN_RECORD: {
            /* User(name=Ada, age=36), Red, or Ok(42) for Results: like the interpreter */
            ZynRecord* r = v.p;
            const ZynShape* s = r->shape;
            if (s->to_string) {
                zyn_sb_add(sb, zyn_as_str(s->to_string(v, NULL)));
                return;
            }
            if (strcmp(s->type_name, "Pair") == 0 && s->nfields == 2) {
                /* (1, a): like Kotlin */
                zyn_sb_add_bytes(sb, "(", 1);
                add_val(sb, r->values[0]);
                zyn_sb_add_bytes(sb, ", ", 2);
                add_val(sb, r->values[1]);
                zyn_sb_add_bytes(sb, ")", 1);
                return;
            }
            zyn_sb_add_bytes(sb, s->name, (int64_t)strlen(s->name));
            if (s->nfields == 0 && s->is_variant) return;
            zyn_sb_add_bytes(sb, "(", 1);
            bool plain = strcmp(s->type_name, "Result") == 0 && s->nfields == 1;
            for (int64_t i = 0; i < s->nfields; i++) {
                if (i > 0) zyn_sb_add_bytes(sb, ", ", 2);
                if (!plain) {
                    zyn_sb_add_bytes(sb, s->fields[i], (int64_t)strlen(s->fields[i]));
                    zyn_sb_add_bytes(sb, "=", 1);
                }
                add_val(sb, r->values[i]);
            }
            zyn_sb_add_bytes(sb, ")", 1);
            return;
        }
        case ZYN_OBJECT: {
            /* Its own toString(), or Dog(name=Rex, energy=10) */
            ZynObject* o = v.p;
            const ZynClass* k = o->klass;
            if (k->to_string) {
                zyn_sb_add(sb, zyn_as_str(zyn_invoke(k->to_string, v, NULL, 0)));
                return;
            }
            /* The name without what tells it from another file's class of that name (Box@grid) */
            zyn_sb_add_bytes(sb, k->name, (int64_t)strcspn(k->name, "@"));
            /* An object inside itself (a child's parent) isn't shown again: Node(...) */
            for (const ZynShowing* s = zyn_showing; s != NULL; s = s->outer) {
                if (s->object == o) {
                    zyn_sb_add_bytes(sb, "(...)", 5);
                    return;
                }
            }
            ZynShowing here = {o, zyn_showing};
            zyn_showing = &here;
            zyn_sb_add_bytes(sb, "(", 1);
            bool first = true;
            for (int64_t i = 0; i < k->nfields; i++) {
                /* (While its constructor runs, a property may not have a value yet) */
                if (o->fields[i].tag == ZYN_MISSING) continue;
                if (!first) zyn_sb_add_bytes(sb, ", ", 2);
                first = false;
                zyn_sb_add_bytes(sb, k->fields[i], (int64_t)strlen(k->fields[i]));
                zyn_sb_add_bytes(sb, "=", 1);
                add_val(sb, o->fields[i]);
            }
            zyn_sb_add_bytes(sb, ")", 1);
            zyn_showing = here.outer;
            return;
        }
    }
}

/** How a value prints: lists as [1, 2], maps as [a: 1] (or [:] when empty). */
ZynString* zyn_to_str(ZynVal v) {
    if (v.tag == ZYN_STRING) return v.p;
    ZynBuilder sb;
    zyn_sb_init(&sb);
    add_val(&sb, v);
    return zyn_sb_done(&sb);
}

/* ---- Loops ---- */

void zyn_iter_init(ZynIter* it, ZynVal v, int line) {
    memset(it, 0, sizeof *it);
    switch (v.tag) {
        case ZYN_LIST: {
            /* The items as they are now, so changing the list inside the loop is safe: a change copies them first */
            ZynList* l = v.p;
            it->len = l->len;
            it->values = l->items;
            if (l->len > 0) l->shared = true;
            return;
        }
        case ZYN_MAP: {
            ZynMap* m = v.p;
            it->keys = zyn_alloc(sizeof(ZynVal) * (size_t)(m->count + 1));
            it->values = zyn_alloc(sizeof(ZynVal) * (size_t)(m->count + 1));
            for (int64_t i = 0; i < m->len; i++) {
                if (m->entries[i].removed) continue;
                it->keys[it->len] = m->entries[i].key;
                it->values[it->len] = m->entries[i].value;
                it->len++;
            }
            return;
        }
        case ZYN_SET: {
            /* The items as they are now, so changing the set inside the loop is safe */
            ZynMap* m = v.p;
            it->values = zyn_alloc(sizeof(ZynVal) * (size_t)(m->count + 1));
            for (int64_t i = 0; i < m->len; i++) {
                if (!m->entries[i].removed) it->values[it->len++] = m->entries[i].key;
            }
            return;
        }
        case ZYN_RANGE: {
            ZynRange* r = v.p;
            it->is_range = true;
            it->next = r->first;
            it->last = r->last;
            it->step = r->step;
            it->done = r->step > 0 ? r->first > r->last : r->first < r->last;
            return;
        }
        case ZYN_STRING:
            zyn_iter_init_str(it, v.p);
            return;
        default: {
            char msg[80];
            snprintf(msg, sizeof msg, "Cannot loop over a %s", zyn_type_name(v));
            zyn_error("Runtime error", msg, line);
        }
    }
}

void zyn_iter_init_str(ZynIter* it, ZynString* s) {
    memset(it, 0, sizeof *it);
    it->is_str = true;
    it->str = s;
}

bool zyn_iter_next(ZynIter* it, ZynVal* key, ZynVal* value) {
    if (it->is_range) {
        if (it->done) return false;
        int64_t v = it->next;
        /* Stop before stepping past the end, so ranges near the largest Int don't overflow */
        if (it->step > 0 ? v > it->last - it->step : v < it->last - it->step) it->done = true;
        else it->next = v + it->step;
        *value = zyn_v_int(v);
        return true;
    }
    if (it->is_str) {
        if (it->pos >= it->str->len) return false;
        *value = zyn_v_char(zyn_utf8_next(it->str, &it->pos));
        return true;
    }
    if (it->pos >= it->len) return false;
    if (it->keys != NULL && key != NULL) *key = it->keys[it->pos];
    *value = it->values[it->pos];
    it->pos++;
    return true;
}
