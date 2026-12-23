# Errors

Zyn separates two kinds of errors:

- **Failures you expect**, like text that isn't a number or a file that isn't there, are *values*: a function returns a `Result`, and the caller decides what to do.
- **Bugs**, like an index past the end of a list, stop the program with a clear message. `panic` does that on purpose.

## Result

`Result<T, E>` is either `Ok(value)` with a value of type `T`, or `Err(error)` with an error of type `E`:

```zyn
fn divide(a: Int, b: Int): Result<Int, String> {
    if b == 0 { return Err("can't divide {a} by zero") }
    return Ok(a / b)
}

println(divide(10, 2))
println(divide(1, 0))
```

`Result` is an ordinary [enum](data-and-enums.md#enums-with-data), so `match` handles both cases:

```zyn
fn divide(a: Int, b: Int): Result<Int, String> =
    if b == 0 { Err("division by zero") } else { Ok(a / b) }

for b in [5, 0] {
    match divide(10, b) {
        Ok(value) -> println("got {value}")
        Err(message) -> println("failed: {message}")
    }
}
```

The type checker won't let you use a `Result` as if it were its value: you have to look inside.

## Passing errors on with `try`

Most code can't fix an error itself, and passes it to its caller. `try` does that: for an `Ok` it gives the value; for an `Err`, it returns that `Err` from the function at once.

```zyn
data Size(width: Int, height: Int)

fn parseSize(text: String): Result<Size, String> {
    let parts = text.split("x")
    if parts.size != 2 { return Err("expected WIDTHxHEIGHT, got '{text}'") }
    let w = try parts[0].toInt()
    let h = try parts[1].toInt()
    return Ok(Size(w, h))
}

println(parseSize("1920x1080"))
println(parseSize("1920"))
println(parseSize("wide x 1080"))
```

`try` works in a function whose return type is a `Result` with a fitting error type. It can't be used in lambdas.

In `main()`, and at the top level of a script, there's no caller to pass the error to. There, `try` ends the program on an `Err`: it shows the error and exits with code 1. A `main` that returns a `Result` itself (`fn main(): Result<Unit, String>`) ends the same way when it gives an `Err`. In a `test`, `try` fails the test with the error instead.

```zyn error
fn main() {
    let port = try "8080".toInt()
    println("port {port}")
    let workers = try "four".toInt()
    println("workers {workers}")
}
```

## Adding context to errors

An error like `'four' is not a whole number` says what went wrong, but not where or why. `context` wraps an error in an `Error` that says what was being done:

```zyn
import std.fs.{readFile}

fn loadConfig(path: String): Result<String, Error> {
    let text = try readFile(path) context "reading {path}"
    return Ok(text)
}

fn workers(text: String): Result<Int, Error> {
    let n = try text.trim().toInt() context "reading the number of workers"
    return Ok(n)
}

match workers("four") {
    Ok(n) -> println(n)
    Err(e) -> println(e)
}
println(loadConfig("/no/such/app.toml").errorOrNull()?.report())
```

`Error` is a data type in the prelude with a `message` and the `cause` that led to it. Each `context` adds a step to the chain, so by the time an error reaches the top it tells the whole story. Printed, an `Error` shows the chain on one line, outermost first (`reading the number of workers: 'four' is not a whole number`). `report()` puts each step on its own line, and `try` in `main()` shows that:

```
Error: starting up
  caused by: reading app.toml
  caused by: 'app.toml' doesn't exist
```

`x context "..."` works on any `Result`. It's the same as `x.context("...")`. An `Ok` passes through unchanged, and an error that isn't an `Error` yet (a `String`, an enum, ...) becomes the root `Error`, with its text as the message. `messages()` gives the chain as a list, and `root()` the error that started it. A function that returns `Result<T, Error>` can make its own with `Err(Error("expected NAME,AGE"))`.

## Working with results

`Result` has helper functions, so a `match` isn't always needed:

```zyn
let good = "42".toInt()
let bad = "forty-two".toInt()

println(good.getOrElse(0))
println(bad.getOrElse(0))
println(bad.getOrNull())
println(bad.errorOrNull())
println(good.isOk())
println(good.map { it * 2 })
println(bad.mapErr { "Oops: {it}" })
println(good.andThen { n -> if n > 100 { Ok(n) } else { Err("too small") } })
```

`unwrap()` gives the value of an `Ok`, and stops the program for an `Err`. Use it when an `Err` would be a bug:

```zyn error
let port = "eighty".toInt().unwrap()
```

All of these are listed in the [standard library](stdlib.md#result).

## Your own error types

The error can be any type. An enum describes the ways something can fail, and `match` makes sure each is handled:

```zyn
enum LoginError {
    UnknownUser(name: String)
    WrongPassword
    Locked(minutes: Int)
}

fn login(name: String, password: String): Result<String, LoginError> = match {
    name != "ada" -> Err(UnknownUser(name))
    password != "secret" -> Err(WrongPassword)
    _ -> Ok("token-123")
}

fn explain(e: LoginError): String = match e {
    UnknownUser(n) -> "nobody is called {n}"
    WrongPassword -> "wrong password"
    Locked(m) -> "try again in {m} minutes"
}

for attempt in [["bob", "x"], ["ada", "x"], ["ada", "secret"]] {
    match login(attempt[0], attempt[1]) {
        Ok(token) -> println("logged in: {token}")
        Err(e) -> println("can't log in: {explain(e)}")
    }
}
```

## Panic

`panic(message)` stops the program with an error. It's for things that should never happen; a program that panics ends with exit code 70.

```zyn error
fn percent(part: Int, whole: Int): Int {
    if whole == 0 { panic("percent of nothing") }
    return part * 100 / whole
}

println(percent(1, 4))
println(percent(1, 0))
```

Errors while running show the line they happened on, in every way of running a program: interpreted, as a jar and native. Other runtime errors work the same way: an index out of bounds, dividing an `Int` by zero, a too-big `Int`, a failed `assert`, endless recursion.

## Stack traces

When the error happened inside a function, the message also shows how the program got there, innermost call first, with the file and line of each call:

```zyn error
fn average(numbers: List<Int>): Int = numbers.sum() / numbers.size

fn report(scores: List<Int>) {
    println("average: {average(scores)}")
}

fn main() {
    report([])
}
```

```
Runtime error: Division by zero
  --> average.zyn:1:53
  |
1 | fn average(numbers: List<Int>): Int = numbers.sum() / numbers.size
  |                                                     ^
  at average (average.zyn:1)
  at report (average.zyn:4)
  at main (average.zyn:8)
  hint: check that the number you divide by isn't 0 first
```

The trace looks the same interpreted, as a jar and native; the jar and the native binary leave out the column.

- A method shows as `Type.method`, a constructor as the type's name, a lambda as `lambda` and a test as `test "its name"`. Code at the top of a script shows as `top level`.
- A function that calls itself over and over shows once, then `... the same call N more times`. A very long trace shows its first 30 and last 5 lines.
- Calls inside the standard library are left out, so the trace starts in your own code. A line at the end says how many were hidden. [`--full-trace`](command-line.md#running-programs) shows them (`zyn run --full-trace app.zyn`, `zyn test --full-trace`, or `ZYN_FULL_TRACE=1` for a built program).
- For common errors a `hint:` line says what usually fixes it. An index out of bounds suggests `getOrNull(index)`, which gives `null` for an index that isn't in the list. A missing map key suggests `getOrDefault`, an `Int` overflow suggests `BigInt`, and `unwrap()` on an `Err` suggests `try`.

## Seeing every call

When a program gives the wrong answer and no error, `zyn run --trace` shows how it got there: every call of the program's functions, with its values and its result, as it happens.

```zyn
fn total(prices: List<Int>): Int {
    var sum = 0
    for p in prices {
        sum = add(sum, p)
    }
    return sum
}

fn add(a: Int, b: Int): Int = a + b

fn main() {
    println("Total: {total([2, 3])}")
}
```

```text
$ zyn run --trace shop.zyn
total([2, 3])
  add(0, 2) = 2
  add(2, 3) = 5
total([2, 3]) = 5
Total: 5
```

A call that makes no others takes one line. Otherwise the calls it makes are inside it, and its result comes after them. There's nothing to add to the program, and it works the same with `--jvm` and `--native`.

- The trace goes to the error output, so `zyn run --trace app.zyn 2> trace.txt` keeps it apart from what the program prints.
- `--trace=add` shows only the calls of `add`, `--trace=Account` those of a type's functions, and `--trace=Account.deposit` one of them. Several are separated by commas.
- A method shows as `Account.deposit(5)`, and a function of a data type or an extension function on its value: `Point(x=1, y=2).length() = 2.23`. A property with a getter shows as `Account.label = "Bo"`, and setting one as `set Account.balance = 5`.
- A call that an error ended shows `failed`. The calls in a [task](concurrent.md) start with `[task 1]`.
- Long values are cut, and a [`Secret`](serialization.md#secrets) stays `***`. Lambdas, constructors and the standard library's own functions aren't shown.

`zyn test --trace --only "adds up"` does the same for a test.

## Catching runtime errors

A bug stops the program, but sometimes one piece of work shouldn't take everything down with it: one bad request to a server, one plugin, one file of many. `runCatching { }` runs its block and gives `Ok` with its value, or `Err` with the message of the runtime error that stopped it: a `panic`, a failed `assert`, an index out of bounds, dividing by zero:

```zyn
fn risky(i: Int): Int = [10, 20, 30][i]

println(runCatching { risky(1) })
println(runCatching { risky(5) })

let printed = runCatching { panic("out of paper") }
match printed {
    Ok(_) -> println("printed")
    Err(e) -> println("didn't print: {e}")
}
```

It needs no import and works the same interpreted, as a jar and native. `exit()` still ends the program: it isn't an error. Prefer `Result` for failures you expect; `runCatching` is the safety net for the ones you don't. Java exceptions are caught with `catching<E> { }` (see [Java interop](java-interop.md)).

## Assertions

`assert(condition)` and `assertEq(actual, expected)` stop the program when something isn't as it should be. They're mostly used in [tests](testing.md), but work anywhere:

```zyn error
let items = [1, 2, 3]
assert(items.size == 3)
assertEq(items.sum(), 7)
```
