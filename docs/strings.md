# Strings

A `String` is a piece of text. Strings are written in double quotes and never change: functions like `uppercase()` return a new string.

```zyn
let greeting = "Hello"
println(greeting.length)
println(greeting.uppercase())
println(greeting + ", world")
println(greeting[0])
```

## String interpolation

An expression inside `{ }` is replaced by its value. There's no `$`: just braces.

```zyn
let name = "Ada"
let born = 1815
println("{name} was born in {born}")
println("{name} would be {2026 - born} years old")
println("Her name in capitals: {name.uppercase()}")
```

Any expression works inside the braces, including calls and other strings:

```zyn
let scores = ["Ada": 9, "Grace": 10]
println("Best: {scores.filter { _, s -> s == 10 }.keys}")
println("Ada scored {scores["Ada"] ?? 0}")
```

To write a brace itself, put a backslash before it:

```zyn
println("A set looks like \{1, 2, 3\}")
```

## Escapes

| Escape | Means |
|---|---|
| `\n` | New line |
| `\t` | Tab |
| `\r` | Carriage return |
| `\0` | The character with code 0 |
| `\"` | `"` |
| `\'` | `'` (mostly in a `Char`: `'\''`) |
| `\\` | `\` |
| `\{` and `\}` | `{` and `}` |
| `\u{e9}` | The character with that code, in hex (1 to 6 digits): `é` |

```zyn
println("one\ttwo\nthree \"quoted\" back\\slash")
println("caf\u{e9} \u{1F600}")
println('\u{3A9}')
```

## Multi-line strings

Three double quotes start a string that can span lines. The indentation the lines share is removed, as are the first and last line breaks:

```zyn
let name = "Zyn"
let poem = """
    Roses are red,
    {name} is new,
    this string has three lines.
    """
println(poem)
```

## Tagged strings

A name right before a string, with no space, makes a tagged string: `re"\d+"`, `json"""{"a": 1}"""`, `sh"git log {branch}"`. The name is a `tag fn`, which gets the string's text parts and the values in its `{ }`, and gives back whatever it makes: a `Regex`, a `Json`, a command. So the text means what the tag says it means, and each value goes in the way that's right there, not just pasted in.

In a tagged string the text is kept as it's written: a `\` stays a `\` (`\"` keeps the string going), and `{` starts an interpolation only when a name follows it, so `\d{3}` and `{"a": 1}` are plain text. Write `{name}` or `{user.name}` for a value; for anything longer, put it in a variable first.

The standard library has four:

| Tag | Gives | Values go in |
|---|---|---|
| `re"..."` from `std.regex` | A `Regex`, checked as the program compiles ([regular expressions](#regular-expressions)) | As text to match exactly |
| `json"""..."""` from `std.json` | A `Json`, checked as the program compiles ([JSON](json.md#tagged-json)) | As JSON values: a string gets its quotes, a list becomes an array |
| `sh"..."` from `std.process` | The `List<String>` of a command, for `runCommand` ([running programs](files.md#running-other-programs)) | As one argument each, whatever spaces they hold |
| `path"..."` from `std.fs` | A tidied path, through `normalizePath` ([paths](files.md#paths)) | As they are |

### Your own tags

`tag fn` declares one. Its first parameter gets the text parts, as a `List<String>`, and its second the values, as a `List` of any type; there's always one more part than values, so the parts around a value are `parts[i]` and `parts[i + 1]`:

```zyn
data Query(sql: String, params: List<Any?>)

tag fn sql(parts: List<String>, values: List<Any?>): Query = Query(parts.joinToString("?"), values)

let id = 42
let name = "O'Brien"
let q = sql"SELECT * FROM users WHERE id = {id} AND name = {name}"
println(q.sql)
println(q.params)
```

```
SELECT * FROM users WHERE id = ? AND name = ?
[42, O'Brien]
```

The values never become part of the SQL, so a name with a quote in it can't break the query.

A [where condition](functions.md#where-conditions) on the parts is checked as the program compiles, since the parts are written in the code. That's how a tag can turn a mistake in its text into a compile error, the way `re` does with a wrong pattern. The condition can return `false`, or stop with its own message:

```zyn check
fn balanced(parts: List<String>): Bool {
    let text = parts.joinToString("")
    if text.toList().filter({ c -> c == '(' }).size != text.toList().filter({ c -> c == ')' }).size {
        panic("The ( and ) in this SQL don't match")
    }
    return true
}

tag fn checkedSql(parts: List<String> where balanced(it), values: List<Any?>): String = parts.joinToString("?")

println(checkedSql"SELECT * FROM t WHERE (a = 1 OR b = 2)")
```

Writing ``checkedSql"SELECT (1"`` would stop the build with *The ( and ) in this SQL don't match*, pointing at the string.

## Characters of a string

`s[i]` is the character at index `i` (from 0). A `for` loop goes over the characters:

```zyn
let word = "héllo"
println(word[1])
for c in word {
    print(c.uppercase())
}
println()
println(word.toList())
```

A range between the brackets gives a part of the string, and `take`, `drop`, `takeLast` and `dropLast` count from an end:

```zyn
let word = "headline"
println(word[0..3])
println(word.take(4))
println(word.drop(4))
println(word.takeLast(3))
```

## Common functions

```zyn
let s = "  Zyn is fun  "
println(s.trim())
println(s.contains("fun"))
println(s.trim().startsWith("Zyn"))
println(s.trim().replace("fun", "great"))
println("a,b,c".split(","))
println("ab".repeat(3))
println("Zyn".reversed())
println("hello world".substring(6))
println("hello".indexOf("l"))
println("hello".indexOf("l", 3))
println("hello".lastIndexOf("l"))
println("[" + s.trimStart() + "]")
println("[" + s.trimEnd() + "]")
println("7".padStart(3, '0'))
println("ab".padEnd(4) + "|")
println("zyn".capitalized())
```

`substringBefore` and `substringAfter` cut a string at a separator, and `substringBeforeLast` and `substringAfterLast` at the last one it has. `removePrefix` and `removeSuffix` take off a start or an end, if it's there:

```zyn
let path = "src/app/main.zyn"
println(path.substringBefore("/"))
println(path.substringAfterLast("/"))
println(path.substringBeforeLast("/"))
println("name=a=b".substringAfter("="))
println("https://zyn.dev".removePrefix("https://"))
println(path.removeSuffix(".zyn"))
```

The full list is in the [standard library](stdlib.md#strings).

### Upper and lower case

`uppercase()` and `lowercase()` know every alphabet, and work the same everywhere: on any system, in any language setting, and whether the program runs with `zyn run`, on the JVM or natively. A letter that has no single capital becomes several, and a Greek sigma at the end of a word is written as one:

```zyn
println("straße".uppercase())
println("Ἀθῆναι".uppercase())
println("ΟΔΥΣΣΕΥΣ".lowercase())
println("ЗДРАВСТВУЙ".lowercase())
println('ж'.uppercase())
println('Ω'.isLetter())
println('٣'.isDigit())
```

### Naming styles

`words()` splits a name into its words however it's written, and `toSnakeCase()`, `toKebabCase()`, `toCamelCase()` and `toPascalCase()` write them in another style: for turning field names into keys, flags or column names. A capital letter starts a word, except in a run of capitals, so `HTTPServer` is `HTTP` and `Server`:

```zyn
println("userAccountID".words())
println("userAccountID".toSnakeCase())
println("HTTPServer".toKebabCase())
println("max_retry_count".toCamelCase())
println("max-retry count".toPascalCase())
println("fontSize".toSnakeCase().uppercase())
```

## Converting

Anything can become a string with interpolation or `toString()`. Strings become numbers with `toInt()` and `toFloat()`, which return a [`Result`](errors.md), or with `toIntOrNull()` and `toFloatOrNull()`, which return `null` if the text isn't a number:

```zyn
println("42".toIntOrNull())
println("4x2".toIntOrNull())
println("2.5".toFloat())
println("abc".toInt())
println(12.toString().length)
```

## Regular expressions

`Regex` from `std.regex` finds patterns in text. Its engine is Zyn's own, so a pattern means the same in every backend. (One exception: on the JVM, whose text is made of UTF-16 units, an emoji counts as two characters, so `.` matches half of one.) `find` gives the first match:

```zyn
import std.regex.{Regex}

let date = Regex("(\\d+)-(\\d+)-(\\d+)")
let m = date.find("Due on 2026-12-18.")
println(m?.value)
println(m?.groups)
println(date.matches("2026-12-18"))
println(Regex("\\s*,\\s*").split("a , b,c"))
println(Regex("(\\w+)@(\\w+)").replace("ada@home bob@work", "$2:$1"))
println(Regex("\\d+").replaceWith("3 apples, 12 pears") { n -> "{n.value.toInt().unwrap() * 2}" })
```

In a plain Zyn string a `\` is written `\\`, and since `{ }` interpolates, a repeat's braces are written `\{` and `\}`: the pattern `\d{4}` is `Regex("\\d\{4\}")`. The `re` [tagged string](#tagged-strings) takes the pattern as it is written instead, checks it as the program compiles, and puts each value in `{ }` in as plain text to match:

```zyn
import std.regex.{re}

let phone = re"\d{3}-\d{4}"
println(phone.matches("555-1234"))
let ext = ".txt"
println(re"\w+{ext}$".matches("notes.txt"))
println(re"\w+{ext}$".matches("notes_txt"))
```

```
true
true
false
```

The `.` in `ext` matches only a `.`, as `escapeRegex` would make it. A wrong pattern, like `re"(\d+"`, is a compile error.

| In a pattern | Matches |
|---|---|
| `a`, `\.`, `\n`, `\t`, `\u00e9` | That character |
| `.` | Any character but a line break (any at all with `(?s)`) |
| `[abc]`, `[a-z0-9_]`, `[^,]` | One of these characters; one that isn't |
| `\d`, `\w`, `\s` | A digit, a word character (`a-z`, `A-Z`, `0-9`, `_`), a space or line break; `\D`, `\W` and `\S` the opposite |
| `^`, `$` | The start and end of the text (of each line with `(?m)` or `multiline = true`) |
| `\b`, `\B` | Where a word starts or ends; anywhere else |
| `x*`, `x+`, `x?`, `x{2}`, `x{2,}`, `x{2,5}` | Repeats of `x`, as many as possible; add `?` for as few as possible: `x*?` |
| `a\|b` | `a` or `b` |
| `(x)`, `(?<name>x)`, `(?:x)` | A group, a named group, a group that isn't kept |
| `\1`, `\k<name>` | The same text as a group matched |
| `x(?=y)`, `x(?!y)` | `x` followed by `y`; not followed by it |
| `(?i)` | Ignore case (or `Regex(pattern, ignoreCase = true)`) |

### Slow patterns

In many languages, a pattern like `(a+)+c` can take minutes on a short text: the `a`s can be split up in very many ways, and all of them are tried when there's no `c`. Zyn's engine remembers where it has been, so the time a search takes only grows with the text's length:

```zyn
import std.regex.{re}

println(re"(a+)+c".containsMatchIn("a".repeat(10000)))
```

Only a back-reference to a group in such a repeat, as in `(a+)+\1`, still has to try them all. `zyn check`, `zyn build` and editors warn about those (`slow-regex`), and about every such pattern given to Java's `Pattern.compile`, whose engine has no protection. A pattern whose repeats multiply to more than 100,000 steps, like `(a{1000}){1000}`, isn't accepted.

### Patterns from users

A wrong pattern stops the program with what's wrong; `parseRegex(pattern)` gives a `Result` instead, for patterns that come from users. `escapeRegex(text)` makes a pattern that matches just `text`.

## Comparing

`==` compares the text; `<` and `>` compare alphabetically (by Unicode value).

```zyn
println("zyn" == "zy" + "n")
println("apple" < "banana")
println("Zebra" < "apple")
```

## Building long strings

Adding strings together in a loop copies the text each time. A `StringBuilder` collects the pieces and joins them once, at the end. `append` adds a value's text (as `"{value}"` shows it) and `appendLine` adds it with a line break; both give the builder back, so calls can be chained. `length` is how many characters it has so far, and `isEmpty()` and `clear()` do what they say:

```zyn
let sb = StringBuilder()
for i in 1..3 {
    sb.append("row ").append(i).appendLine(":")
}
sb.append("done")
println(sb.toString())
println(sb.length)
```

For a list, `joinToString` is often all it takes: `[1, 2, 3].joinToString(", ")` gives `"1, 2, 3"`.
