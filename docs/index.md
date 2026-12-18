# Zyn

<div class="hero">
<p class="lead">Zyn is a statically typed, general-purpose programming language with a familiar Kotlin-like feel. It runs your programs right away with an interpreter, compiles them to fast JVM jars that can use any Java library, and builds native executables that need no Java at all.</p>
</div>

```zyn
data User(name: String, age: Int)

fn greet(user: User): String = "Hello, {user.name}!"

let users = [User("Ada", 36), User("Linus", 54), User("Grace", 85)]

users
    |> filter { it.age < 60 }
    |> map { greet(it) }
    |> forEach { println(it) }
```

Every example in these docs is run by Zyn when the site is built, and the output you see under it is what it really printed.

## Where to start

<div class="cards">
<a class="card" href="getting-started.html"><b>Getting started</b><span>Install Zyn, write a first program and run it.</span></a>
<a class="card" href="basic-syntax.html"><b>Basic syntax</b><span>The whole language on one page, for a quick look.</span></a>
<a class="card" href="null-safety.html"><b>Null safety</b><span>How Zyn keeps null out of places it shouldn't be.</span></a>
<a class="card" href="java-interop.html"><b>Java interop</b><span>Use any Java library, extend Java classes, write plugins.</span></a>
<a class="card" href="projects.html"><b>Projects</b><span>build.zyn, Maven dependencies and runnable jars.</span></a>
<a class="card" href="native.html"><b>Native programs</b><span>Executables for Linux, macOS and Windows, without Java.</span></a>
<a class="card" href="stdlib.html"><b>Standard library</b><span>Every built-in function, with its type.</span></a>
</div>

## What Zyn is like

- **Familiar.** If you know Kotlin, Java, TypeScript or Swift, you can read Zyn right away: `fn`, `let` and `var`, classes, interfaces and lambdas.
- **Safe.** The whole program is type-checked before it runs. Types are inferred, `null` is only allowed where a type says so (`String?`), and a `match` must cover every case.
- **Pleasant.** String interpolation with `{name}`, the pipe operator `|>`, `data` types, enums that carry data, errors as values with `Result` and `try`, and `test` blocks built in.
- **Three ways to run.** `zyn run` interprets a program at once. `zyn build` makes a jar for the JVM, about as fast as Java. `zyn build --native` makes a standalone executable through C. All three print exactly the same: Zyn's own tests check it.

## A slightly longer example

```zyn
import std.math.{PI, round}

enum Shape {
    Circle(radius: Float)
    Rect(width: Float, height: Float)
}

fn area(shape: Shape): Float = match shape {
    Circle(r) -> PI * r * r
    Rect(w, h) -> w * h
}

fn parseSize(text: String): Result<Int, String> {
    let n = try text.toInt()
    if n <= 0 { return Err("the size must be positive") }
    return Ok(n)
}

fn main() {
    let shapes = [Circle(1.0), Rect(2.0, 3.0)]
    for shape in shapes {
        println("{shape} has an area of {round(area(shape))}")
    }
    println(parseSize("12"))
    println(parseSize("-3"))
    println(parseSize("twelve"))
}
```

Zyn is young: it is built for fun and for learning, step by step, with Kotlin-level ambitions. Its design notes are in [DESIGN.md](https://github.com/Zynvie/zyn-lang/blob/main/DESIGN.md).
