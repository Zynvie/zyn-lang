#include "zyn.h"

#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#ifdef _WIN32
#include <windows.h>
#include <fcntl.h>
#include <io.h>
#else
#include <pthread.h>
#endif

const char* zyn_file = "?";
const char* const* zyn_files = NULL;
int zyn_nfiles = 0;
_Thread_local int64_t zyn_depth = 0;
_Thread_local ZynFrame* zyn_top = NULL;
_Thread_local const ZynShowing* zyn_showing = NULL;
_Thread_local int64_t zyn_traced = 0;
void (*zyn_show_trace)(int64_t now) = NULL;
const char* const* zyn_file_paths = NULL;
bool zyn_full_trace = false;
static int exit_code = 0;

/*
 * Where an error jumps back to: the test that's running, or runCatching. They nest; the innermost catches.
 * A test keeps the whole error ("Runtime error: ...\n  --> file:line"), runCatching just its message.
 */
/* The thread's buffer for the strings being built, and how much of it is in use */
static _Thread_local char* scratch;
static _Thread_local int64_t scratch_len, scratch_cap;

/* What stops the code running: an error, or exit() */
typedef struct {
    char* message; /* (malloc'd, like [whole]) */
    char* whole;   /* the whole error, as it's shown: NULL when only the message is needed */
    bool exits;    /* exit(): runCatching doesn't catch it */
    int code;
} Thrown;

/* Each thread has its own: a task's errors are its own */
static _Thread_local ZynCatcher* catcher = NULL;
static _Thread_local Thrown thrown;
static bool testing = false;

/** True while tests run (exit() is then an error in the test). */
bool zyn_testing(void) { return testing; }

/* ---- Errors ---- */

static bool takes(ZynCatcher* c, bool exits) { return c->kind == ZYN_CLEANS_UP || !exits || (c->kind == ZYN_TEST && testing); }

/* In a traced program (zyn run --trace): shows the calls made so far. It's Zyn code, which can print, and runs after
 * errors, even a stack overflow */
void zyn_trace_so_far(int64_t now) {
    static _Thread_local bool showing = false;
    if (zyn_show_trace == NULL || showing) return;
    showing = true;
    int64_t depth = zyn_depth;
    zyn_depth = 0;
    zyn_show_trace(now);
    zyn_depth = depth;
    showing = false;
}

void (*zyn_before_end)(void) = NULL;

/* The error goes to what catches it, or is shown and stops the program */
static _Noreturn void throw(Thrown t) {
    ZynCatcher* c = catcher;
    while (c != NULL && !takes(c, t.exits)) c = c->outer;
    if (c != NULL) {
        thrown = t;
        catcher = c;
        scratch_len = c->scratch;
        zyn_showing = c->showing;
        zyn_traced = c->traced;
        if (zyn_profiling) zyn_profile_back_to(c->profiled);
        longjmp(c->jump, 1);
    }
    if (zyn_before_end != NULL) zyn_before_end();
    if (!t.exits) zyn_trace_so_far(0);
    fflush(stdout);
    if (t.whole != NULL) fprintf(stderr, "%s\n", t.whole);
    fflush(stderr);
    exit(t.whole != NULL ? 70 : t.code);
}

static Thrown take_thrown(void) {
    Thrown t = thrown;
    thrown = (Thrown){NULL, NULL, false, 0};
    return t;
}

static void forget(Thrown t) {
    free(t.message);
    free(t.whole);
}

/* Whether the error's place and trace are shown, or runCatching only gives its message */
static bool shown_later(bool exits) {
    ZynCatcher* c = catcher;
    while (c != NULL && (c->kind == ZYN_CLEANS_UP || !takes(c, exits))) c = c->outer;
    return c == NULL || c->kind != ZYN_CATCHES;
}

_Noreturn void zyn_exit(int code) {
    zyn_trace_so_far(zyn_traced);
    throw((Thrown){NULL, NULL, true, code});
}

static char* describe_error(const char* kind, const char* message, int line);

/* An error that runCatching doesn't catch: exit() in a test */
_Noreturn void zyn_test_error(const char* message, int line) {
    throw((Thrown){strdup(message), describe_error("Runtime error", message, line), true, 0});
}

/* ---- Stack traces: written as zyn's interpreter writes them (traceLines and hintLine in report.zyn) ---- */

typedef struct {
    char* data;
    size_t len;
    size_t cap;
} Text;

static void text_add(Text* t, const char* bytes, size_t n) {
    if (t->len + n + 1 > t->cap) {
        t->cap = (t->len + n + 1) * 2;
        t->data = realloc(t->data, t->cap);
    }
    memcpy(t->data + t->len, bytes, n);
    t->len += n;
    t->data[t->len] = '\0';
}

static void text_put(Text* t, const char* s) { text_add(t, s, strlen(s)); }

static void text_printf(Text* t, const char* format, ...) {
    char buf[512];
    va_list args;
    va_start(args, format);
    int n = vsnprintf(buf, sizeof buf, format, args);
    va_end(args);
    if (n < 0) return;
    if ((size_t)n < sizeof buf) {
        text_add(t, buf, (size_t)n);
        return;
    }
    char* big = malloc((size_t)n + 1);
    va_start(args, format);
    vsnprintf(big, (size_t)n + 1, format, args);
    va_end(args);
    text_add(t, big, (size_t)n);
    free(big);
}

/* A frame of a trace: the function's name, and its file and line */
typedef struct {
    const char* name;
    const char* file;
    int file_index;
    int line;
} TraceLine;

static const char* file_name(int f) { return f > 0 && f < zyn_nfiles ? zyn_files[f] : zyn_file; }

static bool is_std_code(const char* file) { return strncmp(file, "std/", 4) == 0 || strcmp(file, "<prelude>") == 0; }

/* Line [line] of file [f], if the file can be read: (malloc'd) */
static char* code_line(int f, int line) {
    /* (zyn run gives a program the paths: zyn test shows code lines itself, and built programs don't know them) */
    if (zyn_file_paths == NULL || f < 0 || f >= zyn_nfiles) return NULL;
    const char* path = zyn_file_paths[f];
    if (path == NULL) return NULL;
    FILE* in = fopen(path, "rb");
    if (in == NULL) return NULL;
    Text t = {0};
    int n = 1;
    int c;
    while ((c = fgetc(in)) != EOF) {
        if (c == '\n') {
            if (n == line) break;
            n++;
            continue;
        }
        if (n == line && c != '\r') {
            char ch = (char)c;
            text_add(&t, &ch, 1);
        }
    }
    fclose(in);
    if (n != line) {
        free(t.data);
        return NULL;
    }
    return t.data != NULL ? t.data : strdup("");
}

static void add_hint(Text* t, const char* message) {
    const char* bounds = " is out of bounds for a List of size ";
    if (strncmp(message, "Index ", 6) == 0 && strstr(message, bounds) != NULL) {
        const char* start = message + 6;
        const char* end = strchr(start, ' ');
        text_printf(t, "\n  hint: getOrNull(%.*s) gives null instead, for an index that might not be there", (int)(end - start), start);
    } else if (strcmp(message, "Division by zero") == 0) {
        text_put(t, "\n  hint: check that the number you divide by isn't 0 first");
    } else if (strncmp(message, "Int overflow", 12) == 0) {
        text_put(t, "\n  hint: BigInt in std.bignum has no size limit");
    } else if (strncmp(message, "unwrap() was called on Err(", 27) == 0) {
        text_put(t, "\n  hint: 'try' passes the error on to the caller instead, or match on Ok and Err to handle it");
    } else if (strncmp(message, "Key ", 4) == 0) {
        const char* tail = " is not in the map";
        size_t n = strlen(message);
        if (n >= strlen(tail) && strcmp(message + n - strlen(tail), tail) == 0) {
            text_put(t, "\n  hint: set the key first, or use getOrDefault(key, default)");
        }
    }
}

/* The whole error, as it's shown: where it happened (in the program's code), its line, the trace and a hint */
static char* describe_error(const char* kind, const char* message, int line) {
    /* The frames, innermost first: that one is at the error's line, the others at the call they're in */
    int total = 1;
    for (ZynFrame* f = zyn_top; f != NULL; f = f->prev) total++;
    TraceLine* frames = malloc(sizeof(TraceLine) * (size_t)total);
    int count = 0;
    /* The error's line goes with the innermost frame shown. A hidden function (a where condition's check, a test's
       cases) isn't: the error is in the one that called it, at the hidden function's place in the program's code */
    bool carried = true;
    int at = line;
    for (ZynFrame* f = zyn_top; f != NULL; f = f->prev) {
        if (f->name[0] == '_' && f->name[1] == '_') {
            /* A `defer` block is part of its function */
            if (!carried && strcmp(f->name, "__defer") == 0) {
                carried = true;
                at = f->line;
                continue;
            }
            /* (At its call, when it's the standard library's) */
            if (carried && is_std_code(file_name(line / ZYN_FILE_LINES))) carried = false;
            continue;
        }
        int whole = carried ? at : f->line;
        carried = false;
        int file = whole / ZYN_FILE_LINES;
        /* (Line 0: not shown, like the top level while it calls main) */
        if (whole % ZYN_FILE_LINES > 0) frames[count++] = (TraceLine){f->name, file_name(file), file, whole % ZYN_FILE_LINES};
    }
    TraceLine* shown = malloc(sizeof(TraceLine) * (size_t)(count + 1));
    int nshown = 0;
    for (int i = 0; i < count; i++) {
        if (zyn_full_trace || !is_std_code(frames[i].file)) shown[nshown++] = frames[i];
    }
    int hidden = count - nshown;
    /* An error in the standard library's code shows where the program called it */
    TraceLine where = nshown > 0 ? shown[0] : count > 0 ? frames[0] : (TraceLine){"", file_name(at / ZYN_FILE_LINES), at / ZYN_FILE_LINES, at % ZYN_FILE_LINES};
    Text t = {0};
    char number[16];
    snprintf(number, sizeof number, "%d", where.line);
    char gutter[16];
    memset(gutter, ' ', strlen(number));
    gutter[strlen(number)] = '\0';
    text_printf(&t, "%s: %s\n%s --> %s:%d", kind, message, gutter, where.file, where.line);
    char* code = code_line(where.file_index, where.line);
    if (code != NULL) {
        text_printf(&t, "\n%s |\n%s | %s", gutter, number, code);
        free(code);
    }
    /* The "at" lines: a recursion's same call shows once, and a long trace its start and its end */
    if (nshown >= 2) {
        Text lines = {0};
        int nlines = 0;
        for (int i = 0; i < nshown;) {
            int same = 1;
            while (i + same < nshown && strcmp(shown[i + same].name, shown[i].name) == 0 && shown[i + same].line == shown[i].line &&
                   strcmp(shown[i + same].file, shown[i].file) == 0) {
                same++;
            }
            text_printf(&lines, "\n  at %s (%s:%d)", shown[i].name, shown[i].file, shown[i].line);
            nlines++;
            if (same > 1) {
                text_printf(&lines, "\n  ... the same call %d more time%s", same - 1, same == 2 ? "" : "s");
                nlines++;
            }
            i += same;
        }
        if (nlines > 40) {
            /* The first 30 lines, then the last 5 */
            const char* p = lines.data;
            for (int k = 0; k < 31; k++) p = strchr(p + 1, '\n') != NULL ? strchr(p + 1, '\n') : p + strlen(p);
            text_add(&t, lines.data, (size_t)(p - lines.data));
            text_printf(&t, "\n  ... %d more", nlines - 35);
            const char* q = lines.data + lines.len;
            for (int k = 0; k < 5; k++) {
                q--;
                while (q > lines.data && *q != '\n') q--;
            }
            text_put(&t, q);
        } else if (lines.data != NULL) {
            text_put(&t, lines.data);
        }
        free(lines.data);
    }
    if (hidden > 0) {
        text_printf(&t, "\n  (%d frame%s in the standard library hidden: --full-trace shows %s)", hidden, hidden == 1 ? "" : "s", hidden == 1 ? "it" : "them");
    }
    add_hint(&t, message);
    free(frames);
    free(shown);
    return t.data;
}

_Noreturn void zyn_error(const char* kind, const char* message, int line) {
    char* whole = shown_later(false) ? describe_error(kind, message, line) : NULL;
    throw((Thrown){strdup(message), whole, false, 0});
}

/* A where condition failed. [at] is where the value came from: "file.zyn:12:5" */
_Noreturn void zs_fn___whereFailed__ss(ZynString* message, ZynString* at, int line) {
    const char* colon = NULL;
    /* The line's colon: the last but one */
    const char* last = strrchr(at->data, ':');
    for (const char* c = at->data; last != NULL && c < last; c++) {
        if (*c == ':') colon = c;
    }
    if (colon != NULL) {
        size_t n = (size_t)(colon - at->data);
        int f = 0;
        for (int i = 1; i < zyn_nfiles; i++) {
            if (strlen(zyn_files[i]) == n && strncmp(zyn_files[i], at->data, n) == 0) f = i;
        }
        line = f * ZYN_FILE_LINES + atoi(colon + 1);
    }
    zyn_error("Runtime error", message->data, line);
}

_Noreturn void zyn_not_declared(const char* name, int line) {
    char message[250];
    snprintf(message, sizeof message, "'%.100s' is used before it has a value: the line that declares it hasn't run yet", name);
    zyn_error("Runtime error", message, line);
}

_Noreturn void zyn_overflow(int line) {
    zyn_error("Runtime error", "Int overflow: the result is too large", line);
}

_Noreturn void zyn_bad_shift(int64_t n, int line) {
    char message[80];
    snprintf(message, sizeof message, "Can't shift by a negative number of bits (%lld)", (long long)n);
    zyn_error("Runtime error", message, line);
}

_Noreturn void zyn_stack_overflow(int line) {
    zyn_error("Runtime error", "Stack overflow. Is there a recursion without an end?", line);
}

/* ---- Strings ---- */

ZynString* zyn_string(const char* bytes, int64_t len) {
    ZynString* s = zyn_alloc_atomic(sizeof(ZynString) + (size_t)len + 1);
    s->len = len;
    s->chars = -1;
    s->seen = 0;
    memcpy(s->data, bytes, (size_t)len);
    s->data[len] = '\0';
    return s;
}

ZynString* zyn_lit(ZynString** cache, const char* bytes, int64_t len) {
    ZynString* s = __atomic_load_n(cache, __ATOMIC_ACQUIRE);
    if (s == NULL) {
        s = zyn_string(bytes, len);
        __atomic_store_n(cache, s, __ATOMIC_RELEASE); /* two threads may both make it: either is fine */
    }
    return s;
}

ZynString* zyn_concat(ZynString* a, ZynString* b) {
    ZynString* s = zyn_alloc_atomic(sizeof(ZynString) + (size_t)(a->len + b->len) + 1);
    s->len = a->len + b->len;
    s->chars = a->chars >= 0 && b->chars >= 0 ? a->chars + b->chars : -1;
    s->seen = 0;
    memcpy(s->data, a->data, (size_t)a->len);
    memcpy(s->data + a->len, b->data, (size_t)b->len);
    s->data[s->len] = '\0';
    return s;
}

bool zyn_str_eq(ZynString* a, ZynString* b) {
    return a == b || (a->len == b->len && memcmp(a->data, b->data, (size_t)a->len) == 0);
}

int zyn_str_cmp(ZynString* a, ZynString* b) {
    int64_t n = a->len < b->len ? a->len : b->len;
    int c = memcmp(a->data, b->data, (size_t)n);
    if (c != 0) return c;
    return a->len < b->len ? -1 : (a->len > b->len ? 1 : 0);
}

ZynString* zyn_str_int(int64_t n) {
    char buf[32];
    int len = snprintf(buf, sizeof buf, "%lld", (long long)n);
    return zyn_string(buf, len);
}

/**
 * Formats a Float exactly like Java's Double.toString (and so like the interpreter):
 * the shortest digits that read back as the same number, as 123.45 between 0.001 and 10 million,
 * and as 1.2345E7 outside that.
 */
ZynString* zyn_str_float(double d) {
    if (isnan(d)) return zyn_string("NaN", 3);
    if (isinf(d)) return d > 0 ? zyn_string("Infinity", 8) : zyn_string("-Infinity", 9);
    if (d == 0) return signbit(d) ? zyn_string("-0.0", 4) : zyn_string("0.0", 3);

    char sci[40];
    for (int precision = 1; precision <= 17; precision++) {
        snprintf(sci, sizeof sci, "%.*e", precision - 1, d);
        if (strtod(sci, NULL) == d) break;
    }
    /* sci looks like -1.2345e+05: split into sign, digits and exponent */
    const char* p = sci;
    bool negative = *p == '-';
    if (negative) p++;
    char digits[24];
    int nd = 0;
    while (*p != 'e') {
        if (*p != '.') digits[nd++] = *p;
        p++;
    }
    int exponent = atoi(p + 1);
    while (nd > 1 && digits[nd - 1] == '0') nd--; /* drop trailing zeros */

    char out[64];
    int o = 0;
    if (negative) out[o++] = '-';
    double magnitude = fabs(d);
    if (magnitude >= 1e-3 && magnitude < 1e7) {
        if (exponent >= 0) {
            for (int i = 0; i <= exponent; i++) out[o++] = i < nd ? digits[i] : '0';
            out[o++] = '.';
            if (nd > exponent + 1) {
                for (int i = exponent + 1; i < nd; i++) out[o++] = digits[i];
            } else {
                out[o++] = '0';
            }
        } else {
            out[o++] = '0';
            out[o++] = '.';
            for (int i = 0; i < -exponent - 1; i++) out[o++] = '0';
            for (int i = 0; i < nd; i++) out[o++] = digits[i];
        }
    } else {
        out[o++] = digits[0];
        out[o++] = '.';
        if (nd > 1) {
            for (int i = 1; i < nd; i++) out[o++] = digits[i];
        } else {
            out[o++] = '0';
        }
        o += snprintf(out + o, sizeof out - (size_t)o, "E%d", exponent);
    }
    return zyn_string(out, o);
}

ZynString* zyn_str_bool(bool b) {
    return b ? zyn_string("true", 4) : zyn_string("false", 5);
}

ZynString* zyn_str_char(uint32_t c) {
    char buf[4];
    int n;
    if (c < 0x80) {
        buf[0] = (char)c;
        n = 1;
    } else if (c < 0x800) {
        buf[0] = (char)(0xC0 | (c >> 6));
        buf[1] = (char)(0x80 | (c & 0x3F));
        n = 2;
    } else if (c < 0x10000) {
        buf[0] = (char)(0xE0 | (c >> 12));
        buf[1] = (char)(0x80 | ((c >> 6) & 0x3F));
        buf[2] = (char)(0x80 | (c & 0x3F));
        n = 3;
    } else {
        buf[0] = (char)(0xF0 | (c >> 18));
        buf[1] = (char)(0x80 | ((c >> 12) & 0x3F));
        buf[2] = (char)(0x80 | ((c >> 6) & 0x3F));
        buf[3] = (char)(0x80 | (c & 0x3F));
        n = 4;
    }
    return zyn_string(buf, n);
}

ZynString* zyn_str_unit(void) {
    return zyn_string("Unit", 4);
}

/* A buffer bigger than this isn't kept once it's empty */
#define SCRATCH_KEPT (1024 * 1024)

void zyn_sb_init(ZynBuilder* sb) {
    sb->start = scratch_len;
    sb->len = 0;
}

void zyn_sb_add_bytes(ZynBuilder* sb, const char* bytes, int64_t len) {
    int64_t end = sb->start + sb->len;
    if (end + len > scratch_cap) {
        int64_t cap = scratch_cap < 256 ? 256 : scratch_cap;
        while (end + len > cap) cap *= 2;
        char* bigger = realloc(scratch, (size_t)cap);
        if (bigger == NULL) {
            fprintf(stderr, "Runtime error: out of memory\n");
            exit(70);
        }
        scratch = bigger;
        scratch_cap = cap;
    }
    memcpy(scratch + end, bytes, (size_t)len);
    sb->len += len;
    scratch_len = end + len;
}

void zyn_sb_add(ZynBuilder* sb, ZynString* s) {
    zyn_sb_add_bytes(sb, s->data, s->len);
}

/** Frees the thread's buffer: when the thread ends. (In WebAssembly a task runs inside the one that started it, which
    may be building a string.) */
void zyn_scratch_free(void) {
    if (scratch_len > 0) return;
    free(scratch);
    scratch = NULL;
    scratch_cap = 0;
}

ZynString* zyn_sb_done(ZynBuilder* sb) {
    ZynString* s = zyn_string(sb->len > 0 ? scratch + sb->start : "", sb->len);
    scratch_len = sb->start;
    if (scratch_len == 0 && scratch_cap > SCRATCH_KEPT) zyn_scratch_free();
    return s;
}

ZynString* zyn_text(int n, ZynString** parts) {
    int64_t len = 0, chars = 0;
    for (int i = 0; i < n; i++) {
        len += parts[i]->len;
        chars = chars < 0 || parts[i]->chars < 0 ? -1 : chars + parts[i]->chars;
    }
    ZynString* s = zyn_alloc_atomic(sizeof(ZynString) + (size_t)len + 1);
    s->len = len;
    s->chars = chars;
    char* to = s->data;
    for (int i = 0; i < n; i++) {
        memcpy(to, parts[i]->data, (size_t)parts[i]->len);
        to += parts[i]->len;
    }
    return s;
}

/* ---- Printing ---- */

void zyn_print(ZynString* s) {
    zyn_trace_so_far(zyn_traced);
    fwrite(s->data, 1, (size_t)s->len, stdout);
}

/* A line and its line break go out together, even when tasks print at the same time */
#ifdef _WIN32
#define lock_output() _lock_file(stdout)
#define unlock_output() _unlock_file(stdout)
#elif defined(__wasi__)
#define lock_output()
#define unlock_output()
#else
#define lock_output() flockfile(stdout)
#define unlock_output() funlockfile(stdout)
#endif

void zyn_println(ZynString* s) {
    zyn_trace_so_far(zyn_traced);
    lock_output();
    fwrite(s->data, 1, (size_t)s->len, stdout);
    fputc('\n', stdout);
    unlock_output();
}

void zyn_println_empty(void) {
    zyn_trace_so_far(zyn_traced);
    fputc('\n', stdout);
}

/* ---- Starting ---- */

static void (*program_run)(void);

/* The program, then waiting for the tasks it started */
static void run_program(void) {
    ZynFrame root = {"top level", 0, NULL};
    zyn_top = &root;
    const char* full = getenv("ZYN_FULL_TRACE");
    if (full != NULL && strcmp(full, "1") == 0) zyn_full_trace = true;
    program_run();
    if (zyn_before_end != NULL) zyn_before_end();
    zyn_tasks_wait_all();
    if (zyn_profiling) zyn_profile_thread_ends();
}

#ifdef _WIN32
static DWORD WINAPI run_thread(LPVOID unused) {
    (void)unused;
    zyn_gc_set_stack_base(__builtin_frame_address(0));
    run_program();
    return 0;
}
#else
static void* run_thread(void* unused) {
    (void)unused;
    zyn_gc_set_stack_base(__builtin_frame_address(0));
    run_program();
    return NULL;
}
#endif

int zyn_start(void (*run)(void)) {
    program_run = run;
    size_t stack = (size_t)512 * 1024 * 1024; /* deep recursion needs a big stack */
#ifdef _WIN32
    /* Windows prints UTF-8 correctly only when asked */
    SetConsoleOutputCP(CP_UTF8);
    /* Colors and other escape codes (std.terminal) work as they do elsewhere */
    {
        DWORD mode;
        HANDLE out = GetStdHandle(STD_OUTPUT_HANDLE);
        if (GetConsoleMode(out, &mode)) SetConsoleMode(out, mode | 0x0004 /* ENABLE_VIRTUAL_TERMINAL_PROCESSING */);
        HANDLE err = GetStdHandle(STD_ERROR_HANDLE);
        if (GetConsoleMode(err, &mode)) SetConsoleMode(err, mode | 0x0004);
    }
    /* "\n" is written as it is, not as "\r\n": output is the same on every system (and the compiler's C too) */
    _setmode(_fileno(stdout), _O_BINARY);
    _setmode(_fileno(stderr), _O_BINARY);
    HANDLE thread = CreateThread(NULL, stack, run_thread, NULL, STACK_SIZE_PARAM_IS_A_RESERVATION, NULL);
    if (thread == NULL) {
        zyn_gc_set_stack_base(__builtin_frame_address(0));
        run_program();
    } else {
        WaitForSingleObject(thread, INFINITE);
        CloseHandle(thread);
    }
#else
    pthread_attr_t attr;
    pthread_attr_init(&attr);
    pthread_attr_setstacksize(&attr, stack);
    pthread_t thread;
    if (pthread_create(&thread, &attr, run_thread, NULL) != 0) {
        zyn_gc_set_stack_base(__builtin_frame_address(0));
        run_program();
    } else {
        pthread_join(thread, NULL);
    }
#endif
    fflush(stdout);
    return exit_code;
}

/* ---- runCatching ---- */

static void catch_errors(ZynCatcher* c, int kind) {
    c->outer = catcher;
    c->kind = kind;
    c->scratch = scratch_len;
    c->showing = zyn_showing;
    c->traced = zyn_traced;
    c->profiled = zyn_profiling ? zyn_profile_top() : NULL;
}

/** Runs [action]; null if it went well, or the message of the runtime error that stopped it. */
ZynVal zs_fn___catch__v(ZynVal action, int line) {
    ZynCatcher frame;
    catch_errors(&frame, ZYN_CATCHES);
    int64_t depth = zyn_depth;
    ZynFrame* top = zyn_top;
    if (setjmp(frame.jump) == 0) {
        catcher = &frame;
        zyn_call(action, NULL, line);
        catcher = frame.outer;
        return ZYN_NULLV;
    }
    catcher = frame.outer;
    zyn_depth = depth;
    zyn_top = top;
    Thrown t = take_thrown();
    ZynVal message = zyn_v_str(zyn_string(t.message, (int64_t)strlen(t.message)));
    forget(t);
    return message;
}

/**
 * Runs [action], then [after], even if [action] fails: then the error goes on as it was, with where it happened,
 * once [after] has run. For cleanup in the standard library that must happen however a block ends.
 */
void zs_fn___ensure__vv(ZynVal action, ZynVal after, int line) {
    ZynCatcher frame;
    catch_errors(&frame, ZYN_CLEANS_UP);
    int64_t depth = zyn_depth;
    ZynFrame* top = zyn_top;
    if (setjmp(frame.jump) == 0) {
        catcher = &frame;
        zyn_call(action, NULL, line);
        catcher = frame.outer;
        zyn_call(after, NULL, line);
        return;
    }
    catcher = frame.outer;
    zyn_depth = depth;
    zyn_top = top;
    Thrown t = take_thrown();
    zyn_call(after, NULL, line);
    throw(t);
}

/**
 * Runs a task's [action] on this (new) thread. Null if it went well, or the message of the error that stopped it
 * (malloc'd), with the whole error (with where it happened) in [*full].
 */
char* zyn_run_task(ZynVal action, char** full) {
    /* The starter's catcher, where the task runs inside the one that started it */
    ZynCatcher* outer = catcher;
    ZynCatcher frame;
    catch_errors(&frame, ZYN_TASK);
    frame.outer = NULL;
    *full = NULL;
    zyn_showing = NULL;
    zyn_traced = 0;
    if (setjmp(frame.jump) == 0) {
        catcher = &frame;
        zyn_call(action, NULL, 0);
        catcher = outer;
        zyn_showing = frame.showing;
        zyn_traced = frame.traced;
        return NULL;
    }
    zyn_trace_so_far(0);
    catcher = outer;
    Thrown t = take_thrown();
    *full = t.whole;
    return t.message;
}

/* ---- defer ---- */

typedef struct ZynDefer {
    ZynVal block;
    struct ZynDefer* before;
} ZynDefer;

void zyn_defers_begin(ZynDefers* d) {
    catch_errors(&d->catcher, ZYN_CLEANS_UP);
    d->last = NULL;
    d->depth = zyn_depth;
    d->top = zyn_top;
    catcher = &d->catcher;
}

void zyn_defer(ZynDefers* d, ZynVal block) {
    ZynDefer* one = zyn_alloc(sizeof(ZynDefer));
    one->block = block;
    one->before = d->last;
    d->last = one;
}

/* (The catcher stays until they've all run: after an error in one, the others still run, and it goes on up) */
void zyn_defers_run(ZynDefers* d) {
    while (d->last != NULL) {
        ZynVal block = d->last->block;
        d->last = d->last->before;
        zyn_call(block, NULL, 0);
    }
    catcher = d->catcher.outer;
}

_Noreturn void zyn_defers_failed(ZynDefers* d) {
    /* (With some room, as the error may be a stack overflow) */
    zyn_depth = d->depth > 100 ? d->depth - 100 : 0;
    zyn_top = d->top;
    Thrown t = take_thrown();
    zyn_defers_run(d);
    throw(t);
}

/* ---- Tests ---- */

static void (*tests_init)(void);
static int64_t tests_count;
static const char* const* tests_names;
static void (*const* tests_fns)(void);
static const char* tests_file;

static void add_bytes(ZynBuilder* sb, const char* text) { zyn_sb_add_bytes(sb, text, (int64_t)strlen(text)); }

/** Runs each test, catching its errors, then prints the results like the interpreter does. */
static void (*tests_before)(void);
static void (*tests_after)(void);

void zyn_set_test_hooks(void (*before)(void), void (*after)(void)) {
    tests_before = before;
    tests_after = after;
}

/* The whole error that stopped a test */
static char* take_failure(void) {
    Thrown t = take_thrown();
    char* kept = zyn_alloc_atomic(strlen(t.whole) + 1);
    strcpy(kept, t.whole);
    forget(t);
    return kept;
}

static void run_tests(void) {
    tests_init();
    char** failures = zyn_alloc(sizeof(char*) * (size_t)(tests_count + 1));
    ZynFrame* root = zyn_top;
    for (int64_t i = 0; i < tests_count; i++) {
        /* The test's own frame, at the bottom of its errors' traces */
        char* name = malloc(strlen(tests_names[i]) + 8);
        sprintf(name, "test \"%s\"", tests_names[i]);
        ZynFrame frame = {name, 0, root};
        zyn_top = &frame;
        /* (The top level's own calls, before the tests, aren't part of their traces) */
        if (root != NULL) root->line = 0;
        ZynCatcher test;
        catcher = NULL;
        catch_errors(&test, ZYN_TEST);
        failures[i] = NULL;
        zyn_depth = 0;
        if (setjmp(test.jump) == 0) {
            catcher = &test;
            testing = true;
            if (tests_before != NULL) tests_before();
            tests_fns[i]();
        } else {
            failures[i] = take_failure();
        }
        /* afterEach runs whatever happened; if it fails, so does a test that passed */
        if (tests_after != NULL) {
            ZynCatcher cleanup;
            catcher = NULL;
            catch_errors(&cleanup, ZYN_TEST);
            zyn_depth = 0;
            frame.line = 0;
            zyn_top = &frame;
            if (setjmp(cleanup.jump) == 0) {
                catcher = &cleanup;
                testing = true;
                tests_after();
            } else {
                char* failure = take_failure();
                if (failures[i] == NULL) failures[i] = failure;
            }
        }
        catcher = NULL;
        testing = false;
        zyn_top = root;
        free(name);
    }
    ZynBuilder sb;
    zyn_sb_init(&sb);
    if (tests_count == 0) {
        add_bytes(&sb, "No tests in ");
        add_bytes(&sb, tests_file);
        add_bytes(&sb, ". Add some with: test \"name\" { ... }\n");
        zyn_print(zyn_sb_done(&sb));
        return;
    }
    char buf[64];
    snprintf(buf, sizeof buf, "Running %lld test%s in ", (long long)tests_count, tests_count == 1 ? "" : "s");
    add_bytes(&sb, buf);
    add_bytes(&sb, tests_file);
    add_bytes(&sb, "\n");
    int64_t failed = 0;
    for (int64_t i = 0; i < tests_count; i++) {
        add_bytes(&sb, failures[i] == NULL ? "  \xe2\x9c\x93 " : "  \xe2\x9c\x97 ");
        add_bytes(&sb, tests_names[i]);
        add_bytes(&sb, "\n");
        if (failures[i] == NULL) continue;
        failed++;
        /* The error, each line indented */
        add_bytes(&sb, "      ");
        for (const char* c = failures[i]; *c; c++) {
            zyn_sb_add_bytes(&sb, c, 1);
            if (*c == '\n') add_bytes(&sb, "      ");
        }
        add_bytes(&sb, "\n");
    }
    snprintf(buf, sizeof buf, "\n%lld passed, %lld failed\n", (long long)(tests_count - failed), (long long)failed);
    add_bytes(&sb, buf);
    zyn_print(zyn_sb_done(&sb));
    exit_code = failed == 0 ? 0 : 1;
}

int zyn_start_tests(void (*init)(void), int64_t count, const char* const* names, void (*const* fns)(void), const char* file) {
    tests_init = init;
    tests_count = count;
    tests_names = names;
    tests_fns = fns;
    tests_file = file;
    return zyn_start(run_tests);
}
