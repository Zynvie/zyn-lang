# Control flow

Conditions and loops take no parentheses around the condition, and their body always has braces.

## If

```zyn
let temperature = 23
if temperature > 30 {
    println("hot")
} else if temperature > 15 {
    println("nice")
} else {
    println("cold")
}
```

### If as an expression

`if` gives a value: the last expression of the branch that ran. Then it needs an `else`.

```zyn
let a = 4
let b = 9
let bigger = if a > b { a } else { b }
println(bigger)

fn sign(n: Int): String = if n > 0 { "positive" } else if n < 0 { "negative" } else { "zero" }
println(sign(-3))
```

## Match

`match` compares a value against patterns, and is also an expression. It has its own page: [Pattern matching](pattern-matching.md).

```zyn
fn label(code: Int): String = match code {
    200 -> "OK"
    404 -> "Not found"
    500..<600 -> "Server error"
    _ -> "Something else"
}
println(label(404))
println(label(503))
```

Without a value, `match` checks conditions from top to bottom, like a chain of `if`s:

```zyn
let n = 15
let text = match {
    n % 15 == 0 -> "FizzBuzz"
    n % 3 == 0 -> "Fizz"
    n % 5 == 0 -> "Buzz"
    _ -> "{n}"
}
println(text)
```

## For loops

`for` goes over anything you can iterate: ranges, lists, strings and maps.

```zyn
for i in 1..3 {
    println("round {i}")
}
for name in ["Ada", "Grace"] {
    println(name)
}
```

### Ranges

| Range | Numbers |
|---|---|
| `0..5` | 0, 1, 2, 3, 4, 5 (including the end) |
| `0..<5` | 0, 1, 2, 3, 4 (up to the end) |
| `(0..20).step(5)` | 0, 5, 10, 15, 20 |
| `(1..3).reversed()` | 3, 2, 1 |

```zyn
for i in (1..5).reversed() { print("{i} ") }
println()
```

### Index and value

With two names, a `for` over a list gives the index too, and over a map the key and the value:

```zyn
let colors = ["red", "green", "blue"]
for i, color in colors {
    println("{i}: {color}")
}

let ages = ["Ada": 36, "Linus": 54]
for name, age in ages {
    println("{name} is {age}")
}
```

Use `_` for a value you don't need: `for _ in 1..3 { ... }`.

## While loops

```zyn
var n = 27
var steps = 0
while n != 1 {
    n = if n % 2 == 0 { n / 2 } else { 3 * n + 1 }
    steps += 1
}
println("{steps} steps")
```

## Break and continue

`break` leaves the loop; `continue` goes on with the next round.

```zyn
for i in 1..10 {
    if i % 2 == 0 { continue }
    if i > 7 { break }
    print("{i} ")
}
println()
```

### Labels

A loop can get a label, a name followed by `@`. `break@name` and `continue@name` then jump out of, or on with, that loop, not just the innermost one:

```zyn
let grid = [[1, 3, 5], [0, -1, 2], [7, -8, 9]]

outer@ for row in grid {
    for cell in row {
        if cell == 0 {
            continue@outer
        }
        if cell < 0 {
            println("found {cell}")
            break@outer
        }
        print("{cell} ")
    }
}
```

The row with a 0 is skipped, and the search stops at the first negative number after that.

Labels work on `while` loops too. A label is only seen inside its loop, so `break@outer` outside of it, or inside a lambda in it, is an error.

## Return

`return` leaves a function, with a value if the function returns one. In a function with `= expression` there's no `return`: the expression is the value.

```zyn
fn firstNegative(numbers: List<Int>): Int? {
    for n in numbers {
        if n < 0 { return n }
    }
    return null
}
println(firstNegative([3, -1, -5]))
println(firstNegative([1, 2]))
```

> [!NOTE]
> A lambda can't `return`; its value is its last expression. See [Lambdas](functions.md#lambdas).

## Repeating something

`n.repeat { }` runs a block `n` times, with the round's number as `it`:

```zyn
3.repeat { println("Hip hip hooray #{it + 1}") }
```
