# Strings

A `String` is a piece of text. Strings are written in double quotes and never change: functions like `uppercase()` return a new string.

```zyn
let greeting = "Hello"
println(greeting.length)
println(greeting.uppercase())
println(greeting + ", world")
println(greeting[0])
```

## String interpolation

An expression inside `{ }` is replaced by its value. There's no `$`: just braces.

```zyn
let name = "Ada"
let born = 1815
println("{name} was born in {born}")
println("{name} would be {2026 - born} years old")
println("Her name in capitals: {name.uppercase()}")
```

Any expression works inside the braces, including calls and other strings:

```zyn
let scores = ["Ada": 9, "Grace": 10]
println("Best: {scores.filter { _, s -> s == 10 }.keys}")
println("Ada scored {scores["Ada"] ?? 0}")
```

To write a brace itself, put a backslash before it:

```zyn
println("A set looks like \{1, 2, 3\}")
```

## Escapes

| Escape | Means |
|---|---|
| `\n` | New line |
| `\t` | Tab |
| `\"` | `"` |
| `\\` | `\` |
| `\{` and `\}` | `{` and `}` |

```zyn
println("one\ttwo\nthree \"quoted\" back\\slash")
```

## Multi-line strings

Three double quotes start a string that can span lines. The indentation the lines share is removed, as are the first and last line breaks:

```zyn
let name = "Zyn"
let poem = """
    Roses are red,
    {name} is new,
    this string has three lines.
    """
println(poem)
```

## Characters of a string

`s[i]` is the character at index `i` (from 0). A `for` loop goes over the characters:

```zyn
let word = "héllo"
println(word[1])
for c in word {
    print(c.uppercase())
}
println()
println(word.toList())
```

## Common functions

```zyn
let s = "  Zyn is fun  "
println(s.trim())
println(s.contains("fun"))
println(s.trim().startsWith("Zyn"))
println(s.trim().replace("fun", "great"))
println("a,b,c".split(","))
println("ab".repeat(3))
println("Zyn".reversed())
println("hello world".substring(6))
println("hello".indexOf("l"))
```

The full list is in the [standard library](stdlib.md#strings).

## Converting

Anything can become a string with interpolation or `toString()`. Strings become numbers with `toInt()` and `toFloat()`, which return a [`Result`](errors.md), or with `toIntOrNull()` and `toFloatOrNull()`, which return `null` if the text isn't a number:

```zyn
println("42".toIntOrNull())
println("4x2".toIntOrNull())
println("2.5".toFloat())
println("abc".toInt())
println(12.toString().length)
```

## Comparing

`==` compares the text; `<` and `>` compare alphabetically (by Unicode value).

```zyn
println("zyn" == "zy" + "n")
println("apple" < "banana")
println("Zebra" < "apple")
```
