# Serialization

Your own data types can be read from and written to JSON, TOML, YAML and CSV without writing any code for it. `decodeJson<User>(text)` reads a `User`, checking every field, and `user.toJson()` writes one:

```zyn
import std.json.{decodeJson, toJson}

enum Role { Admin, Guest }

data User(name: String, age: Int, roles: List<Role> = [], email: String? = null)

let ada = User("Ada", 36, [Role.Admin])
let text = ada.toJson()
println(text)
println(decodeJson<User>(text))
println(decodeJson<User>("""\{"name": "Grace", "age": 45\}"""))
```

```
{"name":"Ada","age":36,"roles":["Admin"],"email":null}
Ok(User(name=Ada, age=36, roles=[Admin], email=null))
Ok(User(name=Grace, age=45, roles=[], email=null))
```

The compiler knows `User`'s fields, so nothing has to be declared for this: no annotations, no generated files. Reading gives a `Result`, so a document that doesn't fit is an `Err`, never a crash.

The type can also come from where the result goes: `let user: Result<User, String> = decodeJson(text)` reads a `User` too, and so does returning `decodeJson(text)` from a function that gives a `Result<User, String>`.

## Reading

`decodeJson<T>` reads any type made of these:

| In Zyn | In the document |
|---|---|
| `String`, `Int`, `Float`, `Bool` | a string, a whole number, a number (whole numbers too), true or false |
| `Char` | a string of one character |
| `List<T>`, `Set<T>` | an array |
| `Map<K, V>` | an object, with keys that are a `String`, an `Int`, an enum (without data), a distinct type or a type that's written as text |
| `T?` | `null`, or a `T` |
| a data type | an object, with a key for each field |
| an enum without data | its variant's name: `"Admin"` |
| an enum with data | an object, with the variant's name under `"type"` and its fields beside it: `{"type": "Circle", "radius": 2.5}` |
| a distinct type | what it's made from, checked against its `where` condition |
| `Date`, `DateTime`, `Instant`, `Duration` from [std.time](time.md) | a string: `"2026-12-24"`, `"2026-12-24T18:30:00Z"`, `"1h 30m"` |
| `BigInt`, `Decimal` from [std.bignum](types.md#big-and-exact-numbers) | a string (numbers are read too): `"19.99"` |
| a type of yours with [`@AsText`](#types-written-as-text) | a string, as its `toString()` writes it |
| `Any?` | whatever is there, as maps, lists, strings, numbers, true/false and null |

A field that's missing is fine if it has a default (which it gets) or can be `null` (it's then `null`). Keys that no field has are skipped, so a document can hold more than you read.

When something doesn't fit, the error says where, as a path into the document, and what was wrong:

```zyn
import std.json.{decodeJson}

distinct type Port = Int where it in 1..65535

data Service(name: String, port: Port, replicas: Int = 1)

data Deployment(services: List<Service>)

println(decodeJson<Deployment>("""\{"services": [\{"name": "web", "port": 80\}, \{"name": "db", "port": 5432, "replicas": "two"\}]\}"""))
println(decodeJson<Deployment>("""\{"services": [\{"port": 80\}]\}"""))
println(decodeJson<Deployment>("""\{"services": [\{"name": "web", "port": 0\}]\}"""))
```

```
Err(services[1].replicas: expected an Int, found "two")
Err(services[0].name: missing)
Err(services[0].port: Port needs it in 1..65535, but got 0)
```

A `Json` value you already have is read with `decode`: `json.decode<User>()`.

## Writing

`toJson()` writes a value on one line, and `toJson(indent = 2)` over several lines. `toJsonValue()` gives a `Json` instead, to add to or change before writing it. Fields that are `null` are written as `null`.

## Field names

`@Name("...")` gives a field another key in the document, for documents whose names aren't Zyn names. `@Skip` leaves a field out: it's never written, and when reading it gets its default (so it needs one):

```zyn
import std.json.{decodeJson, toJson}

data Account(
    @Name("user_name") name: String,
    @Name("created-at") created: String,
    @Skip loggedIn: Bool = false,
)

let account = decodeJson<Account>("""\{"user_name": "ada", "created-at": "2026-12-21", "loggedIn": true\}""").unwrap()
println(account)
println(account.toJson())
```

```
Account(name=ada, created=2026-12-21, loggedIn=false)
{"user_name":"ada","created-at":"2026-12-21"}
```

## Types written as text

Some values are better written as one piece of text than field by field: a color as `"#ff8800"`, not as three numbers. `@AsText` on a data type, an enum or a class says so. Its `toString()` writes the text, and the function that `@AsText` names reads it back, giving a `Result`:

```zyn
import std.json.{decodeJson, toJson}

@AsText(parseColor)
data Color(red: Int, green: Int, blue: Int) {
    fn toString(): String = "#" + [red, green, blue].map({ n -> n.toString(16).padStart(2, '0') }).joinToString("")
}

fn parseColor(text: String): Result<Color, String> {
    let parts = text.removePrefix("#").toList().chunked(2).mapNotNull { it.joinToString("").toIntOrNull(16) }
    if !text.startsWith("#") || text.length != 7 || parts.size != 3 {
        return Err("'{text}' isn't a color, like #ff8800")
    }
    return Ok(Color(parts[0], parts[1], parts[2]))
}

data Theme(name: String, accent: Color)

println(Theme("dusk", Color(255, 136, 0)).toJson())
println(decodeJson<Theme>("""\{"name": "dawn", "accent": "#ffd1a4"\}"""))
println(decodeJson<Theme>("""\{"name": "dawn", "accent": "orange"\}"""))
```

```
{"name":"dusk","accent":"#ff8800"}
Ok(Theme(name=dawn, accent=#ffd1a4))
Err(accent: 'orange' isn't a color, like #ff8800)
```

That holds for every format here, and for config files and command lines too. The function can also be one of the type's companion: `@AsText(Color.parse)`. Classes can only be read and written this way.

## TOML, YAML and CSV

The other formats work the same way, through `decodeToml` and `toToml()` in `std.config.toml`, `decodeYaml` and `toYaml()` in `std.config.yaml`, and `decodeCsv` and `toCsv()` in `std.csv`. `Toml` and `Yaml` values have `decode` too. TOML has no `null`, so fields that are `null` are left out when writing it. In a YAML file, text that looks like something else (`"1.10"`, `"no: 5"`) goes in quotes, and `toYaml()` puts them where they're needed:

```zyn
import std.config.toml.{decodeToml, toToml}

data Server(host: String, port: Int = 8080)

data Config(name: String, debug: Bool = false, servers: List<Server>)

let config = decodeToml<Config>("""
name = "shop"

[[servers]]
host = "a.example.com"

[[servers]]
host = "b.example.com"
port = 9000
""").unwrap()
println(config.servers)
print(config.copy(debug = true).toToml())
```

```
[Server(host=a.example.com, port=8080), Server(host=b.example.com, port=9000)]
name = "shop"
debug = true

[[servers]]
host = "a.example.com"
port = 8080

[[servers]]
host = "b.example.com"
port = 9000
```

CSV holds a table, so `decodeCsv<T>` reads a list of a data type: the first row names the columns, which are the fields' keys. Since every CSV field is text, it's read as the number, `Bool` or list (split at commas) a field needs, and an empty field is left out (so its field gets its default, or `null`), unless the field is text that can't be `null`. An error says which row is wrong, counting from 1 without the header. Empty lines are skipped, except in a file with a single column, where one is an empty field. `toCsv()` writes a list of a data type back, under a header row:

```zyn
import std.csv.{decodeCsv, toCsv}

data Person(name: String, age: Int, city: String? = null)

let people = decodeCsv<Person>("name,age,city\nAda,36,London\nGrace,45,\n").unwrap()
println(people)
print(people.toCsv())
println(decodeCsv<Person>("name,age\nLin,forty\n"))
```

```
[Person(name=Ada, age=36, city=London), Person(name=Grace, age=45, city=null)]
name,age,city
Ada,36,London
Grace,45,
Err(Row 1: age: expected an Int, found "forty")
```

## Types from a sample file

When you have an answer of the service you call, or a file like the ones you read, you don't have to write its types. `data X from "file"` works them out from it:

```json file=weather.json
{
  "name": "London",
  "main": {"temp": 280.3, "feels-like": 279.1, "humidity": 81},
  "wind": {"speed": 4.1, "gust": null},
  "weather": [
    {"id": 300, "description": "light drizzle"},
    {"id": 701, "description": "mist", "night": true}
  ]
}
```

```zyn
import std.fs.{readFile}
import std.json.{decodeJson}

data Weather from "weather.json"

fn main() {
    let weather = decodeJson<Weather>(readFile("weather.json").unwrap()).unwrap()
    println(weather.main.temp)
    println(weather.main.feelsLike)
    println(weather.weather.filter({ w -> w.night == true }).map({ w -> w.description }))

    let wind: WeatherWind = weather.wind
    println(wind)
}
```

The file is read while the program compiles, so `weather.main.tmp` is a compile error, and the editor completes the fields, shows them when you hover over `Weather`, and goes to the key in the file when you ask where a field is declared. The program doesn't need the file when it runs (this one reads it as its data).

- The path starts at the folder of the Zyn file it's written in. The file is a `.json`, `.toml`, `.yaml` or `.csv` one.
- Each object inside gets a type of its own, named after both: `WeatherMain` is the one under `"main"`.
- A list's items share one type. A field that's `null` or missing in some of them can be `null`, and is `null` if you leave it out. When the file itself is a list, the type is that of its items: read it with `decodeJson<List<Order>>`.
- A number without a dot is an `Int`, so write `280.0` in the sample if it can have a fraction. If some have one and some don't, it's a `Float`.
- An object whose keys all start with digits (ids, dates) is a `Map<String, ...>`, and one without keys is a `Map<String, Any?>`. Values of several kinds in one place are `Any?`.
- A key that can't be a name is written as one (`feels-like` is `feelsLike`), and stays as it is in data.

They're ordinary data types from there on, and can have [methods](data-and-enums.md#methods-for-data-types) in a body: `data Weather from "weather.json" { fn isCold(): Bool = main.temp < 283 }`. To change them, the editor's **Write out the types** puts them into the file in its place.

## In generic functions

How does `decodeJson<User>` know `User`'s fields? It has a last parameter, `schema: Schema<T>`, that calls leave out: the compiler fills it in with what it knows about the call's `T`. That's why the type must be known where `decodeJson` is called, and why a generic function that calls it needs a `Schema<T>` parameter of its own. Calls inside it get that one, and its own callers get theirs filled in:

```zyn
import std.json.{decodeJson, toJson}
import std.fs.{readFile, writeFile}

fn load<T>(path: String, schema: Schema<T>): Result<T, String> {
    let text = try readFile(path)
    return decodeJson<T>(text)
}

fn save<T>(path: String, value: T, schema: Schema<T>): Result<Unit, String> = writeFile(path, value.toJson(indent = 2))

data Settings(theme: String = "dark", fontSize: Int = 14)

save("settings.json", Settings(fontSize = 16)).unwrap()
println(load<Settings>("settings.json"))
println(load<List<Int>>("settings.json"))
```

```
Ok(Settings(theme=dark, fontSize=16))
Err(expected a list, found a map)
```

Your own functions can take a `Schema<T>` the same way, for anything that needs to know a type's fields.

## Your own formats

`std.schema` has what the formats are built on. `toPlain()` turns a value into a plain one (maps with `String` keys, lists, strings, numbers, true/false and null), and `fromPlain<T>(value)` turns a plain value back into a `T`, with the same checks and error paths. `fromPlain<T>(value, lenient = true)` also reads text as the numbers, `Bool`s and lists fields need, as CSV does. A format that reads into maps and lists, or writes them, works with every data type through these two:

```zyn
import std.schema.{toPlain, fromPlain}

data Point(x: Int, y: Int)

println(Point(1, 2).toPlain())
println(fromPlain<Point>(mapOf("x" to "3", "y" to "4"), lenient = true))
```

```
[x: 1, y: 2]
Ok(Point(x=3, y=4))
```

## Loading settings

`loadConfig<Config>` from `std.config` reads a program's settings into a data type from up to three places, each over the one before: a config file (TOML, YAML or JSON, by its extension), environment variables, and flags. A setting none of them has gets its field's default:

```zyn
import std.config.{loadConfig}
import std.fs.{writeFile}

data Database(url: String = "localhost:5432", poolSize: Int = 10)

data Config(name: String, debug: Bool = false, database: Database = Database())

writeFile("app.toml", "name = \"shop\"\n\n[database]\npoolSize = 20\n").unwrap()

println(loadConfig<Config>("app.toml"))
println(loadConfig<Config>("app.toml", envPrefix = "SHOP", flags = ["--debug", "--database.pool-size=50"]))
println(loadConfig<Config>("app.toml", flags = ["--database.pool-size", "lots"]))
println(loadConfig<Config>())
```

```
Ok(Config(name=shop, debug=false, database=Database(url=localhost:5432, poolSize=20)))
Ok(Config(name=shop, debug=true, database=Database(url=localhost:5432, poolSize=50)))
Err(database.poolSize (from --database.pool-size): expected an Int, found "lots")
Err(name: missing: set it with --name)
```

- **The file** is named by the first argument, and must exist when it's given. Leave it out to read only the environment and flags.
- **Environment variables** are read when `envPrefix` is given: `SHOP_DATABASE_POOL_SIZE` sets `database.poolSize` for the prefix `"SHOP"`.
- **A `.env` file** in the folder the program runs in, if there is one, adds variables of its own when `envPrefix` is given: a line for each, like `SHOP_API_KEY=sk-test-4f9a`, with `#` comments. The real environment goes over it. It's where the keys for running a program on your own computer go, kept out of git with a `.gitignore` line; `envFile = "dev.env"` reads another file, and `envFile = ""` none. `readEnvFile(path)` reads one into a map.
- **Flags** come from `flags`, usually `args()`: `--database.pool-size=50`, `--database.pool-size 50`, or `--debug` alone for `true`. An unknown flag is an error that lists the ones there are.

Text from the environment and flags is read as the number, `Bool`, enum or list (split at commas) the field needs, and an error says where the bad value came from. A field that's a `Duration` or a `Date`, or another type that's [written as text](#types-written-as-text), reads its text from any of the three:

```zyn
import std.config.{loadConfig}
import std.time.*

data Backup(folder: String, every: Duration = 1.days, keep: Duration = 30.days, from: Date? = null)

println(loadConfig<Backup>(flags = ["--folder=/data", "--every", "90m", "--from=2027-01-01"]))
println(loadConfig<Backup>(flags = ["--folder=/data", "--every=often"]))
```

## Secrets

A `Secret<T>` holds a value that must never be shown, like an API key or a password. Printed, logged, put in a string, shown by a failed `assert`, in the REPL or in the debugger, it's `***`. `reveal()` gives the value, for the one place that needs it. A config file, an environment variable or a flag fills a `Secret` field like any other. An error about a type with a `Secret` in it never quotes the data, wherever a mistake put it, so it can go in a log:

```zyn
import std.config.{loadConfig}
import std.fs.{writeFile}

data Api(url: String, key: Secret<String>)

data Config(name: String, api: Api, pin: Secret<Int>? = null)

writeFile("app.toml", "name = \"shop\"\n\n[api]\nurl = \"https://api.example.com\"\nkey = \"sk-live-4f9a\"\n").unwrap()

let config = loadConfig<Config>("app.toml").unwrap()
println(config)
println("Calling {config.api.url} with {config.api.key}")
println(config.api.key.reveal().length)
println(loadConfig<Config>("app.toml", flags = ["--pin=12ab"]))

writeFile("broken.toml", "[api]\nkey = sk-live-4f9a\n").unwrap()
println(loadConfig<Config>("broken.toml"))
```

```
Config(name=shop, api=Api(url=https://api.example.com, key=***), pin=null)
Calling https://api.example.com with ***
12
Err(pin (from --pin): expected an Int, found a string)
Err(broken.toml isn't valid TOML (line 2: what's there isn't shown, since a Secret is read from it))
```

The same goes for `decodeJson` and the other formats, `parseArgs`, and the typed requests of `std.http`, whose errors leave out the answer's body if a `Secret` was sent or is read from it. A value for a field that isn't a `Secret` is still shown (`port: expected an Int, found "abc"`), except in CSV, where a comma too many moves values to the next column.

Writing a value that holds a `Secret` with `toJson`, `toToml`, `toYaml`, `toCsv` or `toPlain` is a compile error, which says where the `Secret` is:

```
'toJson' would write the Secret at api.key in a Config, showing its value: pass revealSecrets = true to write it
```

`config.toJson(revealSecrets = true)` writes its value: say so only where that's meant, like saving the settings back to their file. A generic function that writes values it gets a `Schema<T>` for can't be checked this way, so writing a `Secret` there without `revealSecrets = true` stops the program instead.

Two `Secret`s are equal only if they're the same one: `a.reveal() == b.reveal()` compares their values.

## What can't be serialized

Classes and interfaces can't: their state is private to them, and they're built by their own code. (A class with [`@AsText`](#types-written-as-text) can, as its text.) Neither can functions, nor the prelude's own types, like `Result`. Using one is a compile error that says which field is the problem:

```
'decodeJson' needs the fields of Order, but its field 'customer' can't be: Customer is a class: only data types, enums and distinct types have fields that can be read and written
```
