# Data types and enums

`data` types hold a few values together; enums are a value that is one of a fixed set of cases, which can each carry their own data. Together they describe most of a program's information.

## Data types

A `data` type is declared with its fields, and gets equality, printing and copying for free:

```zyn
data User(name: String, age: Int)

let ada = User("Ada", 36)
println(ada)
println(ada.name)
println(ada == User("Ada", 36))
```

Data values never change. `copy` makes a new one with some fields changed, by name:

```zyn
data User(name: String, age: Int)

let ada = User("Ada", 36)
let older = ada.copy(age = 37)
println(older)
println(ada)
```

`old.diff(new)` lists what's different between two values of the same type, one `Change` for each field that isn't equal:

```zyn
data Address(street: String, city: String)
data User(name: String, age: Int, address: Address)

let old = User("Ada", 36, Address("Main St", "London"))
let new = User("Ada", 37, Address("Main St", "Paris"))
println(old.diff(new))

for change in old.diff(new) {
    println("{change.field} was {change.from}, now {change.to}")
}
```

The list is empty when both are equal. Data types inside others are compared field by field too, which gives a path like `address.city`. Lists, enums, and data types with a `toString()` of their own are shown whole, and a [`Secret`](serialization.md#secrets) shows as `***`.

A [`where` condition](functions.md#where-conditions) after the fields is checked whenever a value is made, with the error at the line that makes it:

```zyn
data Span(start: Int, end: Int) where start <= end

println(Span(1, 5))
let a = 9
println(runCatching({ -> Span(a, 2) }))
```

### Named arguments and defaults

Fields can have default values, and values can be given by name:

```zyn
data Config(host: String = "localhost", port: Int = 8080, debug: Bool = false)

println(Config())
println(Config(port = 3000))
println(Config("example.com", debug = true))
```

### Methods for data types

A data type can have a body with methods, properties worked out by a getter, and [operator functions](functions.md#operator-functions). Inside them, the fields are in scope, and `this` is the value the method was called on:

```zyn
import std.math.{sqrt}

data Point(x: Float, y: Float) {
    fn distanceTo(other: Point): Float = sqrt((x - other.x) * (x - other.x) + (y - other.y) * (y - other.y))

    let isOrigin: Bool get() = x == 0.0 && y == 0.0

    operator fn plus(other: Point): Point = Point(x + other.x, y + other.y)
}

let a = Point(0.0, 0.0)
let b = Point(3.0, 4.0)
println(a.distanceTo(b))
println(a.isOrigin)
println(a + b + b)
```

A data type's values are made from its fields alone, so its body holds no stored properties, `init` blocks or `var`s: a property in the body always has a getter.

A `toString()` in the body decides how the values print, in `println`, in string templates and inside lists, instead of `Money(cents=1250)`. An enum's body can have one too:

```zyn
data Money(cents: Int) {
    fn toString(): String = "{cents / 100}.{(cents % 100).toString().padStart(2, '0')} euros"
}

enum Suit {
    Hearts
    Spades

    fn toString(): String = match this {
        Hearts -> "♥"
        Spades -> "♠"
    }
}

println(Money(1250))
println("total: {Money(99)}")
println([Suit.Hearts, Suit.Spades])
```

[Extension functions](functions.md#extension-functions) add methods from outside the body, which is how another file adds functions to a data type it didn't write:

```zyn
data Size(width: Int, height: Int)

fn Size.area(): Int = width * height

println(Size(3, 4).area())
```

### Destructuring

`let (a, b) = value` takes a data value apart into variables, one for each field, in order. `_` skips a field, and `for` loops can do it too:

```zyn
data User(name: String, age: Int)

let (name, age) = User("Ada", 36)
println("{name} is {age}")

for (who, _) in [User("Bo", 5), User("Cy", 7)] {
    println(who)
}
```

Lists destructure into their first items (`let (first, second) = items`), and a class can take part by declaring `operator fn component1()`, `component2()` and so on.

### From a sample file

`data Weather from "weather.json"` makes a data type from a file with an example of the data: its keys are the fields. See [Types from a sample file](serialization.md#types-from-a-sample-file).

### Generic data types

```zyn
data Box<T>(value: T, label: String)

let b = Box(42, "answer")
println(b.value + 1)
```

## Anonymous records

Sometimes a function returns a few values that don't deserve a type of their own. An anonymous record holds them by name without declaring anything: write the fields in parentheses, `(min: 1, max: 9)`, and read them with `.min` and `.max`. Its type is written the same way, with types for values:

```zyn
fn bounds(items: List<Int>): (min: Int, max: Int) = (min: items.min(), max: items.max())

let b = bounds([3, 9, 1])
println(b.max - b.min)
println(b)

let (low, high) = b
println("{low} to {high}")
```

Records behave like data types: they print their fields, compare by value with `==`, can't be changed (`copy(max = 20)` makes a changed copy), and destructure in the order the fields are written.

A record's type is its fields: their names, their order and their types. Two records with the same fields are the same type wherever they're written, in any file, so a function can take one without anyone declaring it:

```zyn
fn describe(range: (min: Int, max: Int)): String = "from {range.min} to {range.max}"

let around = (min: 2, max: 5)
println(describe((min: 0, max: 10)))
println(describe(around))
```

`(max: 10, min: 0)` is a different type, because the order differs, and the field names must be different from each other. Records work well in lambdas too, to carry a value along with something worked out from it:

```zyn
let words = ["ccc", "a", "bb"].map({ (word: it, length: it.length) })
println(words.sortedBy({ it.length }).map({ it.word }))
```

When the same shape shows up all over a program, or needs methods, give it a name with a [data type](#data-types).

## Enums

A simple enum lists its cases. Each case is used by its name:

```zyn
enum Color { Red, Green, Blue }

let favorite = Green
println(favorite)
println(favorite == Color.Green)
println(Color.entries)
```

`Color.Green` and `Green` are the same; the long form is needed only when two enums have a case with the same name.

### Enums with data

Each case of an enum can carry its own fields. A value of the enum is exactly one of the cases:

```zyn
enum Shape {
    Circle(radius: Float)
    Rect(width: Float, height: Float)
    Empty
}

let shapes = [Circle(1.5), Rect(2.0, 3.0), Empty]
println(shapes)
```

The fields are read with [`match`](pattern-matching.md), which makes you handle every case:

```zyn
import std.math.{PI}

enum Shape {
    Circle(radius: Float)
    Rect(width: Float, height: Float)
    Empty
}

fn area(shape: Shape): Float = match shape {
    Circle(r) -> PI * r * r
    Rect(w, h) -> w * h
    Empty -> 0.0
}

println(area(Rect(2.0, 3.0)))
println(area(Empty))
```

This is how Zyn describes things that can be one of several kinds: messages, commands, the nodes of a syntax tree, the states of a game. Add a case, and the type checker shows every `match` that must handle it.

### Generic enums

Enums can have type parameters. A case that doesn't use one fits any of them:

```zyn
enum Tree<T> {
    Leaf(value: T)
    Node(left: Tree<T>, right: Tree<T>)
}

fn sum(tree: Tree<Int>): Int = match tree {
    Leaf(v) -> v
    Node(l, r) -> sum(l) + sum(r)
}

println(sum(Node(Leaf(1), Node(Leaf(2), Leaf(3)))))
```

The built-in [`Result`](errors.md) is an enum like this, written in Zyn: `enum Result<T, E> { Ok(value: T), Err(error: E) }`.

### Methods for enums

Functions can go in the enum's body, after its cases. Inside them, `this` is the value the method was called on:

```zyn
enum Direction {
    North, East, South, West

    fn opposite(): Direction = match this {
        North -> South
        East -> West
        South -> North
        West -> East
    }

    fn turnRight(): Direction = Direction.entries[(this.ordinal + 1) % 4]
}

println(North.opposite())
println(West.turnRight())
```

Properties with a getter go there too:

```zyn
enum Planet {
    Mercury, Venus, Earth

    let isHome: Bool get() = this == Earth
}

println(Earth.isHome)
println(Venus.isHome)
```

They work the same in enums with data and generic enums, where the enum's type parameters can be used:

```zyn
enum Tree<T> {
    Leaf(value: T)
    Node(left: Tree<T>, right: Tree<T>)

    fn size(): Int = match this {
        Leaf(_) -> 1
        Node(l, r) -> l.size() + r.size()
    }
}

println(Node(Leaf("a"), Node(Leaf("b"), Leaf("c"))).size())
```

[Extension functions](functions.md#extension-functions) work too (`fn Direction.opposite(): Direction = ...`), which is how another file adds functions to an enum it didn't write.

### Names and order

For an enum whose cases carry no data, each case knows its `name` and its `ordinal` (its position, from 0), and `valueOf` finds a case by its name, giving `null` when there's no such case:

```zyn
enum Level { Debug, Info, Warn, Error }

println(Warn.name)
println(Warn.ordinal)
println(Level.valueOf("Info"))
println(Level.valueOf("Loud"))

let level = Level.valueOf("Error") ?? Info
println(level > Info)
println([Error, Debug, Warn].sorted())
```

The cases are ordered as they're written, so `Debug` is less than `Info` here: `<` and `>`, `sorted`, `max`, `clamp` and sorting by an enum all follow that order. For another order, give the enum an [`operator fn compareTo`](collections.md#sorting) of its own.

`Level.entries` lists every case, in order. Cases that carry data have no single value to list or to make from a name, so all of this is for enums without data: in an enum that has both kinds, `entries` has only the cases without.

`name` is always the case's name as it's written, also in an enum with its own `toString()`.

## Where they go

`data` and `enum` types are declared at the top level of a file, and can be used before the line that declares them. They can be [imported](modules.md) from other files by name.
