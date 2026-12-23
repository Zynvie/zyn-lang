/*
 * How a program that zyn run interprets goes on natively (see zyn_takeover.c). The C of a program built for that
 * includes this after the runtime's headers: each built-in that asks the world for something, or changes it, first gets
 * what it gave in the interpreter's run, until the program has caught up with it.
 */
#ifndef ZYN_TAKEOVER_H
#define ZYN_TAKEOVER_H

/** True until the program has caught up: it does what the interpreter did, without any effects */
extern volatile bool zyn_following;
/** The first thing the program does: whether it takes over from an interpreter that runs the same program */
void zyn_takeover_begin(void);
/** What the built-in [name] gave when the interpreter called it here: true, with it in [result]. False if the interpreter
    hasn't got here, so this program goes on from here and calls it itself */
bool zyn_follow(const char* name, int n, const ZynVal* args, ZynVal* result);
/** The same for text that's printed, and maybe a line break: true if the interpreter has printed it */
bool zyn_follow_print(ZynString* text, bool newline);
/** Waits until this program goes on by itself: for what can't be done twice, like starting a task */
void zyn_follow_all(void);
/** executablePath() for a program that zyn runs: zyn's path. Null in any other program */
ZynVal zyn_run_by(void);

#define ZT_ALL() ((void)(zyn_following && (zyn_follow_all(), 0)))
#define ZT_ARGS(...) (const ZynVal[]){__VA_ARGS__}
/* A built-in's body: [take] of what it gave, or the real one */
#define ZT(name, n, args, take, real) ZynVal r; if (zyn_following && zyn_follow(name, n, args, &r)) return take; return real
#define ZT_NOTHING(name, n, args, real) ZynVal r; if (zyn_following && zyn_follow(name, n, args, &r)) return; real

/* ---- Printing ---- */

static inline void zt_print(ZynString* s) { if (zyn_following && zyn_follow_print(s, false)) return; zyn_print(s); }
static inline void zt_println(ZynString* s) { if (zyn_following && zyn_follow_print(s, true)) return; zyn_println(s); }
static inline void zt_println_empty(void) { if (zyn_following && zyn_follow_print(NULL, true)) return; zyn_println_empty(); }
static inline void zt_eprint(ZynString* s, int line) { ZT_NOTHING("__eprint", 1, ZT_ARGS(zyn_v_str(s)), zs_fn___eprint__s(s, line)); }

/* ---- The input and the terminal ---- */

static inline ZynVal zt_readLine(int line) { ZT("readLine", 0, NULL, r, zs_fn_readLine__(line)); }
static inline ZynVal zt_readHiddenLine(int line) { ZT("__readHiddenLine", 0, NULL, r, zs_fn___readHiddenLine__(line)); }
static inline ZynString* zt_readInput(int line) { ZT("readInput", 0, NULL, r.p, zs_fn_readInput__(line)); }
static inline ZynVal zt_readInputBytes(int64_t n, int line) { ZT("readInput", 1, ZT_ARGS(zyn_v_int(n)), r, zs_fn_readInput__i(n, line)); }
static inline bool zt_inputReady(int line) { ZT("inputReady", 0, NULL, r.b, zs_fn_inputReady__(line)); }
static inline bool zt_isTerminal(int line) { ZT("isTerminal", 0, NULL, r.b, zs_fn_isTerminal__(line)); }
static inline ZynVal zt_terminalSize(int line) { ZT("__terminalSize", 0, NULL, r, zs_fn___terminalSize__(line)); }

/* ---- The system ---- */

static inline ZynVal zt_env(ZynString* name, int line) { ZT("env", 1, ZT_ARGS(zyn_v_str(name)), r, zs_fn_env__s(name, line)); }
static inline ZynVal zt_executablePath(int line) {
    ZynVal zyn = zyn_run_by();
    return zyn_is_null(zyn) ? zs_fn_executablePath__(line) : zyn;
}
static inline ZynVal zt_currentFolder(int line) { ZT("__currentFolder", 0, NULL, r, zs_fn___currentFolder__(line)); }
static inline int64_t zt_epochMillis(int line) { ZT("__epochMillis", 0, NULL, r.i, zs_fn___epochMillis__(line)); }
static inline int64_t zt_monotonicNanos(int line) { ZT("__monotonicNanos", 0, NULL, r.i, zs_fn___monotonicNanos__(line)); }
static inline void zt_sleepMillis(int64_t n, int line) { ZT_NOTHING("__sleepMillis", 1, ZT_ARGS(zyn_v_int(n)), zs_fn___sleepMillis__i(n, line)); }
static inline int64_t zt_utcOffsetSeconds(int64_t at, int line) { ZT("__utcOffsetSeconds", 1, ZT_ARGS(zyn_v_int(at)), r.i, zs_fn___utcOffsetSeconds__i(at, line)); }
static inline int64_t zt_randomSeed(int line) { ZT("__randomSeed", 0, NULL, r.i, zs_fn___randomSeed__(line)); }
static inline ZynVal zt_secureRandomBytes(int64_t n, int line) { ZT("__secureRandomBytes", 1, ZT_ARGS(zyn_v_int(n)), r, zs_fn___secureRandomBytes__i(n, line)); }
static inline int64_t zt_cpuCount(int line) { ZT("__cpuCount", 0, NULL, r.i, zs_fn___cpuCount__(line)); }
static inline ZynVal zt_runCommand(ZynVal command, ZynString* folder, ZynVal env, int64_t millis, int line) {
    ZT("__runCommand", 4, ZT_ARGS(command, zyn_v_str(folder), env, zyn_v_int(millis)), r, zs_fn___runCommand__vsvi(command, folder, env, millis, line));
}
static inline ZynVal zt_runAttached(ZynVal command, ZynString* folder, ZynVal env, int64_t millis, int line) {
    ZT("__runAttached", 4, ZT_ARGS(command, zyn_v_str(folder), env, zyn_v_int(millis)), r, zs_fn___runAttached__vsvi(command, folder, env, millis, line));
}

/* ---- Files ---- */

static inline bool zt_fileExists(ZynString* path, int line) { ZT("fileExists", 1, ZT_ARGS(zyn_v_str(path)), r.b, zs_fn_fileExists__s(path, line)); }
static inline bool zt_isDirectory(ZynString* path, int line) { ZT("isDirectory", 1, ZT_ARGS(zyn_v_str(path)), r.b, zs_fn_isDirectory__s(path, line)); }
#define ZT_PATH(name) \
    static inline ZynVal zt_##name(ZynString* path, int line) { ZT("__" #name, 1, ZT_ARGS(zyn_v_str(path)), r, zs_fn___##name##__s(path, line)); }
#define ZT_TWO(name) \
    static inline ZynVal zt_##name(ZynString* a, ZynString* b, int line) { ZT("__" #name, 2, ZT_ARGS(zyn_v_str(a), zyn_v_str(b)), r, zs_fn___##name##__ss(a, b, line)); }
ZT_PATH(readFile)
ZT_PATH(readBytes)
ZT_PATH(readResource)
ZT_PATH(listFiles)
ZT_PATH(makeDirectory)
ZT_PATH(deleteFile)
ZT_PATH(fileInfo)
ZT_TWO(writeFile)
ZT_TWO(appendFile)
ZT_TWO(moveFile)
ZT_TWO(copyFile)
static inline ZynVal zt_writeBytes(ZynString* path, ZynVal bytes, int line) { ZT("__writeBytes", 2, ZT_ARGS(zyn_v_str(path), bytes), r, zs_fn___writeBytes__sv(path, bytes, line)); }

/* The program's calls go to those */
#define zyn_print zt_print
#define zyn_println zt_println
#define zyn_println_empty zt_println_empty
#define zs_fn___eprint__s zt_eprint
#define zs_fn_readLine__ zt_readLine
#define zs_fn___readHiddenLine__ zt_readHiddenLine
#define zs_fn_readInput__ zt_readInput
#define zs_fn_readInput__i zt_readInputBytes
#define zs_fn_inputReady__ zt_inputReady
#define zs_fn_isTerminal__ zt_isTerminal
#define zs_fn___terminalSize__ zt_terminalSize
#define zs_fn_env__s zt_env
#define zs_fn_executablePath__ zt_executablePath
#define zs_fn___currentFolder__ zt_currentFolder
#define zs_fn___epochMillis__ zt_epochMillis
#define zs_fn___monotonicNanos__ zt_monotonicNanos
#define zs_fn___sleepMillis__i zt_sleepMillis
#define zs_fn___utcOffsetSeconds__i zt_utcOffsetSeconds
#define zs_fn___randomSeed__ zt_randomSeed
#define zs_fn___secureRandomBytes__i zt_secureRandomBytes
#define zs_fn___cpuCount__ zt_cpuCount
#define zs_fn___runCommand__vsvi zt_runCommand
#define zs_fn___runAttached__vsvi zt_runAttached
#define zs_fn_fileExists__s zt_fileExists
#define zs_fn_isDirectory__s zt_isDirectory
#define zs_fn___readFile__s zt_readFile
#define zs_fn___readBytes__s zt_readBytes
#define zs_fn___readResource__s zt_readResource
#define zs_fn___listFiles__s zt_listFiles
#define zs_fn___makeDirectory__s zt_makeDirectory
#define zs_fn___deleteFile__s zt_deleteFile
#define zs_fn___fileInfo__s zt_fileInfo
#define zs_fn___writeFile__ss zt_writeFile
#define zs_fn___appendFile__ss zt_appendFile
#define zs_fn___moveFile__ss zt_moveFile
#define zs_fn___copyFile__ss zt_copyFile
#define zs_fn___writeBytes__sv zt_writeBytes

/* What can't be done twice, or belongs to the process that did it: tasks, connections, running programs, signals. (The
   interpreter doesn't get past these while there's a program following it) */
#define zs_fn___spawn__v(...) (ZT_ALL(), zs_fn___spawn__v(__VA_ARGS__))
#define zs_fn___spawnBackground__v(...) (ZT_ALL(), zs_fn___spawnBackground__v(__VA_ARGS__))
#define zs_fn___signalWait__i(...) (ZT_ALL(), zs_fn___signalWait__i(__VA_ARGS__))
#define zs_fn___conditionWait__vi(...) (ZT_ALL(), zs_fn___conditionWait__vi(__VA_ARGS__))
#define zs_fn___startProcess__vsv(...) (ZT_ALL(), zs_fn___startProcess__vsv(__VA_ARGS__))
#define zs_fn___netConnect__sii(...) (ZT_ALL(), zs_fn___netConnect__sii(__VA_ARGS__))
#define zs_fn___netListen__si(...) (ZT_ALL(), zs_fn___netListen__si(__VA_ARGS__))

#endif
