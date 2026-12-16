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

Milestones 1 to 9 of 10 are done: numbers, math, `let`/`var`, `if`/`else`, `while`, `for` with ranges,
`break`/`continue`, strings with `{interpolation}`, functions, lambdas, closures, pipes (`|>`),
lists, maps, `null` with `?.` and `??`, a standard library (`map`, `filter`, `sorted`, `groupBy`, ...),
`data` types, enums that carry data, `match` with patterns, named/default arguments, and a static
type checker with inference, null safety, generics and exhaustive `match`, classes with inheritance,
interfaces and extension functions, errors as values with `Result` and `try`, modules (`import`) and
`test` blocks. [examples/tour.zyn](examples/tour.zyn), the sample program written before any code
existed, now runs (with three small changes made along the way, noted in DESIGN.md).
The interpreter is written in Kotlin.

## Documentation

The documentation site, in the style of the Kotlin docs, is built from the Markdown pages in [docs/](docs):

```bash
compiler/build/zyn-compiler run compiler/src/docsite.zyn --jvm build/install/zyn/bin/zyn   # → build/docs/index.html
```

Its generator, [compiler/src/docsite.zyn](compiler/src/docsite.zyn), is written in Zyn. Every example in the
docs is run while the site is built, and the output shown under it is what it printed; a broken example or link
fails the build. The examples that use Java classes run with the `zyn` given by `--jvm` (from
`./gradlew installDist`). The standard library reference is
generated from the type checker's list of built-ins. The [Docs workflow](.github/workflows/docs.yml) publishes
the site on GitHub Pages on every push to `main`.

## Build and run

You need Java 17 or newer.

```bash
./gradlew installDist
build/install/zyn/bin/zyn run examples/tour.zyn
build/install/zyn/bin/zyn test examples/tour.zyn
```

`zyn run` runs a program; `zyn test` runs its `test` blocks; `zyn repl` lets you type code and see results
right away. What comes after the file goes to the program: `zyn run app.zyn a b` → `fn main(args: List<String>)`
gets `[a, b]`, and so does the built-in `args()`. `zyn lsp` is a language server for editors (errors as you type, hover, go to definition, completion);
[editors/vscode](editors/vscode) uses it in VS Code, along with syntax highlighting, and
[editors/intellij](editors/intellij) has an IntelliJ plugin that uses it through IntelliJ's built-in LSP support. Imports are found next to the file you run.

### Compiling

`zyn build` compiles a program to a jar that runs on any Java 17+ JVM, much faster than `zyn run`.
`zyn build --native` compiles it to an executable that needs no Java at all:

```bash
build/install/zyn/bin/zyn build examples/m1-calculator.zyn
java -jar examples/m1-calculator.jar

build/install/zyn/bin/zyn build --native examples/m1-calculator.zyn
examples/m1-calculator

build/install/zyn/bin/zyn build --native --target windows examples/m1-calculator.zyn   # makes a .exe
```

Native builds use [Zig](https://ziglang.org) to compile the generated C code. If it isn't installed, Zyn
downloads it the first time (about 80 MB, once, into `~/.zyn`), so there's nothing to set up.

`zyn run --jvm` and `zyn run --native` compile and run in one step, and `zyn test --jvm` / `zyn test --native`
run a program's tests compiled.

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

Dependencies are resolved like Maven does (with Apache Maven Resolver) and downloaded into `~/.zyn/maven`.
`zyn.lock` pins the exact versions with their checksums; `zyn deps` shows the tree. `zyn build` makes
`build/my-app-1.0.0.jar` with the `implementation` libraries inside, so `java -jar` runs it as it is. The
language server uses the project's libraries too. See the docs' "Projects and dependencies" page.

### Java libraries

Programs can use Java classes with the same `import` as Zyn files:

```zyn
import java.util.{UUID, ArrayList}
import java.lang.Thread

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

Run Zyn's own tests with `./gradlew test`. They run every test program on all three backends;
`ZYN_TEST_NATIVE=0` skips the native one, `ZYN_TEST_COMPILERS=0` skips both compilers.

The test programs in [`tests/`](tests) need no Java: each `.zyn` file there has an `.expected` file with its exit
code and everything it prints. `tests/run.zyn` runs them with the Zyn-written compiler (`--native` builds them
too, and `--update` writes new `.expected` files after a change on purpose):

```bash
compiler/build/zyn-compiler run tests/run.zyn --native
```

New tests of how programs behave go there. So do tests of the commands: a `.command` file gives the command to
run (like `repl`, or `lsp` with a `.messages` file of what the editor sends), and a `.sh` script can run several,
like making a project and running it. `tests/run.zyn` explains the files a case can have. It also checks that
formatting any Zyn file in the repository, or any example in the docs, keeps its tokens and is done in one go.

## Project layout

| File | What it does |
|---|---|
| `src/main/kotlin/zyn/Lexer.kt` | Turns source text into tokens |
| `src/main/kotlin/zyn/Parser.kt` | Turns tokens into a syntax tree (AST) |
| `src/main/kotlin/zyn/Ast.kt` | The syntax tree node types |
| `src/main/kotlin/zyn/Checker.kt` | The type checker: finds type errors before the program runs |
| `src/main/kotlin/zyn/Types.kt` | Types, and how one type fits another |
| `lib/` | The built-in functions' types (`signatures.txt`), the prelude (`prelude.zyn`, Zyn code every program can use, like `Result`), their docs (`docs.json`) and Zyn's version |
| `src/main/kotlin/zyn/Interpreter.kt` | Runs the syntax tree |
| `src/main/kotlin/zyn/Values.kt` | How Zyn values (lists, maps, null, ...) are stored |
| `src/main/kotlin/zyn/Stdlib.kt` | Built-in functions like `map`, `filter` and `sqrt` |
| `src/main/kotlin/zyn/Modules.kt` | Finds and loads imported files |
| `src/main/kotlin/zyn/Compiler.kt` | Compiles Zyn to JVM bytecode |
| `src/main/kotlin/zyn/Build.kt` | Builds jars, and runs compiled code for tests |
| `src/main/java/zyn/runtime/` | The runtime JVM programs use (plain Java) |
| `src/main/kotlin/zyn/NativeCompiler.kt` | Compiles Zyn to C, for native executables |
| `src/main/kotlin/zyn/NativeBuild.kt` | Runs Zig to turn the C code into an executable |
| `runtime/` | The runtime native programs use (C) |
| `src/main/kotlin/zyn/Main.kt` | The `zyn` command-line tool, and the test runner |
| `src/main/kotlin/zyn/Project.kt` | Projects: reading `build.zyn` |
| `src/main/kotlin/zyn/Dependencies.kt`, `Maven.kt` | A project's libraries: Maven resolution, `zyn.lock` |
| `src/main/kotlin/zyn/ProjectCommands.kt` | `zyn init`, `zyn deps`, and `run`/`test`/`build` in projects |
| `src/main/kotlin/zyn/LanguageServer.kt` | `zyn lsp`, the language server for editors |
| `editors/vscode/` | The VS Code extension: highlighting, and the language server (see its README to install it) |
| `editors/intellij/` | The IntelliJ plugin (highlighting, and the language server through IntelliJ's LSP support), and an LSP4IJ setup for other editions |
| `tests/` | Test programs and what they must print, with their runner (`run.zyn`) |
| `docs/` | The documentation site's pages (Markdown), its table of contents and assets |
| `compiler/src/docsite.zyn`, `compiler/src/docsite/` | The docs generator: Markdown to HTML, running the examples, highlighting, search |

- [DESIGN.md](DESIGN.md): the language design and roadmap
- [examples/tour.zyn](examples/tour.zyn): a tour of every planned feature
