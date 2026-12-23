# Collections

Zyn has lists, sets, maps and ranges, with a rich set of functions to work with them.

## Lists

A list holds values in order. `[a, b, c]` makes a list that can't change (*read-only*):

```zyn
let primes = [2, 3, 5, 7, 11]
println(primes)
println(primes.size)
println(primes[0])
println(primes.last())
println(primes.contains(7))
println(primes.indexOf(5))
```

A list's items have one type. Mixing types is an error, unless the list is somewhere that says what it holds:

```zyn
let things: List<Any?> = [1, "two", null]
println(things)
```

Reading past the end stops the program with an error:

```zyn error
let letters = ["a", "b"]
println(letters[2])
```

`getOrNull(index)` gives `null` instead, for an index that might not be there:

```zyn
let letters = ["a", "b"]
println(letters.getOrNull(1))
println(letters.getOrNull(2) ?? "none")
```

A range between the brackets gives a part of the list. `take`, `drop`, `takeLast` and `dropLast` count from an end, and don't mind a list that's too short:

```zyn
let days = ["Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"]
println(days[1..3])
println(days.takeLast(2))
println(days.dropLast(5))
```

### Lists that change

`mutableListOf()` makes a list you can add to, remove from and change. When it starts empty, say what it will hold:

```zyn
let tasks = mutableListOf<String>()
tasks.add("write docs")
tasks.add("fix bug")
tasks.insert(0, "coffee")
tasks[2] = "fix two bugs"
println(tasks)
tasks.removeAt(0)
println(tasks)
println(tasks.remove("write docs"))
println(tasks)
```

`removeFirst` and `removeLast` take an item off an end and give it, `removeAll` removes the items that match, and `sort` and `sortBy` put the list itself in order:

```zyn
let scores = mutableListOf(12, 3, 45, 7, 30)
scores.removeAll { it < 10 }
println(scores)
scores.sort()
println(scores.removeLast())
println(scores)
```

The variable is a `let` (it always points at the same list), but the list itself can change. `toMutableList()` makes a changeable copy of any list:

```zyn
let fixed = [3, 1, 2]
let copy = fixed.toMutableList()
copy.add(0)
println(fixed)
println(copy)
```

## Working with lists

These functions return new lists; the original never changes. Lambdas with one parameter can call it `it`.

```zyn
let numbers = [5, 3, 8, 1, 9, 2]

println(numbers.filter { it > 4 })
println(numbers.map { it * 10 })
println(numbers.sorted())
println(numbers.sortedDescending())
println(numbers.take(2))
println(numbers.drop(4))
println(numbers.sum())
println(numbers.average())
println(numbers.max())
println(numbers.count { it % 2 == 0 })
println(numbers.any { it > 8 })
println(numbers.all { it > 0 })
println(numbers.first { it > 5 })
println(numbers.chunked(4))
```

### More ways to transform

```zyn
data Person(name: String, city: String, age: Int)

let people = [
    Person("Ada", "London", 36),
    Person("Grace", "New York", 85),
    Person("Alan", "London", 41),
]

println(people.map { it.name }.joinToString(", "))
println(people.sortedBy { it.age }.map { it.name })
println(people.maxBy { it.age }.name)
println(people.maxOf { it.age })
println(people.sumOf { it.age })
println(people.groupBy { it.city }.keys)
println(people.fold(0) { total, p -> total + p.age })
println([[1, 2], [3]].flatten())
println(["a b", "c"].flatMap { it.split(" ") })
println([1, 1, 2, 3, 3].distinct())
println(people.distinctBy { it.city }.map { it.name })
println(people.countBy { it.city })
println(["x", "y"].mapIndexed { i, s -> "{i}{s}" })
println(people.associateBy { it.name }.keys)
println(people.partition { it.age > 40 }.first.map { it.name })
println([1, 2, 3].zip(["a", "b", "c"]))
println((1..5).windowed(2))
println([3, 4, 1, 5].takeWhile { it > 2 })
```

### Sorting

`sorted` puts numbers, text, characters and `Bool`s in order (`false` first), and `sortedBy` any items, by what the lambda gives for each. To sort by two things, give a [pair](#pairs) of them: the second one decides when the first ones are equal. `descending` from `std.collections` turns one of them around:

```zyn
import std.collections.{descending}

data Person(name: String, city: String, age: Int)

let people = [
    Person("Grace", "London", 45),
    Person("Alan", "Paris", 41),
    Person("Ada", "London", 36),
]

println(people.sortedBy { it.city to it.name }.map { it.name })
println(people.sortedBy { it.city to descending(it.age) }.map { it.name })
```

Your own types can be sorted too, once they say how two of them compare: with an `operator fn compareTo` that gives a negative number when the first one comes first, 0 when they're equal and a positive number otherwise. `sorted`, `min`, `max`, `<` and `>`, sorting by one of its values, and the [sorted collections](#more-collections) all use it. The dates and durations of [std.time](time.md) have one, and so do [enums](data-and-enums.md#names-and-order), which go in the order of their cases:

```zyn
data Version(major: Int, minor: Int) {
    operator fn compareTo(other: Version): Int =
        if major != other.major { major.compareTo(other.major) } else { minor.compareTo(other.minor) }
}

let releases = [Version(1, 10), Version(2, 0), Version(1, 9)]
println(releases.sorted())
println(releases.max())
println(Version(1, 9) < Version(1, 10))
```

`sortedWith` takes such a comparison as a lambda, for an order that's needed once: `words.sortedWith { a, b -> a.length - b.length }`.

### Pipes

Every one of these works with the pipe operator too, which reads well for longer chains:

```zyn
let words = ["kiwi", "apple", "fig", "banana", "cherry"]
let result = words
    |> filter { it.length > 3 }
    |> sortedBy { it.length }
    |> map { it.uppercase() }
    |> joinToString(" < ")
println(result)
```

The full list is in the [standard library](stdlib.md#lists-and-ranges).

## Tables

A table is a list of records written like a table. It has the types of its columns (two or more), their names on the first line, and a row of values on each line after that:

```zyn
let menu = table<String, Float, Bool> {
    name     | price | vegan
    "tea"    | 2.5   | true
    "cheese" | 4.0   | false
    "soup"   | 6.5   | true
}

for item in menu {
    println("{item.name} costs {item.price}")
}
println(menu.filter({ item -> item.vegan }).sumOf({ item -> item.price }))
```

Every value is checked against its column's type, and every row must have a value for each column. Where there's none, make the column's type nullable and write `null`.

The values can be any expressions, of any type: numbers, calls, lambdas, lists. Blank lines and comments between the rows are fine, and [`zyn fmt`](command-line.md#formatting) lines the columns up.

`menu` is an ordinary `List<(name: String, price: Float, vegan: Bool)>`, a list of [anonymous records](data-and-enums.md#anonymous-records), so everything lists can do works on it, and `for (name, price, _) in menu` takes the rows apart. Tables also read well as the [cases of a test](testing.md#a-test-for-each-case).

## Sets

A set holds each item once, in the order it was first added. `setOf(...)` makes a read-only set, and `mutableSetOf()` one that can change:

```zyn
let tags = setOf("zyn", "fast", "zyn")
println(tags)
println(tags.size)
println(tags.contains("fast"))

let seen = mutableSetOf<Int>()
for n in [3, 1, 3, 2, 1] {
    if seen.add(n) {
        println("first time: {n}")
    }
}
seen.remove(1)
println(seen)
```

`add` gives `true` if the item is new. Any list or range becomes a set with `toSet()`, and sets work with the list functions that don't need an index, like `map`, `filter`, `sorted` and `count`. `union`, `intersect` and `subtract` combine two sets:

```zyn
let a = setOf(1, 2, 3, 4)
let b = setOf(3, 4, 5)
println(a.union(b))
println(a.intersect(b))
println(a.subtract(b))
println([5, 5, 6].toSet() == setOf(6, 5))
```

Two sets are equal when they have the same items, in any order.

## Maps

A map connects keys to values. `[key: value]` makes a read-only map, and `[:]` an empty one:

```zyn
let capitals = ["France": "Paris", "Japan": "Tokyo"]
println(capitals["Japan"])
println(capitals["Peru"])
println(capitals.size)
println(capitals.keys)
println(capitals.values)
println(capitals.containsKey("France"))
```

`mapOf` makes the same kind of map from pairs, written `key to value`:

```zyn
let sizes = mapOf("S" to 36, "M" to 40)
println(sizes)
println(sizes.toList())
```

Looking up a key that isn't there gives `null`, so the result's type is nullable (`String?` here). Use `??` for a default: `capitals["Peru"] ?? "unknown"`, or `capitals.getOrDefault("Peru", "unknown")`. See [Null safety](null-safety.md).

### Maps that change

```zyn
let stock = mutableMapOf("apples" to 10)
stock["pears"] = 4
stock["apples"] = (stock["apples"] ?? 0) - 3
stock.remove("pears")
println(stock)
```

`toMutableMap()` makes a changeable copy of any map.

`getOrPut` gives a key's value, and first sets one if there's none. `removeAll` removes the entries that match, and `putAll` sets all of another map's:

```zyn
let groups = mutableMapOf<Char, MutableList<String>>()
for name in ["Ada", "Alan", "Grace"] {
    groups.getOrPut(name[0], { mutableListOf<String>() }).add(name)
}
println(groups)
groups.removeAll { _, names -> names.size == 1 }
println(groups)
```

### Going through a map

`for key, value in map` loops over the entries, in the order they were added. Map functions take lambdas with a key and a value:

```zyn
let scores = ["Ada": 92, "Grace": 78, "Alan": 85]
for name, score in scores {
    println("{name}: {score}")
}
println(scores.filter { _, score -> score > 80 })
println(scores.map { name, score -> "{name[0]}{score}" })
println(scores.count { _, score -> score < 80 })
println(scores.mapValues { _, score -> score / 10 })
println(scores.filterKeys { it.startsWith("A") })
println(scores + ["Bo": 90])
```

`a + b` is a map with the entries of both, where a key in both gets `b`'s value.

### Counting with a map

`countBy` counts items by what a lambda gives for each. Counting by hand works too:

```zyn
let text = "the cat and the hat and the bat"
println(text.split(" ").countBy { it })

let counts = mutableMapOf<String, Int>()
for word in text.split(" ") {
    counts[word] = (counts[word] ?? 0) + 1
}
println(counts)
```

## Pairs

`a to b` makes a `Pair` of two values, which may have different types. Its parts are `first` and `second`:

```zyn
let point = 3 to 4
println(point)
println(point.first + point.second)

let parts = [1, 20, 3, 40].partition { it < 10 }
println(parts.first)
println(parts.second)
```

Functions that give two things often give a `Pair`, like `partition` and `unzip`. `Pair(a, b)` makes one too. [Destructuring](data-and-enums.md#destructuring) takes one apart:

```zyn
let (small, big) = [1, 20, 3, 40].partition { it < 10 }
println(big)

for (name, score) in ["Ada": 9, "Bo": 7].toList() {
    println("{name}: {score}")
}
```

## Ranges

`a..b` is the whole numbers from `a` to `b`, including `b`; `a..<b` stops before `b`. Ranges work with most list functions:

```zyn
println((1..5).toList())
println((0..<5).map { it * it })
println((1..100).filter { it % 7 == 0 }.take(3))
println((1..10).step(3).toList())
println((1..4).sum())
println((1..10).contains(11))
```

## Sequences

A list holds all its items at once, and `map` or `filter` on it makes a whole new list. A sequence works out its values
one at a time, only when they're asked for, so it can be long, or even go on forever:

```zyn
let squares = generateSequence(1) { it + 1 }.map { it * it }
println(squares.take(5).toList())
println(squares.find { it > 50 })
println(squares.takeWhile { it < 30 }.toList())
```

`map`, `mapIndexed`, `flatMap`, `filter`, `mapNotNull`, `distinct`, `chunked`, `take`, `takeWhile`, `drop` and
`dropWhile` give a new sequence without doing any work yet. `toList`, `first`, `firstOrNull`, `last`, `find`, `forEach`,
`count`, `isEmpty`, `any`, `all`, `none`, `fold`, `reduce`, `sum`, `toSet` and `joinToString` go through it, and `zip`
pairs up two sequences.
`asSequence()` turns a list, set or range into one, and `sequenceOf` makes one from values. A `for` loop goes over a
sequence like over a list:

```zyn
for n in (1..1_000_000_000).asSequence().filter({ it % 7 == 0 }).take(3) {
    println(n)
}
```

This only checks the first 21 numbers: a list would have made a billion first.

### Looping over your own types

A `for` loop works on any type with an `operator fn iterator()` that gives an `Iterator`, made from two functions:
one that says whether there's another value and one that gives it:

```zyn
class Countdown(let from: Int) {
    operator fn iterator(): Iterator<Int> {
        var n = from
        return Iterator({ n > 0 }, {
            n -= 1
            n + 1
        })
    }
}

for n in Countdown(3) {
    println(n)
}
```

The iterator can also be a class of your own, with `operator fn hasNext(): Bool` and `operator fn next()` methods.

## More collections

`std.collections` has four more kinds of collection. A `Deque` is quick to add to and take from at both ends, so it works as a queue or a stack:

```zyn
import std.collections.{Deque}

let queue = Deque<String>()
queue.addLast("first")
queue.addLast("second")
queue.addFirst("urgent")
println(queue.removeFirst())
println(queue)
println(queue.size)
```

A `PriorityQueue` always gives back its smallest item first, however many it holds and in whatever order they came. `priorityQueueOf` orders items the natural way. For any other order, give the comparison, which is negative when its first argument comes first:

```zyn
import std.collections.{PriorityQueue, priorityQueueOf}

let numbers = priorityQueueOf([5, 1, 4, 2])
println(numbers.poll())
println(numbers.poll())

data Job(name: String, priority: Int)

let jobs = PriorityQueue<Job>({ a, b -> b.priority - a.priority })
jobs.add(Job("backup", 1))
jobs.add(Job("deploy", 9))
jobs.add(Job("email", 5))
while jobs.isNotEmpty() {
    println(jobs.poll()?.name)
}
```

A `SortedMap` keeps its keys in order, and a `SortedSet` its items. A `for` loop goes over them in that order, and they can find the entries nearest a key, or the ones between two keys:

```zyn
import std.collections.{sortedMapOf, sortedSetOf}

let prices = sortedMapOf(["pear": 3, "apple": 10])
prices["fig"] = 7
println(prices)
println(prices.firstKey())
println(prices.floorKey("grape"))
println(prices.range("b", "g"))
for (fruit, price) in prices {
    println("{fruit}: {price}")
}

let scores = sortedSetOf([40, 10, 30, 10])
println(scores)
println(scores.ceiling(15))
```

## Strings as collections

A string's characters can be looped over, indexed and turned into a list:

```zyn
let word = "level"
println(word.toList())
println(word.toList().distinct())
println(word == word.reversed())
```
