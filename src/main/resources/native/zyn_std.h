/* The standard library's prototypes. They must match what NativeCompiler.kt generates (a test checks). */
#ifndef ZYN_STD_H
#define ZYN_STD_H

_Noreturn void zs_fn_panic__s(ZynString* message, int line);
void zs_fn_assert__b(bool condition, int line);
void zs_fn_assert__bs(bool condition, ZynString* message, int line);
void zs_fn_assertEq__vv(ZynVal actual, ZynVal expected, int line);
ZynVal zs_fn_listOf__V(int64_t n, ZynVal* items, int line);
ZynVal zs_fn_args__(int line);
ZynVal zs_fn_mutableListOf__V(int64_t n, ZynVal* items, int line);
ZynVal zs_fn_mutableMapOf__(int line);
double zs_fn_sqrt__v(ZynVal x, int line);
double zs_fn_pow__vv(ZynVal base, ZynVal exponent, int line);
ZynVal zs_fn_abs__v(ZynVal x, int line);
int64_t zs_fn_floor__v(ZynVal x, int line);
int64_t zs_fn_ceil__v(ZynVal x, int line);
int64_t zs_fn_round__v(ZynVal x, int line);
ZynVal zs_fn_minOf__vv(ZynVal a, ZynVal b, int line);
ZynVal zs_fn_maxOf__vv(ZynVal a, ZynVal b, int line);

int64_t zs_seq_count__(ZynVal seq, int line);
bool zs_seq_any__(ZynVal seq, int line);
bool zs_seq_none__(ZynVal seq, int line);
bool zs_seq_isEmpty__(ZynVal seq, int line);
bool zs_seq_isNotEmpty__(ZynVal seq, int line);
ZynVal zs_seq_first__(ZynVal seq, int line);
ZynVal zs_seq_last__(ZynVal seq, int line);
ZynVal zs_seq_firstOrNull__(ZynVal seq, int line);
ZynVal zs_seq_lastOrNull__(ZynVal seq, int line);
ZynVal zs_seq_sum__(ZynVal seq, int line);
double zs_seq_average__(ZynVal seq, int line);
ZynVal zs_seq_min__(ZynVal seq, int line);
ZynVal zs_seq_max__(ZynVal seq, int line);
ZynVal zs_seq_minOrNull__(ZynVal seq, int line);
ZynVal zs_seq_maxOrNull__(ZynVal seq, int line);
ZynVal zs_seq_sorted__(ZynVal seq, int line);
ZynVal zs_seq_sortedDescending__(ZynVal seq, int line);
ZynVal zs_seq_take__i(ZynVal seq, int64_t n, int line);
ZynVal zs_seq_drop__i(ZynVal seq, int64_t n, int line);
ZynVal zs_seq_chunked__i(ZynVal seq, int64_t size, int line);
ZynVal zs_seq_distinct__(ZynVal seq, int line);
ZynString* zs_seq_joinToString__(ZynVal seq, int line);
ZynString* zs_seq_joinToString__s(ZynVal seq, ZynString* separator, int line);
ZynVal zs_seq_toList__(ZynVal seq, int line);
ZynVal zs_seq_toMutableList__(ZynVal seq, int line);

int64_t zs_list_indexOf__v(ZynVal list, ZynVal item, int line);
bool zs_list_contains__v(ZynVal list, ZynVal item, int line);
ZynVal zs_list_reversed__(ZynVal list, int line);
ZynVal zs_list_flatten__(ZynVal list, int line);
void zs_list_add__v(ZynVal list, ZynVal item, int line);
void zs_list_addAll__v(ZynVal list, ZynVal items, int line);
void zs_list_insert__iv(ZynVal list, int64_t index, ZynVal item, int line);
ZynVal zs_list_removeAt__i(ZynVal list, int64_t index, int line);
bool zs_list_remove__v(ZynVal list, ZynVal item, int line);
void zs_list_clear__(ZynVal list, int line);

bool zs_range_contains__i(ZynVal range, int64_t x, int line);
ZynVal zs_range_reversed__(ZynVal range, int line);
ZynVal zs_range_step__i(ZynVal range, int64_t n, int line);

bool zs_map_containsKey__v(ZynVal map, ZynVal key, int line);
bool zs_map_contains__v(ZynVal map, ZynVal key, int line);
ZynVal zs_map_getOrDefault__vv(ZynVal map, ZynVal key, ZynVal fallback, int line);
bool zs_map_isEmpty__(ZynVal map, int line);
bool zs_map_isNotEmpty__(ZynVal map, int line);
ZynVal zs_map_toMutableMap__(ZynVal map, int line);
int64_t zs_map_count__(ZynVal map, int line);
ZynVal zs_map_remove__v(ZynVal map, ZynVal key, int line);
void zs_map_clear__(ZynVal map, int line);

ZynVal zs_string_toList__(ZynString* s, int line);
ZynVal zs_string_toMutableList__(ZynString* s, int line);
ZynString* zs_string_uppercase__(ZynString* s, int line);
ZynString* zs_string_lowercase__(ZynString* s, int line);
ZynString* zs_string_trim__(ZynString* s, int line);
bool zs_string_isEmpty__(ZynString* s, int line);
bool zs_string_isNotEmpty__(ZynString* s, int line);
bool zs_string_isBlank__(ZynString* s, int line);
bool zs_string_contains__s(ZynString* s, ZynString* text, int line);
bool zs_string_contains__c(ZynString* s, uint32_t c, int line);
bool zs_string_startsWith__s(ZynString* s, ZynString* prefix, int line);
bool zs_string_endsWith__s(ZynString* s, ZynString* suffix, int line);
int64_t zs_string_indexOf__s(ZynString* s, ZynString* text, int line);
ZynVal zs_string_split__s(ZynString* s, ZynString* separator, int line);
ZynVal zs_string_lines__(ZynString* s, int line);
ZynString* zs_string_replace__ss(ZynString* s, ZynString* old, ZynString* replacement, int line);
ZynString* zs_string_reversed__(ZynString* s, int line);
ZynString* zs_string_repeat__i(ZynString* s, int64_t times, int line);
ZynString* zs_string_substring__i(ZynString* s, int64_t start, int line);
ZynString* zs_string_substring__ii(ZynString* s, int64_t start, int64_t end, int line);
ZynVal zs_string_toIntOrNull__(ZynString* s, int line);
ZynVal zs_string_toFloatOrNull__(ZynString* s, int line);

bool zs_char_isDigit__(uint32_t c, int line);
bool zs_char_isLetter__(uint32_t c, int line);
bool zs_char_isWhitespace__(uint32_t c, int line);
uint32_t zs_char_uppercase__(uint32_t c, int line);
uint32_t zs_char_lowercase__(uint32_t c, int line);
ZynString* zs_char_toString__(uint32_t c, int line);
double zs_int_toFloat__(int64_t n, int line);
ZynString* zs_int_toString__(int64_t n, int line);
int64_t zs_float_toInt__(double x, int line);
ZynString* zs_float_toString__(double x, int line);
ZynString* zs_bool_toString__(bool b, int line);

/* Functions that take functions */
ZynVal zs_seq_map__v(ZynVal seq, ZynVal f, int line);
ZynVal zs_seq_mapIndexed__v(ZynVal seq, ZynVal f, int line);
ZynVal zs_seq_flatMap__v(ZynVal seq, ZynVal f, int line);
ZynVal zs_seq_filter__v(ZynVal seq, ZynVal f, int line);
void zs_seq_forEach__v(ZynVal seq, ZynVal f, int line);
int64_t zs_seq_count__v(ZynVal seq, ZynVal f, int line);
bool zs_seq_any__v(ZynVal seq, ZynVal f, int line);
bool zs_seq_all__v(ZynVal seq, ZynVal f, int line);
bool zs_seq_none__v(ZynVal seq, ZynVal f, int line);
ZynVal zs_seq_find__v(ZynVal seq, ZynVal f, int line);
ZynVal zs_seq_first__v(ZynVal seq, ZynVal f, int line);
ZynVal zs_seq_last__v(ZynVal seq, ZynVal f, int line);
ZynVal zs_seq_sumOf__v(ZynVal seq, ZynVal f, int line);
ZynVal zs_seq_minBy__v(ZynVal seq, ZynVal f, int line);
ZynVal zs_seq_maxBy__v(ZynVal seq, ZynVal f, int line);
ZynVal zs_seq_minByOrNull__v(ZynVal seq, ZynVal f, int line);
ZynVal zs_seq_maxByOrNull__v(ZynVal seq, ZynVal f, int line);
ZynVal zs_seq_sortedBy__v(ZynVal seq, ZynVal f, int line);
ZynVal zs_seq_sortedByDescending__v(ZynVal seq, ZynVal f, int line);
ZynString* zs_seq_joinToString__sv(ZynVal seq, ZynString* separator, ZynVal transform, int line);
ZynVal zs_seq_fold__vv(ZynVal seq, ZynVal initial, ZynVal f, int line);
ZynVal zs_seq_reduce__v(ZynVal seq, ZynVal f, int line);
ZynVal zs_seq_groupBy__v(ZynVal seq, ZynVal f, int line);
void zs_map_forEach__v(ZynVal map, ZynVal f, int line);
ZynVal zs_map_map__v(ZynVal map, ZynVal f, int line);
ZynVal zs_map_filter__v(ZynVal map, ZynVal f, int line);
int64_t zs_map_count__v(ZynVal map, ZynVal f, int line);
bool zs_map_any__v(ZynVal map, ZynVal f, int line);
bool zs_map_all__v(ZynVal map, ZynVal f, int line);
void zs_int_repeat__v(int64_t times, ZynVal f, int line);

#endif
