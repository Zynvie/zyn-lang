/*
 * Compressing for std.zip: deflate (RFC 1951), inflate and CRC-32. The JVM has its own (java.util.zip), whose
 * compressed bytes can differ from these: both unpack to the same.
 */
#include "zyn.h"
#include "zyn_std.h"

#include <stdlib.h>
#include <string.h>

static ZynVal bytes_from(const uint8_t* data, size_t len) {
    ZynString* b = zyn_string((const char*)data, (int64_t)len);
    return zyn_v_bytes(b);
}

/* ---- CRC-32 ---- */

int64_t zs_fn___crc32__v(ZynVal bytes, int line) {
    (void)line;
    ZynString* b = bytes.p;
    uint32_t table[256];
    for (uint32_t i = 0; i < 256; i++) {
        uint32_t c = i;
        for (int k = 0; k < 8; k++) c = c & 1 ? 0xEDB88320u ^ (c >> 1) : c >> 1;
        table[i] = c;
    }
    const uint8_t* data = (const uint8_t*)b->data;
    int64_t len = b->len;
    bool parked = zyn_park();
    uint32_t crc = 0xFFFFFFFFu;
    for (int64_t i = 0; i < len; i++) crc = table[(crc ^ data[i]) & 0xFF] ^ (crc >> 8);
    zyn_unpark(parked);
    return (int64_t)(crc ^ 0xFFFFFFFFu);
}

/* ---- What both ways share ---- */

/* The lengths and distances that symbols stand for: a base, and how many more bits follow */
static const uint16_t LENGTH_BASE[29] = {3, 4, 5, 6, 7, 8, 9, 10, 11, 13, 15, 17, 19, 23, 27, 31, 35, 43, 51, 59, 67, 83, 99, 115, 131, 163, 195, 227, 258};
static const uint8_t LENGTH_BITS[29] = {0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5, 0};
static const uint16_t DISTANCE_BASE[30] = {1, 2, 3, 4, 5, 7, 9, 13, 17, 25, 33, 49, 65, 97, 129, 193, 257, 385, 513, 769, 1025, 1537, 2049, 3073, 4097, 6145, 8193, 12289, 16385, 24577};
static const uint8_t DISTANCE_BITS[30] = {0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 6, 7, 7, 8, 8, 9, 9, 10, 10, 11, 11, 12, 12, 13, 13};
/* The order the lengths of the code lengths' own code are in */
static const uint8_t LENGTHS_ORDER[19] = {16, 17, 18, 0, 8, 7, 9, 6, 10, 5, 11, 4, 12, 3, 13, 2, 14, 1, 15};

static void fixed_lengths(uint8_t* lit, uint8_t* dist) {
    for (int i = 0; i < 288; i++) lit[i] = i < 144 ? 8 : i < 256 ? 9 : i < 280 ? 7 : 8;
    for (int i = 0; i < 30; i++) dist[i] = 5;
}

/* ---- Inflate ---- */

typedef struct {
    const uint8_t* in;
    size_t in_len, pos;
    uint64_t bits; /* read from [in], but not used yet: [count] of them */
    int count;
    uint8_t* out;
    size_t len, cap;
    size_t most; /* the most bytes to unpack, and whether there'd be more */
    bool more;
} Inflate;

/* A Huffman code: how many symbols have each length, the symbols in the code's order, and a table for the short ones
   (by the next FAST bits: the symbol and its length) */
#define FAST 10
typedef struct {
    uint16_t count[16];
    uint16_t symbols[288];
    uint16_t fast[1 << FAST];
} Codes;

static uint32_t reversed(uint32_t code, int length) {
    uint32_t r = 0;
    for (int i = 0; i < length; i++) r |= ((code >> i) & 1) << (length - 1 - i);
    return r;
}

/* False if the lengths don't make a code */
static bool make_codes(Codes* c, const uint8_t* lengths, int n) {
    memset(c, 0, sizeof *c);
    for (int i = 0; i < n; i++) c->count[lengths[i]]++;
    int left = 1, longest = 0;
    for (int len = 1; len < 16; len++) {
        left = left * 2 - c->count[len];
        if (left < 0) return false;
        if (c->count[len] > 0) longest = len;
    }
    /* A code may only leave some bits unused if it has at most one symbol */
    if (left > 0 && longest > 1) return false;
    uint16_t offsets[16], next[16];
    offsets[1] = 0;
    uint32_t code = 0;
    next[0] = 0;
    for (int len = 1; len < 16; len++) {
        code = (code + (len > 1 ? c->count[len - 1] : 0)) << 1;
        next[len] = (uint16_t)code;
        if (len > 1) offsets[len] = offsets[len - 1] + c->count[len - 1];
    }
    for (int i = 0; i < n; i++) {
        int len = lengths[i];
        if (len == 0) continue;
        c->symbols[offsets[len]++] = (uint16_t)i;
        uint32_t own = next[len]++;
        if (len <= FAST) {
            for (uint32_t k = reversed(own, len); k < 1 << FAST; k += 1u << len) c->fast[k] = (uint16_t)(i << 4 | len);
        }
    }
    c->count[0] = 0;
    return true;
}

static void fill_bits(Inflate* s) {
    while (s->count <= 56 && s->pos < s->in_len) {
        s->bits |= (uint64_t)s->in[s->pos++] << s->count;
        s->count += 8;
    }
}

/* The next [n] bits, or -1 at the end */
static int take_bits(Inflate* s, int n) {
    if (s->count < n) {
        fill_bits(s);
        if (s->count < n) return -1;
    }
    int value = (int)(s->bits & ((1u << n) - 1));
    s->bits >>= n;
    s->count -= n;
    return value;
}

/* The next symbol, or -1 if there's none with these bits */
static int symbol(Inflate* s, const Codes* c) {
    if (s->count < 15) fill_bits(s);
    int entry = c->fast[s->bits & ((1 << FAST) - 1)];
    if (entry != 0) {
        int len = entry & 15;
        if (len > s->count) return -1;
        s->bits >>= len;
        s->count -= len;
        return entry >> 4;
    }
    int code = 0, first = 0, index = 0;
    for (int len = 1; len < 16 && len <= s->count; len++) {
        code |= (int)(s->bits >> (len - 1)) & 1;
        int count = c->count[len];
        if (code - count < first) {
            s->bits >>= len;
            s->count -= len;
            return c->symbols[index + (code - first)];
        }
        index += count;
        first = (first + count) << 1;
        code <<= 1;
    }
    return -1;
}

/* Makes room for [n] more bytes: false if that's more than there may be */
static bool make_room(Inflate* s, size_t n) {
    if (n > s->most - s->len) {
        s->more = true;
        return false;
    }
    if (s->len + n > s->cap) {
        size_t cap = s->cap * 2 + n + 1024;
        if (cap > s->most) cap = s->most;
        uint8_t* bigger = realloc(s->out, cap);
        if (bigger == NULL) return false;
        s->out = bigger;
        s->cap = cap;
    }
    return true;
}

static bool stored_block(Inflate* s) {
    /* It starts at a whole byte */
    s->bits >>= s->count & 7;
    s->count -= s->count & 7;
    int len = take_bits(s, 16);
    int check = take_bits(s, 16);
    if (len < 0 || check < 0 || (len ^ 0xFFFF) != check) return false;
    /* What was read ahead goes back */
    s->pos -= (size_t)(s->count / 8);
    s->bits = 0;
    s->count = 0;
    if ((size_t)len > s->in_len - s->pos || !make_room(s, (size_t)len)) return false;
    if (len > 0) memcpy(s->out + s->len, s->in + s->pos, (size_t)len);
    s->pos += (size_t)len;
    s->len += (size_t)len;
    return true;
}

static bool coded_block(Inflate* s, const Codes* lit, const Codes* dist) {
    for (;;) {
        int sym = symbol(s, lit);
        if (sym < 0) return false;
        if (sym < 256) {
            if (s->len == s->cap && !make_room(s, 1)) return false;
            s->out[s->len++] = (uint8_t)sym;
            continue;
        }
        if (sym == 256) return true;
        if (sym > 285) return false;
        int more = take_bits(s, LENGTH_BITS[sym - 257]);
        if (more < 0) return false;
        size_t length = LENGTH_BASE[sym - 257] + (size_t)more;
        sym = symbol(s, dist);
        if (sym < 0 || sym > 29) return false;
        more = take_bits(s, DISTANCE_BITS[sym]);
        if (more < 0) return false;
        size_t distance = DISTANCE_BASE[sym] + (size_t)more;
        if (distance > s->len || !make_room(s, length)) return false;
        uint8_t* to = s->out + s->len;
        const uint8_t* from = to - distance;
        for (size_t i = 0; i < length; i++) to[i] = from[i];
        s->len += length;
    }
}

/* The codes that a block brings with it */
static bool own_codes(Inflate* s, Codes* lit, Codes* dist) {
    int nlit = take_bits(s, 5), ndist = take_bits(s, 5), nlen = take_bits(s, 4);
    if (nlit < 0 || ndist < 0 || nlen < 0) return false;
    nlit += 257;
    ndist += 1;
    nlen += 4;
    if (nlit > 286 || ndist > 30) return false;
    uint8_t lengths[286 + 30] = {0};
    for (int i = 0; i < nlen; i++) {
        int len = take_bits(s, 3);
        if (len < 0) return false;
        lengths[LENGTHS_ORDER[i]] = (uint8_t)len;
    }
    if (!make_codes(lit, lengths, 19)) return false;
    memset(lengths, 0, 19);
    int at = 0;
    while (at < nlit + ndist) {
        int sym = symbol(s, lit);
        if (sym < 0) return false;
        if (sym < 16) {
            lengths[at++] = (uint8_t)sym;
            continue;
        }
        if (sym == 16 && at == 0) return false;
        uint8_t again = sym == 16 ? lengths[at - 1] : 0;
        int times = sym == 16 ? take_bits(s, 2) : sym == 17 ? take_bits(s, 3) : take_bits(s, 7);
        if (times < 0) return false;
        times += sym == 18 ? 11 : 3;
        if (at + times > nlit + ndist) return false;
        while (times-- > 0) lengths[at++] = again;
    }
    /* Without the symbol that ends a block, it wouldn't */
    if (lengths[256] == 0) return false;
    return make_codes(lit, lengths, nlit) && make_codes(dist, lengths + nlit, ndist);
}

static bool inflate_all(Inflate* s, Codes* lit, Codes* dist) {
    for (;;) {
        int last = take_bits(s, 1);
        int kind = take_bits(s, 2);
        if (last < 0 || kind < 0 || kind == 3) return false;
        if (kind == 0) {
            if (!stored_block(s)) return false;
        } else {
            if (kind == 1) {
                uint8_t l[288], d[30];
                fixed_lengths(l, d);
                make_codes(lit, l, 288);
                /* (The two codes of 5 bits that no distance has aren't there: it's not a whole code, but it's right) */
                memset(dist, 0, sizeof *dist);
                dist->count[5] = 30;
                for (int i = 0; i < 30; i++) {
                    dist->symbols[i] = (uint16_t)i;
                    for (uint32_t k = reversed((uint32_t)i, 5); k < 1 << FAST; k += 32) dist->fast[k] = (uint16_t)(i << 4 | 5);
                }
            } else if (!own_codes(s, lit, dist)) {
                return false;
            }
            if (!coded_block(s, lit, dist)) return false;
        }
        if (last) return true;
    }
}

/* Unpacks deflated data that starts at [from]: [the bytes, where it ended], nothing if it's damaged, or [0] if it unpacks
   to more than [most] bytes (-1: no limit) */
ZynVal zs_fn___inflate__vii(ZynVal bytes, int64_t from, int64_t most, int line) {
    (void)line;
    ZynString* b = bytes.p;
    ZynList* result = zyn_list_new(2);
    if (from < 0 || from > b->len) return zyn_v_list(result);
    Inflate s = {(const uint8_t*)b->data, (size_t)b->len, (size_t)from, 0, 0, NULL, 0, 0, most < 0 || (uint64_t)most > SIZE_MAX / 4 ? SIZE_MAX / 4 : (size_t)most, false};
    Codes* codes = malloc(sizeof(Codes) * 2);
    bool parked = zyn_park();
    bool ok = codes != NULL && inflate_all(&s, codes, codes + 1);
    zyn_unpark(parked);
    if (ok) {
        zyn_list_push(result, bytes_from(s.out, s.len));
        /* The whole bytes that were read ahead aren't part of it */
        zyn_list_push(result, zyn_v_int((int64_t)(s.pos - (size_t)(s.count / 8))));
    }
    if (!ok && s.more) zyn_list_push(result, zyn_v_int(0));
    free(codes);
    free(s.out);
    return zyn_v_list(result);
}

/* ---- Deflate ---- */

#define WINDOW 32768
#define HASHES 32768
#define SHORTEST 3
#define LONGEST 258
#define BLOCK 32768  /* symbols in a block, at most */
#define TRIES 128    /* earlier places that are tried for a match */

typedef struct {
    uint8_t* out;
    size_t len, cap;
    uint64_t bits;
    int count;
    int64_t* head;  /* by hash: the last place with it, or -1 */
    int64_t* prev;  /* by place (in the window): the one before with the same hash */
    uint16_t* values;    /* the block's symbols: a byte, or a match's length... */
    uint16_t* distances; /* ...with its distance (0 for a byte) */
    int symbols;
    uint8_t length_symbol[LONGEST + 1];
    uint8_t near_symbol[257], far_symbol[257];
} Deflate;

static void put_bits(Deflate* d, uint32_t value, int n) {
    d->bits |= (uint64_t)value << d->count;
    d->count += n;
    while (d->count >= 8) {
        if (d->len == d->cap) {
            d->cap = d->cap * 2 + 1024;
            d->out = realloc(d->out, d->cap);
        }
        d->out[d->len++] = (uint8_t)d->bits;
        d->bits >>= 8;
        d->count -= 8;
    }
}

static int distance_symbol(const Deflate* d, int distance) {
    return distance <= 256 ? d->near_symbol[distance] : d->far_symbol[(distance - 1) >> 7];
}

typedef struct { uint32_t freq; int symbol; } Weight;

static int lighter(const void* a, const void* b) {
    const Weight* x = a;
    const Weight* y = b;
    return x->freq != y->freq ? (x->freq < y->freq ? -1 : 1) : x->symbol - y->symbol;
}

/* The length of each symbol's code, [limit] at most, from how often it's used (0: not at all) */
static void code_lengths(const uint32_t* freq, int n, int limit, uint8_t* lengths) {
    Weight w[288];
    int count = 0;
    memset(lengths, 0, (size_t)n);
    for (int i = 0; i < n; i++) {
        if (freq[i] > 0) w[count++] = (Weight){freq[i], i};
    }
    /* A code has two symbols at least */
    for (int i = 0; count < 2; i++) {
        if (freq[i] == 0) w[count++] = (Weight){1, i};
    }
    qsort(w, (size_t)count, sizeof *w, lighter);
    /* Huffman's tree: the two lightest become one, until one is left. The leaves are sorted, and so are the nodes made */
    uint32_t weight[288];
    int parent[576];
    int leaf = 0, node = 0;
    for (int made = 0; made < count - 1; made++) {
        uint32_t sum = 0;
        for (int k = 0; k < 2; k++) {
            if (leaf < count && (node >= made || w[leaf].freq <= weight[node])) {
                sum += w[leaf].freq;
                parent[leaf++] = made;
            } else {
                sum += weight[node];
                parent[count + node++] = made;
            }
        }
        weight[made] = sum;
    }
    int depth[288];
    int per_length[64] = {0};
    depth[count - 2] = 0;
    for (int i = count - 3; i >= 0; i--) depth[i] = depth[parent[count + i]] + 1;
    for (int i = 0; i < count; i++) {
        int len = depth[parent[i]] + 1;
        per_length[len > limit ? limit : len]++;
    }
    /* Codes that were too long are shortened: others get longer until they all fit */
    uint32_t total = 0;
    for (int len = 1; len <= limit; len++) total += (uint32_t)per_length[len] << (limit - len);
    while (total > 1u << limit) {
        per_length[limit]--;
        for (int len = limit - 1; len > 0; len--) {
            if (per_length[len] == 0) continue;
            per_length[len]--;
            per_length[len + 1] += 2;
            break;
        }
        total--;
    }
    int at = 0;
    for (int len = limit; len > 0; len--) {
        for (int k = 0; k < per_length[len]; k++) lengths[w[at++].symbol] = (uint8_t)len;
    }
}

/* The codes for the lengths, with their bits in the order they're written */
static void make_written_codes(const uint8_t* lengths, int n, uint16_t* codes) {
    int per_length[16] = {0};
    for (int i = 0; i < n; i++) per_length[lengths[i]]++;
    per_length[0] = 0;
    uint32_t next[16] = {0}, code = 0;
    for (int len = 1; len < 16; len++) {
        code = (code + (uint32_t)per_length[len - 1]) << 1;
        next[len] = code;
    }
    for (int i = 0; i < n; i++) codes[i] = lengths[i] == 0 ? 0 : (uint16_t)reversed(next[lengths[i]]++, lengths[i]);
}

static void write_symbols(Deflate* d, const uint8_t* lit, const uint8_t* dist) {
    uint16_t lit_codes[288], dist_codes[30];
    make_written_codes(lit, 288, lit_codes);
    make_written_codes(dist, 30, dist_codes);
    for (int i = 0; i < d->symbols; i++) {
        int value = d->values[i], distance = d->distances[i];
        if (distance == 0) {
            put_bits(d, lit_codes[value], lit[value]);
            continue;
        }
        int sym = d->length_symbol[value];
        put_bits(d, lit_codes[257 + sym], lit[257 + sym]);
        put_bits(d, (uint32_t)(value - LENGTH_BASE[sym]), LENGTH_BITS[sym]);
        sym = distance_symbol(d, distance);
        put_bits(d, dist_codes[sym], dist[sym]);
        put_bits(d, (uint32_t)(distance - DISTANCE_BASE[sym]), DISTANCE_BITS[sym]);
    }
    put_bits(d, lit_codes[256], lit[256]);
}

/* Writes the symbols so far, which stand for the [size] bytes at [data], in the shortest of the three ways */
static void write_block(Deflate* d, const uint8_t* data, size_t size, bool last) {
    uint32_t lit_freq[288] = {0}, dist_freq[30] = {0};
    uint64_t extra = 0;
    lit_freq[256] = 1;
    for (int i = 0; i < d->symbols; i++) {
        if (d->distances[i] == 0) {
            lit_freq[d->values[i]]++;
            continue;
        }
        int l = d->length_symbol[d->values[i]], s = distance_symbol(d, d->distances[i]);
        lit_freq[257 + l]++;
        dist_freq[s]++;
        extra += LENGTH_BITS[l] + DISTANCE_BITS[s];
    }
    uint8_t lit[288], dist[30], fixed_lit[288], fixed_dist[30];
    code_lengths(lit_freq, 286, 15, lit);
    lit[286] = lit[287] = 0;
    code_lengths(dist_freq, 30, 15, dist);
    fixed_lengths(fixed_lit, fixed_dist);
    int nlit = 286, ndist = 30;
    while (nlit > 257 && lit[nlit - 1] == 0) nlit--;
    while (ndist > 1 && dist[ndist - 1] == 0) ndist--;

    /* The lengths of the codes, with runs of the same one written shorter */
    uint8_t all[286 + 30], runs[286 + 30], run_bits[286 + 30];
    int count = 0;
    memcpy(all, lit, (size_t)nlit);
    memcpy(all + nlit, dist, (size_t)ndist);
    uint32_t run_freq[19] = {0};
    for (int i = 0; i < nlit + ndist;) {
        int same = 1;
        while (i + same < nlit + ndist && all[i + same] == all[i]) same++;
        int taken = 1;
        runs[count] = all[i];
        run_bits[count] = 0;
        if (all[i] == 0 && same >= 11) {
            taken = same > 138 ? 138 : same;
            runs[count] = 18;
            run_bits[count] = (uint8_t)(taken - 11);
        } else if (all[i] == 0 && same >= 3) {
            taken = same;
            runs[count] = 17;
            run_bits[count] = (uint8_t)(taken - 3);
        } else if (i > 0 && all[i - 1] == all[i] && same >= 3) {
            taken = same > 6 ? 6 : same;
            runs[count] = 16;
            run_bits[count] = (uint8_t)(taken - 3);
        }
        run_freq[runs[count++]]++;
        i += taken;
    }
    uint8_t run_lengths[19];
    code_lengths(run_freq, 19, 7, run_lengths);
    int nlen = 19;
    while (nlen > 4 && run_lengths[LENGTHS_ORDER[nlen - 1]] == 0) nlen--;

    uint64_t own_size = 14 + (uint64_t)nlen * 3 + extra, fixed_size = extra;
    for (int i = 0; i < 19; i++) own_size += (uint64_t)run_freq[i] * (run_lengths[i] + (i == 16 ? 2 : i == 17 ? 3 : i == 18 ? 7 : 0));
    for (int i = 0; i < 286; i++) {
        own_size += (uint64_t)lit_freq[i] * lit[i];
        fixed_size += (uint64_t)lit_freq[i] * fixed_lit[i];
    }
    for (int i = 0; i < 30; i++) {
        own_size += (uint64_t)dist_freq[i] * dist[i];
        fixed_size += (uint64_t)dist_freq[i] * 5;
    }
    uint64_t stored_size = ((uint64_t)size + (size / 65535 + 1) * 5) * 8;

    if (stored_size < own_size && stored_size < fixed_size) {
        do {
            size_t part = size > 65535 ? 65535 : size;
            size -= part;
            put_bits(d, last && size == 0, 3);
            if (d->count > 0) put_bits(d, 0, 8 - d->count);
            put_bits(d, (uint32_t)part, 16);
            put_bits(d, (uint32_t)part ^ 0xFFFF, 16);
            for (size_t i = 0; i < part; i++) put_bits(d, data[i], 8);
            data += part;
        } while (size > 0);
    } else if (fixed_size <= own_size) {
        put_bits(d, (uint32_t)last | 1 << 1, 3);
        write_symbols(d, fixed_lit, fixed_dist);
    } else {
        put_bits(d, (uint32_t)last | 2 << 1, 3);
        put_bits(d, (uint32_t)(nlit - 257), 5);
        put_bits(d, (uint32_t)(ndist - 1), 5);
        put_bits(d, (uint32_t)(nlen - 4), 4);
        for (int i = 0; i < nlen; i++) put_bits(d, run_lengths[LENGTHS_ORDER[i]], 3);
        uint16_t run_codes[19];
        make_written_codes(run_lengths, 19, run_codes);
        for (int i = 0; i < count; i++) {
            put_bits(d, run_codes[runs[i]], run_lengths[runs[i]]);
            if (runs[i] >= 16) put_bits(d, run_bits[i], runs[i] == 16 ? 2 : runs[i] == 17 ? 3 : 7);
        }
        write_symbols(d, lit, dist);
    }
    d->symbols = 0;
}

static uint32_t hash_at(const uint8_t* p) {
    return (((uint32_t)p[0] << 16 | (uint32_t)p[1] << 8 | p[2]) * 2654435761u) >> 17;
}

/* The longest match for what's at [at] that's longer than [longer], or 0 */
static int find_match(const Deflate* d, const uint8_t* in, int64_t size, int64_t at, int longer, int* distance) {
    int most = size - at > LONGEST ? LONGEST : (int)(size - at);
    if (most < SHORTEST) return 0;
    int best = longer;
    int found = 0;
    int64_t from = d->head[hash_at(in + at)];
    for (int tries = TRIES; from >= 0 && at - from <= WINDOW && tries > 0 && best < most; tries--) {
        if (in[from + best] == in[at + best] && in[from] == in[at]) {
            int len = 0;
            while (len < most && in[from + len] == in[at + len]) len++;
            if (len > best) {
                best = len;
                found = len;
                *distance = (int)(at - from);
            }
        }
        int64_t before = d->prev[from & (WINDOW - 1)];
        if (before >= from) break;
        from = before;
    }
    /* Three bytes from far away take more room than the bytes themselves */
    return found == SHORTEST && *distance > 4096 ? 0 : found;
}

static void remember(Deflate* d, const uint8_t* in, int64_t size, int64_t at) {
    if (at + SHORTEST > size) return;
    uint32_t h = hash_at(in + at);
    d->prev[at & (WINDOW - 1)] = d->head[h];
    d->head[h] = at;
}

static void add_symbol(Deflate* d, int value, int distance) {
    d->values[d->symbols] = (uint16_t)value;
    d->distances[d->symbols++] = (uint16_t)distance;
}

static void deflate_all(Deflate* d, const uint8_t* in, int64_t size) {
    for (int i = 0; i < 28; i++) {
        for (int k = 0; k < 1 << LENGTH_BITS[i]; k++) d->length_symbol[LENGTH_BASE[i] + k] = (uint8_t)i;
    }
    d->length_symbol[LONGEST] = 28;
    for (int i = 0; i < 30; i++) {
        for (int k = 0; k < 1 << DISTANCE_BITS[i]; k++) {
            int distance = DISTANCE_BASE[i] + k;
            if (distance <= 256) d->near_symbol[distance] = (uint8_t)i;
            else d->far_symbol[(distance - 1) >> 7] = (uint8_t)i;
        }
    }
    for (int i = 0; i < HASHES; i++) d->head[i] = -1;
    int64_t start = 0, at = 0;
    int length = 0, distance = 0; /* the match at [at] that was found one byte earlier */
    while (at < size) {
        if (length == 0) length = find_match(d, in, size, at, SHORTEST - 1, &distance);
        remember(d, in, size, at);
        if (length == 0) {
            add_symbol(d, in[at++], 0);
        } else {
            /* A longer match one byte on is better: then this is a byte */
            int next_distance = 0;
            int next = length < 32 && at + 1 < size ? find_match(d, in, size, at + 1, length, &next_distance) : 0;
            if (next > 0) {
                add_symbol(d, in[at++], 0);
                length = next;
                distance = next_distance;
            } else {
                add_symbol(d, length, distance);
                for (int64_t end = at++ + length; at < end; at++) remember(d, in, size, at);
                length = 0;
            }
        }
        if (d->symbols == BLOCK) {
            write_block(d, in + start, (size_t)(at - start), at == size);
            start = at;
            if (at == size) return;
        }
    }
    write_block(d, in + start, (size_t)(size - start), true);
}

ZynVal zs_fn___deflate__v(ZynVal bytes, int line) {
    ZynString* b = bytes.p;
    Deflate* d = calloc(1, sizeof(Deflate));
    d->head = malloc(sizeof(int64_t) * HASHES);
    d->prev = malloc(sizeof(int64_t) * WINDOW);
    d->values = malloc(sizeof(uint16_t) * BLOCK);
    d->distances = malloc(sizeof(uint16_t) * BLOCK);
    if (d->head == NULL || d->prev == NULL || d->values == NULL || d->distances == NULL) zyn_error("Runtime error", "Out of memory", line);
    bool parked = zyn_park();
    deflate_all(d, (const uint8_t*)b->data, b->len);
    if (d->count > 0) put_bits(d, 0, 8 - d->count);
    zyn_unpark(parked);
    ZynVal result = bytes_from(d->out, d->len);
    free(d->head);
    free(d->prev);
    free(d->values);
    free(d->distances);
    free(d->out);
    free(d);
    return result;
}
