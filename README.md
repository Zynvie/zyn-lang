# Zyn

A statically typed, general-purpose programming language with a Kotlin/Java feel and a few twists:
pipes (`|>`), `match` with data-carrying enums, null safety, errors as values, and built-in `test` blocks.

Zyn source files use the `.zyn` extension.

```zyn
enum Shape {
    Circle(radius: Float)
    Rect(width: Float, height: Float)
}

fn area(shape: Shape): Float = match shape {
    Circle(r)  -> 3.14 * r * r
    Rect(w, h) -> w * h
}

fn main() {
    [Circle(2.0), Rect(3.0, 4.0)]
        |> map { area(it) }
        |> println
}
```

## Status

Zyn hasn't had a release yet: 1.0 comes when it's ready. [CHANGELOG.md](CHANGELOG.md) sums up what it has, and
[Versions and compatibility](docs/compatibility.md) says what 1.0 promises: from then on, minor and patch versions
don't break working code.

Zyn is written in Zyn: the `zyn` command (interpreter, compilers, language server, formatter and all) is the
program in [compiler/](compiler), and it compiles itself.

## Install

On Linux or macOS:

```bash
curl -fsSL https://raw.githubusercontent.com/Zynvie/zyn-lang/main/install.sh | sh
```

On Windows, in PowerShell:

```powershell
irm https://raw.githubusercontent.com/Zynvie/zyn-lang/main/install.ps1 | iex
```

This installs the newest [release](https://github.com/Zynvie/zyn-lang/releases) in `~/.zyn/bin`; `zyn upgrade`
updates it later. To build Zyn from its source instead, see [Build and run](#build-and-run).

## Documentation

The documentation site, in the style of the Kotlin docs, is built from the Markdown pages in [docs/](docs):

```bash
compiler/build/zyn run compiler/src/docsite.zyn   # → build/docs/index.html
```

Its generator, [compiler/src/docsite.zyn](compiler/src/docsite.zyn), is written in Zyn. Every example in the
docs is run while the site is built, and the output shown under it is what it printed; a broken example or link
fails the build. The examples that use Java classes run on the JVM, so building the docs needs a JDK. The standard
library reference is
generated from the type checker's list of built-ins. The [Docs workflow](.github/workflows/docs.yml) publishes
the site on GitHub Pages on every push to `main`.

## Build and run

Building Zyn takes only [Zig](https://ziglang.org) 0.17.1 (`pip install ziglang==0.17.1`, or a download from Zig's site):
[compiler/bootstrap/zyn.c](compiler/bootstrap) is the C the compiler made of its own source, and the script builds
it, then checks that the new `zyn` compiles its source to that same C.

```bash
compiler/bootstrap/build.sh        # makes compiler/build/zyn
compiler/build/zyn run examples/tour.zyn
compiler/build/zyn test examples/tour.zyn
```

Put `compiler/build` on your `PATH` to type just `zyn`. Programs that use Java classes, and jars (`zyn build`),
need a JDK 21 or newer.

### Releases

[compiler/bootstrap/release.sh](compiler/bootstrap/release.sh) builds `zyn` for Linux, macOS and Windows (x86_64
and arm64) from `zyn.c`, all on one computer, as Zig compiles for every system. The
[Release workflow](.github/workflows/release.yml) runs it when a version tag is pushed, installs each build on its
own system with [install.sh](install.sh) or [install.ps1](install.ps1) to try it, then publishes the GitHub
release. To make one:

1. Set the version in [lib/version.txt](lib/version.txt).
2. Run `compiler/bootstrap/build.sh --update` until it says Done (the version is built into `zyn`).
3. In [CHANGELOG.md](CHANGELOG.md), rename "Unreleased" to the version (`## 1.0.0`, or `## 1.0.0 - 2027-01-15`):
   that section becomes the release's notes, and the workflow stops without one.
4. Commit, then tag and push: `git tag v1.0.0 && git push origin v1.0.0`.

To try all of it without releasing, run the workflow by hand (*Actions → Release → Run workflow*, or
`gh workflow run release.yml`): it builds and tries every system, and shows the notes the next release would have,
but publishes nothing. `compiler/bootstrap/release-notes.sh Unreleased` prints those notes too.

`zyn run` runs a program; `zyn test` runs its `test` blocks; `zyn repl` lets you type code and see results
right away. What comes after the file goes to the program: `zyn run app.zyn a b` → `fn main(args: List<String>)`
gets `[a, b]`, and so does `args()` from `std.system`. `zyn lsp` is a language server for editors (errors as you type, hover, go to definition, completion), and `zyn dap` a debugger for them;
[editors/vscode](editors/vscode) uses both in VS Code, along with syntax highlighting, and
[editors/intellij](editors/intellij) has an IntelliJ plugin that uses it through IntelliJ's built-in LSP support. Imports are found next to the file you run.

### Compiling

`zyn build` compiles a program to a jar that runs on Java 21 or newer, much faster than `zyn run` (it writes Java
source, which the JDK's javac compiles).
`zyn build --native` compiles it to an executable that needs no Java at all:

```bash
zyn build examples/m1-calculator.zyn
java -jar examples/m1-calculator.jar

zyn build --native examples/m1-calculator.zyn
examples/m1-calculator

zyn build --native --target windows examples/m1-calculator.zyn   # makes a .exe
```

Native builds use [Zig](https://ziglang.org) to compile the generated C code. If it isn't installed, Zyn
downloads it the first time (about 80 MB, once, into `~/.zyn`), so there's nothing to set up.

`zyn run --jvm` and `zyn run --native` compile and run in one step, and `zyn test --jvm` / `zyn test --native`
run a program's tests compiled. Plain `zyn run` starts at once by interpreting, and a program that's still busy after a
second goes on natively from where it is, once it's compiled in the background.

Both compilers handle the whole language: every program in Zyn's test suite prints the same with the
interpreter, the JVM compiler and the native compiler (the tests check this). Native programs free memory
with their own garbage collector. All the milestones in Part 2 of [DESIGN.md](DESIGN.md) are done.

### Projects and dependencies

A folder with a `build.zyn` is a project. `zyn init my-app` makes one; inside it, `zyn run`, `zyn test` and
`zyn build` need no file name. The build file is Zyn code, in the style of Gradle's Kotlin build files:

```zyn
project {
    name = "my-app"
    version = "1.0.0"
}

repositories {
    mavenCentral()
}

dependencies {
    implementation("com.google.code.gson:gson:2.11.0")    // bundled in the jar
    compileOnly("io.papermc.paper:paper-api:1.21.11-R0.1-SNAPSHOT")   // not bundled: the host has it
}
```

Dependencies are resolved with Maven's rules (by Zyn's own resolver, `compiler/src/maven.zyn`) and downloaded into `~/.zyn/maven`.
`zyn.lock` pins the exact versions with their checksums; `zyn deps` shows the tree. `zyn build` makes
`build/my-app-1.0.0.jar` with the `implementation` libraries inside, so `java -jar` runs it as it is. The
language server uses the project's libraries too. See the docs' "Projects and dependencies" page.

### Java libraries

Programs can use Java classes, imported with `jimport`:

```zyn
jimport java.util.{UUID, ArrayList}
jimport java.lang.Thread

let names = ArrayList<String>()
names.add("Ada")
println("{UUID.randomUUID()} {names.size()}")
Thread { println("hello from a thread") }.start()
```

In a project, libraries come from `build.zyn`; for a single file, `--classpath` adds jars (`zyn run --classpath lib.jar app.zyn`, same for `test` and `build`). Zyn classes can extend
Java classes and implement Java interfaces, and declarations can have Java annotations (`@EventHandler`).
Programs that use Java need the JVM: `zyn run` compiles them first, and native builds aren't possible.
Files in a `resources/` folder next to the program go into the jar.
[examples/minecraft-plugin](examples/minecraft-plugin) is a Minecraft (Paper) plugin written in Zyn.

### Zyn's own tests

Each `.zyn` file in [`tests/`](tests) has an `.expected` file with its exit code and everything it prints.
`tests/run.zyn` runs them with the interpreter; `--native` also builds each one natively and `--jvm` compiles each
for the JVM, and both must print the same. `--update` writes new `.expected` files after a change on purpose:

```bash
compiler/build/zyn run tests/run.zyn --native
compiler/build/zyn run tests/run.zyn --jvm
```

New tests of how programs behave go there. So do tests of the commands: a `.command` file gives the command to
run (like `repl`, or `lsp` and `dap` with a `.messages` file of what the editor sends), and a `.sh` script can run several,
like making a project and running it. `tests/run.zyn` explains the files a case can have. It also checks that
formatting any Zyn file in the repository, or any example in the docs, keeps its tokens and is done in one go.

## Project layout

| File | What it does |
|---|---|
| `compiler/src/main.zyn` | The `zyn` command: `run`, `test`, `build`, `repl`, `fmt`, `init`, `deps`, `lsp`, `dap`, ... |
| `compiler/src/syntax/` | The lexer (source text to tokens), the parser (tokens to a syntax tree) and the tree's node types |
| `compiler/src/check/` | The type checker, its types, imported files (`modules.zyn`), and Java classes (`java.zyn`) |
| `lib/` | The built-in functions' types (`signatures.txt`), the prelude (`prelude.zyn`, Zyn code every program can use, like `Result`), the `std` modules (`std/`, imported like `import std.fs.{readFile}`), their docs (`docs.json`) and Zyn's version |
| `compiler/src/interp/` | The interpreter and the REPL. `takeover.zyn` is how `zyn run` goes on natively with a program that runs for long |
| `compiler/src/interp/scripts.zyn`, `guard.zyn`, `compiler/src/engine.zyn` | Scripts that a program runs (`std.script`): what they may do, and the checker and interpreter that go into a compiled program for them |
| `compiler/src/gen/native.zyn`, `zig.zyn` | Compiles Zyn to C, and runs Zig to turn it into an executable |
| `runtime/` | The runtime native programs use (C) |
| `compiler/src/gen/jvm.zyn`, `jvmbuild.zyn` | Compiles Zyn to Java source for javac, and builds jars |
| `runtime/jvm/zyn/runtime/` | The runtime JVM programs use (plain Java) |
| `compiler/java/ZynJava.java` | The Java helper: tells the compiler about Java classes, runs javac, writes jars, downloads |
| `compiler/java/ZynDebug.java` | The debugger for programs on the JVM (with Java's debugging interface), which `zyn dap` hands over to |
| `compiler/src/project.zyn`, `deps.zyn`, `maven.zyn` | Projects: reading `build.zyn`, and their libraries (Maven resolution, `zyn.lock`) |
| `compiler/src/lsp/` | `zyn lsp`, the language server for editors |
| `compiler/src/dap/` | `zyn dap`, the debugger for editors (Debug Adapter Protocol), running programs in the interpreter (or on the JVM, with `ZynDebug.java`) |
| `compiler/src/changes.zyn`, `interp/reload.zyn`, `gen/hot.zyn` | Hot reload: what changed in a program that's being debugged, and its new code for the interpreter and a JVM |
| `compiler/src/format.zyn` | `zyn fmt`, Zyn's code style |
| `compiler/src/embed.zyn` | Puts `lib/`, `runtime/`, the Java helper and the JVM debugger inside the compiler (it has no files of its own when it runs) |
| `compiler/bootstrap/` | `zyn.c`, the C the compiler makes of its own source, `build.sh`, which builds `zyn` from it with Zig, and `release.sh`, which builds it for every system |
| `install.sh`, `install.ps1` | Install the newest release (on Linux and macOS, and on Windows) |
| `editors/vscode/` | The VS Code extension: highlighting, the language server and the debugger (see its README to install it) |
| `editors/intellij/` | The IntelliJ plugin (highlighting, and the language server through IntelliJ's LSP support), and an LSP4IJ setup for other editions |
| `tests/` | Test programs and what they must print, with their runner (`run.zyn`) |
| `docs/` | The documentation site's pages (Markdown), its table of contents and assets |
| `compiler/src/docsite.zyn`, `compiler/src/docsite/` | The docs generator: Markdown to HTML, running the examples, highlighting, search |

- [DESIGN.md](DESIGN.md): the language design and roadmap
- [examples/tour.zyn](examples/tour.zyn): a tour of every planned feature

## License

All rights reserved: see [LICENSE](LICENSE). The code is public to read, but using, copying or distributing it needs permission.
