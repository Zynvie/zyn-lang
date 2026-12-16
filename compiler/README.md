# The Zyn compiler, in Zyn

A compiler for Zyn written in Zyn itself, for `zyn build --native`: it turns a Zyn program into C. The goal is a
compiler that compiles itself, and then replaces the Kotlin one for native builds.

It's built step by step, and each step must match the Kotlin compiler exactly. `SelfHostTest` (in `src/test`)
builds it and compares the two on every Zyn file in the repository, every example in the docs, every program in the
Kotlin compiler's tests (many of them with mistakes on purpose) and a set of tricky cases.

| Step | | Command |
|---|---|---|
| Lexer | done | `zyn-compiler tokens FILE` |
| Parser | done | `zyn-compiler ast FILE` |
| Type checker | done | `zyn-compiler check FILE` |
| C generation | done | `zyn-compiler c FILE`, or `c-test FILE` for a program that runs its tests |
| Compiling itself | | |

Build and try it:

```bash
cd compiler
zyn build --native
build/zyn-compiler tokens src/main.zyn
build/zyn-compiler ast src/main.zyn
build/zyn-compiler check src/main.zyn
build/zyn-compiler c src/main.zyn > main.c
```

The C it prints is built with the runtime in `src/main/resources/native`, as `zyn build --native` does:

```bash
zig cc -O2 -std=gnu11 -w -o program main.c zyn.c zyn_values.c zyn_std.c zyn_gc.c zyn_system.c -lm
```

The built-in signatures and the prelude come from the Kotlin compiler: `src/check/builtins.zyn` is written by
`SelfHostTest` when they change (the test then fails once, so the new file gets committed).

Known differences:

- Native programs can't use Java, so this compiler has no Java interop: `import java.util.UUID` is a missing module
  and every annotation is unknown. The Kotlin compiler reports those as programs that need the JVM.
- A syntax error in an imported file stops this compiler at once; the Kotlin one lists it with the type errors.
- `Char.isLetter()` in native programs only knows Latin, Greek and Cyrillic letters, so identifiers
in other scripts are an error in this compiler (when built natively) but not in the Kotlin one.
