# Native programs

`zyn build --native` compiles a program to an executable that runs without Java: a single small file that starts at once.

```bash
zyn build --native app.zyn
./app
```

The executable prints exactly what `zyn run` prints for the same program. `zyn run --native app.zyn` builds and runs in one step, and `zyn test --native app.zyn` runs the tests natively.

## Nothing to install

Native builds compile Zyn to C, which [Zig](https://ziglang.org)'s C compiler turns into machine code. If you don't have Zig, Zyn downloads it the first time it's needed (about 80 MB, once, into `~/.zyn`). The download is checked against fixed SHA-256 sums, so Zyn only runs the exact files it was built with.

The compiler that turns your program into C is `zyn` itself, written in Zyn (it's in `compiler/` in Zyn's repository). Building a program takes well under a second plus Zig's time.

Zyn's C runtime is compiled once for each system you build for, and kept in `~/.zyn/cache/native`. After that, a build compiles only your program, so it takes a fraction of a second. The first build of a program that uses [std.http](http.md) takes a few seconds longer, for the copy of Mbed TLS that gives it HTTPS. The cache is compiled again by itself when Zyn or Zig changes, and it's safe to delete.

Zyn uses, in this order: `$ZYN_ZIG`, a `zig` on your `PATH`, its own downloaded copy, or the `ziglang` Python package. `ZYN_NO_ZIG_DOWNLOAD=1` turns the download off.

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

The language is the same; only a few things differ from the JVM:

- Native programs can't use [Java libraries](java-interop.md).
- `uppercase()`, `lowercase()` and `isLetter()` know ASCII and Latin-1 letters (é → É), not yet every alphabet.
- Errors show the line they happened on, but not the column.
