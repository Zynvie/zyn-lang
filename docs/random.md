# Random numbers

`std.random` rolls dice, picks items and shuffles lists:

```zyn no-output
import std.random.*

println(randomInt(100))
println((1..6).random())
println(listOf("rock", "paper", "scissors").random())
println((1..10).toList().shuffled())
println(randomFloat() < 0.5)
println(randomBool())
```

`randomInt(n)` is from 0 up to `n` without it, like list indexes; a range's `random()` includes both ends, and keeps to its steps: `(0..100).step(10).random()` is a multiple of 10. `list.random()` stops the program on an empty list, and `randomOrNull()` gives `null` instead. `shuffled()` gives a shuffled copy, and `shuffle()` shuffles a mutable list in place.

## The same numbers every time

These functions use a generator that starts somewhere different in each run. To get the same numbers every time, for a test, a replay or a level made from a seed, make a `Random` with a seed and use it:

```zyn
import std.random.*

let dice = Random(2026)
println((1..5).map { _ -> (1..6).random(dice) })
println(dice.nextInt(100))
println(listOf("north", "east", "south", "west").random(dice))
println((1..8).toList().shuffled(dice))
```

The numbers come from Zyn's own generator (SplitMix64), so a seed gives the same ones on the JVM, natively and in `zyn run`. `Random()` without a seed starts from the system's random source.

> [!WARNING]
> These numbers are fine for games, tests and sampling, but someone who sees enough of them could work out the rest. Don't use them for passwords, tokens or keys: use `secureRandomBytes` from [std.crypto](encoding.md#random-bytes-for-secrets) for those.

## IDs

`randomUuid()` makes a random UUID (version 4), like `1b4e28ba-2fa1-4d2f-883f-0016d3cca427`, from the system's secure generator, so it's fine for IDs others shouldn't guess:

```zyn no-output
import std.random.{randomUuid}

println(randomUuid())
```
