#include "zyn.h"

#include <setjmp.h>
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
static int exit_code = 0;

/*
 * Where an error jumps back to: the test that's running, or runCatching. They nest; the innermost catches.
 * A test keeps the whole error ("Runtime error: ...\n  --> file:line"), runCatching just its message.
 */
typedef struct Catcher {
    jmp_buf jump;
    struct Catcher* outer;
    bool test;
} Catcher;
/* Each thread has its own: a task's errors are its own */
static _Thread_local Catcher* catcher = NULL;
static _Thread_local char* caught = NULL;       /* the message, or the whole error for a test */
static _Thread_local char* caught_full = NULL;  /* the whole error */
static bool testing = false;

/** True while tests run (exit() is then an error in the test). */
bool zyn_testing(void) { return testing; }

/* ---- Errors ---- */

/* Set for an error that runCatching doesn't catch: exit() in a test */
static _Thread_local bool skip_run_catching = false;

_Noreturn void zyn_test_error(const char* message, int line) {
    skip_run_catching = true;
    zyn_error("Runtime error", message, line);
}

_Noreturn void zyn_error(const char* kind, const char* message, int line) {
    /* Lines of imported files carry the file's number: ZYN_LINE(file, line) */
    int f = line / ZYN_FILE_LINES;
    const char* file = f > 0 && f < zyn_nfiles ? zyn_files[f] : zyn_file;
    line %= ZYN_FILE_LINES;
    Catcher* c = catcher;
    if (skip_run_catching) {
        while (c != NULL && !c->test) c = c->outer;
        skip_run_catching = false;
    }
    if (c != NULL) {
        free(caught);
        free(caught_full);
        int n = snprintf(NULL, 0, "%s: %s\n  --> %s:%d", kind, message, file, line);
        caught_full = malloc((size_t)n + 1);
        snprintf(caught_full, (size_t)n + 1, "%s: %s\n  --> %s:%d", kind, message, file, line);
        if (c->test) {
            caught = malloc((size_t)n + 1);
            strcpy(caught, caught_full);
        } else {
            caught = malloc(strlen(message) + 1);
            strcpy(caught, message);
        }
        catcher = c;
        longjmp(c->jump, 1);
    }
    fflush(stdout);
    fprintf(stderr, "%s: %s\n  --> %s:%d\n", kind, message, file, line);
    fflush(stderr);
    exit(70);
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
    return a->len == b->len && memcmp(a->data, b->data, (size_t)a->len) == 0;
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

void zyn_sb_init(ZynBuilder* sb) {
    sb->cap = 64;
    sb->len = 0;
    sb->buf = zyn_alloc_atomic((size_t)sb->cap);
}

void zyn_sb_add_bytes(ZynBuilder* sb, const char* bytes, int64_t len) {
    if (sb->len + len > sb->cap) {
        while (sb->len + len > sb->cap) sb->cap *= 2;
        char* bigger = zyn_alloc_atomic((size_t)sb->cap);
        memcpy(bigger, sb->buf, (size_t)sb->len);
        zyn_free(sb->buf);
        sb->buf = bigger;
    }
    memcpy(sb->buf + sb->len, bytes, (size_t)len);
    sb->len += len;
}

void zyn_sb_add(ZynBuilder* sb, ZynString* s) {
    zyn_sb_add_bytes(sb, s->data, s->len);
}

ZynString* zyn_sb_done(ZynBuilder* sb) {
    ZynString* s = zyn_string(sb->buf, sb->len);
    zyn_free(sb->buf);
    return s;
}

/* ---- Printing ---- */

void zyn_print(ZynString* s) {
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
    lock_output();
    fwrite(s->data, 1, (size_t)s->len, stdout);
    fputc('\n', stdout);
    unlock_output();
}

void zyn_println_empty(void) {
    fputc('\n', stdout);
}

/* ---- Starting ---- */

static void (*program_run)(void);

/* The program, then waiting for the tasks it started */
static void run_program(void) {
    program_run();
    zyn_tasks_wait_all();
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

/** Runs [action]; null if it went well, or the message of the runtime error that stopped it. */
ZynVal zs_fn___catch__v(ZynVal action, int line) {
    Catcher frame;
    frame.outer = catcher;
    frame.test = false;
    int64_t depth = zyn_depth;
    if (setjmp(frame.jump) == 0) {
        catcher = &frame;
        zyn_call(action, NULL, line);
        catcher = frame.outer;
        return ZYN_NULLV;
    }
    catcher = frame.outer;
    zyn_depth = depth;
    return zyn_v_str(zyn_string(caught, (int64_t)strlen(caught)));
}

/**
 * Runs a task's [action] on this (new) thread. Null if it went well, or the message of the error that stopped it
 * (malloc'd), with the whole error (with where it happened) in [*full].
 */
char* zyn_run_task(ZynVal action, char** full) {
    Catcher frame;
    frame.outer = NULL;
    frame.test = false;
    *full = NULL;
    if (setjmp(frame.jump) == 0) {
        catcher = &frame;
        zyn_call(action, NULL, 0);
        catcher = NULL;
        return NULL;
    }
    catcher = NULL;
    char* message = caught;
    *full = caught_full;
    caught = NULL;
    caught_full = NULL;
    return message;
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

static void run_tests(void) {
    tests_init();
    char** failures = zyn_alloc(sizeof(char*) * (size_t)(tests_count + 1));
    for (int64_t i = 0; i < tests_count; i++) {
        Catcher test;
        test.outer = NULL;
        test.test = true;
        failures[i] = NULL;
        zyn_depth = 0;
        if (setjmp(test.jump) == 0) {
            catcher = &test;
            testing = true;
            if (tests_before != NULL) tests_before();
            tests_fns[i]();
        } else {
            failures[i] = zyn_alloc_atomic(strlen(caught) + 1);
            strcpy(failures[i], caught);
        }
        /* afterEach runs whatever happened; if it fails, so does a test that passed */
        if (tests_after != NULL) {
            Catcher cleanup;
            cleanup.outer = NULL;
            cleanup.test = true;
            zyn_depth = 0;
            if (setjmp(cleanup.jump) == 0) {
                catcher = &cleanup;
                testing = true;
                tests_after();
            } else if (failures[i] == NULL) {
                failures[i] = zyn_alloc_atomic(strlen(caught) + 1);
                strcpy(failures[i], caught);
            }
        }
        catcher = NULL;
        testing = false;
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
