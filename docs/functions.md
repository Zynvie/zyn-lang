# Functions

Functions are declared with `fn`. Parameters have their type written after a colon, and so does the result:

```zyn
fn add(a: Int, b: Int): Int {
    return a + b
}

println(add(2, 3))
```

## Expression bodies

A function that is one expression can be written with `=`. Its return type can then be left out:

```zyn
fn square(x: Int) = x * x
fn isAdult(age: Int): Bool = age >= 18

println(square(9))
println(isAdult(15))
```

A function without a return type, and with a block body, returns `Unit` (nothing useful).

## Default values and named arguments

Parameters can have default values. Arguments can be given by name, which also makes calls easier to read:

```zyn
fn greet(name: String, greeting: String = "Hello", punctuation: String = "!"): String =
    "{greeting}, {name}{punctuation}"

println(greet("Ada"))
println(greet("Ada", "Welcome"))
println(greet("Ada", punctuation = "?"))
println(greet(greeting = "Hi", name = "Grace"))
```

Unnamed arguments come before named ones.

A default can be any expression. It's worked out for each call that leaves the argument out, and it can use the parameters before it:

```zyn
fn area(width: Int, height: Int = width): Int = width * height

println(area(3))
println(area(3, 5))
```

A method's defaults can also use the object (`this` and its members). When a class overrides a method, it can give a parameter a default of its own, or leave it out to keep the one it has.

## Where conditions

A parameter's type can say more than its type: `where` adds a condition the value must meet, with `it` for the value. The condition is checked where the value comes in, and when it doesn't hold, the error points at the call, the line that's wrong, not at the function:

```zyn
fn connect(host: String where it.isNotEmpty(), port: Int where it in 1..65535): String =
    "{host}:{port}"

println(connect("example.com", 443))
let port = 0
println(runCatching({ -> connect("example.com", port) }))
```

```
example.com:443
Err('port' needs it in 1..65535, but got 0)
```

Conditions go on:

- **parameters**: `count: Int where it > 0`, checked at each call
- **return types**: `fn find(): Int where it >= 0 { ... }`, checked at each `return`, with the error at the `return`
- **variables and properties with a type**: `var level: Int where it in 0..10 = 5`, checked when they're set, and at each assignment after that, with the error at the assignment
- **type aliases**: `typealias Port = Int where it in 1..65535`, checked wherever a value goes into a `Port`: a parameter, a variable, a return value (see [type aliases](types.md#type-aliases))
- **data types and classes**: `data Span(start: Int, end: Int) where start <= end` names the fields; it's checked when a value is made, and for a class, whenever one of its `var` properties is set (see [classes](classes.md#where-conditions))

When the value is a literal, the condition is checked as the program compiles: writing `connect("example.com", 0)`, with the literal `0`, is a type error, not a runtime one. A condition can use `it` (or the fields, for a data type or class), and top-level functions and values.

The checks stay in release builds. `--unchecked` (for `run`, `test` and `build`) leaves them out, for code where every call counts and the conditions are known to hold.

## Any number of arguments

A `vararg` parameter takes any number of arguments, none included. Inside the function it's a `List`:

```zyn
fn average(vararg values: Float): Float =
    if values.isEmpty() { 0.0 } else { values.sum() / values.size }

println(average(1.0, 2.0, 4.5))
println(average())

fn tag(name: String, vararg classes: String): String =
    "<{name} class=\"{classes.joinToString(" ")}\">"

println(tag("div", "card", "wide"))
```

Only the last parameter can be `vararg`, and its arguments are given without a name. They're given one by one: a list can't be passed in their place, so a function that's mostly called with a list is better off taking a `List`.

## Calling before declaring

Functions can be used before the line that declares them, so a file can be ordered however reads best:

```zyn
println(isEven(10))

fn isEven(n: Int): Bool = n % 2 == 0
```

Top-level variables get their values in order, though, from top to bottom. A function that uses one before its line has run stops the program with an error:

```zyn error
let price = withTax(100.0)
let taxRate = 0.2

fn withTax(amount: Float): Float = amount * (1.0 + taxRate)
```

Here `taxRate` has to come first. (A `lazy let` can be anywhere: it's worked out the first time it's used.)

## Recursion

```zyn
fn factorial(n: Int): Int = if n <= 1 { 1 } else { n * factorial(n - 1) }

println(factorial(20))
```

A recursive function sometimes needs its return type written out: when what it returns can't be worked out without already knowing it, an error says so. Run with `zyn run`, functions can call each other 10,000 deep; programs built for the JVM or natively go much deeper.

## Keeping results

`@Memo` makes a function keep the results it gives, by its arguments: called again with the same ones, it gives the kept result instead of working it out again. Recursive calls use the kept results too, so this takes 81 calls instead of billions:

```zyn
@Memo
fn fib(n: Int): Int = if n < 2 { n } else { fib(n - 1) + fib(n - 2) }

println(fib(80))
```

`@Memo(expire = 5.minutes)` keeps each result for that long, for values that change now and then, like a page downloaded from a server:

```zyn
import std.time.{minutes}

@Memo(expire = 5.minutes)
fn exchangeRate(currency: String): Float = if currency == "EUR" { 1.08 } else { 1.0 }

println(exchangeRate("EUR"))
```

The arguments are compared by value, like `==` does (an extension function's receiver counts as one), so they should be values that don't change, like numbers, strings and data. Tasks can call a memoized function at the same time. A call that fails keeps nothing. `@Memo` goes on top-level functions.

## Local functions

Functions can be declared inside other functions, and use the variables around them:

```zyn
fn report(items: List<String>) {
    let prefix = "*"
    fn line(text: String) = println("{prefix} {text}")
    for item in items { line(item) }
}

report(["one", "two"])
```

## Lambdas

A lambda is a function without a name, written in braces: parameters, `->`, then the body. Its value is its last expression.

```zyn
let add = { a: Int, b: Int -> a + b }
let shout = { text: String ->
    let loud = text.uppercase()
    loud + "!"
}
println(add(2, 3))
println(shout("hey"))
```

### Function types

A function's type is written `(Parameter types) -> Result`. Functions can take and return functions:

```zyn
fn applyTwice(x: Int, f: (Int) -> Int): Int = f(f(x))

fn adder(amount: Int): (Int) -> Int = { x: Int -> x + amount }

let addTen = adder(10)
println(applyTwice(1, addTen))
println(applyTwice(3, { x: Int -> x * x }))
```

A function that may be missing has its type in parentheses with a `?` after them, `((Int) -> Int)?`. Like any value that might be `null`, it's checked before it's called:

```zyn
class Button(let label: String, let onClick: ((String) -> Unit)? = null) {
    fn click() {
        if onClick != null {
            onClick(label)
        } else {
            println("{label} does nothing")
        }
    }
}

Button("Save", { label -> println("{label} was clicked") }).click()
Button("Help").click()
```

### Function types with a receiver

A function type can also say what `this` is in the lambda: `StringBuilder.() -> Unit` is a function that runs on a StringBuilder. In a lambda passed for it, `this` is that StringBuilder, and its members can be used by their names alone, as in its own methods. That makes small builders read well:

```zyn
fn text(build: StringBuilder.() -> Unit): String {
    let sb = StringBuilder()
    build(sb)
    return sb.toString()
}

println(text {
    append("Hello, ")
    append("Zyn ")
    append(length)
})
```

Such a function is called with its receiver as the first argument, `build(sb)`. More parameters go in the parentheses, `Point.(Int) -> Int`, and a lambda names them as usual (or uses `it` for one). A function with a receiver can be used where one taking the receiver as its first parameter is wanted, and back.

### `it` and trailing lambdas

When the function a lambda is passed to says what its parameters are, their types can be left out, and a lambda with one parameter can use `it` instead of naming it. When a lambda is the last argument, it can go after the parentheses, and empty parentheses can be left out:

```zyn
fn applyTwice(x: Int, f: (Int) -> Int): Int = f(f(x))

println(applyTwice(3) { it + 10 })
println([1, 2, 3].map { it * it })
println([1, 2, 3].map { n -> n * 2 })
println([4, 1, 3].sortedBy { -it })
```

A lambda after the parentheses goes to the last parameter when that takes a function, so the ones before it can be left out (when they have defaults) or given by name:

```zyn
fn shout(text: String, times: Int = 1, end: String = "!", make: (String) -> String) {
    println(make(text).repeat(times) + end)
}

shout("hi") { it.uppercase() }
shout("hey", end = "?") { it + " " }
```

### Closures

A lambda can use, and change, the variables around it:

```zyn
var count = 0
let increment = { count += 1 }
increment()
increment()
println(count)

fn counter(): () -> Int {
    var n = 0
    return {
        n += 1
        n
    }
}
let next = counter()
next()
next()
println(next())
```

> [!NOTE]
> In an `if`, `while` or `for` header, the `{` starts the body, so a trailing lambda there needs parentheses: `if list.any({ it > 3 }) { ... }`.

## Pipes

The pipe operator `|>` passes the value on its left as the *first argument* of the function on its right. Long chains of calls read from top to bottom, in the order they happen:

```zyn
import std.math.{minOf}

fn double(x: Int): Int = x * 2
fn addOne(x: Int): Int = x + 1
fn clamp(x: Int, max: Int): Int = minOf(x, max)

println(5 |> double |> addOne)
println(5 |> double |> clamp(8))     // clamp(10, 8)
```

Every built-in function works in pipes, including those called on a value like `filter` and `map`:

```zyn
let result = (1..20)
    |> filter { it % 3 == 0 }
    |> map { it * it }
    |> take(3)
println(result)
```

## Extension functions

An extension function adds a function to an existing type, even a built-in one. Inside it, `this` is the value it's called on (and its members can be used without `this.`):

```zyn
fn String.shout(): String = this.uppercase() + "!"
fn Int.isEven(): Bool = this % 2 == 0
fn List<Int>.secondOrZero(): Int = if size > 1 { this[1] } else { 0 }

println("hey".shout())
println(4.isEven())
println([7, 8, 9].secondOrZero())
println("pipes too" |> shout)
```

A class's own methods win over extensions with the same name, and your extensions win over the built-in ones. The one exception: a call with type arguments that the method doesn't take goes to an extension of the same name that takes them. That's how [std.http](http.md#typed-bodies)'s `router.post<NewUser>(...)` sits beside `Router`'s own `post`:

```zyn
class Box {
    fn put(item: String): String = "put {item}"
}

fn Box.put<T>(item: T, show: (T) -> String): String = "put {show(item)}, shown"

println(Box().put("a hat"))
println(Box().put<Int>(5, { n -> "{n} socks" }))
```

An extension property works the same way, but is used without parentheses. It has nothing to store a value in, so its getter works the value out each time it's read:

```zyn
data Rect(width: Int, height: Int)

let Rect.area: Int get() = width * height
let String.shouted: String get() = uppercase() + "!"

println(Rect(3, 4).area)
println("hey".shouted)
```

One that can be set too is a `var`, with a `set(value)` after its getter, like a [property in a class](classes.md#properties-with-a-getter):

```zyn
var MutableList<Int>.first: Int
    get() = this[0]
    set(value) {
        this[0] = value
    }

let numbers = mutableListOf(1, 2, 3)
numbers.first = 10
println(numbers)
```

Another file's extension functions are imported by name, like its other functions (`import text.{shout}`). The ones a module declares for its own types are the exception: they come with the type, like members, so `json.stringify()` works on any [std.json](stdlib.md) `Json` without importing `stringify`.

## Operator functions

`operator fn` lets `+`, `<`, `[ ]` and the other operators work on your own types. Each operator calls a function with a fixed name:

| Operator | Calls |
|---|---|
| `a + b`, `a - b`, `a * b`, `a / b`, `a % b` | `a.plus(b)`, `a.minus(b)`, `a.times(b)`, `a.div(b)`, `a.rem(b)` |
| `a < b`, `a > b`, `a <= b`, `a >= b` | `a.compareTo(b)`, which gives a negative number, zero or a positive number |
| `x in a`, `x !in a` | `a.contains(x)` |
| `a[i]`, `a[i] = v` | `a.get(i)`, `a.set(i, v)` |
| `-a`, `!a` | `a.unaryMinus()`, `a.not()` |
| `let (x, y) = a` | `a.component1()`, `a.component2()`, ... (see [destructuring](data-and-enums.md)) |
| `for x in a` | `a.iterator()`, then `hasNext()` and `next()` on what it gives (see [collections](collections.md)) |

They can be methods of a class, or extension functions (which is how data types get them):

```zyn
data Vec(x: Int, y: Int)

operator fn Vec.plus(other: Vec): Vec = Vec(x + other.x, y + other.y)
operator fn Vec.times(k: Int): Vec = Vec(x * k, y * k)
operator fn Vec.unaryMinus(): Vec = Vec(-x, -y)

class Money(let cents: Int) {
    operator fn plus(other: Money): Money = Money(cents + other.cents)
    operator fn compareTo(other: Money): Int = cents - other.cents
}

let a = Vec(1, 2)
var total = a + Vec(10, 20)
total += a
println(total)
println(-a * 3)
println(Money(150) + Money(250) > Money(300))
```

`a += b` works too, as `a = a + b`. `==` isn't an operator fn: data types compare their fields, and classes compare identity.

`in` also works on lists, sets, maps (their keys), strings and ranges: `3 in [1, 2, 3]`, `"ell" in "hello"`, `age in 18..65`.

## Infix functions

An extension function or method with one parameter can be marked `infix`, and then go between two values without the dot and parentheses:

```zyn
infix fn Int.pow(exponent: Int): Int {
    var result = 1
    for _ in 0..<exponent {
        result *= this
    }
    return result
}

infix fn String.repeatedTimes(n: Int): String = this.repeat(n)

println(2 pow 10)
println(2.pow(10))
println("ab" repeatedTimes 3)
```

Infix calls bind tighter than comparisons and `&&`, and looser than `+` and `*`, so `2 pow 3 + 1` is `2 pow 4`, and `x pow 2 > 10` compares the result. Only functions declared `infix` can be called this way. `to` (`"a" to 1`) and the bit operations (`a shl 2`, `a and b`) work the same.

## Scope functions

Five small functions from the prelude work on any value:

| Function | Gives |
|---|---|
| `x.let { ... }` | what the lambda gives; `it` is `x` |
| `x.also { ... }` | `x` itself, after running the lambda with `it` as `x` |
| `x.apply { ... }` | `x` itself, after running the lambda with `this` as `x` |
| `x.takeIf { ... }` | `x` when the lambda gives `true`, otherwise `null` |
| `x.takeUnless { ... }` | `x` when the lambda gives `false`, otherwise `null` |

They are most useful with `?.`, to do something only when a value isn't `null`, and in chains:

```zyn
fn findUser(id: Int): String? = if id == 1 { "ada" } else { null }

findUser(1)?.let({ println("hello, {it}") })
findUser(2)?.let({ println("hello, {it}") })

let length = findUser(1)?.let({ it.length }) ?? 0
println(length)

let port = "8080".toIntOrNull()?.takeIf({ it in 1..65535 }) ?? 80
println(port)

let list = mutableListOf(1, 2).also({ println("made {it}") })
list.add(3)
println(list)
```

`apply` is for setting a value up where it's made. In its lambda, `this` is the value, so its members need no name in front:

```zyn
class Server(let port: Int) {
    var name = "server"
    var workers = 1
}

let server = Server(8080).apply {
    name = "api"
    workers = 4
}
println("{server.name} on {server.port} with {server.workers} workers")
```

## Defer

A `defer { ... }` block runs when the function returns, however it returns: at its end, from a `return`, or when [`try`](errors.md#passing-errors-on-with-try) passes an error on. It keeps cleanup next to the code that needs it:

```zyn
fn work(n: Int): Int {
    println("start {n}")
    defer {
        println("cleanup 1")
    }
    defer {
        println("cleanup 2")
    }
    if n > 1 {
        return n * 10
    }
    println("end {n}")
    return 0
}

println(work(1))
println(work(2))
```

Several defers run in reverse order, the last one first, so things are undone in the opposite order to how they were set up. They also run when an error stops the function, before [`runCatching`](errors.md#catching-runtime-errors) gives the error to its caller or the program ends with it, and when [`exit`](files.md#the-program-itself) ends the program. A `defer` goes directly in a function's body (not in an `if`, a loop or a lambda), and can't `return` itself.

### use

`x.use { ... }` runs a block with a value that has a `close()` method, and closes it afterwards, also when an error stops the block or `exit` ends the program. Any class with `close()` works, and so do Java's closeable classes:

```zyn
class Connection(let name: String) {
    fn send(text: String): Int {
        println("{name} <- {text}")
        return text.length
    }

    fn close() {
        println("closed {name}")
    }
}

let sent = Connection("db").use { c -> c.send("hello") }
println(sent)
```

## Generic functions

Type parameters go in angle brackets after the name. Zyn works out what they are at each call:

```zyn
fn firstOrDefault<T>(items: List<T>, default: T): T =
    if items.isEmpty() { default } else { items[0] }


println(firstOrDefault([3, 4], 0))
println(firstOrDefault(listOf<String>(), "none"))
```

They can also be given, in angle brackets after the name, where there's nothing to work them out from or the one worked out isn't the one wanted. Type arguments go to the first type parameters, and the rest are still worked out from the arguments:

```zyn
fn convert<R, T>(value: T, how: (T) -> R): R = how(value)

let n = convert<Int?>("42", { s -> s.toIntOrNull() })
println(n)
println(convert<String, Int>(7, { i -> "#{i}" }))
```

### Bounds

A bound after a colon says what a type parameter must be. Inside the function, values of that type have the bound's members, and each call is checked:

```zyn
interface Shape {
    fn area(): Float
}

class Circle(let r: Float) : Shape {
    override fn area(): Float = 3.0 * r * r
}

class Square(let side: Float) : Shape {
    override fn area(): Float = side * side
}

fn biggest<T: Shape>(items: List<T>): T {
    var best = items[0]
    for item in items {
        if item.area() > best.area() {
            best = item
        }
    }
    return best
}


let big: Circle = biggest([Circle(1.0), Circle(2.0)])
println(big.r)
```

`biggest([1, 2])` doesn't compile: `'biggest' needs T to be a Shape, but got Int`. The result keeps its own type, so `big` is a `Circle`, not just a `Shape`.

`Comparable<T>` lets values be compared with `<` and `>`. It takes `Int`, `Float`, `String`, `Char`, `Bool`, and every type with an `operator fn compareTo` for its own values, like the dates of [std.time](time.md), enums (those whose cases carry no data) and [your own types](collections.md#sorting). `Number` takes `Int` and `Float`:

```zyn
fn largest<T: Comparable<T>>(items: List<T>): T {
    var best = items[0]
    for item in items {
        if item > best {
            best = item
        }
    }
    return best
}


println(largest([3, 9, 2]))
println(largest(["pear", "apple"]))

data Version(major: Int, minor: Int) {
    operator fn compareTo(other: Version): Int =
        if major != other.major { major - other.major } else { minor - other.minor }
}

println(largest([Version(1, 2), Version(1, 10)]))
```

## Working things out while compiling

`comptime let` works its value out while the program compiles, and the program gets the value itself, as if it had been written in the code. `comptime fn` is a function that runs while compiling: each call of it, wherever it's written, is replaced with what it returned:

```zyn
comptime fn fib(n: Int): Int = if n < 2 { n } else { fib(n - 1) + fib(n - 2) }

comptime fn primesBelow(n: Int): List<Int> {
    let found = mutableListOf<Int>()
    for i in 2..<n {
        if found.all({ p -> i % p != 0 }) {
            found.add(i)
        }
    }
    return found
}

comptime let PRIMES = primesBelow(50)

println(PRIMES)
println(fib(25))
```

The program that runs holds the list of primes and the number 75025: neither is worked out again when it runs. That's useful for tables, lookups and anything else that's the same on every run.

Comptime code can read files, which puts their contents in the program: a version number, a template, test data. Relative paths are from the folder of the file the code is in:

```zyn check
import std.fs.{readFile}

comptime let VERSION = readFile("version.txt").getOrElse("dev").trim()
```

What comptime code can use:

- literals, functions, types, and other comptime values, from any file. Not a plain `let` or a local variable: those get their values when the program runs
- the arguments of a comptime fn called from code that runs must be known while compiling too: `fib(10)` or `fib(LIMIT)` with a comptime `LIMIT`, not `fib(n)` with a parameter `n`

A comptime value is made of numbers, strings, chars, bools, `null`, lists, sets, maps, ranges, [records](data-and-enums.md#anonymous-records) and data types. An error while working it out, like an index out of bounds, stops the build with the error at the line that caused it. A local `comptime let` can be written inside a function too.

## Deprecating

`@Deprecated` marks a function, class or property that's on its way out, with a message saying what to use instead. Using it still works, but gets a warning, and editors strike it out:

```zyn warning
@Deprecated("use total instead")
fn sum(a: Int, b: Int): Int = a + b

fn total(a: Int, b: Int): Int = a + b

println(sum(1, 2))
```

The message is optional: `@Deprecated` alone works too. The warning is the `deprecated` [inspection](editors.md#inspections), so `@Suppress("deprecated")` turns it off where an old name still has to be used.

`replaceWith` says what to write instead, and editors offer a quick fix that writes it. It can be a name, which replaces the old one and keeps the arguments, or code that uses the function's parameters, which the fix fills in with each call's arguments:

```zyn warning
@Deprecated("use repeat", replaceWith = "text.repeat(times)")
fn copies(text: String, times: Int): String = text.repeat(times)

@Deprecated(replaceWith = "LIMIT")
let maxItems = 100

let LIMIT = 100

println(copies("ab", 3).length + maxItems)
```

The fix turns `copies("ab", 3)` into `"ab".repeat(3)`, and `maxItems` into `LIMIT`. A method's `replaceWith` is written as it's called on the same object: `@Deprecated(replaceWith = "isEmpty()")` on `fn hasNothing()` turns `cart.hasNothing()` into `cart.isEmpty()`. `replaceWith` is a string like any other, so braces in it are written `\{` and `\}`. Without a message, the warning says what to write: `'maxItems' is deprecated: write 'LIMIT' instead`.
