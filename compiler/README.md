# The Zyn compiler, in Zyn

A compiler for Zyn written in Zyn itself: it turns a Zyn program into C. It compiles itself, and `zyn build
--native` uses it: Zyn builds it the first time it's needed (see `SelfHosted.kt` and the "Compiling itself" part of
DESIGN.md).

It's built step by step, and each step must match the Kotlin compiler exactly. `SelfHostTest` (in `src/test`)
builds it and compares the two on every Zyn file in the repository, every example in the docs, every program in the
Kotlin compiler's tests (many of them with mistakes on purpose) and a set of tricky cases.

| Step | | Command |
|---|---|---|
| Lexer | done | `zyn-compiler tokens FILE` |
| Parser | done | `zyn-compiler ast FILE` |
| Type checker | done | `zyn-compiler check FILE` |
| C generation | done | `zyn-compiler c FILE`, or `c-test FILE` for a program that runs its tests |
| Compiling itself | done | stage 2 and stage 3 give the same C |
| JVM generation | done | `zyn-compiler java FILE`: Java source, which javac compiles |
| Building and running | done | `zyn-compiler run FILE [ARGS...]`, `test FILE`, `build FILE [-o OUT]`, each with `--jvm` or `--native` |
| Maven dependencies | done | `zyn-compiler deps [--update]`, and `zyn.lock`, as `zyn` resolves them |
| Formatting | done | `zyn-compiler fmt [--check] [FILES OR FOLDERS...]`, or `format FILE` to print one file formatted |

Build and try it:

```bash
cd compiler
zyn build --native
build/zyn-compiler tokens src/main.zyn
build/zyn-compiler ast src/main.zyn
build/zyn-compiler check src/main.zyn
build/zyn-compiler c src/main.zyn > main.c
```

The C it prints is built with the runtime in `runtime/`, as `zyn build --native` does:

```bash
zig cc -O2 -std=gnu11 -w -o program main.c zyn.c zyn_values.c zyn_std.c zyn_gc.c zyn_system.c -lm
```

## Building and running programs

It does what `zyn run`, `zyn test` and `zyn build` do. Programs are interpreted, unless they use Java or `--jvm` says
to compile them for the JVM (as Java source, compiled with javac: it needs a JDK), or `--native` to build them with
Zig:

```bash
build/zyn-compiler run app.zyn some arguments       # interprets it (on the JVM if it uses Java)
build/zyn-compiler run --jvm app.zyn                # compiles it for the JVM (unless it hasn't changed) and runs it
build/zyn-compiler run --native app.zyn             # builds it with Zig (unless it hasn't changed) and runs it
build/zyn-compiler test app.zyn                     # runs the file's tests (also with --jvm or --native)
build/zyn-compiler build app.zyn                    # builds app.jar, which java -jar runs
build/zyn-compiler build --native app.zyn           # builds the executable app
build/zyn-compiler build --native app.zyn --target windows   # app.exe, for Windows (also linux, macos, linux-arm, macos-arm)
build/zyn-compiler fmt                              # formats the .zyn files here and below, like zyn fmt
```

`--classpath JARS` adds Java libraries to run, test and build.

In a project (a folder with a `build.zyn`, here or above), the file can be left out, as with `zyn`:

```bash
zyn-compiler run some arguments    # runs the project's main (arguments that look like options go after --)
zyn-compiler test                  # runs the tests of every source file, then shows the totals
zyn-compiler build                 # builds build/<name>-<version>.jar, with the project's libraries inside
zyn-compiler build --native        # builds build/<project name>
zyn-compiler deps                  # shows the project's dependencies (--update: resolves them again)
zyn-compiler fmt                   # formats the project's sources and build.zyn
```

The C runtime comes inside it (`src/gen/runtime.zyn`, which `src/embed.zyn` writes from
`runtime/`). Zig is found as `$ZYN_ZIG`, `zig` on the `PATH`, the one Zyn downloaded into
`~/.zyn/zig`, or `python3 -m ziglang`; unlike `zyn`, it doesn't download Zig itself. `run` keeps each program's
build in `~/.zyn/run` (`~/.zyn/jvm-run` for the JVM), so running a program that hasn't changed starts it at once.

A project's Maven dependencies are resolved as `zyn` resolves them (with Maven's rules: the nearest version wins,
scopes, exclusions, parent POMs, managed versions and BOMs, version ranges and Gradle's `+`), into the same
`zyn.lock`, and downloaded into `~/.zyn/maven`. What takes binary files (jars, SHA-256s, downloads) goes to a small
Java helper (`java/ZynJava.java`), which also reads Java classes for the type checker. Native builds don't use the
libraries: they're for the JVM.

## Compiling itself

The Kotlin compiler builds this one (stage 1). Stage 1 compiles its own source to C (stage 2), which is built
into a new compiler; that one compiles the source again (stage 3). The C of stages 2 and 3 is the same, byte for
byte, and it's also what the Kotlin compiler makes of the source. `SelfHostTest` checks all of this, and the Tests
workflow runs it on every push. By hand:

```bash
cd compiler/src
../build/zyn-compiler c main.zyn > stage2.c
zig cc -O2 -std=gnu11 -w -o stage2 stage2.c ...runtime files... -lm
./stage2 c main.zyn > stage3.c
cmp stage2.c stage3.c
```

## Building it without Java

`bootstrap/zyn-compiler.c` is the C this compiler makes of its own source, kept in the repository so that it can
be built with nothing but Zig:

```bash
compiler/bootstrap/build.sh
```

That builds `compiler/build/zyn-compiler` from it, then checks that the new compiler compiles its source to the
same C again. `SelfHostTest` writes the file again when the source changes (and fails once, so it gets committed);
`build.sh --update` does the same without Java. The Tests workflow builds from it on Linux.

## Notes

The built-in signatures, the prelude and their docs come from `lib/`: `src/embed.zyn` writes
`src/check/builtins.zyn` from them (`bootstrap/build.sh --update` runs it, and `build.sh` checks it's up to date).

`src/docsite.zyn` is a program of its own beside the compiler: it builds the documentation site from `docs/`,
running every example with the compiler (see the main README).

Known differences:

- Native programs can't use Java, so this compiler has no Java interop: `jimport java.util.UUID` is an error
  and every annotation is unknown. The Kotlin compiler reports those as programs that need the JVM.
- A syntax error in an imported file stops this compiler at once; the Kotlin one lists it with the type errors.
- `Char.isLetter()` in native programs only knows Latin, Greek and Cyrillic letters, so identifiers
in other scripts are an error in this compiler (when built natively) but not in the Kotlin one.
