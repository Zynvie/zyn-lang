# Null safety

`null` means "no value". In Zyn, a variable can only be `null` if its type says so, with a `?` at the end. The type checker makes sure such values are checked before they're used, so a program can't crash because something was unexpectedly `null`.

## Nullable types

`String` is always a string. `String?` is a string or `null`:

```zyn
var name: String? = "Ada"
println(name)
name = null
println(name)
```

A `null` where the type doesn't allow it is an error, found before the program runs:

```zyn error
var name: String = "Ada"
name = null
```

So is using a nullable value as if it were there:

```zyn error
fn nickname(name: String): String? = if name == "Robert" { "Bob" } else { null }

let nick = nickname("Ada")
println(nick.length)
```

## Checking for null

After a check for `null`, Zyn knows the value is there, and the variable has the non-null type: this is called a *smart cast*.

```zyn
fn describe(nick: String?): String {
    if nick != null {
        return "{nick} has {nick.length} letters"   // nick is a String here
    }
    return "no nickname"
}

println(describe("Bob"))
println(describe(null))
```

An early `return` works too, and so does `&&`:

```zyn
fn shout(text: String?): String {
    if text == null { return "(silence)" }
    return text.uppercase()      // text is a String from here on
}

fn isLong(text: String?): Bool = text != null && text.length > 5

println(shout("hi"))
println(shout(null))
println(isLong("wonderful"))
```

They also work on properties that can't change: fields of `data` types and `let` properties of classes, reached from a `let` variable, a parameter or `this`:

```zyn
data Contact(name: String, email: String?)

fn mailTo(c: Contact): String {
    if c.email == null { return "{c.name} has no email" }
    return "mailto:{c.email.lowercase()}"   // c.email is a String here
}

println(mailTo(Contact("Ana", "ANA@example.com")))
println(mailTo(Contact("Bo", null)))
```

### Variables that change

A `var` can be checked too. What a check says about it holds until the `var` gets a new value, and a new value that can't be `null` counts as a check. So a loop can go on while there's a value, and an `if` can fill in what's missing:

```zyn
data Stop(name: String, next: Stop?)

let route = Stop("Harbor", Stop("Museum", Stop("Park", null)))

var stop: Stop? = route
while stop != null {
    println(stop.name)      // stop is a Stop here
    stop = stop.next        // ... and may be null again from here on
}

fn greet(given: String?): String {
    var name = given
    if name == null { name = "stranger" }
    return "Hello, {name.capitalized()}!"      // a String, whichever way it got here
}

println(greet("ada"))
println(greet(null))
```

```
Harbor
Museum
Park
Hello, Ada!
Hello, Stranger!
```

Two things keep a check from holding: a `var` that a lambda or another function changes, since that can happen at any time, and a `var` property, which anything that has the object can change. The error says so, and the way out is to copy the value into a `let` and check that:

```zyn error
class Player(var target: String?)

fn aim(p: Player) {
    if p.target != null {
        println(p.target.length)
    }
}
```

```zyn
class Player(var target: String?)

fn aim(p: Player) {
    let target = p.target
    if target != null {
        println("Aiming at {target}, {target.length} letters")
    }
}

aim(Player("the moon"))
```

## Safe calls: `?.`

`a?.b` gives `a.b` if `a` isn't `null`, and `null` if it is. Safe calls can be chained:

```zyn
data User(name: String, email: String?)

let users = ["ada": User("Ada", "ada@example.com"), "bob": User("Bob", null)]

println(users["ada"]?.email?.length)
println(users["bob"]?.email?.length)
println(users["eve"]?.name)
```

## Default values: `??`

`a ?? b` gives `a` if it isn't `null`, and otherwise `b`. Together with `?.` it covers most cases:

```zyn
let ages = ["Ada": 36]
println(ages["Ada"] ?? 0)
println(ages["Bob"] ?? 0)

let input: String? = null
let size = input?.length ?? 0
println(size)
```

The right side of `??` can also be a `panic`, for when there's no sensible default (`panic` has the type `Nothing`, which fits anywhere):

```zyn
fn initial(name: String?): Char {
    let n = name ?? panic("a name is needed")
    return n[0]
}
println(initial("Zyn"))
```

### Leaving early: `?? return`

The right side can also be `return`, `continue` or `break`. When the left side is `null`, the function returns (or the loop moves on, or ends) right there; otherwise you get the value, which is no longer nullable. It saves an `if x == null` for each value a function needs:

```zyn
data User(id: Int, name: String)

let users = [User(1, "Ada"), User(2, "Grace")]

fn nameOf(text: String): Result<String, String> {
    let id = text.toIntOrNull() ?? return Err("'{text}' isn't a number")
    let user = users.find({ it.id == id }) ?? return Err("no user {id}")
    return Ok(user.name)
}

println(nameOf("2"))
println(nameOf("two"))
println(nameOf("7"))

for text in ["1", "x", "2"] {
    let n = text.toIntOrNull() ?? continue
    println(n * 10)
}
```

In a function that returns nothing, it's `?? return`, and a labeled loop takes `?? break@outer` or `?? continue@outer`. As everywhere, `return` can't be used in a lambda.

## Where nulls come from

- **Map lookups**: `map[key]` is `null` when the key isn't there, so its type is `V?`.
- **Functions that might not find something**: `find`, `firstOrNull`, `toIntOrNull`, `maxOrNull`, ...
- **Your own functions**, when their return type ends in `?`.
- **Java methods**: see [Java interop](java-interop.md#nullability).

```zyn
let numbers = [4, 8, 15]
let big = numbers.find { it > 10 }
let huge = numbers.find { it > 100 }
println("{big} {huge}")
println("12".toIntOrNull() ?? -1)
```

## Matching on null

A `match` on a nullable value can have a `null` branch, and must cover it:

```zyn
fn describe(n: Int?): String = match n {
    null -> "nothing"
    0 -> "zero"
    _ -> "the number {n}"
}
println(describe(null))
println(describe(7))
```
