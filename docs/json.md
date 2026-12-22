# JSON

`std.json` reads and writes JSON. A JSON value is a `Json`, an enum you can read with short functions or take apart with `match`. To read JSON straight into your own data types, and write them back, use `decodeJson<User>(text)` and `user.toJson()`: see [Serialization](serialization.md).

## Reading JSON

`parseJson` reads text into a `Json`. (In a Zyn string, `{` starts an interpolation, so the braces of JSON written in the code are written `\{` and `\}`; JSON read from a file or a request needs nothing.) Its parts are read with `get(key)` for an object's field and `at(index)` for an array's item, and turned into Zyn values with `text()`, `int()`, `float()` and `bool()`. Each gives `null` when the value isn't there or isn't of that kind, so `?.` and `??` read a path through the value safely:

```zyn
import std.json.{parseJson}

let doc = parseJson("""
    \{"name": "Ada", "age": 36, "langs": ["en", "fr"], "admin": false\}
""").unwrap()

println(doc.get("name")?.text())
println(doc.get("age")?.int())
println(doc.get("langs")?.at(1)?.text())
println(doc.get("admin")?.bool())
println(doc.get("email")?.text() ?? "no email")
```

`items()` gives an array's items, `fields()` an object's names and values, and `keys()` just its names, in the order they're written. Each is empty for other values, so a loop over them needs no checks:

```zyn
import std.json.{parseJson}

let doc = parseJson("""\{"users": [\{"name": "Ada"\}, \{"name": "Grace"\}], "page": 1\}""").unwrap()
for user in doc.get("users")?.items() ?? [] {
    println(user.get("name")?.text())
}
println(doc.keys())
```

Text that isn't JSON gives an `Err` that says what's wrong and where:

```zyn
import std.json.{parseJson}

println(parseJson("""\{"name" "Ada"\}"""))
```

## Matching on values

`Json` is an enum with a variant for each kind of JSON value: `JsonNull`, `JsonBool(value)`, `JsonInt(value)`, `JsonFloat(value)`, `JsonString(value)`, `JsonArray(items)` and `JsonObject(fields)`. Numbers without a fraction or exponent are `JsonInt`; the others are `JsonFloat`, and so is a whole number too large for an `Int` (beyond 9,223,372,036,854,775,807), which can lose its last digits that way. To keep all of them, send such a number as text, or [decode it](serialization.md#types-written-as-text) into a `BigInt` field from text. A `match` handles each kind:

```zyn
import std.json.*

fn describe(value: Json): String = match value {
    JsonNull -> "nothing"
    JsonBool(b) -> if b { "yes" } else { "no" }
    JsonInt(n) -> "the number {n}"
    JsonFloat(x) -> "about {x}"
    JsonString(s) -> "\"{s}\""
    JsonArray(items) -> "{items.size} items"
    JsonObject(fields) -> "an object with {fields.keys.joinToString(", ")}"
}

for v in parseJson("""[null, true, 7, 2.5, "hi", [1, 2], \{"a": 1, "b": 2\}]""").unwrap().items() {
    println(describe(v))
}
```

## Writing JSON

`jsonOf` makes a `Json` from Zyn values: `null`, booleans, numbers, strings and characters become JSON's own, lists become arrays and maps objects (each key's text as the name), item by item. A `Json` inside stays as it is. Anything else, like a data type, becomes its text, so build an object from a map to choose its fields (or write the whole value with [toJson](serialization.md)).

`stringify()` writes a value on one line, and `pretty()` over several lines, indented by 2 spaces (or the number given):

```zyn
import std.json.{Json, jsonOf}

data User(name: String, langs: List<String>, admin: Bool)

fn User.toJson(): Json = jsonOf(["name": name, "langs": langs, "admin": admin])

let ada = User("Ada", ["en", "fr"], false)
println(ada.toJson().stringify())
println(jsonOf(["users": [ada.toJson()], "total": 1, "next": null]).pretty())
```

Strings are escaped as JSON needs: quotes, backslashes, line breaks and other control characters.

## Tagged JSON

The `json` [tagged string](strings.md#tagged-strings) writes JSON as it is, in triple quotes so its own `"` need no escaping. The JSON is checked as the program compiles, and each value in `{ }` goes in as JSON, as `jsonOf` makes it: a string gets its quotes and escapes, a list becomes an array. Inside a JSON string, a value goes in as text:

```zyn
import std.json.{json}

let name = "Ada \"the first\""
let langs = ["en", "fr"]
let user = json"""{"name": {name}, "langs": {langs}, "greeting": "Hi {name}!"}"""
println(user.stringify())
println(user.get("langs")?.items()?.size)
```

```
{"name":"Ada \"the first\"","langs":["en","fr"],"greeting":"Hi Ada \"the first\"!"}
2
```

## JSON over HTTP

With [std.http](http.md), `response.json()` reads a response's body and `request.json()` a request's, both giving a `Result<Json, String>`. `jsonResponse(text)` answers a request with JSON text and the `application/json` content type.
