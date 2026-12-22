# Pattern matching

`match` compares a value with patterns, from top to bottom, and runs the branch of the first that fits. It's an expression: it gives the value of that branch.

```zyn
fn describe(n: Int): String = match n {
    0 -> "zero"
    1 -> "one"
    _ -> "many"
}

println(describe(1))
println(describe(5))
```

`_` matches anything. Each branch is an expression, a single statement, or a block in braces:

```zyn
let command = "stop"
match command {
    "go" -> println("going")
    "stop" -> {
        println("stopping")
        println("stopped")
    }
    _ -> println("unknown command")
}
```

## Every case is covered

A `match` must handle every possible value: every case of an enum, both `true` and `false`, `null` for a nullable value, or have a `_` branch. A missing case is an error before the program runs:

```zyn error
enum Light { Red, Yellow, Green }

fn next(light: Light): Light = match light {
    Red -> Green
    Green -> Yellow
}
```

## Patterns

| Pattern | Matches |
|---|---|
| `42`, `"text"`, `'c'`, `true`, `null`, `-1` | That exact value |
| `Limit` (an uppercase name of a top-level `let`) | The value it holds |
| `0..<13`, `'a'..'z'` | A value in the range |
| `_` | Anything |
| `n` (a lowercase name) | Anything, and gives it the name `n` |
| `Circle(r)` | That enum case, naming its fields |
| `Circle` | That enum case, whatever its fields |
| `User(name, _)` | A data value, naming its fields |
| `is Int` | A value of that type |
| `n: Int` | A value of that type, and gives it the name `n` |
| `1, 2` | What either pattern matches |
| `pattern if condition` | The pattern, when the condition is also true |

Patterns nest: `Login(User(name, _))` matches a `Login` whose user it names `name`.

### Several patterns

A branch can have several patterns, with commas between them. It runs when any of them matches:

```zyn
fn describe(n: Int): String = match n {
    0 -> "none"
    1, 2 -> "a few"
    3..9, 20 -> "some"
    _ -> "many"
}

println((0..3).toList().map({ n -> describe(n) }))
println(describe(20))
```

```
[none, a few, a few, some]
some
```

They can name values too, as long as each of them names the same ones, with the same types:

```zyn
enum Shape {
    Circle(size: Int)
    Square(size: Int)
    Dot
}

fn sizeOf(s: Shape): Int = match s {
    Circle(n), Square(n) -> n
    Dot -> 0
}

println(sizeOf(Square(4)))
```

A [guard](#guards) goes after all of them, and counts for each: `1, 2 if ready -> ...`.

### Ranges

```zyn
fn ageGroup(age: Int): String = match age {
    0..<13 -> "child"
    13..<20 -> "teenager"
    _ -> "adult"
}

fn kind(c: Char): String = match c {
    'a'..'z' -> "small letter"
    'A'..'Z' -> "capital"
    '0'..'9' -> "digit"
    _ -> "other"
}

println(ageGroup(15))
println(kind('Q'))
```

### Enum cases and their fields

```zyn
enum Event {
    Click(x: Int, y: Int)
    Key(char: Char)
    Quit
}

fn handle(e: Event): String = match e {
    Click(x, y) -> "click at {x}, {y}"
    Key(c) -> "key {c}"
    Quit -> "bye"
}

println(handle(Click(3, 4)))
println(handle(Key('z')))
println(handle(Quit))
```

### Data types, nested

```zyn
data User(name: String, admin: Bool)

enum Request {
    Login(user: User)
    Logout
}

fn greet(r: Request): String = match r {
    Login(User(name, true)) -> "Welcome back, admin {name}"
    Login(User(name, _)) -> "Hello, {name}"
    Logout -> "Goodbye"
}

println(greet(Login(User("Ada", true))))
println(greet(Login(User("Bob", false))))
```

### Lists

A list pattern matches a list by its shape: how many items it has, and what they are. `[a, b]` matches a list of exactly two items and names them. `..` stands for any number of items (none too), and `..rest` keeps them as a list:

```zyn
fn command(args: List<String>): String = match args {
    ["run", file] -> "running {file}"
    ["test", ..rest] -> "testing {rest}"
    ["version"] -> "1.0"
    [] -> "help"
    _ -> "unknown command"
}

println(command(["run", "app.zyn"]))
println(command(["test", "a", "b"]))
println(command([]))
```

The `..` can go anywhere in the list, so a pattern can look at the end as well as the start. Each item is a pattern of its own, so literals, data types and nested lists all work inside:

```zyn
data Point(x: Int, y: Int)

fn describe(scores: List<Int>): String = match scores {
    [] -> "no games"
    [only] -> "one game: {only}"
    [first, .., last] -> "from {first} to {last}"
}

fn sum(xs: List<Int>): Int = match xs {
    [] -> 0
    [head, ..tail] -> head + sum(tail)
}

fn start(points: List<Point>): String = match points {
    [Point(0, 0), ..] -> "starts at the origin"
    [Point(x, _), ..] -> "starts at x = {x}"
    [] -> "no points"
}

println(describe([3, 9, 4]))
println(sum([1, 2, 3, 4]))
println(start([Point(2, 5)]))
```

These matches need no `_ ->` branch: `[]`, `[only]` and `[first, .., last]` together cover every size of list. When sizes are left out, the error says which, like `Missing: [_, _, ..]`. A list can have only one `..`.

### Strings

A string pattern matches text by how it starts or ends, and names the rest. `"!ban " + user` matches text that starts with `!ban `, and `user` is what comes after it. `name + ".png"` matches text that ends with `.png`, and `"<" + tag + ">"` checks both ends:

```zyn
fn reply(msg: String): String = match msg {
    "!ban " + user -> "banned {user}"
    "!say " + text -> text
    "!ping" -> "pong"
    name + ".png" -> "image {name}"
    "<" + tag + ">" -> "tag {tag}"
    "#" + _ -> "a channel"
    _ -> "?"
}

println(reply("!ban bob"))
println(reply("cat.png"))
println(reply("<div>"))
println(reply("#general"))
```

The rest can be empty: `"!ban "` alone matches the first branch, with `user` as `""`. Use a guard when it shouldn't be: `"!ban " + user if user.isNotEmpty() -> ...`. Write `_` in place of the name when you only care how the text starts or ends. The parts in quotes are plain text, so they can't interpolate with `{ }`.

### Guards

`if` after a pattern adds a condition. A branch with a guard doesn't count toward covering every case:

```zyn
enum Shape {
    Circle(radius: Float)
    Rect(width: Float, height: Float)
}

fn describe(s: Shape): String = match s {
    Rect(w, h) if w == h -> "a square"
    Rect(_, _) -> "a rectangle"
    Circle(r) if r > 10.0 -> "a big circle"
    Circle(_) -> "a circle"
}

println(describe(Rect(2.0, 2.0)))
println(describe(Circle(20.0)))
```

## Match without a value

`match` without a value checks conditions, top to bottom, and is a neat replacement for long `if`/`else if` chains. Branches can also be on one line, separated by commas:

```zyn
fn fizzBuzz(n: Int): String = match {
    n % 15 == 0 -> "FizzBuzz"
    n % 3 == 0 -> "Fizz"
    n % 5 == 0 -> "Buzz"
    _ -> "{n}"
}

println((1..15).map { fizzBuzz(it) }.joinToString(" "))

let x = -4
println(match { x > 0 -> "positive", x < 0 -> "negative", _ -> "zero" })
```

## Types

`is Dog` matches values of a type, and `d: Dog` also names them. This is how objects of classes are matched, and how [union types](types.md#union-types) are taken apart:

```zyn
open class Animal(let name: String)
class Dog(name: String) : Animal(name)
class Cat(name: String) : Animal(name)

fn sound(a: Animal): String = match a {
    d: Dog -> "{d.name} says woof"
    is Cat -> "{a.name} says meow"
    _ -> "..."
}

println(sound(Dog("Rex")))
println(sound(Cat("Tom")))
```

### Sealed types

When the value's type is a [sealed interface or class](classes.md#sealed-interfaces-and-classes), the compiler knows every type it can be, so covering each of them is enough, with no `_ ->`:

```zyn
sealed interface Shape
class Circle(let r: Float) : Shape
class Square(let side: Float) : Shape

fn area(s: Shape): Float = match s {
    c: Circle -> 3.14 * c.r * c.r
    q: Square -> q.side * q.side
}

println(area(Square(2.0)))
```

Leaving one out is an error that names it: `'match' doesn't cover every case. Missing: is Square. Add it or a '_ ->' branch`.

