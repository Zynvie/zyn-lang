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
- classes (with properties that have a getter and a setter), interfaces, abstract classes, `object` and companion objects, `data` types (with `copy`, and `old.diff(new)`
  for what changed, and `data Weather from "weather.json"` for types worked out from a sample file), enums that carry data, sealed interfaces, union types, anonymous records, tables
  (`table<String, Int> { name | count ... }`), distinct types, type aliases, generics with constraints (type
  arguments can be given for only the first type parameters, and the rest are worked out)
- `match` that must cover every case, with patterns for data types, enums, lists and strings, several patterns per
  case (`1, 2 -> ...`), and guards
- errors as values (`Result`, `try`, error context) and typed Java exceptions (`catching<E>`)
- `where` conditions on parameters, `lazy let`, `defer`, `use`, labels, `comptime`, `@Memo` functions, `@Deprecated` with what to
  write instead (a quick fix in the editor makes the change)
- `private` and `protected`, modules, star and multiline imports, and other names for what's imported
  (`import shapes.Point as Place`)
- `test` blocks built in: parameterized tests, property tests (`for all`), snapshots, hooks, fakes, and a clock
  that tests move by hand (`withClock { ... advance(3.hours) }`)

### Running programs

- `zyn run` interprets a program at once, with a REPL and scripts (`#!` lines and `// dep:` comments). One that runs for
  long is compiled in the background, and goes on natively from where it was
- on the JVM: `zyn build` makes jars, and Zyn code uses any Java class (`jimport`), extends Java classes, and works
  in plugins for Java programs
- native executables through C and Zig, for Linux, macOS and Windows on x86_64 and arm64, with `cimport` for C
  headers
- all three print the same, which Zyn's own tests check
- stack traces that point at Zyn lines in all three, and `zyn run --trace`, which shows every call as it happens

### Standard library

- `std` modules for text, collections, math and big numbers, regular expressions, bit operations, files and
  processes, time and scheduling, randomness, logging, the terminal, encoding and hashing
- JSON, CSV, TOML and YAML, with automatic serialization of data types, typed configuration (`loadConfig<T>`) and
  command-line options from data types (`parseArgs<T>`)
- `Secret<T>` for API keys and passwords: shown as `***` everywhere, filled in by `loadConfig`, and written out only
  where a call says `revealSecrets = true`
- `loadConfig` reads a `.env` file too, for keys kept out of git; naming styles for strings (`toSnakeCase`,
  `toCamelCase`, `toKebabCase`, `toPascalCase`); upper and lower case for every alphabet
- `withLogContext` adds fields (a request's id, say) to every log line in a block and the tasks it starts
- questions in the terminal (`ask`, `askSecret`, `confirm`, `choose`), progress bars and spinners, which write
  plain lines when the output isn't a terminal
- zip files and gzip (`std.zip`), and running other programs with a time limit, environment variables of their own and
  a way to stop them
- regular expressions that stay fast whatever the pattern, with a warning for the few that can't be
- live values (`std.signal`): change a signal, and what's computed from it and the effects that read it follow
- safe scripts (`std.script`): `Script("mod.zyn", allow = [readFiles("data")]).call("onJoin", player)` runs Zyn code that
  someone else wrote, with only the access the program gives it, and with limits on its time and memory
- concurrency with real threads (`spawn`, channels, locks), and HTTP clients and servers with TLS, graceful
  shutdown and a test client; routes and clients that read and write data types as JSON (`router.post<NewUser>`,
  `httpGetJson<T>`, `toJsonResponse`); WebSockets on both sides (`router.socket("/chat", { socket -> ... })` and
  `openSocket(url)`), with groups for rooms, JSON messages and in-memory sockets for tests

### Tools

- projects with `build.zyn`: Maven dependencies with `zyn.lock`, Zyn libraries from folders and git, modules, tasks,
  Java sources, fat and reproducible jars, relocation, publishing, templates (`zyn init --from`), strict mode,
  native builds for several systems, and a build cache
- `zyn check` (incremental), `zyn fmt`, `zyn doc`, `zyn test` with coverage and JUnit reports, `zyn bench`,
  `zyn profile` (which functions take the time), `zyn explain` for error codes, `zyn deps`, `zyn upgrade`
- a language server (`zyn lsp`) with completion and auto-imports, about 45 inspections with quick fixes,
  intentions, refactorings, navigation into Java sources, inlay hints and semantic highlighting
- made for big projects too: files are checked one by one and only again when a change can affect them, and native
  builds use every core and compile just the parts that changed
- a debugger (`zyn dap`) for the interpreter, with going back in time, and for the JVM, including attaching to a
  running JVM. Saving a file while debugging puts its new code into the running program (hot reload)
- an extension for VS Code and a plugin for IntelliJ IDEA (debugging in 2026.3 and newer)
- a docs site where every example is run when it's built, with a browser playground (WebAssembly)
- `install.sh` and `install.ps1`

The compiler, the language server, the debugger and the docs site are all written in Zyn, and Zyn builds itself
from the C it generates (`compiler/bootstrap`).
