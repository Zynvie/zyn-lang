# Playground

Edit this program and press **Run** (or Ctrl+Enter) to run it in your browser. Nothing is installed and nothing leaves your computer: the playground is Zyn's own type checker and interpreter, compiled to WebAssembly.

```zyn
data City(name: String, people: Int)

let cities = [
    City("Lagos", 15_400_000),
    City("Lima", 10_900_000),
    City("Oslo", 709_000),
]

for city in cities.sortedBy({ c -> c.name }) {
    println("{city.name}: {city.people.format()} people")
}

let big = cities.filter({ c -> c.people > 1_000_000 }).map({ c -> c.name })
println("Big cities: {big.joinToString(", ")}")
```

Tests run too. In an example that has `test` blocks, Run runs the tests, like `zyn test`:

```zyn test
fn slug(title: String): String = title.lowercase().split(" ").filter({ w -> w != "" }).joinToString("-")

test "words are joined with dashes" {
    assertEq(slug("Hello Zyn World"), "hello-zyn-world")
}

test "extra spaces are dropped" {
    assertEq(slug("  Zyn   by example "), "zyn-by-example")
}
```

Every example in these docs that can run in a browser has a Run button, like the ones above.

## What it can't do

The browser has no files, network or other programs, so a program that uses [std.fs](stdlib.md#std-fs), [std.http](http.md) or [std.process](stdlib.md#std-process) only runs with `zyn` on your computer, and so do programs that use [Java classes](java-interop.md) or [C headers](native.md#c-libraries). `args()` is empty, `readLine()` gives `null`, and `env(...)` gives `null`. Very deep recursion stops sooner than with `zyn`, since the browser's stack is smaller.

There are no threads either: a [task](concurrent.md) runs to its end when it's started, before the code after `spawn`. Programs that share work between tasks give the same results that way, but a task that waits for one started after it stops with an error, and a job from `every` or `daily` runs until you press **Stop**.

The playground runs programs with the interpreter that `zyn run` uses, so they print exactly what they print there. To install Zyn, see [Getting started](getting-started.md).
