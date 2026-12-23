# Zyn by example

Short programs, one idea each, with what they print. Each one is a whole program: press Run to run it in your browser (you can edit it first), or copy it into a file and `zyn run` it. The other pages explain each idea in more depth.

## Hello, world

A program is a file of statements, run from top to bottom. There's no `main` to write.

```zyn
println("Hello, world")
```

## Values and variables

`let` names a value that never changes, and `var` one that can. Types are worked out from the value, or written after a colon.

```zyn
let name = "Ada"
var visits = 1
visits += 1
let pi: Float = 3.14159
println("{name} visited {visits} times")
println(pi * 2)
```

## Strings

Expressions go inside `{ }` in a string. Strings never change: their functions give new ones.

```zyn
let word = "zyn"
println("{word} has {word.length} letters")
println(word.uppercase() + "!")
println("a,b,c".split(","))
println("  padded  ".trim())
```

## If and match

`if` and `match` are expressions, so they give a value. A `match` case can add a condition with `if`.

```zyn
let temperature = 23
let feel = if temperature > 20 { "warm" } else { "cold" }
println(feel)

let size = match temperature {
    0 -> "freezing"
    t if t < 16 -> "chilly"
    t if t < 26 -> "pleasant"
    _ -> "hot"
}
println(size)
```

## Loops

`for` goes through a range or a collection. `..` includes the end and `..<` leaves it out.

```zyn
for i in 1..3 {
    println("step {i}")
}
let fruits = ["apple", "pear"]
for i in fruits.indices {
    println("{i}: {fruits[i]}")
}
var n = 10
while n > 1 {
    n /= 2
}
println(n)
```

## Functions

A function's parameters and result have types. A function that's one expression can use `=`.

```zyn
fn greet(name: String, greeting: String = "Hello"): String = "{greeting}, {name}!"

fn factorial(n: Int): Int {
    if n <= 1 {
        return 1
    }
    return n * factorial(n - 1)
}

println(greet("Ada"))
println(greet("Grace", greeting = "Hi"))
println(factorial(10))
```

## Lambdas

A lambda is a function written as a value. When it's the last argument, it goes after the parentheses, and with one parameter it can call it `it`.

```zyn
let numbers = [3, 1, 4, 1, 5, 9, 2, 6]
println(numbers.filter { it > 3 })
println(numbers.map { n -> n * n })
println(numbers.sortedBy { -it }.take(3))

let twice = { f: (Int) -> Int, x: Int -> f(f(x)) }
println(twice({ it + 10 }, 1))
```

## Null safety

A type with `?` can be `null`, and Zyn makes you deal with it before you use the value.

```zyn
fn findUser(id: Int): String? = if id == 1 { "ada" } else { null }

let user = findUser(2)
println(user?.uppercase())
println(user ?? "nobody")
let name = findUser(1)
if name != null {
    println(name.length)
}
```

## Lists, maps and sets

Lists keep their order, maps look values up by key, and sets hold each value once. The `mutable` kinds can change.

```zyn
let primes = [2, 3, 5, 7]
println(primes.sum())

let ages = mutableMapOf("Ada" to 36, "Grace" to 85)
ages["Linus"] = 54
for name, age in ages {
    println("{name} is {age}")
}

let seen = mutableSetOf<String>()
for word in "to be or not to be".split(" ") {
    seen.add(word)
}
println(seen)
```

## Data types

A `data` type holds values. It gets equality, a readable `toString` and `copy` for free.

```zyn
data Point(x: Int, y: Int)

let a = Point(1, 2)
let b = a.copy(y = 5)
println(a)
println(b)
println(a == Point(1, 2))
let (x, y) = b
println(x + y)
```

## Enums

An enum is a fixed set of values. Its variants can carry data, and `match` checks that every one is handled.

```zyn
enum Shape {
    Circle(radius: Float),
    Square(side: Float),
}

fn area(shape: Shape): Float = match shape {
    Circle(r) -> 3.14159 * r * r
    Square(s) -> s * s
}

println(area(Circle(1.0)))
println(area(Square(3.0)))
```

## Classes and interfaces

A class has state and methods. An interface lists methods that classes promise to have.

```zyn
interface Animal {
    fn sound(): String
}

class Dog(let name: String) : Animal {
    var tricks = 0

    override fn sound(): String = "Woof"

    fn learn() {
        tricks += 1
    }
}

let dog = Dog("Rex")
dog.learn()
println("{dog.name} says {dog.sound()} and knows {dog.tricks} trick")
```

## Extensions

Extension functions and properties add to types you didn't write, like `String` or `Int`.

```zyn
fn String.shout(): String = uppercase() + "!"
let Int.isEven: Bool get() = this % 2 == 0

println("hello".shout())
println(4.isEven)
```

## Operators

An `operator fn` gives your types `+`, `[ ]`, `in` and the other operators.

```zyn
data Money(cents: Int)

operator fn Money.plus(other: Money): Money = Money(cents + other.cents)
operator fn Money.compareTo(other: Money): Int = cents - other.cents

println(Money(250) + Money(199))
println(Money(100) < Money(99))
```

## Errors

Functions that can fail give a `Result`: `Ok` with the value, or `Err` with what went wrong.

```zyn
fn parseAge(text: String): Result<Int, String> {
    let n = text.toIntOrNull()
    if n == null || n < 0 {
        return Err("'{text}' isn't an age")
    }
    return Ok(n)
}

for input in ["42", "old"] {
    match parseAge(input) {
        Ok(age) -> println("age {age}")
        Err(message) -> println(message)
    }
}
```

## Sequences

A sequence works out its values only when they're needed, so it can even be endless.

```zyn
let squares = generateSequence(1) { it + 1 }.map { it * it }
println(squares.filter { it % 2 == 1 }.take(5).toList())
```

## Files

std.fs reads and writes files. Its functions give a `Result`, since a file can be missing.

```zyn
import std.fs.{writeFile, readFile, deleteFile}

writeFile("notes.txt", "first line\nsecond line")
match readFile("notes.txt") {
    Ok(text) -> println(text.lines().size)
    Err(message) -> println(message)
}
deleteFile("notes.txt")
```

## JSON

std.json reads JSON into values you can walk through, and writes them back.

```zyn
import std.json.{parseJson}

let json = parseJson("\{\"name\": \"Zyn\", \"tags\": [\"fast\", \"small\"]\}").unwrap()
println(json.get("name")?.text())
println(json.get("tags")?.items()?.size)
println(json.pretty())
```

## Concurrency

`spawn` runs a block on another thread, and `await` waits for its value.

```zyn
import std.concurrent.{spawn}

let tasks = (1..4).map { n -> spawn { (1..n * 1000).sum() } }
println(tasks.map { it.await() })
```

## Time

std.time has durations like `5.seconds`, and dates and times.

```zyn
import std.time.{seconds, minutes}

let wait = 90.seconds
println(wait.inWholeMinutes())
println((wait + 2.minutes).format())
```

## Command-line arguments

std.cli reads options and flags, and writes the help text.

```zyn args="--name Ada --loud"
import std.cli.{CommandLine}
import std.system.{args}

let cli = CommandLine("greet", "Says hello")
cli.option("name", default = "world")
cli.flag("loud")
let options = cli.parseOrExit(args())
let text = "Hello, {options.option("name")}"
println(if options.flag("loud") { text.uppercase() } else { text })
```

## Bytes and hashes

`Bytes` is binary data. std.encoding and std.crypto work with it.

```zyn
import std.encoding.{encodeBase64, encodeHex}
import std.crypto.{sha256}

let bytes = "hi".toBytes()
println(bytes)
println(encodeBase64(bytes))
println(encodeHex(sha256(bytes)).substring(0, 16))
```

## Regular expressions

std.regex finds patterns in text. Since `{ }` interpolates in a string, a pattern's braces are written `\{` and `\}`.

```zyn
import std.regex.{Regex}

let dates = Regex("(\\d\{4\})-(\\d\{2\})")
for m in dates.findAll("from 2024-05 to 2026-12") {
    println("year {m.groups[1]}, month {m.groups[2]}")
}
```

## An HTTP server

std.http serves web pages, with a router for paths.

```zyn check
import std.http.{Router, serve, textResponse}

let router = Router()
router.get("/") { request -> textResponse("Hello from Zyn") }
router.get("/hello/:name") { request -> textResponse("Hello, {request.params["name"]}") }
serve(8080, router.handler())
```

## WebSockets

A WebSocket stays open, so both sides can send whenever they like. `openSocket` is the client's side.

```zyn
import std.http.{Router, openSocket, startServer}

let router = Router().socket("/chat", { socket ->
    socket.onMessage({ text -> socket.send("You said {text}") })
})
let server = startServer(0, router.handler()).unwrap()

let socket = openSocket("ws://127.0.0.1:{server.port}/chat").unwrap()
socket.send("hello")
println(socket.receive())
socket.close()
server.stop()
```

## Tests

`test` blocks hold tests, and `zyn test` runs them.

```zyn test
fn isPalindrome(word: String): Bool = word == word.reversed()

test "palindromes" {
    assert(isPalindrome("level"))
    assert(!isPalindrome("zyn"))
}
```
