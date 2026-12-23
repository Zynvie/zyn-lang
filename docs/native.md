# Native programs

`zyn build --native` compiles a program to an executable that runs without Java: a single small file that starts at once.

```bash
zyn build --native app.zyn
./app
```

The executable prints exactly what `zyn run` prints for the same program. `zyn run --native app.zyn` builds and runs in one step (plain `zyn run` does that for [long programs](command-line.md#long-programs), while they run), and `zyn test --native app.zyn` runs the tests natively.

## Nothing to install

Native builds compile Zyn to C, which [Zig](https://ziglang.org)'s C compiler turns into machine code. If you don't have Zig, Zyn downloads it the first time it's needed (about 80 MB, once, into `~/.zyn`). The download is checked against fixed SHA-256 sums, so Zyn only runs the exact files it was built with.

The compiler that turns your program into C is `zyn` itself, written in Zyn (it's in `compiler/` in Zyn's repository). Building a program takes well under a second plus Zig's time.

Zyn's C runtime is compiled once for each system you build for, and kept in `~/.zyn/cache/native`. After that, a build compiles only your program, so it takes a fraction of a second. A big program is compiled in parts, on all of the computer's cores, and building it again only compiles the parts that changed. The first build of a program that uses [std.http](http.md) takes a few seconds longer, for the copy of Mbed TLS that gives it HTTPS. The cache is compiled again by itself when Zyn or Zig changes, and it's safe to delete.

Zyn uses, in this order: `$ZYN_ZIG`, a `zig` on your `PATH`, its own downloaded copy, or the `ziglang` Python package. `ZYN_NO_ZIG_DOWNLOAD=1` turns the download off.

## Resources

A `resources/` folder next to the program (or a project's) is built into the executable, so [`readResource` and `readResourceText`](files.md#resources) find its files wherever the executable is copied.

## Other systems

Zig compiles for other systems from any system, so you can build a Windows `.exe` on Linux:

```bash
zyn build --native --target windows app.zyn    # app.exe
zyn build --native --target macos-arm app.zyn  # for Apple silicon
zyn build --native --target linux,windows app.zyn  # app-linux and app-windows.exe
zyn build --native --target all app.zyn        # one for each system below
```

| Target | System |
|---|---|
| `linux` | Linux, x86-64 |
| `linux-arm` | Linux, ARM64 |
| `macos` | macOS, Intel |
| `macos-arm` | macOS, Apple silicon |
| `windows` | Windows, x86-64 |

## C libraries

`cimport` reads a C header, and its functions and constants are then used through the name after `as`:

```zyn
cimport "math.h" as m
cimport "string.h" as s

println(m.sqrt(2.0))
println(m.pow(2.0, 10.0))
println(s.strlen("hello"))
```

A program with `cimport` is native only: `zyn run` and `zyn test` build it natively by themselves, and `--jvm` or a jar gives an error. The header is looked for next to the file, in the project's `includeDir`s, and in the C library's headers (Zig has them for every system), so `stdio.h`, `stdlib.h`, `math.h` and the rest work without installing anything.

C's types become Zyn's:

| C | Zyn |
|---|---|
| `char`, `short`, `int`, `long`, `size_t`, `int64_t`, ... | `Int` |
| `float`, `double` | `Float` |
| `bool` | `Bool` |
| `char *`, `const char *` | `String?` (`NULL` is `null`) |
| any other pointer | `CPointer?` |
| `void` (as a result) | `Unit` |

Strings are copied each way: a Zyn string is passed as a `NUL`-ended `const char *`, and a `char *` that comes back is copied into a Zyn string. `#define` constants that are numbers or strings work too, like `libc.EXIT_FAILURE`. Functions that take a struct by value, a function pointer or a variable number of arguments (like `printf`) can't be called; using one says why.

### Pointers

A `CPointer` is memory that C gave you. Its methods read and write it, at an offset in bytes:

```zyn
cimport "stdlib.h" as libc

let p = libc.calloc(2, 8)
if p != null {
    p.writeInt64(42)
    p.writeFloat64(1.5, 8)
    println(p.readInt64())
    println(p.readFloat64(8))
    libc.free(p)
}
```

| Method | Does |
|---|---|
| `readByte(offset)`, `readInt32`, `readInt64`, `readFloat32`, `readFloat64` | Reads a number |
| `readPointer(offset)` | Reads a pointer, giving `CPointer?` |
| `readString(offset)` | Reads a `NUL`-ended string |
| `writeByte(value, offset)`, `writeInt32`, `writeInt64`, `writeFloat32`, `writeFloat64`, `writePointer` | Writes one |
| `offset(bytes)` | A pointer further on |

The offset is 0 when it's left out. Nothing checks these: like in C, reading past the memory, or after `free`, is undefined. A C function that gives back a value through a pointer (like `sqlite3_open(path, &db)`) takes memory from `calloc`, and `readPointer()` gets the value out of it.

### Libraries

A C library's functions are in its own library file, so a project names it in the build file's `native` block:

```zyn build
native {
    library("sqlite3")
    includeDir("include")
    libraryDir("lib")
}
```

```zyn ignore
cimport "sqlite3.h" as sql

println(sql.sqlite3_libversion())
```

`library("sqlite3")` links `libsqlite3`, found in the `libraryDir`s and the system's usual places. `includeDir` adds a folder for headers. Both are relative to the project's folder. A header with only `static inline` functions needs no library.

## Debugging

`--debug` builds an executable for a C debugger like lldb or gdb. Their breakpoints, steps and stack traces then use your Zyn files and lines, and so does a crash:

```bash
zyn build --native --debug app.zyn
lldb ./app
(lldb) breakpoint set --file app.zyn --line 12
(lldb) run
```

A debug build isn't optimized, so it runs slower: use it for debugging only. Variables show with their C names and values, since Zyn's values are C structs there. To look at Zyn values by name, debug with the interpreter instead ([editors](editors.md) can do that through `zyn dap`).

## Memory

Native programs free memory they no longer use with their own garbage collector, so you never manage memory by hand. It runs when the program has allocated as much again as it was using, so memory stays within about twice what the program really needs. `ZYN_GC_STATS=1` shows what it did:

```bash
ZYN_GC_STATS=1 ./app
```

Deep recursion works (programs get a large stack), and endless recursion gives a Zyn error instead of a crash.

## Differences

The language is the same; only libraries differ from the JVM: native programs can't use [Java libraries](java-interop.md), and JVM programs can't use [C headers](#c-libraries). In both, an error shows the line it happened on but not the column, which only the interpreter knows.
