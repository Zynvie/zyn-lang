# Live values

`std.signal` keeps things in step. A signal holds a value that can change, a computed value is worked out from signals, and an effect is code that runs again when something it read has changed:

```zyn
import std.signal.{computed, effect, signal}

let count = signal(1)
let double = computed { count.value * 2 }

effect { println("{count.value} doubled is {double.value}") }

count.value = 5
count.value = 6
```

Nothing says what depends on what: reading `value` in a `computed { }` or an `effect { }` is enough. That suits anything that shows or follows something that changes, like a status line, a settings screen, a scoreboard, or a cache that has to stay right.

## Signals

`signal(value)` makes one. Read and set it with `value`:

```zyn
import std.signal.{effect, signal}

let name = signal<String?>(null)
effect { println("Hello, {name.value ?? "whoever you are"}!") }

name.value = "Ada"
name.value = "Ada"
println(name)
```

Setting a signal to a value equal to the one it has does nothing, so the effect above ran twice, not three times. When a set is done, every effect it reaches has run.

What counts is setting the signal, not changing what's in it: a `MutableList` in a signal can grow without anyone noticing. Keep a `List` in it, and give it a new one:

```zyn
import std.signal.{computed, signal}

let prices = signal([3, 4])
let total = computed { prices.value.sum() }

prices.update({ old -> old + [5] })
println(total.value)
```

`update` gives the signal what a function makes of its value. With several [tasks](concurrent.md), it's also the safe way to count: `count.value += 1` reads and then sets, so two tasks doing it at once can lose one, and `count.update({ n -> n + 1 })` can't.

## Computed values

`computed { }` works its value out when it's read, keeps it, and only works it out again after something it read has changed. It can read other computed values:

```zyn
import std.signal.{computed, signal}

let words = signal("the quick brown fox")
let list = computed {
    println("(splitting)")
    words.value.split(" ")
}
let longest = computed { list.value.maxBy({ w -> w.length }) }

println("made")
println(longest.value)
println(longest.value)
words.value = "a lazy dog"
println(longest.value)
```

It's for working something out, so it can't set a signal: that's an error, and so is a computed value that needs itself.

## Effects

`effect { }` runs its code at once, and again after each change to what it read the last time. What it reads may differ from one time to the next, and only the last time counts:

```zyn
import std.signal.{effect, signal}

let detailed = signal(false)
let load = signal(20)

let status = effect {
    println(if detailed.value { "load {load.value}%" } else { "fine" })
}

load.value = 30
detailed.value = true
load.value = 40

status.stop()
load.value = 50
```

`load.value = 30` printed nothing, as the effect hadn't read `load`. `stop()` ends an effect. An effect that's started inside another one ends when the outer one runs again, which starts it anew.

An effect may set signals, and what follows from that runs before the first set is done. One that keeps changing what it reads itself would never end, so that's an error after 100 times.

If an effect fails, the set that made it run fails with its error, once the other effects have run.

### Old and new values

`onChange` calls a function with the value before and the new one, but not for the value at the start. It works on signals and computed values, and gives an effect that `stop()` ends:

```zyn
import std.signal.{computed, signal}

let celsius = signal(21)
let warm = computed { celsius.value > 25 }

warm.onChange({ before, now -> println("warm: {before} -> {now}") })

celsius.value = 23
celsius.value = 28
celsius.value = 30
```

### Several changes at once

In a `batch { }`, effects wait until the end, so they never see a half-done change:

```zyn
import std.signal.{batch, effect, signal}

let first = signal("Ada")
let last = signal("Lovelace")
effect { println("{first.value} {last.value}") }

batch {
    first.value = "Grace"
    last.value = "Hopper"
}
```

### Reading without following

What's read in `untracked { }` doesn't make the effect run again:

```zyn
import std.signal.{effect, signal, untracked}

let score = signal(0)
let player = signal("Ada")
effect { println("{untracked({ player.value })} has {score.value}") }

player.value = "Grace"
score.value = 10
```

## In classes and functions

`Live<T>` is the type of both kinds, for code that only reads. A class can keep its signals private and show a `Live`:

```zyn
import std.signal.{Live, computed, effect, signal}

class Cart {
    private let prices = signal<List<Int>>([])
    let total: Live<Int> = computed { prices.value.sum() }

    fn add(price: Int) {
        prices.update({ old -> old + [price] })
    }
}

let cart = Cart()
effect { println("To pay: {cart.total.value}") }
cart.add(10)
cart.add(5)
```

A computed value that no effect follows isn't kept alive by the signals it reads, so making many short-lived ones is fine.

## With tasks

Signals can be read and set from any [task](concurrent.md). An effect runs in the task that made the change, and never twice at the same time: if another task is running it already, that one runs it again. What a task started inside an effect reads isn't followed.
