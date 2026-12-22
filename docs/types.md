# Basic types

Every value in Zyn has a type, known before the program runs. Most of the time Zyn works it out by itself:

```zyn
let count = 42          // Int
let price = 9.99        // Float
let ready = true        // Bool
let letter = 'z'        // Char
let name = "Zyn"        // String
println("{count} {price} {ready} {letter} {name}")
```

## Numbers

Zyn has two number types:

| Type | What it holds | Examples |
|---|---|---|
| `Int` | A 64-bit whole number | `0`, `42`, `-7`, `1_000_000` |
| `Float` | A 64-bit floating point number | `3.14`, `-0.5`, `2.0`, `1.5e3` |

Underscores in numbers are only for reading: `1_000_000` is a million. Whole numbers can also be written in hexadecimal (`0xFF`), binary (`0b1010`) or octal (`0o17`). A Float can have an exponent: `1.5e3` is `1500.0` and `2e-3` is `0.002`.

### Arithmetic

`+`, `-`, `*`, `/` and `%` (remainder). Dividing two `Int`s gives an `Int`, without the fraction. If either side is a `Float`, the result is a `Float`:

```zyn
println(7 / 2)
println(7 % 2)
println(7.0 / 2)
println(1 + 2.5)
println(2 * 3 + 1)
println(2 * (3 + 1))
```

`+=`, `-=`, `*=`, `/=` and `%=` change a `var`:

```zyn
var total = 10
total += 5
total *= 2
println(total)
```

### No surprises

An `Int` that grows too big for 64 bits stops the program with an error instead of silently wrapping around, and so does dividing an `Int` by zero:

```zyn error
import std.math.{MAX_INT}

println(MAX_INT + 1)
```

`MAX_INT` and `MIN_INT`, in `std.math`, are the largest and smallest `Int`s. For hashes and checksums, where wrapping around is what's wanted, use `wrappingAdd`, `wrappingSub` and `wrappingMul`:

```zyn
import std.math.{MAX_INT}

println(MAX_INT.wrappingAdd(1))
println(0x100000001B3.wrappingMul(0xCBF29CE484222325))
```

### Bits

As in Kotlin, the bit operators are words: `and`, `or`, `xor`, `shl` (shift left), `shr` (shift right, keeping the sign) and `ushr` (shift right, filling with zeros), with `inv()` turning every bit over. They work on `Int`s:

```zyn
let flags = 0b0110
println(flags and 0b0100)
println(flags or 0b0001)
println(flags xor 0b1111)
println(1 shl 10)
println(-16 shr 2)
println(-1 ushr 60)
println(0.inv())
println(flags and 1 == 0)
```

They bind more tightly than comparisons and less tightly than `+`, so `flags and 1 == 0` checks the lowest bit and `1 + 2 shl 1` is `6`. All six bind the same, from the left. They're only operators between two values, so `and` and the others still work as names.

Shifting by 64 or more gives 0 (-1 for `shr` of a negative number), and shifting by a negative number is an error.

To see or read the bits, numbers convert to and from other bases, and count their bits:

```zyn
println(255.toString(16))
println(10.toString(2))
println("ff".toInt(16))
println("777".toIntOrNull(8))
println(0b1011.countOneBits())
println(8.countTrailingZeroBits())
println(1.countLeadingZeroBits())
```

### Converting

`Int` and `Float` never turn into each other by themselves. Write `2.0` for a `Float`, or convert:

```zyn error
let half: Float = 1
```

```zyn
import std.math.{floor, round}

let n = 7
let f = n.toFloat() / 2
println(f)
println(f.toInt())       // drops the fraction
println(round(3.6))
println(floor(3.6))
println("42".toIntOrNull())
```

### Formatting

`format` shows a Float with a set number of decimals, rounded, and can put a separator between thousands. An Int's
`format` puts commas between thousands, or any other separator:

```zyn
println(3.14159.format(2))
println(2.5.format(0))
println(1234567.891.format(2, ","))
println((-0.001).format(2))
println(1234567.format())
println(1234567.format(" "))
```

Math functions like `sqrt`, `pow`, `abs`, `minOf` and `maxOf`, and `PI` and `MAX_INT`, are in `std.math`: `import std.math.{sqrt, PI}` (see [Modules](modules.md)).

### Big and exact numbers

An Int stops at 9,223,372,036,854,775,807, and a Float rounds to binary fractions, so `0.1 + 0.2` is `0.30000000000000004`. `std.bignum` has two numbers without those limits. A `BigInt` is a whole number of any size, and a `Decimal` an exact decimal number, which is what money needs. Both work with `+ - * / %` and comparisons, and print as their digits:

```zyn
import std.bignum.{bigIntOf, decimalOf, toBigInt}

var factorial = 1.toBigInt()
for i in 2..30 {
    factorial = factorial * i.toBigInt()
}
println(factorial)
println(bigIntOf("123456789012345678901234567890") % 97.toBigInt())
println(2.toBigInt().pow(100))

println(decimalOf("0.1") + decimalOf("0.2"))
println(decimalOf("19.99") * decimalOf("3"))
```

A Decimal keeps its places: `1.50 + 1.25` is `2.75` and `1.5 * 1.5` is `2.25`. `/` works to 16 places, or more if one of the numbers has more. `divide` and `setScale` round to the places you ask for, in the way you ask (`Rounding.HalfEven` unless told otherwise, the way banks round):

```zyn
import std.bignum.{Rounding, decimalOf}

println(decimalOf("1") / decimalOf("3"))
println(decimalOf("10").divide(decimalOf("3"), 2))
println(decimalOf("2.345").setScale(2))
println(decimalOf("2.345").setScale(2, Rounding.HalfUp))
println(decimalOf("7.10").stripped())
```

`bigIntOf` and `decimalOf` are for numbers written in the code: they stop the program if the text isn't a number. For text from outside, `"...".toBigInt()` and `"...".toDecimal()` give a `Result` instead.

## Booleans

`Bool` is `true` or `false`, with `&&` (and), `||` (or) and `!` (not). `&&` and `||` only look at their right side when they need to.

```zyn
let sunny = true
let warm = false
println(sunny && warm)
println(sunny || warm)
println(!warm)
```

## Comparing

`==` and `!=` compare values, also of strings, lists and data types. `<`, `<=`, `>` and `>=` work on numbers, `Char`s and `String`s (alphabetically).

```zyn
println(3 == 3.0)
println("apple" < "banana")
println([1, 2] == [1, 2])
println('a' < 'b')
```

## Characters

A `Char` is one character, in single quotes. `.code` gives its Unicode number.

```zyn
let c = 'Z'
println(c.isLetter())
println(c.lowercase())
println(c.code)
println('7'.isDigit())
```

## Strings

`String`s are text, in double quotes. They have their own page: [Strings](strings.md).

## Bytes

`Bytes` is binary data: what an image file holds, or text as UTF-8. Like strings, `Bytes` never change. Each byte reads as an `Int` from 0 to 255:

```zyn
let text = "hé".toBytes()
println(text)
println(text.size)
println(text[1])
println(text + bytesOf(33))
println((text + bytesOf(33)).decodeToString())
for b in bytesOf(1, 2, 255) {
    print("{b} ")
}
println()
```

To put many pieces together, use a `ByteBuilder`, which joins them once at the end:

```zyn
let out = ByteBuilder()
out.addByte(0x89)
out.appendString("PNG")
out.append(bytesOf(13, 10))
println(out.toBytes())
```

`readBytes` and `writeBytes` from [`std.fs`](stdlib.md#std-fs) read and write files as `Bytes`; [`std.encoding`](stdlib.md#std-encoding) turns them into Base64 or hex text and back, and [`std.crypto`](stdlib.md#std-crypto) hashes them:

```zyn
import std.encoding.{encodeBase64, encodeHex}
import std.crypto.{sha256}

println(encodeBase64("Zyn!".toBytes()))
println(encodeHex(sha256("abc".toBytes())))
```

On the JVM, `bytes.toByteArray()` gives Java a `byte[]` and `array.toBytes()` turns one back into `Bytes`; both copy, so the `Bytes` never change. The full list is in the [standard library](stdlib.md#bytes).

## Any, Unit and Nothing

A few types appear in special places:

- `Any` is the type of every value (except `null`; that's `Any?`). `println` takes `Any?`, so it can print anything.
- `Unit` is what a function returns when it returns nothing useful, like `println`. A function without a return type returns `Unit`.
- `Nothing` is the type of something that never finishes, like `panic(...)`. It fits anywhere.

```zyn
fn check(n: Int): Int {
    if n < 0 { panic("negative!") }   // panic is Nothing, so it fits in an Int function
    return n
}

let things = listOf<Any>(1, "two", 3.0, true)
for thing in things {
    if thing is String {
        println("a string: {thing}")
    }
}
println(check(5))
```

## Type checks and casts

`is` checks a value's type. After an `is` check (or a `!= null` check), Zyn knows the narrower type: this is a *smart cast*. For a `var`, it holds until the `var` changes (see [Variables that change](null-safety.md#variables-that-change)).

```zyn
fn describe(x: Any): String {
    if x is Int {
        return "an Int, doubled {x * 2}"
    }
    if x is String {
        return "a String of {x.length} characters"
    }
    return "something else"
}

println(describe(21))
println(describe("hello"))
println(describe(2.5))
```

`as` casts a value to a type when you know more than the type checker. If the value isn't of that type, the program stops with an error. `as?` gives `null` instead:

```zyn
let settings: Map<String, Any> = ["name": "zyn", "port": 8080]
let port = settings["port"] as Int
println(port + 1)
println(settings["name"] as? Int)
println((settings["name"] as? String)?.uppercase())
```

A cast can't check type arguments, so `x as List<String>` only checks that `x` is a list. Prefer `is` or `match` where you can: they can't fail.

## Union types

A union type is one of several types: an `Int | ParseError` is either an `Int` or a `ParseError`. It's how a function can give back different kinds of things without a wrapper type, and `match` checks that every one is handled:

```zyn
data ParseError(message: String, at: Int)

fn parse(text: String): Int | ParseError {
    for i in 0..<text.length {
        if !text[i].isDigit() {
            return ParseError("not a digit", i)
        }
    }
    return text.toInt().getOrElse(0)
}

for text in ["42", "4x2"] {
    match parse(text) {
        n: Int -> println("parsed {n}")
        ParseError(message, at) -> println("error at {at}: {message}")
    }
}
```

`n: Int ->` matches the `Int`s and names them; `is Int ->` matches them without a name. Leaving a type out is an error: `'match' doesn't cover every case. Missing: is ParseError`.

Outside a match, `is` narrows a union like any other type, and the `else` side gets the members that are left:

```zyn
typealias Id = Int | String

fn show(id: Id): String {
    if id is Int {
        return "#{id}"
    }
    return "@" + id.lowercase()
}

println(show(7))
println(show("ANN"))
```

A union's members can be built-in types, data types, enums and classes. A nullable member makes the whole union nullable (`Int | String?` is `(Int | String)?`), and a member that fits another is left out (`Int | Any` is `Any`). Function types, type parameters and types with type arguments, like `List<Int>`, can't be members: those can't be told apart at run time. A union has no members of its own to call: check which type a value is first.

## Type inference

Types of variables, of lambdas' parameters (where the function they're passed to says what they are) and of expression-bodied functions are inferred. Function parameters always have their types written, and so do the return types of block-bodied functions that return something.

```zyn
fn area(w: Float, h: Float) = w * h      // returns Float, inferred

let sizes = [1.5, 2.0]                   // List<Float>
let areas = sizes.map { area(it, it) }   // List<Float>: `it` is a Float
println(areas)
```

## Type aliases

`typealias` gives a type another name. It's the same type under that name, not a new one: a `Score` is an `Int`, and an `Int` is a `Score`. Aliases shorten long types, and name what a type is for:

```zyn
typealias Score = Int
typealias Scores = Map<String, List<Score>>
typealias Check<T> = (T) -> Bool

fn best(scores: Scores): Score = scores.values.flatten().max()

fn keep(names: List<String>, check: Check<String>): List<String> = names.filter(check)

println(best(["ann": [3, 9], "bob": [7]]))
println(keep(["ann", "bob", "al"], { it.startsWith("a") }))
```

An alias can add a [`where` condition](functions.md#where-conditions), which every value of that type must meet. It's checked wherever a value goes into the alias, so a function that takes a `Port` doesn't check it again:

```zyn
typealias Port = Int where it in 1..65535
typealias Percent = Int where it in 0..100

fn listen(port: Port): String = "listening on {port}"

println(listen(8080))
let volume: Percent = 40
println(volume)
```

An alias of an alias keeps both conditions. A literal that doesn't fit, like `listen(0)`, is a type error.

An alias can take type parameters (`Check<T>` above), and can be `private`. Other files import it like a type: `import scores.{Scores}`. It works in `is` and `as` too. Values are still made with the type's own name: `Point(1, 2)` for a `typealias Spot = Point`. An alias can't stand for itself, directly or through other aliases.

## Distinct types

A `typealias` is the same type under another name, so nothing stops a user id going where an order id belongs: both are just `Int`s. `distinct type` makes a new type instead. It is stored as the type on the right, but the checker keeps it apart from that type and from every other distinct type:

```zyn
distinct type UserId = Int
distinct type OrderId = Int

fn lookup(id: UserId): String = "user {id.value}"

let user = UserId(42)
let order = OrderId(42)
println(lookup(user))
println(user == UserId(42))
```

`lookup(order)` and `lookup(42)` are type errors. Make a value with the type's name, `UserId(42)`, and get the plain value back with `.value`. Inside an extension function on the type, `value` alone works too.

At run time a distinct value is just its plain value: no wrapper, no extra memory, and it prints as `42`. Distinct types work as map keys, in lists and in data types, and compare with `==` like their plain values.

A distinct type doesn't get the operators of the type it's made from, because they often make no sense (adding two user ids). Write [operator functions](functions.md#operator-functions) for the ones that do:

```zyn
distinct type Cents = Int

operator fn Cents.plus(other: Cents): Cents = Cents(value + other.value)
fn Cents.show(): String = "${value / 100}.{(value % 100).toString().padStart(2, '0')}"

let total = Cents(1050) + Cents(299)
println(total.show())
```

Like an alias, a distinct type can have a [`where` condition](functions.md#where-conditions). It's checked when a value is made, so every value of the type meets it:

```zyn
distinct type Email = String where it.contains("@")

fn send(to: Email): String = "sending to {to.value}"

println(send(Email("ada@example.com")))
```

`Email("nope")` with a literal is a type error. With text from outside it stops the program, so check it first when the text might not fit.

Because a distinct value is its plain value at run time, `is UserId`, `as UserId` and unions with a distinct type are type errors: nothing at run time tells a `UserId` from an `Int`. A distinct type can't take type parameters.
