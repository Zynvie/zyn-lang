# Modules

Every `.zyn` file is a *module*. A program can be split over many files, which use each other with `import`.

## Importing a file

Say a project has a file `geometry.zyn`:

```zyn file=geometry.zyn
import std.math.{pow, sqrt}

data Point(x: Float, y: Float)

fn distance(a: Point, b: Point): Float = sqrt(pow(a.x - b.x, 2) + pow(a.y - b.y, 2))

let origin = Point(0.0, 0.0)
```

`import geometry` brings in the module; its names are used through it:

```zyn
import geometry

println(geometry.distance(geometry.origin, geometry.Point(3.0, 4.0)))
```

Or import names directly, in braces:

```zyn
import geometry.{Point, distance, origin}

println(distance(origin, Point(6.0, 8.0)))
```

Everything public at a module's top level can be imported: functions, `let`s and `var`s, data types, enums (with their cases), classes and interfaces. Types are imported by name, like `Point` above. Extension functions a module declares for its own types come with them and need no import (see [Extension functions](functions.md#extension-functions)).

A module's `var` is shared by every file that uses it, and any of them can change it, through the module's name or after importing it by name. Say `settings.zyn` has:

```zyn file=settings.zyn
var volume = 5
var theme = "light"
```

```zyn
import settings
import settings.{theme}

settings.volume += 3
theme = "dark"
println("{settings.volume} {settings.theme}")
```

A long list of names can go over several lines:

```zyn
import geometry.{
    Point,
    distance,
    origin,
}

println(distance(origin, Point(5.0, 12.0)))
```

Or import everything a module has with `*`:

```zyn
import geometry.*

println(distance(origin, Point(8.0, 15.0)))
```

`*` brings what the module itself declares (not what it imports from elsewhere), and only what this file is allowed to use (see [Visibility](#visibility)). The file's own names, and names imported by name, win over those. When two `*` imports both have a name, using it is an error that says to import it by name from the one you mean.

`as` gives what's imported another name in this file: a module, or one of its names. It's for names that are long, or that two modules both use:

```zyn
import geometry as geo
import geometry.{Point as Place, distance as howFar}

data Point(label: String)

println(howFar(geo.origin, Place(3.0, 4.0)))
println(Point("home"))
```

`import geometry.distance as howFar` is the same without braces, for just one name.

Each file's types are its own: two files can both declare a `Point`, and each file's functions get its own. In an error message, the one declared later shows with its module, like `grid.Point`.

## Folders

Module names follow folders, starting from the *project folder*: the folder of the file you run. `import text.format` loads `text/format.zyn`, from whichever file the import is in:

```zyn file=text/format.zyn
fn title(s: String): String = s.split(" ").map { w -> if w.isEmpty() { w } else { w[0].uppercase().toString() + w.substring(1) } }.joinToString(" ")

fn box(s: String): String {
    let line = "-".repeat(s.length + 4)
    return "{line}\n| {s} |\n{line}"
}
```

```zyn
import text.format.{title, box}

println(box(title("hello from a module")))
```

## Visibility

Declarations are public: any file can import them. `private` and `protected` keep them closer:

| | At a file's top level | In a class |
|---|---|---|
| (nothing) | every file | everywhere |
| `private` | only this file | only the class itself |
| `protected` | the files in this file's folder and the folders below it | the class, its subclasses, and the files in the class's file's folder and below |

So in `util/text.zyn`, a `protected fn` can be used by `util/format.zyn` and `util/html/escape.zyn`, but not by `main.zyn` or `model/user.zyn`. Folders count from where imports start (a project's `src/`); a [library's](projects.md#zyn-libraries) from its own folder, so its protected declarations are its own.

```zyn file=util/slug.zyn
private fn clean(s: String): String = s.trim().lowercase()

protected fn joinWords(words: List<String>): String = words.joinToString("-")

fn slug(title: String): String = joinWords(clean(title).split(" "))
```

```zyn
import util.slug.{slug}

println(slug("  Hello Modules World "))
```

Importing `clean` here would be an error: `'clean' is private in util/slug.zyn: only util/slug.zyn can use it`. A private declaration that its own file never uses gets a warning, since nothing else can use it either.

`private` and `protected` go before `fn`, `let`, `var`, `data`, `enum`, `class` and `interface`, and in a class before its members and constructor properties (`class User(private let password: String)`). An `override` can make a method more visible than the one it overrides, not less, and a private method can't be `open`. On the JVM everything is compiled as public: visibility is the compiler's check.

## The standard library

Besides what every file has (`println`, `listOf`, `Result`, `StringBuilder`, the methods of lists and strings, ...), Zyn's standard library is in `std` modules, which are imported like any other:

```zyn
import std.math.{sqrt, PI}
import std.fs.*

writeFile("circle.txt", "{PI * sqrt(2.0)}").unwrap()
println(readFile("circle.txt").unwrap())
```

| Module | What's in it |
|---|---|
| `std.math` | `sqrt`, `pow`, `abs`, `floor`, `ceil`, `round`, `minOf`, `maxOf`, `sin`, `cos`, `tan`, `asin`, `acos`, `atan`, `atan2`, `log`, `log10`, `exp`, `PI`, `E` |
| `std.io` | `readLine`, `readInput`, `inputReady` ([guide](files.md#the-program-itself)) |
| `std.fs` | `readFile`, `writeFile`, `readBytes`, `writeBytes`, `listFiles`, `walkFiles`, `glob`, `makeDirectory`, `copyFile`, `deleteFile`, `deleteRecursively`, `fileExists`, `isDirectory`, `joinPath`, `fileName`, `fileExtension`, `parentPath`, `normalizePath` ([guide](files.md)) |
| `std.json` | `parseJson`, `jsonOf`, `decodeJson`, `toJson`, `toJsonValue`, `Json` ([guide](json.md)) |
| `std.regex` | `Regex`, `parseRegex`, `escapeRegex`, `RegexMatch` ([guide](strings.md#regular-expressions)) |
| `std.encoding` | `encodeBase64`, `decodeBase64`, `encodeHex`, `decodeHex` ([guide](encoding.md)) |
| `std.crypto` | `sha256`, `sha1`, `hmacSha256`, `hmacSha1`, `constantTimeEquals`, `secureRandomBytes` ([guide](encoding.md)) |
| `std.time` | `now`, `today`, `localNow`, `utcNow`, `sleep`, `measureTime`, `withClock` and `advance` for tests, `seconds` and the other units, `parseDate`, `parseDateTime`, `parseInstant`, `Duration`, `Instant`, `Date`, `DateTime`, `Weekday` ([guide](time.md)) |
| `std.random` | `randomInt`, `randomFloat`, `randomBool`, `random`, `shuffled`, `shuffle`, `randomUuid`, `Random` ([guide](random.md)) |
| `std.concurrent` | `spawn`, `awaitAll`, `mapConcurrently`, `cpuCount`, `Task`, `Lock`, `Condition`, `Channel`, `AtomicInt` ([guide](concurrent.md)) |
| `std.script` | `Script`, `readFiles`, `writeFiles`, `network`, `environment`, `runPrograms` ([guide](scripts.md)) |
| `std.signal` | `signal`, `computed`, `effect`, `batch`, `untracked`, `Live`, `Signal`, `Computed`, `Effect` ([guide](live-values.md)) |
| `std.http` | `httpGet`, `httpPost`, `httpRequest`, `startServer`, `serve`, `textResponse`, `htmlResponse`, `jsonResponse`, `urlEncode`, `urlDecode`, `HttpResponse`, `HttpRequest` ([guide](http.md)) |
| `std.cli` | `CommandLine`, `ParsedArgs`, `parseArgs`, `parseArgsOrExit` ([guide](command-line.md#reading-options)) |
| `std.log` | `logDebug`, `logInfo`, `logWarn`, `logError`, `setLogLevel`, `Logger`, `LogLevel` ([guide](logging.md)) |
| `std.process` | `runCommand`, `runAttached`, `startProcess`, `Process`, `CommandResult` ([guide](files.md#running-other-programs)) |
| `std.zip` | `unzip`, `zipFolder`, `readZip`, `parseZip`, `ZipBuilder`, `Zip`, `gzip`, `gunzip` ([guide](files.md#zip-files)) |
| `std.system` | `args`, `exit`, `env`, `executablePath` ([guide](files.md#the-program-itself)) |
| `std.terminal` | `red`, `green`, `bold`, `styled` and the other colors and styles, `setColors`, `isTerminal`, `terminalSize`, `stripStyles`, `clearLine`, `Color` ([guide](terminal.md)) |
| `std.collections` | `Deque`, `PriorityQueue`, `SortedMap`, `SortedSet`, `priorityQueueOf`, `sortedMapOf`, `sortedSetOf` ([guide](collections.md#more-collections)) |
| `std.bignum` | `BigInt`, `Decimal`, `Rounding`, `bigIntOf`, `decimalOf`, `toBigInt`, `toDecimal` ([guide](types.md#big-and-exact-numbers)) |
| `std.csv` | `parseCsv`, `toCsv`, `parseCsvTable`, `decodeCsv`, `CsvTable` ([guide](data-formats.md#csv)) |
| `std.config` | `loadConfig` ([guide](serialization.md#loading-settings)) |
| `std.config.toml` | `parseToml`, `decodeToml`, `toToml`, `toTomlValue`, `Toml` ([guide](data-formats.md#toml)) |
| `std.config.yaml` | `parseYaml`, `parseYamlDocuments`, `decodeYaml`, `toYaml`, `toYamlValue`, `Yaml` ([guide](data-formats.md#yaml)) |
| `std.schema` | `toPlain`, `fromPlain` ([guide](serialization.md#your-own-formats)) |

A whole module can be imported too, and its names used through the module's last name:

```zyn
import std.math

println(math.sqrt(2.0) * math.PI)
println(math.maxOf(1, 2))
```

Using one without importing it is an error that says where it is, like `Unknown function 'sqrt'. It's in std.math: import std.math.{sqrt}`, and editors offer the import. The [standard library](stdlib.md) page lists everything.

`std` is taken by the standard library, so a project can't have modules in a folder named `std`.

## Imports come first

Imports are at the top of a file, before anything else. A file can be imported by many others; it's loaded and run once, the first time it's imported, and every importer sees the same values.

Two files can't import each other in a circle: Zyn reports it as an error. Move what they share into a third file.

## A typical layout

A [project](projects.md) keeps its code in `src/`, where imports start:

```text
my-app/
├── build.zyn             ← the project and its libraries
├── src/
│   ├── main.zyn          ← zyn run
│   ├── model/
│   │   ├── user.zyn      ← import model.user.{User}
│   │   └── order.zyn     ← import model.order
│   └── util/
│       └── text.zyn      ← import util.text
└── resources/            ← copied into the jar by zyn build
```

## Java classes

`jimport` brings in Java classes:

```zyn
jimport java.util.UUID
jimport java.time.LocalDate

println(UUID.fromString("123e4567-e89b-12d3-a456-426614174000").version())
println(LocalDate.of(2026, 1, 31).plusDays(1))
```

See [Java interop](java-interop.md).
