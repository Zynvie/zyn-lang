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

Milestones 1 to 8 of 10 are done: numbers, math, `let`/`var`, `if`/`else`, `while`, `for` with ranges,
`break`/`continue`, strings with `{interpolation}`, functions, lambdas, closures, pipes (`|>`),
lists, maps, `null` with `?.` and `??`, a standard library (`map`, `filter`, `sorted`, `groupBy`, ...),
`data` types, enums that carry data, `match` with patterns, named/default arguments, and a static
type checker with inference, null safety, generics and exhaustive `match`, classes with inheritance,
interfaces and extension functions, and errors as values with `Result` and `try`.
The interpreter is written in Kotlin.

## Build and run

You need Java 17 or newer.

```bash
./gradlew installDist
build/install/zyn/bin/zyn run examples/m8-errors.zyn
```

Run the tests with `./gradlew test`.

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
| `src/main/kotlin/zyn/Main.kt` | The `zyn` command-line tool |

- [DESIGN.md](DESIGN.md): the language design and roadmap
- [examples/tour.zyn](examples/tour.zyn): a tour of every planned feature
