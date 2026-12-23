# Safe scripts

`std.script` runs Zyn code that someone else wrote, with only the access you give it: mods for a game, plugins for an app, rules that users write themselves. Say someone sends you this `welcome.zyn`:

```zyn file=mods/welcome.zyn
var joined = 0

data Player(name: String)

fn onJoin(player: Player): String {
    joined += 1
    return "Welcome, {player.name}! You're number {joined}"
}
```

A program loads it as a `Script`, and calls its functions by their names:

```zyn
import std.script.{Script}

data Player(name: String, health: Int)

let mod = Script("mods/welcome.zyn")

println(mod.call<String>("onJoin", Player("Ada", 20)))
println(mod.call<String>("onJoin", Player("Grace", 15)))
```

The script can compute whatever it likes, and that's all. It can't touch files, the network, environment variables, other programs or Java classes, it can't end the program, and it's stopped if it runs for too long or fills the memory.

It's read when it's first needed, and keeps its variables from one call to the next, as `joined` shows.

## Calling it

`call<R>(name, values...)` gives a `Result`: `Ok` with the `R` that the function gave, or `Err` with what went wrong. Without a type it's for a function that gives nothing. The type can also come from where the result goes:

```zyn
import std.script.{Script}

data Player(name: String)

let mod = Script("mods/welcome.zyn")

fn welcome(player: Player): Result<String, String> = mod.call("onJoin", player)

println(welcome(Player("Ada")))
println(mod.call<Int>("onJoin", Player("Ada")))
println(mod.call<String>("onJoin", "Ada"))
println(mod.call("onLeave", Player("Ada")))
```

A mistake in a script never stops the program: it's an `Err` too, and shows the place in the script.

```zyn file=mods/broken.zyn
fn share(total: Int, players: Int): Int = total / players
```

```zyn
import std.script.{Script}

let mod = Script("mods/broken.zyn")

match mod.call<Int>("share", 100, 0) {
    Ok(each) -> println("{each} each")
    Err(why) -> println("The mod failed. {why}")
}
```

To find out before calling anything, `mod.problem()` gives what's wrong with the script, as `zyn check` would show it, or null if it's fine. `mod.has("onJoin")` says whether it has a public function with that name, for the ones a mod can leave out.

## What can go in and out

The program and the script each have types of their own, and values are copied from one to the other by their shape. A script declares the types it needs with just the fields it uses, like `Player` above, which has no `health`. These can go both ways:

- `null`, `Bool`, numbers, `Char` and `String`
- lists, sets and maps
- data types, enums and distinct types
- functions, which run on the side they come from
- objects, as an interface that they implement

An interface is how a program lets its scripts do things. Its methods run in the program, so they can do what the script itself can't:

```zyn file=mods/healer.zyn
data Player(name: String, health: Int)

interface Game {
    fn players(): List<Player>
    fn say(text: String): Unit
    fn heal(name: String, by: Int): Unit
}

fn onTick(game: Game) {
    for p in game.players() {
        if p.health < 10 {
            game.heal(p.name, 5)
            game.say("{p.name} feels better")
        }
    }
}
```

```zyn
import std.script.{Script}

data Player(name: String, health: Int)

interface Game {
    fn players(): List<Player>
    fn say(text: String): Unit
    fn heal(name: String, by: Int): Unit
}

class MyGame : Game {
    var all = [Player("Ada", 20), Player("Grace", 6)]
    override fn players(): List<Player> = all
    override fn say(text: String) = println("[game] {text}")
    override fn heal(name: String, by: Int) {
        all = all.map({ p -> if p.name == name { p.copy(health = p.health + by) } else { p } })
    }
}

let mine = MyGame()
let game: Game = mine
let mod = Script("mods/healer.zyn")

mod.call("onTick", game).unwrap()
println(mine.all)
```

What else a value has stays in the program. An object of a class can't be passed as it is, only as an interface, so it's always clear what a script can call. A [Secret](serialization.md#secrets) can't be passed at all: `zyn check` says so.

Functions work the other way too. This script gives one back, which keeps working after the call:

```zyn file=mods/prices.zyn
fn discount(percent: Int): (Int) -> Int = { price: Int -> price * (100 - percent) / 100 }
```

```zyn
import std.script.{Script}

let sale = Script("mods/prices.zyn").call<(Int) -> Int>("discount", 25).unwrap()
println([40, 80, 100].map(sale))
```

If such a function fails or is stopped, calling it panics, like any function that fails.

## Giving it access

`allow` lists what else the script may use:

```zyn file=mods/notes.txt
Bring snacks
```

```zyn file=mods/reader.zyn
import std.fs.{readFile, writeFile}

fn notes(): String = readFile("mods/notes.txt").unwrap()

fn save(text: String): Bool = writeFile("mods/notes.txt", text).isOk()
```

```zyn
import std.script.{Script, readFiles}

let mod = Script("mods/reader.zyn", allow = [readFiles("mods")])

println(mod.call<String>("notes"))
println(mod.call<Bool>("save", "No snacks"))
```

| Access | Lets the script |
| --- | --- |
| `readFiles("data", "maps/a.json")` | read these files, and all files in these folders |
| `writeFiles("saves")` | write, move and delete them (reading them needs `readFiles` too) |
| `network("api.example.com", "localhost:8080")` | connect to these hosts, on any port or just the one given. `"*"` is any host |
| `environment("LANG")` | read these environment variables. Others look unset |
| `runPrograms("git")` | run these programs. What they do has no limits |

Paths mean where a file really is, so neither `..` nor a link leads out of a folder. Relative ones are from the folder the program runs in, for the script too.

A script can import the files beside it and in folders below, and the standard library. It can't start tasks, run a server, read the input, or run scripts of its own.

## Limits

A call that takes longer than `timeLimit` (10 seconds unless you say otherwise) or needs more than about `memoryLimit` bytes (256 MB) is stopped, whatever the script is doing. The time that the program's own functions take isn't counted. Checking the script, before its first call, isn't part of that call: it may take 10 seconds and 512 MB, or your own limits if they're higher.

```zyn
import std.script.{Script}
import std.time.{milliseconds}

let mod = Script("loop.zyn", text = "fn spin() \{ while true \{\} \}", timeLimit = 100.milliseconds)

println(mod.call("spin").isErr())
```

`text` is for a script that doesn't come from a file. Its name is then only for errors, and it can't import files.

What a script prints goes to the program's output, or to a function: `Script("mods/welcome.zyn", onPrint = { text -> log.info(text) })`.

A script runs one call at a time: when several [tasks](concurrent.md) call the same one, they wait for each other. Different scripts take turns, so one that computes for long slows the others down, but not the rest of a compiled program. Call it from a task of its own, and the program goes on meanwhile.

These limits are kept by Zyn's interpreter, in the same process as your program. That's right for mods and plugins that people choose to install. Code from someone who's out to attack you belongs in a separate process or machine as well, with the system's own limits around it.

## In compiled programs

Scripts run the same with `zyn run`, in [native programs](native.md) and [on the JVM](jvm.md). They're always interpreted, so a compiled program that imports `std.script` has Zyn's interpreter in it: that adds about 4.5 MB to an executable and 2.5 MB to a jar, and the first build takes longer. The computer it runs on needs nothing installed.
