# The Zyn compiler, in Zyn

A compiler for Zyn written in Zyn itself, for `zyn build --native`: it turns a Zyn program into C. The goal is a
compiler that compiles itself, and then replaces the Kotlin one for native builds.

It's built step by step, and each step must match the Kotlin compiler exactly. `SelfHostTest` (in `src/test`)
builds it and compares the two on every Zyn file in the repository, every example in the docs and a set of tricky cases.

| Step | | Command |
|---|---|---|
| Lexer | done | `zyn-compiler tokens FILE` |
| Parser | done | `zyn-compiler ast FILE` |
| Type checker | | |
| C generation | | |
| Compiling itself | | |

Build and try it:

```bash
cd compiler
zyn build --native
build/zyn-compiler tokens src/main.zyn
build/zyn-compiler ast src/main.zyn
```

Known differences: `Char.isLetter()` in native programs only knows Latin, Greek and Cyrillic letters, so identifiers
in other scripts are an error in this compiler (when built natively) but not in the Kotlin one.
