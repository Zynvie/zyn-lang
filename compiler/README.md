# Zyn, in Zyn

This is Zyn: the `zyn` command, written in Zyn itself. It interprets programs, compiles them to C (built with Zig)
or to Java source (compiled with javac), type-checks them, formats them, resolves Maven dependencies and is the
language server editors use. It compiles itself.

Build it with nothing but [Zig](https://ziglang.org) (see "Building it" below), then try it:

```bash
compiler/bootstrap/build.sh
cd compiler
build/zyn tokens src/main.zyn         # the file's tokens
build/zyn ast src/main.zyn            # its syntax tree
build/zyn check src/main.zyn          # its type errors and warnings
build/zyn c src/main.zyn > main.c     # the program as C
build/zyn java src/main.zyn           # the program as Java source
```

The C it prints is built with the runtime in `runtime/`, as `zyn build --native` does:

```bash
zig cc -O2 -std=gnu11 -w -o program main.c zyn.c zyn_values.c zyn_std.c zyn_gc.c zyn_system.c -lm
```

## Building and running programs

Programs are interpreted, unless they use Java or `--jvm` says to compile them for the JVM (as Java source,
compiled with javac: it needs a JDK), or `--native` to build them with Zig:

```bash
zyn run app.zyn some arguments       # interprets it (on the JVM if it uses Java)
zyn run --jvm app.zyn                # compiles it for the JVM (unless it hasn't changed) and runs it
zyn run --native app.zyn             # builds it with Zig (unless it hasn't changed) and runs it
zyn test app.zyn                     # runs the file's tests (also with --jvm or --native)
zyn build app.zyn                    # builds app.jar, which java -jar runs
zyn build --native app.zyn           # builds the executable app
zyn build --native app.zyn --target windows   # app.exe, for Windows (also linux, macos, linux-arm, macos-arm)
zyn fmt                              # formats the .zyn files here and below
```

`--classpath JARS` adds Java libraries to run, test and build.

In a project (a folder with a `build.zyn`, here or above), the file can be left out:

```bash
zyn run some arguments    # runs the project's main (arguments that look like options go after --)
zyn test                  # runs the tests of every source file, then shows the totals
zyn build                 # builds build/<name>-<version>.jar, with the project's libraries inside
zyn build --native        # builds build/<project name>
zyn deps                  # shows the project's dependencies (--update: resolves them again)
zyn fmt                   # formats the project's sources and build.zyn
```

The C runtime comes inside it (`src/gen/runtime.zyn`, which `src/embed.zyn` writes from `runtime/`). Zig is found
as `$ZYN_ZIG`, `zig` on the `PATH`, the one Zyn downloaded into `~/.zyn/zig`, or `python3 -m ziglang`, and
downloaded when there's none. `run` keeps each program's build in `~/.zyn/run` (`~/.zyn/jvm-run` for the JVM), so
running a program that hasn't changed starts it at once.

A project's Maven dependencies are resolved with Maven's rules (the nearest version wins, scopes, exclusions,
parent POMs, managed versions and BOMs, version ranges and Gradle's `+`), pinned in `zyn.lock`, and downloaded into
`~/.zyn/maven`. What needs Java (reading Java classes for the type checker, javac, writing jars, SHA-256s and
downloads) goes to a small Java helper (`java/ZynJava.java`), which runs beside the compiler. Native builds don't
use the libraries: they're for the JVM.

## Building it

`bootstrap/zyn.c` is the C this compiler makes of its own source, kept in the repository so that it can be built
with nothing but Zig:

```bash
compiler/bootstrap/build.sh
```

That builds `compiler/build/zyn` from it, then checks that the new compiler compiles its source to the same C
again. After changing the source, `build.sh --update` writes `zyn.c` again from it; run it once more to build the
new compiler from the new C (it says so). The Tests workflow builds from `zyn.c` on every push, and fails if it's
out of date.

## Compiling itself

A compiler built from `zyn.c` (stage 1) compiles its own source to C (stage 2), which is built into a new
compiler; that one compiles the source again (stage 3). The C of stages 2 and 3 is the same, byte for byte, and
it's `zyn.c` itself. By hand:

```bash
cd compiler/src
../build/zyn c main.zyn > stage2.c
zig cc -O2 -std=gnu11 -w -o stage2 stage2.c ...runtime files... -lm
./stage2 c main.zyn > stage3.c
cmp stage2.c stage3.c
```

The first `zyn.c` was made by Zyn's first compiler, written in Kotlin, which built this one until it could build
itself. Every step of this one was checked against it, on every Zyn file in the repository, every example in the
docs and every program in its tests, before it was removed.

## Notes

The built-in signatures, the prelude and their docs come from `lib/`, and the runtimes from `runtime/`:
`src/embed.zyn` writes `src/check/builtins.zyn`, `src/gen/runtime.zyn`, `src/gen/jvmruntime.zyn` and
`src/check/javahelper.zyn` from them (`bootstrap/build.sh --update` runs it, and `build.sh` checks they're up to
date).

`src/docsite.zyn` is a program of its own beside the compiler: it builds the documentation site from `docs/`,
running every example with the compiler (see the main README).

`Char.isLetter()` in native programs only knows Latin, Greek and Cyrillic letters, so identifiers in other scripts
are an error in the compiler, which is a native program.
