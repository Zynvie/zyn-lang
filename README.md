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

## Build and run

You need Java 17 or newer.

```bash
./gradlew installDist
build/install/zyn/bin/zyn run examples/tour.zyn
build/install/zyn/bin/zyn test examples/tour.zyn
```

`zyn run` runs a program; `zyn test` runs its `test` blocks; `zyn repl` lets you type code and see results
right away. Imports are found next to the file you run.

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

Native builds need [Zig](https://ziglang.org), which compiles the generated C code. The easiest way to get it
is `pip install ziglang`.

The compilers are being built in steps (see Part 2 of [DESIGN.md](DESIGN.md)). They handle numbers, strings,
variables, `if`, loops, functions, lists, maps, ranges, `null`, lambdas, closures, the standard library,
`data` types, enums, `match`, classes, interfaces, inheritance, extension functions and generics so far; for
anything else (like imports or `try`) they say which step adds it.

Run Zyn's own tests with `./gradlew test`.

## Project layout

| File | What it does |
|---|---|
| `src/main/kotlin/zyn/Lexer.kt` | Turns source text into tokens |
| `src/main/kotlin/zyn/Parser.kt` | Turns tokens into a syntax tree (AST) |
| `src/main/kotlin/zyn/Ast.kt` | The syntax tree node types |
| `src/main/kotlin/zyn/Checker.kt` | The type checker: finds type errors before the program runs |
| `src/main/kotlin/zyn/Types.kt` | Types, and how one type fits another |
| `src/main/kotlin/zyn/StdlibTypes.kt` | The types of the built-in functions |
| `src/main/kotlin/zyn/Interpreter.kt` | Runs the syntax tree |
| `src/main/kotlin/zyn/Values.kt` | How Zyn values (lists, maps, null, ...) are stored |
| `src/main/kotlin/zyn/Stdlib.kt` | Built-in functions like `map`, `filter` and `sqrt` |
| `src/main/kotlin/zyn/Prelude.kt` | Zyn code every program can use, like `Result` (written in Zyn) |
| `src/main/kotlin/zyn/Modules.kt` | Finds and loads imported files |
| `src/main/kotlin/zyn/Compiler.kt` | Compiles Zyn to JVM bytecode |
| `src/main/kotlin/zyn/Build.kt` | Builds jars, and runs compiled code for tests |
| `src/main/java/zyn/runtime/` | The runtime JVM programs use (plain Java) |
| `src/main/kotlin/zyn/NativeCompiler.kt` | Compiles Zyn to C, for native executables |
| `src/main/kotlin/zyn/NativeBuild.kt` | Runs Zig to turn the C code into an executable |
| `src/main/resources/native/` | The runtime native programs use (C) |
| `src/main/kotlin/zyn/Main.kt` | The `zyn` command-line tool, and the test runner |

- [DESIGN.md](DESIGN.md): the language design and roadmap
- [examples/tour.zyn](examples/tour.zyn): a tour of every planned feature
