/*
 * The system for native programs: files and folders, running other programs, the environment, exit.
 * Mirrors the "system" part of Std.java: same results, same messages. POSIX and Windows.
 */
#define _POSIX_C_SOURCE 200809L
#define _CRT_RAND_S
#define _DEFAULT_SOURCE
/* macOS hides some of what's used here (like _SC_NPROCESSORS_ONLN) in strict POSIX mode */
#define _DARWIN_C_SOURCE
#include "zyn.h"

#include <errno.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#ifndef __wasi__
#include <signal.h>
#endif
#include <time.h>

#ifdef _WIN32
#include <windows.h>
#include <fcntl.h>
#include <io.h>
#else
#include <dirent.h>
#include <fcntl.h>
#include <unistd.h>
#include <pthread.h>
#ifndef __wasi__
#include <poll.h>
#include <signal.h>
#include <spawn.h>
#include <sys/wait.h>
#include <sys/ioctl.h>
#include <termios.h>
#endif
extern char** environ;
#ifdef __APPLE__
#include <mach-o/dyld.h>
#endif
#endif

bool zyn_testing(void);

/* ---- Helpers ---- */

static ZynString* str(const char* text) { return zyn_string(text, (int64_t)strlen(text)); }

/** A message made of pieces, like "'" + path + "' doesn't exist". The pieces end with NULL. */
static ZynString* message(const char* first, ...) {
    ZynBuilder sb;
    zyn_sb_init(&sb);
    va_list ap;
    va_start(ap, first);
    for (const char* p = first; p != NULL; p = va_arg(ap, const char*)) zyn_sb_add_bytes(&sb, p, (int64_t)strlen(p));
    va_end(ap);
    return zyn_sb_done(&sb);
}

/** ["err", message] */
static ZynVal err_list(ZynString* m) {
    ZynList* l = zyn_list_new(2);
    zyn_list_push(l, zyn_v_str(str("err")));
    zyn_list_push(l, zyn_v_str(m));
    return zyn_v_list(l);
}

/** ["ok", exit code], from __runAttached. */
static ZynVal exit_code_list(long code) {
    char number[24];
    snprintf(number, sizeof number, "%ld", code);
    ZynList* l = zyn_list_new(2);
    zyn_list_push(l, zyn_v_str(str("ok")));
    zyn_list_push(l, zyn_v_str(str(number)));
    return zyn_v_list(l);
}

static int compare_names(const void* a, const void* b) {
    ZynString* x = zyn_as_str(*(const ZynVal*)a);
    ZynString* y = zyn_as_str(*(const ZynVal*)b);
    int64_t n = x->len < y->len ? x->len : y->len;
    int c = memcmp(x->data, y->data, (size_t)n);
    return c != 0 ? c : (x->len < y->len ? -1 : x->len > y->len ? 1 : 0);
}

/** errno as a reason, like Java's: "permission denied", ... */
static const char* reason(int e) {
    if (e == EACCES || e == EPERM) return "permission denied";
    return strerror(e);
}

/* ---- Exit and the environment ---- */

_Noreturn void zs_fn_exit__i(int64_t code, int line) {
    if (zyn_testing()) {
        char m[80];
        snprintf(m, sizeof m, "exit(%lld) was called in a test", (long long)code);
        zyn_test_error(m, line);
    }
    zyn_exit((int)code);
}

_Noreturn void zs_fn___exit__i(int64_t code, int line) { zs_fn_exit__i(code, line); }

void zs_fn___eprint__s(ZynString* text, int line) {
    (void)line;
    fflush(stdout); // keeps the order of what was printed
    fwrite(text->data, 1, (size_t)text->len, stderr);
    fflush(stderr);
}

/* ---- Reading the input ---- */

/* Shows what was printed so far (a prompt, say) before waiting for input. On Windows, the input is read as bytes,
 * so "\r\n" isn't turned into "\n" and readInput(n) reads exactly n bytes, as everywhere else. */
static void start_reading(void) {
    static bool started = false;
    fflush(stdout);
    if (!started) {
#ifdef _WIN32
        _setmode(_fileno(stdin), _O_BINARY);
#endif
        started = true;
    }
}

/* The input is read through this buffer (not stdio's), so inputReady can tell whether a read would wait.
   Tasks take turns with it: in_lock is held while reading. */
static char in_buf[65536];
static size_t in_pos = 0, in_len = 0;
static bool in_ended = false;
static ZynMutex in_lock;

/* Processes started with startProcess: procs_lock is held while the list changes or is read */
static ZynMutex procs_lock;

__attribute__((constructor)) static void init_locks(void) {
    zyn_mutex_init(&in_lock);
    zyn_mutex_init(&procs_lock);
}

static _Noreturn void cant_read(int line) {
    char m[300];
    snprintf(m, sizeof m, "Can't read the input: %s", strerror(errno));
    zyn_mutex_unlock(&in_lock);
    zyn_error("Runtime error", m, line);
}

/* Reads more of the input into the buffer: false at its end. An error ends the program */
static bool in_fill(int line) {
    if (in_ended) return false;
    for (;;) {
        bool parked = zyn_park();
#ifdef _WIN32
        int n = _read(0, in_buf, (unsigned)sizeof in_buf);
#else
        ssize_t n = read(0, in_buf, sizeof in_buf);
#endif
        int e = errno;
        zyn_unpark(parked);
        errno = e;
        if (n > 0) {
            in_pos = 0;
            in_len = (size_t)n;
            return true;
        }
        if (n == 0) {
            in_ended = true;
            return false;
        }
        if (errno == EINTR) continue;
#ifdef _WIN32
        /* A pipe whose writer is gone */
        if (errno == EPIPE) {
            in_ended = true;
            return false;
        }
#endif
        cant_read(line);
    }
}

static int in_getc(int line) {
    if (in_pos == in_len && !in_fill(line)) return EOF;
    return (unsigned char)in_buf[in_pos++];
}

ZynVal zs_fn_readLine__(int line) {
    zyn_mutex_lock(&in_lock);
    start_reading();
    int c = in_getc(line);
    if (c == EOF) {
        zyn_mutex_unlock(&in_lock);
        return ZYN_NULLV;
    }
    size_t cap = 128, n = 0;
    char* buf = malloc(cap);
    while (c != EOF && c != '\n') {
        if (n == cap) buf = realloc(buf, cap *= 2);
        buf[n++] = (char)c;
        c = in_getc(line);
    }
    if (n > 0 && buf[n - 1] == '\r') n--;
    zyn_mutex_unlock(&in_lock);
    ZynString* s = zyn_outside_text(buf, (int64_t)n);
    free(buf);
    return zyn_v_str(s);
}

ZynString* zs_fn_readInput__(int line) {
    zyn_mutex_lock(&in_lock);
    start_reading();
    ZynBuilder sb;
    zyn_sb_init(&sb);
    while (in_pos < in_len || in_fill(line)) {
        zyn_sb_add_bytes(&sb, in_buf + in_pos, (int64_t)(in_len - in_pos));
        in_pos = in_len;
    }
    zyn_mutex_unlock(&in_lock);
    return zyn_checked_text(zyn_sb_done(&sb));
}

ZynVal zs_fn_readInput__i(int64_t byteCount, int line) {
    if (byteCount < 0 || byteCount > ((int64_t)1 << 40)) {
        char m[100];
        snprintf(m, sizeof m, "readInput can't read %lld bytes", (long long)byteCount);
        zyn_error("Runtime error", m, line);
    }
    zyn_mutex_lock(&in_lock);
    start_reading();
    char* buf = malloc(byteCount > 0 ? (size_t)byteCount : 1);
    size_t got = 0;
    while (got < (size_t)byteCount && (in_pos < in_len || in_fill(line))) {
        size_t take = in_len - in_pos;
        if (take > (size_t)byteCount - got) take = (size_t)byteCount - got;
        memcpy(buf + got, in_buf + in_pos, take);
        in_pos += take;
        got += take;
    }
    zyn_mutex_unlock(&in_lock);
    if (got < (size_t)byteCount) {
        free(buf);
        return ZYN_NULLV;
    }
    ZynString* s = zyn_outside_text(buf, byteCount);
    free(buf);
    return zyn_v_str(s);
}

/* True if reading the input won't wait: some of it is there, or it has ended */
bool zs_fn_inputReady__(int line) {
    (void)line;
    /* A program asking is waiting for an answer to what it wrote: send that first */
    fflush(stdout);
    zyn_mutex_lock(&in_lock);
    bool ready = in_pos < in_len || in_ended;
    zyn_mutex_unlock(&in_lock);
    if (ready) return true;
#ifdef _WIN32
    HANDLE h = GetStdHandle(STD_INPUT_HANDLE);
    switch (GetFileType(h)) {
        case FILE_TYPE_PIPE: {
            DWORD available = 0;
            /* Fails once the writer is gone: then a read gives the end at once */
            if (!PeekNamedPipe(h, NULL, 0, NULL, &available, NULL)) return true;
            return available > 0;
        }
        case FILE_TYPE_CHAR:
            return WaitForSingleObject(h, 0) == WAIT_OBJECT_0;
        default:
            return true;
    }
#elif defined(__wasi__)
    return true;
#else
    struct pollfd fd = {0, POLLIN, 0};
    int n;
    do {
        n = poll(&fd, 1, 0);
    } while (n < 0 && errno == EINTR);
    return n != 0;
#endif
}

/* ---- The terminal ---- */

/** True if the output goes to a terminal (not a file or a pipe). */
bool zs_fn_isTerminal__(int line) {
    (void)line;
#ifdef _WIN32
    DWORD mode;
    return GetConsoleMode(GetStdHandle(STD_OUTPUT_HANDLE), &mode) != 0;
#elif defined(__wasi__)
    return false;
#else
    return isatty(1) == 1;
#endif
}

/**
 * Reads a line like readLine, without showing what's typed when the input is a terminal (for passwords). The
 * newline the typing would have shown is written after it.
 */
ZynVal zs_fn___readHiddenLine__(int line) {
    fflush(stdout);
#ifdef _WIN32
    HANDLE h = GetStdHandle(STD_INPUT_HANDLE);
    DWORD mode;
    bool hidden = GetConsoleMode(h, &mode) && SetConsoleMode(h, mode & ~(DWORD)ENABLE_ECHO_INPUT);
    ZynVal typed = zs_fn_readLine__(line);
    if (hidden) {
        SetConsoleMode(h, mode);
        fputs("\n", stdout);
        fflush(stdout);
    }
    return typed;
#elif defined(__wasi__)
    return zs_fn_readLine__(line);
#else
    struct termios before;
    bool hidden = isatty(0) && tcgetattr(0, &before) == 0;
    if (hidden) {
        struct termios quiet = before;
        quiet.c_lflag &= ~(tcflag_t)ECHO;
        quiet.c_lflag |= ECHONL;
        hidden = tcsetattr(0, TCSAFLUSH, &quiet) == 0;
    }
    ZynVal typed = zs_fn_readLine__(line);
    if (hidden) tcsetattr(0, TCSAFLUSH, &before);
    return typed;
#endif
}

/** The terminal's columns and rows, or an empty list when there's no terminal to ask. */
ZynVal zs_fn___terminalSize__(int line) {
    (void)line;
    ZynList* l = zyn_list_new(2);
    int64_t columns = 0, rows = 0;
#ifdef _WIN32
    CONSOLE_SCREEN_BUFFER_INFO info;
    if (GetConsoleScreenBufferInfo(GetStdHandle(STD_OUTPUT_HANDLE), &info)) {
        columns = info.srWindow.Right - info.srWindow.Left + 1;
        rows = info.srWindow.Bottom - info.srWindow.Top + 1;
    }
#elif !defined(__wasi__)
    struct winsize ws;
    for (int fd = 1; fd >= 0 && columns == 0; fd = fd == 1 ? 2 : fd == 2 ? 0 : -1) {
        if (ioctl(fd, TIOCGWINSZ, &ws) == 0 && ws.ws_col > 0) {
            columns = ws.ws_col;
            rows = ws.ws_row;
        }
    }
#endif
    if (columns > 0) {
        zyn_list_push(l, zyn_v_int(columns));
        zyn_list_push(l, zyn_v_int(rows));
    }
    return zyn_v_list(l);
}

uint32_t zs_int_toChar__(int64_t n, int line) {
    if (n < 0 || n > 0x10FFFF || (n >= 0xD800 && n <= 0xDFFF)) {
        char m[80];
        snprintf(m, sizeof m, "%lld isn't a character code", (long long)n);
        zyn_error("Runtime error", m, line);
    }
    return (uint32_t)n;
}

ZynString* zs_int_toCharString__(int64_t n, int line) { return zyn_str_char(zs_int_toChar__(n, line)); }

#ifdef _WIN32

/* ---- Windows: paths are UTF-8 in Zyn, UTF-16 for Windows ---- */

static wchar_t* wide(const char* s) {
    int n = MultiByteToWideChar(CP_UTF8, 0, s, -1, NULL, 0);
    wchar_t* w = zyn_alloc_atomic(sizeof(wchar_t) * (size_t)(n > 0 ? n : 1));
    if (n > 0) MultiByteToWideChar(CP_UTF8, 0, s, -1, w, n); else w[0] = 0;
    return w;
}

static ZynString* narrow(const wchar_t* w, int len) {
    int n = WideCharToMultiByte(CP_UTF8, 0, w, len, NULL, 0, NULL, NULL);
    char* buf = zyn_alloc_atomic((size_t)n + 1);
    WideCharToMultiByte(CP_UTF8, 0, w, len, buf, n, NULL, NULL);
    return zyn_string(buf, n);
}

static const char* win_reason(DWORD e) {
    if (e == ERROR_ACCESS_DENIED) return "permission denied";
    static char buf[256];
    DWORD n = FormatMessageA(FORMAT_MESSAGE_FROM_SYSTEM | FORMAT_MESSAGE_IGNORE_INSERTS, NULL, e, 0, buf, sizeof buf, NULL);
    while (n > 0 && (buf[n - 1] == '\n' || buf[n - 1] == '\r' || buf[n - 1] == '.')) buf[--n] = 0;
    if (n == 0) snprintf(buf, sizeof buf, "error %lu", (unsigned long)e);
    return buf;
}

static DWORD attributes(ZynString* path) { return GetFileAttributesW(wide(path->data)); }

/* True for "" (this program's folder) or a folder */
static bool is_folder(ZynString* folder) {
    if (folder->len == 0) return true;
    DWORD a = attributes(folder);
    return a != INVALID_FILE_ATTRIBUTES && (a & FILE_ATTRIBUTE_DIRECTORY);
}

ZynVal zs_fn_executablePath__(int line) {
    (void)line;
    wchar_t path[32768];
    DWORD n = GetModuleFileNameW(NULL, path, 32768);
    if (n == 0 || n >= 32768) return ZYN_NULLV;
    return zyn_v_str(narrow(path, (int)n));
}

ZynVal zs_fn_env__s(ZynString* name, int line) {
    (void)line;
    wchar_t* w = wide(name->data);
    DWORD n = GetEnvironmentVariableW(w, NULL, 0);
    if (n == 0) return ZYN_NULLV;
    wchar_t* value = zyn_alloc_atomic(sizeof(wchar_t) * n);
    DWORD len = GetEnvironmentVariableW(w, value, n);
    return zyn_v_str(narrow(value, (int)len));
}

bool zs_fn_fileExists__s(ZynString* path, int line) { (void)line; return attributes(path) != INVALID_FILE_ATTRIBUTES; }

bool zs_fn_isDirectory__s(ZynString* path, int line) {
    (void)line;
    DWORD a = attributes(path);
    return a != INVALID_FILE_ATTRIBUTES && (a & FILE_ATTRIBUTE_DIRECTORY);
}

static bool parent_missing(ZynString* path) {
    int64_t cut = -1;
    for (int64_t i = 0; i < path->len; i++) if (path->data[i] == '/' || path->data[i] == '\\') cut = i;
    if (cut <= 0 || (cut == 2 && path->data[1] == ':')) return false;
    ZynString* parent = zyn_string(path->data, cut);
    DWORD a = attributes(parent);
    return a == INVALID_FILE_ATTRIBUTES || !(a & FILE_ATTRIBUTE_DIRECTORY);
}

static FILE* open_file(ZynString* path, const wchar_t* mode) { return _wfopen(wide(path->data), mode); }

ZynVal zs_fn___listFiles__s(ZynString* path, int line) {
    (void)line;
    DWORD a = attributes(path);
    if (a == INVALID_FILE_ATTRIBUTES) return err_list(message("'", path->data, "' doesn't exist", NULL));
    if (!(a & FILE_ATTRIBUTE_DIRECTORY)) return err_list(message("'", path->data, "' isn't a folder", NULL));
    ZynString* pattern = message(path->data, "\\*", NULL);
    WIN32_FIND_DATAW found;
    HANDLE h = FindFirstFileW(wide(pattern->data), &found);
    ZynList* names = zyn_list_new(16);
    if (h != INVALID_HANDLE_VALUE) {
        do {
            if (wcscmp(found.cFileName, L".") == 0 || wcscmp(found.cFileName, L"..") == 0) continue;
            zyn_list_push(names, zyn_v_str(narrow(found.cFileName, -1)));
            /* narrow() with -1 counts the closing 0: drop it */
            ZynString* last = zyn_as_str(names->items[names->len - 1]);
            if (last->len > 0 && last->data[last->len - 1] == 0) names->items[names->len - 1] = zyn_v_str(zyn_string(last->data, last->len - 1));
        } while (FindNextFileW(h, &found));
        FindClose(h);
    } else if (GetLastError() != ERROR_FILE_NOT_FOUND) {
        return err_list(message("Can't list '", path->data, "': ", win_reason(GetLastError()), NULL));
    }
    qsort(names->items, (size_t)names->len, sizeof(ZynVal), compare_names);
    ZynList* l = zyn_list_new(names->len + 1);
    zyn_list_push(l, zyn_v_str(str("ok")));
    for (int64_t i = 0; i < names->len; i++) zyn_list_push(l, names->items[i]);
    return zyn_v_list(l);
}

static bool make_one(const char* dir) {
    if (CreateDirectoryW(wide(dir), NULL)) return true;
    return GetLastError() == ERROR_ALREADY_EXISTS;
}

static int64_t is_separator(char c) { return c == '/' || c == '\\'; }

ZynVal zs_fn___makeDirectory__s(ZynString* path, int line) {
    (void)line;
    DWORD a = attributes(path);
    if (a != INVALID_FILE_ATTRIBUTES) {
        if (a & FILE_ATTRIBUTE_DIRECTORY) return ZYN_NULLV;
        return zyn_v_str(message("'", path->data, "' is a file, not a folder", NULL));
    }
    for (int64_t i = 1; i <= path->len; i++) {
        if (i < path->len && !is_separator(path->data[i])) continue;
        if (i == 2 && path->data[1] == ':') continue; /* C: */
        ZynString* part = zyn_string(path->data, i);
        if (!make_one(part->data)) return zyn_v_str(message("Can't make the folder '", path->data, "': ", win_reason(GetLastError()), NULL));
    }
    return ZYN_NULLV;
}

ZynVal zs_fn___deleteFile__s(ZynString* path, int line) {
    (void)line;
    DWORD a = attributes(path);
    if (a == INVALID_FILE_ATTRIBUTES) return zyn_v_str(message("'", path->data, "' doesn't exist", NULL));
    if (a & FILE_ATTRIBUTE_DIRECTORY) {
        if (RemoveDirectoryW(wide(path->data))) return ZYN_NULLV;
        if (GetLastError() == ERROR_DIR_NOT_EMPTY) return zyn_v_str(message("'", path->data, "' is a folder that isn't empty", NULL));
    } else if (DeleteFileW(wide(path->data))) {
        return ZYN_NULLV;
    }
    return zyn_v_str(message("Can't delete '", path->data, "': ", win_reason(GetLastError()), NULL));
}

ZynVal zs_fn___moveFile__ss(ZynString* from, ZynString* to, int line) {
    (void)line;
    if (MoveFileExW(wide(from->data), wide(to->data), MOVEFILE_REPLACE_EXISTING | MOVEFILE_COPY_ALLOWED)) return ZYN_NULLV;
    return zyn_v_str(message("Can't move '", from->data, "' to '", to->data, "': ", win_reason(GetLastError()), NULL));
}

/* Whether [path] is a link (a symbolic one, or a folder's junction). A file that's kept online has a reparse point too */
static bool is_link(ZynString* path) {
    WIN32_FIND_DATAW found;
    HANDLE h = FindFirstFileW(wide(path->data), &found);
    if (h == INVALID_HANDLE_VALUE) return false;
    FindClose(h);
    return (found.dwFileAttributes & FILE_ATTRIBUTE_REPARSE_POINT) &&
        (found.dwReserved0 == IO_REPARSE_TAG_SYMLINK || found.dwReserved0 == IO_REPARSE_TAG_MOUNT_POINT);
}

/* Finds which file on which disk [path] is */
static bool file_identity(ZynString* path, BY_HANDLE_FILE_INFORMATION* out) {
    HANDLE h = CreateFileW(wide(path->data), 0, FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE, NULL, OPEN_EXISTING, FILE_FLAG_BACKUP_SEMANTICS, NULL);
    if (h == INVALID_HANDLE_VALUE) return false;
    bool ok = GetFileInformationByHandle(h, out);
    CloseHandle(h);
    return ok;
}

static bool same_file(ZynString* a, ZynString* b) {
    BY_HANDLE_FILE_INFORMATION x, y;
    return file_identity(a, &x) && file_identity(b, &y) && x.dwVolumeSerialNumber == y.dwVolumeSerialNumber &&
        x.nFileIndexHigh == y.nFileIndexHigh && x.nFileIndexLow == y.nFileIndexLow;
}

ZynVal zs_fn___copyFile__ss(ZynString* from, ZynString* to, int line) {
    (void)line;
    if (CopyFileW(wide(from->data), wide(to->data), FALSE)) return ZYN_NULLV;
    DWORD e = GetLastError();
    if (e == ERROR_SHARING_VIOLATION && same_file(from, to)) return ZYN_NULLV; /* onto itself: there's nothing to do */
    return zyn_v_str(message("Can't copy '", from->data, "' to '", to->data, "': ", win_reason(e), NULL));
}

/* [size, when it last changed (ms), 1 for a link], or nothing if it isn't there */
ZynVal zs_fn___fileInfo__s(ZynString* path, int line) {
    (void)line;
    ZynList* l = zyn_list_new(3);
    WIN32_FILE_ATTRIBUTE_DATA d;
    if (GetFileAttributesExW(wide(path->data), GetFileExInfoStandard, &d)) {
        int64_t size = ((int64_t)d.nFileSizeHigh << 32) | d.nFileSizeLow;
        /* In 100 ns since 1601 */
        int64_t time = ((int64_t)d.ftLastWriteTime.dwHighDateTime << 32) | d.ftLastWriteTime.dwLowDateTime;
        zyn_list_push(l, zyn_v_int(size));
        zyn_list_push(l, zyn_v_int(time / 10000 - 11644473600000LL));
        zyn_list_push(l, zyn_v_int(is_link(path)));
    }
    return zyn_v_list(l);
}

/* ---- Windows: running programs ---- */

/** Adds [arg] to a command line, quoted the way programs' CommandLineToArgvW reads it back. */
static void add_argument(ZynBuilder* sb, ZynString* arg) {
    bool plain = arg->len > 0;
    for (int64_t i = 0; i < arg->len; i++) {
        char c = arg->data[i];
        if (c == ' ' || c == '\t' || c == '"' || c == '\n' || c == '\v') plain = false;
    }
    if (plain) { zyn_sb_add_bytes(sb, arg->data, arg->len); return; }
    zyn_sb_add_bytes(sb, "\"", 1);
    for (int64_t i = 0; i < arg->len; i++) {
        int64_t backslashes = 0;
        while (i < arg->len && arg->data[i] == '\\') { backslashes++; i++; }
        if (i == arg->len) {
            for (int64_t k = 0; k < backslashes * 2; k++) zyn_sb_add_bytes(sb, "\\", 1);
            break;
        }
        if (arg->data[i] == '"') {
            for (int64_t k = 0; k < backslashes * 2 + 1; k++) zyn_sb_add_bytes(sb, "\\", 1);
        } else {
            for (int64_t k = 0; k < backslashes; k++) zyn_sb_add_bytes(sb, "\\", 1);
        }
        zyn_sb_add_bytes(sb, &arg->data[i], 1);
    }
    zyn_sb_add_bytes(sb, "\"", 1);
}

typedef struct { HANDLE pipe; char* data; size_t len; size_t cap; } Reader;

static DWORD WINAPI read_all(LPVOID p) {
    Reader* r = p;
    for (;;) {
        if (r->len + 4096 > r->cap) {
            r->cap = r->cap * 2 + 8192;
            r->data = realloc(r->data, r->cap);
        }
        DWORD n = 0;
        if (!ReadFile(r->pipe, r->data + r->len, 4096, &n, NULL) || n == 0) break;
        r->len += n;
    }
    return 0;
}

ZynVal zs_fn___runCommand__vs(ZynVal command, ZynString* folder, int line) {
    (void)line;
    ZynList* items = command.p;
    if (items->len == 0) return err_list(str("The command is empty: it needs at least the program to run"));
    ZynString* name = zyn_as_str(items->items[0]);
    if (!is_folder(folder)) return err_list(message("Can't run '", name->data, "': there's no folder '", folder->data, "'", NULL));
    ZynBuilder sb;
    zyn_sb_init(&sb);
    for (int64_t i = 0; i < items->len; i++) {
        if (i > 0) zyn_sb_add_bytes(&sb, " ", 1);
        add_argument(&sb, zyn_as_str(items->items[i]));
    }
    ZynString* commandLine = zyn_sb_done(&sb);

    SECURITY_ATTRIBUTES inherit = {sizeof inherit, NULL, TRUE};
    HANDLE outRead, outWrite, errRead, errWrite;
    CreatePipe(&outRead, &outWrite, &inherit, 0);
    CreatePipe(&errRead, &errWrite, &inherit, 0);
    SetHandleInformation(outRead, HANDLE_FLAG_INHERIT, 0);
    SetHandleInformation(errRead, HANDLE_FLAG_INHERIT, 0);
    HANDLE nul = CreateFileW(L"NUL", GENERIC_READ, FILE_SHARE_READ | FILE_SHARE_WRITE, &inherit, OPEN_EXISTING, 0, NULL);

    STARTUPINFOW si;
    memset(&si, 0, sizeof si);
    si.cb = sizeof si;
    si.dwFlags = STARTF_USESTDHANDLES;
    si.hStdInput = nul;
    si.hStdOutput = outWrite;
    si.hStdError = errWrite;
    PROCESS_INFORMATION pi;
    fflush(stdout);
    BOOL started = CreateProcessW(NULL, wide(commandLine->data), NULL, NULL, TRUE, 0, NULL, folder->len > 0 ? wide(folder->data) : NULL, &si, &pi);
    DWORD startError = GetLastError();
    CloseHandle(outWrite);
    CloseHandle(errWrite);
    CloseHandle(nul);
    if (!started) {
        CloseHandle(outRead);
        CloseHandle(errRead);
        if (startError == ERROR_FILE_NOT_FOUND || startError == ERROR_PATH_NOT_FOUND) return err_list(message("Can't run '", name->data, "': it wasn't found", NULL));
        return err_list(message("Can't run '", name->data, "': ", win_reason(startError), NULL));
    }
    Reader out = {outRead, NULL, 0, 0}, err = {errRead, NULL, 0, 0};
    HANDLE errThread = CreateThread(NULL, 0, read_all, &err, 0, NULL);
    bool parked = zyn_park();
    read_all(&out);
    WaitForSingleObject(errThread, INFINITE);
    CloseHandle(errThread);
    WaitForSingleObject(pi.hProcess, INFINITE);
    zyn_unpark(parked);
    DWORD code = 0;
    GetExitCodeProcess(pi.hProcess, &code);
    CloseHandle(pi.hProcess);
    CloseHandle(pi.hThread);
    CloseHandle(outRead);
    CloseHandle(errRead);

    char number[24];
    snprintf(number, sizeof number, "%lu", (unsigned long)code);
    ZynList* l = zyn_list_new(4);
    zyn_list_push(l, zyn_v_str(str("ok")));
    zyn_list_push(l, zyn_v_str(str(number)));
    zyn_list_push(l, zyn_v_str(zyn_outside_text(out.data ? out.data : "", (int64_t)out.len)));
    zyn_list_push(l, zyn_v_str(zyn_outside_text(err.data ? err.data : "", (int64_t)err.len)));
    free(out.data);
    free(err.data);
    return zyn_v_list(l);
}

static BOOL WINAPI ignore_ctrl(DWORD kind) {
    return kind == CTRL_C_EVENT || kind == CTRL_BREAK_EVENT;
}

ZynVal zs_fn___runAttached__vs(ZynVal command, ZynString* folder, int line) {
    (void)line;
    ZynList* items = command.p;
    if (items->len == 0) return err_list(str("The command is empty: it needs at least the program to run"));
    ZynString* name = zyn_as_str(items->items[0]);
    if (!is_folder(folder)) return err_list(message("Can't run '", name->data, "': there's no folder '", folder->data, "'", NULL));
    ZynBuilder sb;
    zyn_sb_init(&sb);
    for (int64_t i = 0; i < items->len; i++) {
        if (i > 0) zyn_sb_add_bytes(&sb, " ", 1);
        add_argument(&sb, zyn_as_str(items->items[i]));
    }
    ZynString* commandLine = zyn_sb_done(&sb);

    STARTUPINFOW si;
    memset(&si, 0, sizeof si);
    si.cb = sizeof si;
    PROCESS_INFORMATION pi;
    fflush(stdout);
    fflush(stderr);
    if (!CreateProcessW(NULL, wide(commandLine->data), NULL, NULL, TRUE, 0, NULL, folder->len > 0 ? wide(folder->data) : NULL, &si, &pi)) {
        DWORD startError = GetLastError();
        if (startError == ERROR_FILE_NOT_FOUND || startError == ERROR_PATH_NOT_FOUND) return err_list(message("Can't run '", name->data, "': it wasn't found", NULL));
        return err_list(message("Can't run '", name->data, "': ", win_reason(startError), NULL));
    }
    /* Ctrl+C goes to the program too: this one waits for it to end */
    SetConsoleCtrlHandler(ignore_ctrl, TRUE);
    bool parked = zyn_park();
    WaitForSingleObject(pi.hProcess, INFINITE);
    zyn_unpark(parked);
    SetConsoleCtrlHandler(ignore_ctrl, FALSE);
    DWORD code = 0;
    GetExitCodeProcess(pi.hProcess, &code);
    CloseHandle(pi.hProcess);
    CloseHandle(pi.hThread);
    return exit_code_list((long)code);
}


/* A program started with startProcess (see "Processes" below) */
typedef struct {
    HANDLE process;
    HANDLE in;  /* its input; NULL once closed */
    HANDLE out; /* its output; NULL once closed */
    char* name;
    char* buf;
    size_t start, len, cap;
    bool ended; /* its output ended */
    bool waited;
    long code;
} Proc;

static ZynString* start_proc(ZynList* items, ZynString* folder, Proc* proc) {
    ZynString* name = zyn_as_str(items->items[0]);
    ZynBuilder sb;
    zyn_sb_init(&sb);
    for (int64_t i = 0; i < items->len; i++) {
        if (i > 0) zyn_sb_add_bytes(&sb, " ", 1);
        add_argument(&sb, zyn_as_str(items->items[i]));
    }
    ZynString* commandLine = zyn_sb_done(&sb);

    SECURITY_ATTRIBUTES inherit = {sizeof inherit, NULL, TRUE};
    HANDLE inRead, inWrite, outRead, outWrite;
    CreatePipe(&inRead, &inWrite, &inherit, 0);
    CreatePipe(&outRead, &outWrite, &inherit, 0);
    SetHandleInformation(inWrite, HANDLE_FLAG_INHERIT, 0);
    SetHandleInformation(outRead, HANDLE_FLAG_INHERIT, 0);

    STARTUPINFOW si;
    memset(&si, 0, sizeof si);
    si.cb = sizeof si;
    si.dwFlags = STARTF_USESTDHANDLES;
    si.hStdInput = inRead;
    si.hStdOutput = outWrite;
    si.hStdError = GetStdHandle(STD_ERROR_HANDLE);
    PROCESS_INFORMATION pi;
    fflush(stdout);
    fflush(stderr);
    BOOL started = CreateProcessW(NULL, wide(commandLine->data), NULL, NULL, TRUE, 0, NULL, folder->len > 0 ? wide(folder->data) : NULL, &si, &pi);
    DWORD startError = GetLastError();
    CloseHandle(inRead);
    CloseHandle(outWrite);
    if (!started) {
        CloseHandle(inWrite);
        CloseHandle(outRead);
        if (startError == ERROR_FILE_NOT_FOUND || startError == ERROR_PATH_NOT_FOUND) return message("Can't run '", name->data, "': it wasn't found", NULL);
        return message("Can't run '", name->data, "': ", win_reason(startError), NULL);
    }
    CloseHandle(pi.hThread);
    proc->process = pi.hProcess;
    proc->in = inWrite;
    proc->out = outRead;
    return NULL;
}

/* Bytes of its output: 0 at the end */
static long proc_read(Proc* p, char* into, size_t n) {
    DWORD got = 0;
    bool parked = zyn_park();
    BOOL ok = ReadFile(p->out, into, (DWORD)n, &got, NULL);
    zyn_unpark(parked);
    if (!ok) return 0;
    return (long)got;
}

/* NULL, or why it couldn't be written */
static const char* proc_write(Proc* p, const char* data, size_t n) {
    while (n > 0) {
        DWORD wrote = 0;
        bool parked = zyn_park();
        BOOL ok = WriteFile(p->in, data, (DWORD)n, &wrote, NULL);
        zyn_unpark(parked);
        if (!ok) {
            DWORD e = GetLastError();
            return e == ERROR_BROKEN_PIPE || e == ERROR_NO_DATA ? "it has stopped reading its input" : win_reason(e);
        }
        data += wrote;
        n -= wrote;
    }
    return NULL;
}

static void proc_close_input(Proc* p) {
    if (p->in != NULL) CloseHandle(p->in);
    p->in = NULL;
}

static void proc_close_output(Proc* p) {
    if (p->out != NULL) CloseHandle(p->out);
    p->out = NULL;
}

static long proc_wait(Proc* p) {
    bool parked = zyn_park();
    WaitForSingleObject(p->process, INFINITE);
    zyn_unpark(parked);
    DWORD code = 0;
    GetExitCodeProcess(p->process, &code);
    CloseHandle(p->process);
    return (long)code;
}

#define PROC_INPUT_CLOSED(p) ((p)->in == NULL)

#else

/* ---- POSIX ---- */

ZynVal zs_fn_executablePath__(int line) {
    (void)line;
    char* found = NULL;
#if defined(__APPLE__)
    char buf[4096];
    uint32_t size = sizeof buf;
    if (_NSGetExecutablePath(buf, &size) == 0) found = realpath(buf, NULL);
#elif defined(__linux__)
    found = realpath("/proc/self/exe", NULL);
#endif
    if (found == NULL) return ZYN_NULLV;
    ZynString* s = zyn_string(found, (int64_t)strlen(found));
    free(found);
    return zyn_v_str(s);
}

ZynVal zs_fn_env__s(ZynString* name, int line) {
    (void)line;
    const char* value = getenv(name->data);
    return value == NULL ? ZYN_NULLV : zyn_v_str(zyn_outside_text(value, (int64_t)strlen(value)));
}

bool zs_fn_fileExists__s(ZynString* path, int line) {
    (void)line;
    struct stat st;
    return stat(path->data, &st) == 0;
}

bool zs_fn_isDirectory__s(ZynString* path, int line) {
    (void)line;
    struct stat st;
    return stat(path->data, &st) == 0 && S_ISDIR(st.st_mode);
}

static bool parent_missing(ZynString* path) {
    int64_t cut = -1;
    for (int64_t i = 0; i < path->len; i++) if (path->data[i] == '/') cut = i;
    if (cut <= 0) return false;
    ZynString* parent = zyn_string(path->data, cut);
    struct stat st;
    return stat(parent->data, &st) != 0 || !S_ISDIR(st.st_mode);
}

static FILE* open_file(ZynString* path, const char* mode) { return fopen(path->data, mode); }

ZynVal zs_fn___listFiles__s(ZynString* path, int line) {
    (void)line;
    struct stat st;
    if (stat(path->data, &st) != 0) return err_list(message("'", path->data, "' doesn't exist", NULL));
    if (!S_ISDIR(st.st_mode)) return err_list(message("'", path->data, "' isn't a folder", NULL));
    DIR* d = opendir(path->data);
    if (d == NULL) return err_list(message("Can't list '", path->data, "': ", reason(errno), NULL));
    ZynList* names = zyn_list_new(16);
    struct dirent* e;
    while ((e = readdir(d)) != NULL) {
        if (strcmp(e->d_name, ".") == 0 || strcmp(e->d_name, "..") == 0) continue;
        zyn_list_push(names, zyn_v_str(str(e->d_name)));
    }
    closedir(d);
    qsort(names->items, (size_t)names->len, sizeof(ZynVal), compare_names);
    ZynList* l = zyn_list_new(names->len + 1);
    zyn_list_push(l, zyn_v_str(str("ok")));
    for (int64_t i = 0; i < names->len; i++) zyn_list_push(l, names->items[i]);
    return zyn_v_list(l);
}

ZynVal zs_fn___makeDirectory__s(ZynString* path, int line) {
    (void)line;
    struct stat st;
    if (stat(path->data, &st) == 0) {
        if (S_ISDIR(st.st_mode)) return ZYN_NULLV;
        return zyn_v_str(message("'", path->data, "' is a file, not a folder", NULL));
    }
    for (int64_t i = 1; i <= path->len; i++) {
        if (i < path->len && path->data[i] != '/') continue;
        ZynString* part = zyn_string(path->data, i);
        if (mkdir(part->data, 0777) != 0 && errno != EEXIST) {
            return zyn_v_str(message("Can't make the folder '", path->data, "': ", reason(errno), NULL));
        }
    }
    return ZYN_NULLV;
}

ZynVal zs_fn___deleteFile__s(ZynString* path, int line) {
    (void)line;
    struct stat st;
    if (lstat(path->data, &st) != 0) return zyn_v_str(message("'", path->data, "' doesn't exist", NULL));
    if (S_ISDIR(st.st_mode)) {
        if (rmdir(path->data) == 0) return ZYN_NULLV;
        if (errno == ENOTEMPTY || errno == EEXIST) return zyn_v_str(message("'", path->data, "' is a folder that isn't empty", NULL));
    } else if (unlink(path->data) == 0) {
        return ZYN_NULLV;
    }
    return zyn_v_str(message("Can't delete '", path->data, "': ", reason(errno), NULL));
}

/* Gives "" for a file on another disk, which can only be copied */
ZynVal zs_fn___moveFile__ss(ZynString* from, ZynString* to, int line) {
    (void)line;
    if (rename(from->data, to->data) == 0) return ZYN_NULLV;
    if (errno == EXDEV) return zyn_v_str(str(""));
    return zyn_v_str(message("Can't move '", from->data, "' to '", to->data, "': ", reason(errno), NULL));
}

/* The copy can be run if the file can: a new file gets its permissions */
static bool copy_file(const char* from, const char* to) {
    struct stat a, b;
    int in = open(from, O_RDONLY);
    if (in < 0) return false;
    if (fstat(in, &a) != 0) {
        close(in);
        return false;
    }
    if (stat(to, &b) == 0 && a.st_dev == b.st_dev && a.st_ino == b.st_ino) {
        close(in); /* onto itself: there's nothing to do */
        return true;
    }
    int out = open(to, O_WRONLY | O_CREAT | O_TRUNC, a.st_mode & 0777);
    if (out < 0) {
        int e = errno;
        close(in);
        errno = e;
        return false;
    }
    size_t size = 1 << 16;
    char* buf = malloc(size);
    bool ok = true;
    int e = 0;
    for (;;) {
        ssize_t n = read(in, buf, size);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) {
            ok = n == 0;
            e = errno;
            break;
        }
        for (ssize_t at = 0; at < n && ok;) {
            ssize_t written = write(out, buf + at, (size_t)(n - at));
            if (written < 0 && errno == EINTR) continue;
            if (written < 0) {
                ok = false;
                e = errno;
            } else {
                at += written;
            }
        }
        if (!ok) break;
    }
    free(buf);
    close(in);
    if (close(out) != 0 && ok) {
        ok = false;
        e = errno;
    }
    errno = e;
    return ok;
}

ZynVal zs_fn___copyFile__ss(ZynString* from, ZynString* to, int line) {
    (void)line;
    if (copy_file(from->data, to->data)) return ZYN_NULLV;
    return zyn_v_str(message("Can't copy '", from->data, "' to '", to->data, "': ", reason(errno), NULL));
}

/* [size, when it last changed (ms), 1 for a link], or nothing if it isn't there */
ZynVal zs_fn___fileInfo__s(ZynString* path, int line) {
    (void)line;
    ZynList* l = zyn_list_new(3);
    struct stat st, own;
    if (stat(path->data, &st) == 0) {
#ifdef __APPLE__
        struct timespec t = st.st_mtimespec;
#else
        struct timespec t = st.st_mtim;
#endif
        zyn_list_push(l, zyn_v_int((int64_t)st.st_size));
        zyn_list_push(l, zyn_v_int((int64_t)t.tv_sec * 1000 + t.tv_nsec / 1000000));
        zyn_list_push(l, zyn_v_int(lstat(path->data, &own) == 0 && S_ISLNK(own.st_mode)));
    }
    return zyn_v_list(l);
}

/* ---- POSIX: running programs ---- */

#ifdef __wasi__
/* WebAssembly (the docs site's playground) has no other programs to run */

#define NO_PROCESSES "The playground can't run other programs: run this with zyn on your computer"

static bool is_folder(ZynString* folder) {
    struct stat st;
    return folder->len == 0 || (stat(folder->data, &st) == 0 && S_ISDIR(st.st_mode));
}

ZynVal zs_fn___runCommand__vs(ZynVal command, ZynString* folder, int line) {
    (void)command; (void)folder; (void)line;
    return err_list(str(NO_PROCESSES));
}

ZynVal zs_fn___runAttached__vs(ZynVal command, ZynString* folder, int line) {
    (void)command; (void)folder; (void)line;
    return err_list(str(NO_PROCESSES));
}

typedef struct {
    int in;
    char* name;
    char* buf;
    size_t start, len, cap;
    bool ended;
    bool waited;
    long code;
} Proc;

static ZynString* start_proc(ZynList* items, ZynString* folder, Proc* proc) {
    (void)items; (void)folder; (void)proc;
    return str(NO_PROCESSES);
}

static long proc_read(Proc* p, char* into, size_t n) { (void)p; (void)into; (void)n; return 0; }
static const char* proc_write(Proc* p, const char* data, size_t n) { (void)p; (void)data; (void)n; return NO_PROCESSES; }
static void proc_close_input(Proc* p) { p->in = -1; }
static void proc_close_output(Proc* p) { (void)p; }
static long proc_wait(Proc* p) { (void)p; return -1; }

#define PROC_INPUT_CLOSED(p) ((p)->in < 0)

#else
/* posix_spawnp, in [folder] ("" for this program's): the folder is changed around it, as nothing else runs meanwhile */
static int spawn_in(ZynString* folder, pid_t* pid, const char* name, posix_spawn_file_actions_t* actions, char** argv) {
    char* here = NULL;
    if (folder->len > 0) {
        here = getcwd(NULL, 0);
        if (here == NULL) return errno;
        if (chdir(folder->data) != 0) {
            int e = errno;
            free(here);
            return e;
        }
    }
    int started = posix_spawnp(pid, name, actions, NULL, argv, environ);
    if (here != NULL) {
        if (chdir(here) != 0) {}
        free(here);
    }
    return started;
}

/* True for "" (this program's folder) or a folder */
static bool is_folder(ZynString* folder) {
    struct stat st;
    return folder->len == 0 || (stat(folder->data, &st) == 0 && S_ISDIR(st.st_mode));
}

typedef struct { char* data; size_t len; size_t cap; } Buffer;

static void buffer_add(Buffer* b, const char* data, size_t n) {
    if (b->len + n > b->cap) {
        b->cap = (b->len + n) * 2 + 4096;
        b->data = realloc(b->data, b->cap);
    }
    memcpy(b->data + b->len, data, n);
    b->len += n;
}

ZynVal zs_fn___runCommand__vs(ZynVal command, ZynString* folder, int line) {
    (void)line;
    ZynList* items = command.p;
    if (items->len == 0) return err_list(str("The command is empty: it needs at least the program to run"));
    ZynString* name = zyn_as_str(items->items[0]);
    if (!is_folder(folder)) return err_list(message("Can't run '", name->data, "': there's no folder '", folder->data, "'", NULL));
    char** argv = malloc(sizeof(char*) * (size_t)(items->len + 1));
    for (int64_t i = 0; i < items->len; i++) argv[i] = zyn_as_str(items->items[i])->data;
    argv[items->len] = NULL;

    int out[2], err[2];
    if (pipe(out) != 0 || pipe(err) != 0) {
        free(argv);
        return err_list(message("Can't run '", name->data, "': ", reason(errno), NULL));
    }
    posix_spawn_file_actions_t actions;
    posix_spawn_file_actions_init(&actions);
    posix_spawn_file_actions_addopen(&actions, 0, "/dev/null", O_RDONLY, 0);
    posix_spawn_file_actions_adddup2(&actions, out[1], 1);
    posix_spawn_file_actions_adddup2(&actions, err[1], 2);
    posix_spawn_file_actions_addclose(&actions, out[0]);
    posix_spawn_file_actions_addclose(&actions, err[0]);
    posix_spawn_file_actions_addclose(&actions, out[1]);
    posix_spawn_file_actions_addclose(&actions, err[1]);
    fflush(stdout);
    pid_t pid;
    int started = spawn_in(folder, &pid, name->data, &actions, argv);
    posix_spawn_file_actions_destroy(&actions);
    free(argv);
    close(out[1]);
    close(err[1]);
    if (started != 0) {
        close(out[0]);
        close(err[0]);
        if (started == ENOENT) return err_list(message("Can't run '", name->data, "': it wasn't found", NULL));
        return err_list(message("Can't run '", name->data, "': ", reason(started), NULL));
    }

    /* Read both outputs as they come, so a program that fills one of them doesn't wait forever */
    Buffer bufs[2] = {{NULL, 0, 0}, {NULL, 0, 0}};
    struct pollfd fds[2] = {{out[0], POLLIN, 0}, {err[0], POLLIN, 0}};
    int open_count = 2;
    char chunk[8192];
    while (open_count > 0) {
        bool parked = zyn_park();
        int polled = poll(fds, 2, -1);
        int e = errno;
        zyn_unpark(parked);
        if (polled < 0) {
            if (e == EINTR) continue;
            break;
        }
        for (int i = 0; i < 2; i++) {
            if (fds[i].fd < 0 || fds[i].revents == 0) continue;
            ssize_t n = read(fds[i].fd, chunk, sizeof chunk);
            if (n > 0) {
                buffer_add(&bufs[i], chunk, (size_t)n);
            } else if (n == 0 || errno != EINTR) {
                close(fds[i].fd);
                fds[i].fd = -1;
                open_count--;
            }
        }
    }
    int status = 0;
    bool waiting = zyn_park();
    while (waitpid(pid, &status, 0) < 0 && errno == EINTR) {}
    zyn_unpark(waiting);
    int code = WIFEXITED(status) ? WEXITSTATUS(status) : WIFSIGNALED(status) ? 128 + WTERMSIG(status) : -1;

    char number[24];
    snprintf(number, sizeof number, "%d", code);
    ZynList* l = zyn_list_new(4);
    zyn_list_push(l, zyn_v_str(str("ok")));
    zyn_list_push(l, zyn_v_str(str(number)));
    zyn_list_push(l, zyn_v_str(zyn_outside_text(bufs[0].data ? bufs[0].data : "", (int64_t)bufs[0].len)));
    zyn_list_push(l, zyn_v_str(zyn_outside_text(bufs[1].data ? bufs[1].data : "", (int64_t)bufs[1].len)));
    free(bufs[0].data);
    free(bufs[1].data);
    return zyn_v_list(l);
}

/* The program runAttached waits for, to pass SIGTERM on to */
static volatile pid_t attached_child = 0;

static void pass_signal(int sig) {
    if (sig == SIGTERM && attached_child > 0) kill(attached_child, SIGTERM);
}

ZynVal zs_fn___runAttached__vs(ZynVal command, ZynString* folder, int line) {
    (void)line;
    ZynList* items = command.p;
    if (items->len == 0) return err_list(str("The command is empty: it needs at least the program to run"));
    ZynString* name = zyn_as_str(items->items[0]);
    if (!is_folder(folder)) return err_list(message("Can't run '", name->data, "': there's no folder '", folder->data, "'", NULL));
    char** argv = malloc(sizeof(char*) * (size_t)(items->len + 1));
    for (int64_t i = 0; i < items->len; i++) argv[i] = zyn_as_str(items->items[i])->data;
    argv[items->len] = NULL;
    fflush(stdout);
    fflush(stderr);
    /* While it runs, Ctrl+C (which goes to it too) doesn't stop this program, and SIGTERM is passed on to it: it can
       shut down in its own way, and this one waits for it. (Caught signals are back to normal in the program) */
    struct sigaction passing, oldInt, oldTerm;
    memset(&passing, 0, sizeof passing);
    passing.sa_handler = pass_signal;
    sigemptyset(&passing.sa_mask);
    passing.sa_flags = SA_RESTART;
    sigaction(SIGINT, &passing, &oldInt);
    sigaction(SIGTERM, &passing, &oldTerm);
    pid_t pid;
    int started = spawn_in(folder, &pid, name->data, NULL, argv);
    free(argv);
    if (started != 0) {
        sigaction(SIGINT, &oldInt, NULL);
        sigaction(SIGTERM, &oldTerm, NULL);
    }
    if (started == ENOENT) return err_list(message("Can't run '", name->data, "': it wasn't found", NULL));
    if (started != 0) return err_list(message("Can't run '", name->data, "': ", reason(started), NULL));
    attached_child = pid;
    int status = 0;
    bool waiting = zyn_park();
    while (waitpid(pid, &status, 0) < 0 && errno == EINTR) {}
    zyn_unpark(waiting);
    attached_child = 0;
    sigaction(SIGINT, &oldInt, NULL);
    sigaction(SIGTERM, &oldTerm, NULL);
    return exit_code_list(WIFEXITED(status) ? WEXITSTATUS(status) : WIFSIGNALED(status) ? 128 + WTERMSIG(status) : -1);
}


/* A program started with startProcess (see "Processes" below) */
typedef struct {
    pid_t pid;
    int in;  /* its input; -1 once closed */
    int out; /* its output; -1 once closed */
    char* name;
    char* buf;
    size_t start, len, cap;
    bool ended; /* its output ended */
    bool waited;
    long code;
} Proc;

/* A pipe whose ends later programs don't inherit (only the one it's given to, through dup2) */
static int private_pipe(int fds[2]) {
    if (pipe(fds) != 0) return -1;
    fcntl(fds[0], F_SETFD, FD_CLOEXEC);
    fcntl(fds[1], F_SETFD, FD_CLOEXEC);
    return 0;
}

static ZynString* start_proc(ZynList* items, ZynString* folder, Proc* proc) {
    ZynString* name = zyn_as_str(items->items[0]);
    /* Writing to a program that has ended is an error to report, not a reason to end this one */
    signal(SIGPIPE, SIG_IGN);
    int in[2], out[2];
    if (private_pipe(in) != 0) return message("Can't run '", name->data, "': ", reason(errno), NULL);
    if (private_pipe(out) != 0) {
        int e = errno;
        close(in[0]);
        close(in[1]);
        return message("Can't run '", name->data, "': ", reason(e), NULL);
    }
    char** argv = malloc(sizeof(char*) * (size_t)(items->len + 1));
    for (int64_t i = 0; i < items->len; i++) argv[i] = zyn_as_str(items->items[i])->data;
    argv[items->len] = NULL;
    posix_spawn_file_actions_t actions;
    posix_spawn_file_actions_init(&actions);
    posix_spawn_file_actions_adddup2(&actions, in[0], 0);
    posix_spawn_file_actions_adddup2(&actions, out[1], 1);
    fflush(stdout);
    fflush(stderr);
    pid_t pid;
    int started = spawn_in(folder, &pid, name->data, &actions, argv);
    posix_spawn_file_actions_destroy(&actions);
    free(argv);
    close(in[0]);
    close(out[1]);
    if (started != 0) {
        close(in[1]);
        close(out[0]);
        if (started == ENOENT) return message("Can't run '", name->data, "': it wasn't found", NULL);
        return message("Can't run '", name->data, "': ", reason(started), NULL);
    }
    proc->pid = pid;
    proc->in = in[1];
    proc->out = out[0];
    return NULL;
}

/* Bytes of its output: 0 at the end */
static long proc_read(Proc* p, char* into, size_t n) {
    bool parked = zyn_park();
    long result = 0;
    for (;;) {
        ssize_t got = read(p->out, into, n);
        if (got >= 0) {
            result = (long)got;
            break;
        }
        if (errno != EINTR) break;
    }
    zyn_unpark(parked);
    return result;
}

/* NULL, or why it couldn't be written */
static const char* proc_write(Proc* p, const char* data, size_t n) {
    while (n > 0) {
        bool parked = zyn_park();
        ssize_t wrote = write(p->in, data, n);
        int e = errno;
        zyn_unpark(parked);
        errno = e;
        if (wrote < 0) {
            if (errno == EINTR) continue;
            return errno == EPIPE ? "it has stopped reading its input" : reason(errno);
        }
        data += wrote;
        n -= (size_t)wrote;
    }
    return NULL;
}

static void proc_close_input(Proc* p) {
    if (p->in >= 0) close(p->in);
    p->in = -1;
}

static void proc_close_output(Proc* p) {
    if (p->out >= 0) close(p->out);
    p->out = -1;
}

static long proc_wait(Proc* p) {
    int status = 0;
    bool parked = zyn_park();
    while (waitpid(p->pid, &status, 0) < 0 && errno == EINTR) {}
    zyn_unpark(parked);
    return WIFEXITED(status) ? WEXITSTATUS(status) : WIFSIGNALED(status) ? 128 + WTERMSIG(status) : -1;
}

#define PROC_INPUT_CLOSED(p) ((p)->in < 0)
#endif /* __wasi__ */

#endif

/* ---- Processes: programs started with startProcess, running alongside this one (both systems) ---- */

/* Each one started, by its number (from 1) */
static Proc** procs = NULL;
static int64_t proc_count = 0;

static Proc* proc_of(int64_t id, int line) {
    zyn_mutex_lock(&procs_lock);
    Proc* p = id >= 1 && id <= proc_count ? procs[id - 1] : NULL;
    zyn_mutex_unlock(&procs_lock);
    if (p == NULL) zyn_error("Runtime error", "There's no process with that number", line);
    return p;
}

ZynVal zs_fn___startProcess__vs(ZynVal command, ZynString* folder, int line) {
    (void)line;
    ZynList* items = command.p;
    if (items->len == 0) return err_list(str("The command is empty: it needs at least the program to run"));
    if (!is_folder(folder)) return err_list(message("Can't run '", zyn_as_str(items->items[0])->data, "': there's no folder '", folder->data, "'", NULL));
    Proc* p = calloc(1, sizeof(Proc));
    ZynString* error = start_proc(items, folder, p);
    if (error != NULL) {
        free(p);
        return err_list(error);
    }
    ZynString* name = zyn_as_str(items->items[0]);
    p->name = malloc((size_t)name->len + 1);
    memcpy(p->name, name->data, (size_t)name->len + 1);
    zyn_mutex_lock(&procs_lock);
    procs = realloc(procs, sizeof(Proc*) * (size_t)(proc_count + 1));
    procs[proc_count++] = p;
    int64_t id = proc_count;
    zyn_mutex_unlock(&procs_lock);
    char number[24];
    snprintf(number, sizeof number, "%lld", (long long)id);
    ZynList* l = zyn_list_new(2);
    zyn_list_push(l, zyn_v_str(str("ok")));
    zyn_list_push(l, zyn_v_str(str(number)));
    return zyn_v_list(l);
}

ZynVal zs_fn___processWrite__is(int64_t id, ZynString* text, int line) {
    Proc* p = proc_of(id, line);
    if (p->waited || PROC_INPUT_CLOSED(p)) return zyn_v_str(message("Can't write to '", p->name, "': its input is closed", NULL));
    const char* error = proc_write(p, text->data, (size_t)text->len);
    if (error != NULL) return zyn_v_str(message("Can't write to '", p->name, "': ", error, NULL));
    return ZYN_NULLV;
}

/* The next line of its output, without the line break ("\n" or "\r\n"); null at the end */
ZynVal zs_fn___processReadLine__i(int64_t id, int line) {
    Proc* p = proc_of(id, line);
    for (;;) {
        char* nl = p->len > p->start ? memchr(p->buf + p->start, '\n', p->len - p->start) : NULL;
        if (nl != NULL || (p->ended && p->len > p->start)) {
            size_t end = nl != NULL ? (size_t)(nl - p->buf) : p->len;
            size_t textEnd = end;
            if (nl != NULL && textEnd > p->start && p->buf[textEnd - 1] == '\r') textEnd--;
            ZynString* text = zyn_outside_text(p->buf + p->start, (int64_t)(textEnd - p->start));
            p->start = nl != NULL ? end + 1 : end;
            return zyn_v_str(text);
        }
        if (p->ended || p->waited) return ZYN_NULLV;
        /* Keep only what's not been returned yet, then read more */
        if (p->start > 0) {
            memmove(p->buf, p->buf + p->start, p->len - p->start);
            p->len -= p->start;
            p->start = 0;
        }
        if (p->len + 8192 > p->cap) {
            p->cap = p->cap * 2 + 8192;
            p->buf = realloc(p->buf, p->cap);
        }
        fflush(stdout); /* what this program printed shows before it waits */
        long got = proc_read(p, p->buf + p->len, 8192);
        if (got <= 0) {
            p->ended = true;
            proc_close_output(p);
        } else {
            p->len += (size_t)got;
        }
    }
}

void zs_fn___processCloseInput__i(int64_t id, int line) {
    proc_close_input(proc_of(id, line));
}

/* Closes its input, skips the rest of its output, waits for it to end and gives its exit code */
int64_t zs_fn___processWait__i(int64_t id, int line) {
    Proc* p = proc_of(id, line);
    if (p->waited) return p->code;
    proc_close_input(p);
    char chunk[8192];
    while (!p->ended) {
        if (proc_read(p, chunk, sizeof chunk) <= 0) p->ended = true;
    }
    proc_close_output(p);
    free(p->buf);
    p->buf = NULL;
    p->start = p->len = p->cap = 0;
    p->code = proc_wait(p);
    p->waited = true;
    return p->code;
}


/* ---- Reading and writing files (both systems) ---- */

#ifdef _WIN32
#define READ_MODE L"rb"
#define WRITE_MODE L"wb"
#define APPEND_MODE L"ab"
typedef const wchar_t* FileMode;
#define IS_DIR(p) zs_fn_isDirectory__s((p), 0)
#else
#define READ_MODE "rb"
#define WRITE_MODE "wb"
#define APPEND_MODE "ab"
typedef const char* FileMode;
#define IS_DIR(p) zs_fn_isDirectory__s((p), 0)
#endif

/* ["ok", what the file has] (as it is, in a string that may not be UTF-8) or ["err", message] */
static ZynVal read_whole(ZynString* path) {
    if (!zs_fn_fileExists__s(path, 0)) return err_list(message("'", path->data, "' doesn't exist", NULL));
    if (IS_DIR(path)) return err_list(message("'", path->data, "' is a folder, not a file", NULL));
    FILE* f = open_file(path, READ_MODE);
    if (f == NULL) return err_list(message("Can't read '", path->data, "': ", reason(errno), NULL));
    ZynBuilder sb;
    zyn_sb_init(&sb);
    char chunk[65536];
    size_t n;
    while ((n = fread(chunk, 1, sizeof chunk, f)) > 0) zyn_sb_add_bytes(&sb, chunk, (int64_t)n);
    bool failed = ferror(f);
    int e = errno;
    fclose(f);
    if (failed) return err_list(message("Can't read '", path->data, "': ", reason(e), NULL));
    ZynList* l = zyn_list_new(2);
    zyn_list_push(l, zyn_v_str(str("ok")));
    zyn_list_push(l, zyn_v_str(zyn_sb_done(&sb)));
    return zyn_v_list(l);
}

ZynVal zs_fn___readFile__s(ZynString* path, int line) {
    (void)line;
    ZynVal r = read_whole(path);
    ZynList* l = r.p;
    l->items[1] = zyn_v_str(zyn_checked_text(l->items[1].p));
    return r;
}

static ZynVal write_text(ZynString* path, ZynString* text, FileMode mode) {
    if (IS_DIR(path)) return zyn_v_str(message("'", path->data, "' is a folder, not a file", NULL));
    if (parent_missing(path)) return zyn_v_str(message("Can't write '", path->data, "': the folder it's in doesn't exist", NULL));
    FILE* f = open_file(path, mode);
    if (f == NULL) return zyn_v_str(message("Can't write '", path->data, "': ", reason(errno), NULL));
    bool ok = fwrite(text->data, 1, (size_t)text->len, f) == (size_t)text->len;
    int e = errno;
    if (fclose(f) != 0) ok = false;
    if (!ok) return zyn_v_str(message("Can't write '", path->data, "': ", reason(e), NULL));
    return ZYN_NULLV;
}

ZynVal zs_fn___writeFile__ss(ZynString* path, ZynString* text, int line) {
    (void)line;
    return write_text(path, text, WRITE_MODE);
}

ZynVal zs_fn___appendFile__ss(ZynString* path, ZynString* text, int line) {
    (void)line;
    return write_text(path, text, APPEND_MODE);
}

/* ["ok", bytes] or ["err", message]. Bytes are kept like strings, so this reads the file as __readFile does */
ZynVal zs_fn___readBytes__s(ZynString* path, int line) {
    (void)line;
    ZynVal r = read_whole(path);
    ZynList* l = r.p;
    if (((ZynString*)l->items[0].p)->data[0] == 'o') l->items[1] = zyn_v_bytes(l->items[1].p);
    return r;
}

/* The files of resources/, which the compiler built into the program */
static const ZynResource* resource_table = NULL;
static int resource_count = 0;

void zyn_set_resources(const ZynResource* table, int count) {
    resource_table = table;
    resource_count = count;
}

/* The bytes of the resource [path] ("config.yml", "images/logo.png"), or null if there's none */
ZynVal zs_fn___readResource__s(ZynString* path, int line) {
    (void)line;
    for (int i = 0; i < resource_count; i++) {
        const char* name = resource_table[i].name;
        if ((int64_t)strlen(name) == path->len && memcmp(name, path->data, (size_t)path->len) == 0) {
            return zyn_v_bytes(zyn_string((const char*)resource_table[i].data, resource_table[i].size));
        }
    }
    return ZYN_NULLV;
}

ZynVal zs_fn___writeBytes__sv(ZynString* path, ZynVal bytes, int line) {
    return zs_fn___writeFile__ss(path, bytes.p, line);
}

/* [count] bytes from the system's secure random generator */
ZynVal zs_fn___secureRandomBytes__i(int64_t count, int line) {
    ZynBuilder sb;
    zyn_sb_init(&sb);
    unsigned char chunk[256];
    int64_t left = count;
#if !defined(_WIN32) && !defined(__wasi__)
    FILE* f = fopen("/dev/urandom", "rb");
    if (f == NULL) zyn_error("Runtime error", "Can't read /dev/urandom for secure random bytes", line);
#endif
    while (left > 0) {
        size_t n = left < (int64_t)sizeof chunk ? (size_t)left : sizeof chunk;
#if defined(__wasi__)
        /* WebAssembly: the browser's crypto.getRandomValues */
        if (getentropy(chunk, n) != 0) zyn_error("Runtime error", "The system's secure random generator failed", line);
#elif defined(_WIN32)
        for (size_t i = 0; i < n; i += 4) {
            unsigned int r;
            if (rand_s(&r) != 0) zyn_error("Runtime error", "The system's secure random generator failed", line);
            for (size_t j = 0; j < 4 && i + j < n; j++) chunk[i + j] = (unsigned char)(r >> (j * 8));
        }
#else
        if (fread(chunk, 1, n, f) != n) {
            fclose(f);
            zyn_error("Runtime error", "Can't read /dev/urandom for secure random bytes", line);
        }
#endif
        zyn_sb_add_bytes(&sb, (const char*)chunk, (int64_t)n);
        left -= (int64_t)n;
    }
#if !defined(_WIN32) && !defined(__wasi__)
    fclose(f);
#endif
    return zyn_v_bytes(zyn_sb_done(&sb));
}

/* ---- Time ---- */

#ifdef _WIN32
/* Milliseconds since 1970-01-01 UTC */
int64_t zs_fn___epochMillis__(int line) {
    (void)line;
    FILETIME ft;
    GetSystemTimePreciseAsFileTime(&ft);
    uint64_t t = ((uint64_t)ft.dwHighDateTime << 32) | ft.dwLowDateTime;
    /* 100 ns steps since 1601 */
    return (int64_t)((t - 116444736000000000ULL) / 10000);
}

/* Nanoseconds from a fixed point: only differences mean something */
int64_t zs_fn___monotonicNanos__(int line) {
    (void)line;
    LARGE_INTEGER count, frequency;
    QueryPerformanceCounter(&count);
    QueryPerformanceFrequency(&frequency);
    int64_t seconds = count.QuadPart / frequency.QuadPart;
    int64_t rest = count.QuadPart % frequency.QuadPart;
    return seconds * 1000000000LL + rest * 1000000000LL / frequency.QuadPart;
}

void zs_fn___sleepMillis__i(int64_t millis, int line) {
    (void)line;
    if (millis <= 0) return;
    bool parked = zyn_park();
    Sleep((DWORD)(millis > 0x7fffffff ? 0x7fffffff : millis));
    zyn_unpark(parked);
}

/* How far the local time zone is ahead of UTC at that moment, in seconds */
int64_t zs_fn___utcOffsetSeconds__i(int64_t epochSeconds, int line) {
    (void)line;
    __time64_t t = (__time64_t)epochSeconds;
    struct tm local;
    if (_localtime64_s(&local, &t) != 0) return 0;
    return (int64_t)(_mkgmtime64(&local) - t);
}
#else
int64_t zs_fn___epochMillis__(int line) {
    (void)line;
    struct timespec ts;
    clock_gettime(CLOCK_REALTIME, &ts);
    return (int64_t)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

int64_t zs_fn___monotonicNanos__(int line) {
    (void)line;
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000000000LL + ts.tv_nsec;
}

void zs_fn___sleepMillis__i(int64_t millis, int line) {
    (void)line;
    if (millis <= 0) return;
    struct timespec wanted = { (time_t)(millis / 1000), (long)(millis % 1000) * 1000000L };
    struct timespec left;
    bool parked = zyn_park();
    while (nanosleep(&wanted, &left) != 0 && errno == EINTR) wanted = left;
    zyn_unpark(parked);
}

int64_t zs_fn___utcOffsetSeconds__i(int64_t epochSeconds, int line) {
    (void)line;
    time_t t = (time_t)epochSeconds;
    struct tm local;
    if (localtime_r(&t, &local) == NULL) return 0;
    return (int64_t)local.tm_gmtoff;
}
#endif

/* ---- Random seeds ---- */

/* A seed for std.random from the system's random source; if that fails, from the clock and process id */
int64_t zs_fn___randomSeed__(int line) {
    uint64_t seed = 0;
#ifdef _WIN32
    unsigned int high, low;
    if (rand_s(&high) == 0 && rand_s(&low) == 0) return (int64_t)(((uint64_t)high << 32) | low);
    seed = (uint64_t)GetCurrentProcessId();
#elif defined(__wasi__)
    if (getentropy(&seed, sizeof seed) == 0) return (int64_t)seed;
    seed = 1;
#else
    FILE* f = fopen("/dev/urandom", "rb");
    if (f != NULL) {
        size_t got = fread(&seed, sizeof seed, 1, f);
        fclose(f);
        if (got == 1) return (int64_t)seed;
    }
    seed = (uint64_t)getpid();
#endif
    seed = seed * 0x100000001B3ULL ^ (uint64_t)zs_fn___monotonicNanos__(line);
    seed = seed * 0x100000001B3ULL ^ (uint64_t)zs_fn___epochMillis__(line);
    return zs_fn___splitMix__ii((int64_t)seed, 0, line);
}

/* ---- Tasks, locks and conditions (std.concurrent) ----
 * Each is an object of a class with no fields, with what the runtime needs after the class pointer. Zyn code sees
 * it as an Any. The collector frees it like any other object (mutexes and condition variables need no freeing).
 */

static const ZynClass task_class = {"TaskHandle", 0, NULL, 0, NULL, NULL, NULL, NULL};
static const ZynClass lock_class = {"LockHandle", 0, NULL, 0, NULL, NULL, NULL, NULL};
static const ZynClass condition_class = {"ConditionHandle", 0, NULL, 0, NULL, NULL, NULL, NULL};

/* Its address tells threads apart */
static _Thread_local char me;

/* The object in [v], if it's of [klass] (a Task made with a number instead of a handle would otherwise crash) */
static void* handle(ZynVal v, const ZynClass* klass, int line) {
    if (v.tag != ZYN_OBJECT || ((ZynObject*)v.p)->klass != klass) {
        zyn_error("Runtime error", "This isn't a handle made by std.concurrent", line);
    }
    return v.p;
}

typedef struct Task {
    const ZynClass* klass;
    ZynMutex mutex;
    ZynCond cond;
    ZynVal action;
    bool done, awaited;
    ZynString* error;      /* its error's message, once it's done */
    ZynString* full_error; /* the whole error, with where it happened */
} Task;

typedef struct {
    const ZynClass* klass;
    ZynMutex mutex;
    void* owner; /* &me of the thread that holds it */
} Lock;

typedef struct {
    const ZynClass* klass;
    ZynCond cond;
    Lock* lock;
} Condition;

/* Tasks still running, and tasks that failed (nothing may await them), under tasks_lock */
static ZynMutex tasks_lock;
static ZynCond tasks_cond;
static int64_t live_tasks = 0;
static bool spawned = false;
static ZynList* failed_tasks = NULL;

__attribute__((constructor)) static void init_tasks(void) {
    zyn_mutex_init(&tasks_lock);
    zyn_cond_init(&tasks_cond);
    zyn_gc_root(&failed_tasks, sizeof failed_tasks);
}

typedef struct {
    Task* task;
    void* thread;
    int64_t depth;
    int64_t id;
    bool background; /* not waited for when the program ends */
} TaskStart;

/* The task this thread runs, for __taskId: 0 for the program's own, then 1, 2, ... in the order they start */
static _Thread_local int64_t current_task = 0;
static int64_t last_task = 0;

static void run_task(TaskStart* start) {
    Task* t = start->task;
    void* thread = start->thread;
    int64_t depth = start->depth;
    bool background = start->background;
    int64_t id = start->id;
    free(start);
#ifdef __wasi__
    /* The task runs inside the one that started it, which goes on as it was */
    int64_t outer_task = current_task, outer_depth = zyn_depth;
    ZynFrame* outer_top = zyn_top;
#endif
    current_task = id;
    zyn_gc_thread_begin(thread, __builtin_frame_address(0));
    zyn_depth = depth;
    /* The task's trace starts at the function it runs */
    ZynFrame root = {"task", 0, NULL};
    zyn_top = &root;
    char* full = NULL;
    char* error = zyn_run_task(t->action, &full);
    ZynString* message = error != NULL ? str(error) : NULL;
    ZynString* whole = full != NULL ? str(full) : NULL;
    free(error);
    free(full);
    zyn_mutex_lock(&t->mutex);
    t->error = message;
    t->full_error = whole;
    t->done = true;
    bool unawaited = message != NULL && !t->awaited;
    zyn_cond_signal(&t->cond, true);
    zyn_mutex_unlock(&t->mutex);
    zyn_mutex_lock(&tasks_lock);
    if (unawaited) {
        if (failed_tasks == NULL) failed_tasks = zyn_list_new(4);
        zyn_list_push(failed_tasks, (ZynVal){.tag = ZYN_OBJECT, .p = t});
    }
    if (!background) live_tasks--;
    zyn_cond_signal(&tasks_cond, true);
    zyn_mutex_unlock(&tasks_lock);
    zyn_gc_thread_end(thread);
    zyn_scratch_free();
#ifdef __wasi__
    current_task = outer_task;
    zyn_depth = outer_depth;
    zyn_top = outer_top;
#endif
}

#ifdef _WIN32
static DWORD WINAPI task_thread(LPVOID start) {
    run_task(start);
    return 0;
}
#else
static void* task_thread(void* start) {
    run_task(start);
    return NULL;
}
#endif

/* Starts a thread for the task, with a big stack (deep recursion needs it), or a smaller one if that fails */
static bool start_thread(TaskStart* start) {
    size_t sizes[] = {(size_t)512 * 1024 * 1024, (size_t)64 * 1024 * 1024, (size_t)8 * 1024 * 1024};
    for (int i = 0; i < 3; i++) {
        /* A smaller stack has room for fewer calls: start the count higher, so too deep is still an error */
        start->depth = i == 0 ? 0 : ZYN_MAX_DEPTH - (int64_t)((double)sizes[i] / (double)sizes[0] * ZYN_MAX_DEPTH);
#if defined(__wasi__)
        /* No threads in WebAssembly: the task runs now, to its end */
        (void)sizes;
        start->depth = zyn_depth;
        task_thread(start);
        return true;
#elif defined(_WIN32)
        HANDLE h = CreateThread(NULL, sizes[i], task_thread, start, STACK_SIZE_PARAM_IS_A_RESERVATION, NULL);
        if (h != NULL) {
            CloseHandle(h);
            return true;
        }
#else
        pthread_attr_t attr;
        pthread_attr_init(&attr);
        pthread_attr_setstacksize(&attr, sizes[i]);
        pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
        pthread_t thread;
        int failed = pthread_create(&thread, &attr, task_thread, start);
        pthread_attr_destroy(&attr);
        if (failed == 0) return true;
#endif
    }
    return false;
}

static ZynVal spawn_task(ZynVal action, bool background, int line) {
    Task* t = zyn_alloc(sizeof(Task));
    t->klass = &task_class;
    zyn_mutex_init(&t->mutex);
    zyn_cond_init(&t->cond);
    t->action = action;
    void* thread = zyn_gc_thread_new(t);
    zyn_mutex_lock(&tasks_lock);
    spawned = true;
    if (!background) live_tasks++;
    int64_t id = ++last_task;
    zyn_mutex_unlock(&tasks_lock);
    TaskStart* start = malloc(sizeof(TaskStart));
    start->id = id;
    start->task = t;
    start->thread = thread;
    start->background = background;
    if (!start_thread(start)) {
        free(start);
        zyn_gc_thread_end(thread);
        zyn_mutex_lock(&tasks_lock);
        if (!background) live_tasks--;
        zyn_mutex_unlock(&tasks_lock);
        zyn_error("Runtime error", "Can't start a task: the system has no room for another thread", line);
    }
    return (ZynVal){.tag = ZYN_OBJECT, .p = t};
}

ZynVal zs_fn___spawn__v(ZynVal action, int line) {
    return spawn_task(action, false, line);
}

/* A task the program doesn't wait for when it ends, like std.system's watch for Ctrl+C */
void zs_fn___spawnBackground__v(ZynVal action, int line) {
    spawn_task(action, true, line);
}

/* ---- Signals: Ctrl+C and SIGTERM, for std.system's onShutdown ---- */

#if !defined(__wasi__)
static volatile sig_atomic_t caught_signal = 0;
static bool signals_caught = false;

static void on_signal(int sig) {
    /* A second one while the first is handled: stop now */
    if (caught_signal != 0) _exit(128 + sig);
    caught_signal = sig;
#ifdef _WIN32
    signal(sig, on_signal);
#endif
}
#endif

/* Waits up to [millis] for Ctrl+C or SIGTERM: the signal's number once one came, 0 if none has yet, or -1 where
   they can't be caught */
int64_t zs_fn___signalWait__i(int64_t millis, int line) {
#if defined(__wasi__)
    (void)millis;
    (void)line;
    return -1;
#else
    zyn_mutex_lock(&tasks_lock);
    if (!signals_caught) {
        signals_caught = true;
        signal(SIGINT, on_signal);
        signal(SIGTERM, on_signal);
    }
    zyn_mutex_unlock(&tasks_lock);
    for (int64_t waited = 0; caught_signal == 0 && waited < millis; waited += 10) zs_fn___sleepMillis__i(10, line);
    return caught_signal;
#endif
}

#if defined(__wasi__)
/* A wait that only another thread could end, where there are none (see start_thread) */
static _Noreturn void waits_forever(int line) {
    zyn_error("Runtime error", "This would wait forever: there are no threads here, so each task runs to its end when it's started", line);
}
#endif

/* Waits for the task to end: null if it went well, or its error's message */
ZynVal zs_fn___join__v(ZynVal task, int line) {
    Task* t = handle(task, &task_class, line);
    zyn_mutex_lock(&t->mutex);
    t->awaited = true;
#if defined(__wasi__)
    if (!t->done) waits_forever(line);
#endif
    while (!t->done) zyn_cond_wait(&t->cond, &t->mutex, -1);
    ZynString* error = t->error;
    zyn_mutex_unlock(&t->mutex);
    return error != NULL ? zyn_v_str(error) : ZYN_NULLV;
}

bool zs_fn___taskDone__v(ZynVal task, int line) {
    Task* t = handle(task, &task_class, line);
    zyn_mutex_lock(&t->mutex);
    bool done = t->done;
    zyn_mutex_unlock(&t->mutex);
    return done;
}

void zyn_tasks_wait_all(void) {
    zyn_mutex_lock(&tasks_lock);
    if (!spawned) {
        zyn_mutex_unlock(&tasks_lock);
        return;
    }
    while (live_tasks > 0) zyn_cond_wait(&tasks_cond, &tasks_lock, -1);
    ZynString* failure = NULL;
    for (int64_t i = 0; failed_tasks != NULL && i < failed_tasks->len && failure == NULL; i++) {
        Task* t = failed_tasks->items[i].p;
        if (!t->awaited) failure = t->full_error;
    }
    zyn_mutex_unlock(&tasks_lock);
    if (failure != NULL) {
        fflush(stdout);
        fprintf(stderr, "%s\n  (in a task that nothing awaited)\n", failure->data);
        fflush(stderr);
        exit(70);
    }
}

ZynVal zs_fn___lockNew__(int line) {
    (void)line;
    Lock* l = zyn_alloc(sizeof(Lock));
    l->klass = &lock_class;
    zyn_mutex_init(&l->mutex);
    return (ZynVal){.tag = ZYN_OBJECT, .p = l};
}

void zs_fn___lock__v(ZynVal lock, int line) {
    Lock* l = handle(lock, &lock_class, line);
    if (l->owner == &me) zyn_error("Runtime error", "This task holds the lock already: it would wait for itself forever", line);
    zyn_mutex_lock(&l->mutex);
    l->owner = &me;
}

bool zs_fn___tryLock__v(ZynVal lock, int line) {
    Lock* l = handle(lock, &lock_class, line);
    if (l->owner == &me || !zyn_mutex_try_lock(&l->mutex)) return false;
    l->owner = &me;
    return true;
}

void zs_fn___unlock__v(ZynVal lock, int line) {
    Lock* l = handle(lock, &lock_class, line);
    if (l->owner != &me) zyn_error("Runtime error", "unlock() was called by a task that doesn't hold the lock", line);
    l->owner = NULL;
    zyn_mutex_unlock(&l->mutex);
}

ZynVal zs_fn___conditionNew__v(ZynVal lock, int line) {
    Lock* l = handle(lock, &lock_class, line);
    Condition* c = zyn_alloc(sizeof(Condition));
    c->klass = &condition_class;
    zyn_cond_init(&c->cond);
    c->lock = l;
    return (ZynVal){.tag = ZYN_OBJECT, .p = c};
}

/* Waits for a notify (at most [millis] ms if that's 0 or more), with the lock let go meanwhile. False if it timed out */
bool zs_fn___conditionWait__vi(ZynVal condition, int64_t millis, int line) {
    Condition* c = handle(condition, &condition_class, line);
    Lock* l = c->lock;
    if (l->owner != &me) zyn_error("Runtime error", "wait() needs the condition's lock, but this task doesn't hold it", line);
#if defined(__wasi__)
    if (millis < 0) waits_forever(line);
#endif
    l->owner = NULL;
    bool signaled = zyn_cond_wait(&c->cond, &l->mutex, millis);
    l->owner = &me;
    return signaled;
}

void zs_fn___conditionNotify__vb(ZynVal condition, bool all, int line) {
    Condition* c = handle(condition, &condition_class, line);
    if (c->lock->owner != &me) zyn_error("Runtime error", "notify() needs the condition's lock, but this task doesn't hold it", line);
    zyn_cond_signal(&c->cond, all);
}

int64_t zs_fn___taskId__(int line) {
    (void)line;
    return current_task;
}

void zs_fn___fence__(int line) {
    (void)line;
    __atomic_thread_fence(__ATOMIC_ACQ_REL);
}

int64_t zs_fn___cpuCount__(int line) {
    (void)line;
#ifdef _WIN32
    SYSTEM_INFO info;
    GetSystemInfo(&info);
    return info.dwNumberOfProcessors > 0 ? (int64_t)info.dwNumberOfProcessors : 1;
#else
    long n = sysconf(_SC_NPROCESSORS_ONLN);
    return n > 0 ? (int64_t)n : 1;
#endif
}
