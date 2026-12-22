# Changelog

What changed in each version of Zyn. Versions are numbered as [Versions and compatibility](docs/compatibility.md)
says: from 1.0 on, nothing in a minor or patch version breaks working code.

When a version is released, its section here becomes the GitHub release's notes, so the release workflow stops if
the version has none. Changes go under "Unreleased" until then.

## Unreleased

The first release. Zyn so far, in short:

### Language

- Statically typed, with types inferred; `null` only where a type allows it (`String?`), with `?.`, `??`, smart
  casts, and `?? return` / `?? continue` / `?? break`
- `fn`, `let`, `var`, lambdas, extension functions and properties, operator functions, default and named arguments,
  `vararg`, the pipe operator `|>`, string interpolation, tagged strings, destructuring
- classes, interfaces, abstract classes, `object` and companion objects, `data` types, enums that carry data, sealed
  interfaces, union types, anonymous records, distinct types, type aliases, generics with constraints
- `match` that must cover every case, with patterns for data types, enums, lists and strings, and guards
- errors as values (`Result`, `try`, error context) and typed Java exceptions (`catching<E>`)
- `where` conditions on parameters, `lazy let`, `defer`, `use`, labels, `comptime`, `@Memo` functions, `@Deprecated`
- `private` and `protected`, modules, star and multiline imports
- `test` blocks built in: parameterized tests, property tests (`for all`), snapshots, hooks, fakes

### Running programs

- `zyn run` interprets a program at once, with a REPL and scripts (`#!` lines and `// dep:` comments)
- on the JVM: `zyn build` makes jars, and Zyn code uses any Java class (`jimport`), extends Java classes, and works
  in plugins for Java programs
- native executables through C and Zig, for Linux, macOS and Windows on x86_64 and arm64, with `cimport` for C
  headers
- all three print the same, which Zyn's own tests check
- stack traces that point at Zyn lines in all three

### Standard library

- `std` modules for text, collections, math and big numbers, regular expressions, bit operations, files and
  processes, time and scheduling, randomness, logging, the terminal, encoding and hashing
- JSON, CSV, TOML and YAML, with automatic serialization of data types, typed configuration (`loadConfig<T>`) and
  command-line options from data types (`parseArgs<T>`)
- concurrency with real threads (`spawn`, channels, locks), and HTTP clients and servers with TLS, graceful
  shutdown and a test client

### Tools

- projects with `build.zyn`: Maven dependencies with `zyn.lock`, Zyn libraries from folders and git, modules, tasks,
  Java sources, fat and reproducible jars, relocation, publishing, templates (`zyn init --from`), strict mode,
  native builds for several systems, and a build cache
- `zyn check` (incremental), `zyn fmt`, `zyn doc`, `zyn test` with coverage and JUnit reports, `zyn bench`,
  `zyn explain` for error codes, `zyn deps`, `zyn upgrade`
- a language server (`zyn lsp`) with completion and auto-imports, about 45 inspections with quick fixes,
  intentions, refactorings, navigation into Java sources, inlay hints and semantic highlighting
- a debugger (`zyn dap`) for the interpreter, with going back in time, and for the JVM, including attaching to a
  running JVM
- an extension for VS Code and a plugin for IntelliJ IDEA (debugging in 2026.3 and newer)
- a docs site where every example is run when it's built, with a browser playground (WebAssembly)
- `install.sh` and `install.ps1`

The compiler, the language server, the debugger and the docs site are all written in Zyn, and Zyn builds itself
from the C it generates (`compiler/bootstrap`).
