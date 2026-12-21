# CSV, TOML and YAML

Three std modules read and write the text formats that data and settings usually come in. `std.csv` reads tables, and `std.config.toml` and `std.config.yaml` read config files. They're written in Zyn, so they work the same on every backend. Each can also read and write your own data types, as [Serialization](serialization.md) shows.

## CSV

`parseCsv` reads CSV text into rows, each a list of its fields. Quoted fields can hold commas, line breaks and `""` for a quote, as RFC 4180 has it. `rows.toCsv()` writes rows back, quoting only the fields that need it:

```zyn
import std.csv.{parseCsv, toCsv}

let rows = parseCsv("""
name,city,note
Ada,London,"wrote ""the first program"" in 1843"
Grace,"New York, NY",
""".trimStart()).unwrap()

println(rows[1])
println(rows[2][1])
println([["id", "label"], ["1", "a, b"]].toCsv())
```

Another separator goes as the second argument: `parseCsv(text, ';')` and `rows.toCsv(';')`, or `'\t'` for tab-separated values. CSV that's broken gives an `Err` saying where:

```zyn
import std.csv.{parseCsv}

println(parseCsv("a,b\n\"c,d\n"))
```

When the first row names the columns, `parseCsvTable` keeps them apart from the rows. `column` gives one column, and `records` each row as a map:

```zyn
import std.csv.{parseCsvTable}

let table = parseCsvTable("name,age\nAda,36\nGrace,45\n").unwrap()
println(table.header)
println(table.column("age"))
for record in table.records() {
    println("{record["name"]} is {record["age"]}")
}
```

## TOML

`parseToml` reads a TOML 1.0 document into a `Toml` table. Its values are read like [JSON](json.md)'s: `get` for a key, `lookup` for a dotted path, `at` for an array's item, and `text()`, `int()`, `float()` and `bool()` to get Zyn values out. Each gives `null` when the value isn't there or is another kind:

```zyn
import std.config.toml.{parseToml}

let config = parseToml("""
title = "My app"

[server]
host = "localhost"
port = 8080
tags = ["web", "api"]

[database]
url = "postgres://db/app"
pool = \{ min = 1, max = 10 \}
""").unwrap()

println(config.get("title")?.text())
println(config.lookup("server.port")?.int())
println(config.lookup("server.tags")?.at(1)?.text())
println(config.lookup("database.pool.max")?.int() ?? 5)
println(config.keys())
```

Every kind of TOML value has a case of the `Toml` enum (`TomlString`, `TomlInt`, `TomlFloat`, `TomlBool`, `TomlDateTime`, `TomlArray` and `TomlTable`), so `match` takes a value apart. Dates and times are kept as they're written, like `1979-05-27T07:32:00Z`; [std.time](time.md)'s `parseDateTime` reads them. A document with a mistake gives an `Err` with the line, and `toToml()` writes a table back as TOML:

```zyn
import std.config.toml.{parseToml}

println(parseToml("name = \"a\"\nname = \"b\""))

let doc = parseToml("[owner]\nname = \"Ada\"\n\n[[servers]]\nip = \"10.0.0.1\"\n").unwrap()
print(doc.toToml())
```

## YAML

`parseYaml` reads a YAML document into a `Yaml` value, read the same way. A path for `lookup` can use list indexes too, like `"steps.0"`. It reads what config files use: mappings and lists, in block style or flow style (`[a, b]`, `\{a: 1\}`), plain and quoted text, block text (`|` keeps line breaks, `>` folds lines into one), comments, and anchors and aliases (`&name`, `*name` and `<<: *name` to merge one mapping into another):

```zyn
import std.config.yaml.{parseYaml}

let ci = parseYaml("""
name: build
defaults: &defaults
  os: ubuntu-latest
  timeout: 30
jobs:
  test:
    <<: *defaults
    timeout: 60
    steps:
      - run: zyn test
      - name: Build
        run: |
          zyn build
          zyn doc
""").unwrap()

println(ci.get("name")?.text())
println(ci.lookup("jobs.test.os")?.text())
println(ci.lookup("jobs.test.timeout")?.int())
println(ci.lookup("jobs.test.steps.1.run")?.text())
```

Values are typed as YAML 1.2's core schema says. `42` is an Int, `4.2` a Float, `true` and `false` Bools, `null`, `~` and nothing at all `YamlNull`, and everything else text. `yes`, `no` and `on` are text too, unlike in older YAML. Quoting a value keeps it text: `"42"`. The `Yaml` enum's cases are `YamlNull`, `YamlBool`, `YamlInt`, `YamlFloat`, `YamlString`, `YamlList` and `YamlMap`:

```zyn
import std.config.yaml.{Yaml, parseYaml}

let doc = parseYaml("port: 8080\nversion: \"8080\"\ndebug: yes\nlimit: ~").unwrap()
for key, value in doc.fields() {
    let kind = match value {
        YamlInt(n) -> "the number {n}"
        YamlString(s) -> "the text '{s}'"
        YamlNull -> "nothing"
        _ -> "something else"
    }
    println("{key}: {kind}")
}
```

Text with several documents, split by `---` lines, is read with `parseYamlDocuments`. `toYaml()` writes a value back, quoting text only where it has to, and a document with a mistake gives an `Err` with the line:

```zyn
import std.config.yaml.{parseYaml, parseYamlDocuments}

println(parseYamlDocuments("kind: a\n---\nkind: b\n").unwrap().size)
print(parseYaml("app: \{name: shop, ports: [80, 443]\}\nnote: \"a: b\"").unwrap().toYaml())
println(parseYaml("a: 1\na: 2"))
```

Tags other than `!!str`, `!!int`, `!!float`, `!!bool` and `!!null` aren't supported, and neither are keys that are lists or mappings.
