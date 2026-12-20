# Java interop

Programs compiled for the JVM can use any Java class: the whole JDK, and any library on the classpath. Zyn classes can extend Java classes and implement Java interfaces, so Zyn can be used where Java code expects your classes: frameworks, servers, game plugins.

## Using Java classes

Java classes are imported with `jimport` (`import` is for [Zyn files](modules.md)):

```zyn
jimport java.util.{ArrayList, HashMap, Random}
jimport java.lang.{Math, StringBuilder as JStringBuilder}

let random = Random(42)
println(random.nextInt(100) == Random(42).nextInt(100))
println(Math.max(3, 7))

let sb = JStringBuilder()
sb.append("Hello").append(", ").append("Java")
println(sb.toString())

let names = ArrayList<String>()
names.add("Ada")
names.add("Grace")
println(names.size())

let counts = HashMap<String, Int>()
counts.put("apples", 3)
println(counts.get("apples"))
```

Constructors are called like functions (no `new`), and static members through the class: `Math.max(3, 7)`, `Integer.MAX_VALUE`. Everything is type-checked like Zyn code.

`as` gives a class another name in the file. A class whose name Zyn already uses, like `StringBuilder`, `List` or `Map`, needs one, so that `StringBuilder` always means the same thing: `jimport java.util.List as JList`.

Programs that use Java need the JVM: `zyn run` compiles them first, by itself. They can't be [native](native.md), and the REPL can't use Java classes yet.

## Libraries

The easy way to use a library is a [project](projects.md): name it in `build.zyn`, and Zyn downloads it (and what it needs) from Maven Central or any Maven repository, and puts it in your jar:

```zyn build
dependencies {
    implementation("com.google.code.gson:gson:2.11.0")
}
```

For a single file, `--classpath` adds jars, or folders of classes, for `run`, `test` and `build`:

```bash
zyn run --classpath libs/gson.jar app.zyn
zyn build --classpath "libs/*" app.zyn      # every jar in libs
zyn build --classpath "server/libraries/**" plugin.zyn   # also in subfolders
```

Separate entries with `:` (`;` on Windows). Libraries given with `--classpath` aren't copied into the jar.

Zyn reads a library's classes with the Java it runs on, so a library made for a newer Java needs Zyn to run on that Java too: Paper 26's API, for example, needs Java 25. Zyn says so when it happens; point `JAVA_HOME` (or your `PATH`) at the newer Java. The programs Zyn compiles target that Java too, unless the project's [java block](projects.md#java) names an older one.

## Types

| Java | Zyn |
|---|---|
| `int`, `long`, `short`, `byte` (and `Integer`, ...) | `Int` |
| `double`, `float` | `Float` |
| `boolean` | `Bool` |
| `char` | `Char` |
| `String` | `String` |
| `Object` | `Any` |
| `java.util.List<T>`, `java.util.Map<K, V>` | `MutableList<T>`, `MutableMap<K, V>` (Zyn's read-only ones can be passed too) |
| `T[]` | `Array<T>` |
| `byte[]`, `int[]`, `double[]`, ... | `ByteArray`, `IntArray`, `DoubleArray`, ... |
| `void` | `Unit` |

Zyn's `Int` is 64 bits. Passing one that's too big to an `int` parameter stops the program with an error, instead of silently cutting it.

## Arrays

As in Kotlin, Java's arrays are `Array<T>` in Zyn, and arrays of primitives have their own types: `ByteArray`, `ShortArray`, `IntArray`, `LongArray`, `FloatArray`, `DoubleArray`, `CharArray` and `BoolArray`. They're passed to Java and back as they are, without copying, so Java can fill one you give it:

```zyn
jimport java.io.ByteArrayInputStream
jimport java.util.{Arrays, Base64}

let input = ByteArrayInputStream(Base64.getDecoder().decode("SGVsbG8="))
let buffer = ByteArray(8)
let n = input.read(buffer)
println("read {n}: {buffer}")

let words = ["pear", "fig", "apple"].toArray()
Arrays.sort(words)
println(words)
println(words.toList())
```

- `ByteArray(size)` and the like make a primitive array of zeros (or `false`); `items.toArray()` makes an `Array<T>` from a list, and `array.toList()` makes a list from an array.
- Arrays have `size` and `indices`, are read and set with `array[i]`, and go in `for` loops like lists.
- Items are read as Zyn's types: a `ByteArray`'s items are `Int`s, a `FloatArray`'s are `Float`s. Setting one that doesn't fit, like `300` in a `ByteArray`, stops the program with an error.
- Java doesn't say whether an array's items can be `null`, so items of an `Array<T>` from Java are `T`, and reading a `null` one stops the program with an error. Read it as `T?` where it can be: `let x: Thing? = items[i]`.
- Lists aren't arrays: a Java method that takes one needs an array. Varargs (`String...`) are the exception and take the items themselves.
- When you override a Java method that takes an array, the parameter can be the array (`Array<String>`) or a list (`List<String>`), which gets a copy.

## Getters and setters as properties

As in Kotlin, Java getters can be read like properties: `user.name` calls `getName()`, and `player.isOp` calls `isOp()`. Setters are set like them: `date.time = 0` calls `setTime(0)`, and `date.time += 1000` calls both.

```zyn
jimport java.time.LocalDate
jimport java.util.Date

let date = LocalDate.of(2026, 3, 14)
println(date.dayOfWeek)
println(date.year)
println(date.isLeapYear)

let d = Date(0)
d.time += 1000
println(d.time)
```

A call with parentheses always means the method: an executor has `isShutdown()` and `shutdown()`, so `ex.isShutdown` reads the first and `ex.shutdown()` calls the second.

## Nullability

Java doesn't say which results can be `null`, but many libraries mark them with a `@Nullable` annotation. Zyn reads those (also JetBrains' and others kept only in the class file), so their results have a `?` type and must be checked:

- Results annotated `@Nullable` are nullable: `String?`.
- So are the JDK's results that are `null` when there's nothing, though the JDK doesn't mark them: a map's `get`, `put` and `remove`, a queue's `poll` and `peek`, `readLine()`, `System.getenv(name)`, `getProperty`, an exception's `message` and `cause`, and others like them.
- Other results are taken to be non-null, and checked when they arrive: a `null` stops the program with an error that names the method, instead of causing trouble later.
- Where `null` is fine anyway, say so: `let value: Int? = thing.find(key)` accepts a `null`.

```zyn
jimport java.util.HashMap

let m = HashMap<String, Int>()
m.put("x", 1)
println("{m.get("x")} {m.get("nope")}")
println((m.get("nope") ?? 0) + 1)
```

## Java enums

A Java enum's constants can be matched, and a `match` without `_` has to name them all:

```zyn
jimport java.time.{DayOfWeek, LocalDate}

fn kind(day: DayOfWeek): String = match day {
    DayOfWeek.SATURDAY -> "weekend"
    DayOfWeek.SUNDAY -> "weekend"
    _ -> "a weekday"
}

println(kind(LocalDate.of(2026, 3, 14).dayOfWeek))
```

## Exceptions

Java methods report problems with exceptions. One that nothing catches stops the program with an error, like a `panic`. `catching<E> { ... }` runs a block and catches the exceptions of class `E` (and its subclasses), giving a [`Result`](errors.md):

```zyn
jimport java.io.{BufferedReader, FileReader, IOException}
jimport java.lang.{Integer, NumberFormatException}
import std.fs.{writeFile}

fn firstLine(path: String): Result<String, IOException> = catching<IOException> {
    let reader = BufferedReader(FileReader(path))
    let line = reader.readLine() ?? ""
    reader.close()
    line
}

writeFile("notes.txt", "Buy milk\nCall Ada\n").unwrap()
println(firstLine("notes.txt"))

match firstLine("missing.txt") {
    Ok(line) -> println(line)
    Err(e) -> println("Couldn't read it: {e.message}")
}

let n = catching<NumberFormatException> { Integer.parseInt("4x2") }
println(n.getOrElse(0))
```

The `Err` holds the exception itself, so its class and its methods are all there (`e.message`, `e.cause`, `e is FileNotFoundException`). Other exceptions aren't caught: they go on as if `catching` weren't there. To catch every error, Zyn's own included, use `runCatching`, which gives the error's message as a `String`.

## Lambdas for Java interfaces

A lambda can be passed where Java expects an interface with one method (`Runnable`, `Comparator`, `Consumer`, an event listener, ...):

```zyn
jimport java.lang.Thread
jimport java.util.ArrayList

let t = Thread { println("hello from a thread") }
t.start()
t.join()

let words = ArrayList<String>()
words.add("pear")
words.add("fig")
words.add("banana")
words.sort { a, b -> a.length - b.length }
println(words)
println(words.stream().map { it.uppercase() }.toList())
```

## Extending Java classes

Zyn classes can extend Java classes and implement Java interfaces, overriding their methods with `override`:

```zyn
jimport java.lang.Thread
jimport java.util.{ArrayList, Comparator}

class Worker(let job: String) : Thread() {
    override fn run() {
        println("working on {job}")
    }
}

class ByLength : Comparator<String> {
    override fn compare(a: String, b: String): Int = a.length - b.length
}

let w = Worker("the docs")
w.start()
w.join()

let words = ArrayList<String>()
words.add("ccc")
words.add("a")
words.add("bb")
words.sort(ByLength())
println(words)
```

The type checker makes sure abstract methods are implemented and overrides match Java's parameters. Where Java's signature differs from Zyn's (an `int` where Zyn has `Int`), the compiler adds the bridge Java needs.

## Annotations

Classes, methods, functions and properties can have Java annotations, with constant arguments: numbers, strings, booleans, Java enum constants and lists of them.

```zyn check
jimport java.lang.Deprecated

@Deprecated(since = "2.0", forRemoval = true)
fn oldApi(): Int = 1
```

They're real annotations in the class files, so frameworks that look for them find them, like an event handler in a server plugin:

```zyn ignore
jimport org.bukkit.event.{EventHandler, Listener}
jimport org.bukkit.event.player.PlayerJoinEvent

class JoinListener : Listener {
    @EventHandler
    fn onJoin(event: PlayerJoinEvent) {
        event.player.sendMessage("Welcome, {event.player.name}!")
    }
}
```

## Java using Zyn classes

A Zyn class is a JVM class with its own name. In a [project](projects.md#class-names-on-the-jvm), it's in the project's package: `class JoinListener` in the project `hello-zyn` is `zynproject.hello_zyn.JoinListener`, and that's the name to give tools that load classes by name, like a plugin's `plugin.yml`. Java can make objects of it directly, before the Zyn program's `main` runs: the file's top-level values are set up the first time any of its classes is used.

The repository has a complete example: a Minecraft (Paper) plugin written in Zyn, in `examples/minecraft-plugin`. It's a [project](projects.md#an-example-a-server-plugin) that compiles against Paper's API, with its `plugin.yml` in a [resources folder](jvm.md#resources).
