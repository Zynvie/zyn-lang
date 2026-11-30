# Zyn Language Design

> Living design document. Decisions are added as we make them.

## 1. Identity (decided)

| Question        | Decision                                                        |
|-----------------|-----------------------------------------------------------------|
| Name            | **Zyn**                                                         |
| File extension  | `.zyn`                                                          |
| Purpose         | For fun / learning                                              |
| Audience        | Just me                                                         |
| Scope           | General purpose (Kotlin-level ambitions, built step by step)    |
| Feel            | Kotlin/Java-like and familiar, with a few unique, pleasant twists |
| Author knows    | Java, Kotlin, TypeScript, JavaScript                            |

## 2. Syntax & unique features (decided)

- [x] `fn` keyword, no semicolons
- [x] `let` (immutable) / `var` (mutable)
- [x] String interpolation: `"Hi {name}"`
- [x] Null safety: `String?`, `?.`, `??`
- [x] Pipe operator: `x |> f |> g`. Passes the left value as the first argument of the right function. Works with any function.
- [x] `match` with pattern matching
- [x] Enums with data (sum types)
- [x] `data` types
- [x] Ranges: `0..10`, `0..<10`
- [x] Errors as values: `Result`, `try` propagation
- [x] Extension functions
- [x] Built-in `test` blocks

## 3. Core semantics (in progress)

- **Typing:** static, with type inference (`let x = 5` is inferred as `Int`).
  Built in stages: first run code without checking, then add the type checker.
- **Numbers:** `Int` (64-bit) and `Float` (64-bit). Other basics: `Bool`, `String`, `Char`, `Unit`.
- **Objects:** Kotlin-style classes. Classes are final by default; `open` allows
  inheritance, `override` overrides. Interfaces are supported, alongside `data` types and data-carrying enums.
- **Generics:** in the language from the start (`List<T>`, `Result<T, E>`, generic functions).
- **Entry point:** both. A file with top-level code runs as a script; larger programs use `fn main()`.
- **Modules:** one `.zyn` file = one module; `import` between files.

### Syntax choices from `examples/tour.zyn` (confirmed)

1. `if`/`while`/`for` take no parentheses around the condition; braces are always required.
2. Block-bodied functions need `return`; `= expr` gives a one-line body.
3. Map literals: `["a": 1]`, empty map `[:]`.
4. Iterating a map: `for key, value in map`.
5. Enum variants can be used unqualified: `Circle(2.0)`, not `Shape.Circle(2.0)`.
6. Literal braces in strings are escaped as `\{`.
7. Result propagation uses a `try` keyword: `let n = try text.toInt()`. On `Err`, the function returns that `Err`.
8. A file is either a script (top-level statements) or has `fn main()`. With `main`, the top level may
   only declare things (`fn`, `let`, `var`); those run first, then `main()` is called.
9. Pipes: `x |> f(a)` means `f(x, a)`. To pipe into a function stored in a variable, use `x |> add100`.
10. Trailing lambdas are not allowed directly in an `if`/`while`/`for` header, where `{` starts the body.
    Use parentheses: `if list.any({ it > 3 }) { ... }`.
11. `return` isn't allowed inside lambdas. A lambda's value is its last expression.
12. Functions can be called before the line that declares them.
13. List and map literals are read-only. `mutableListOf()`, `mutableMapOf()`, `.toMutableList()` and
    `.toMutableMap()` give mutable ones.
14. Looking up a missing map key gives `null`, so `ages["Bob"] ?? 0` works.
15. Every built-in method works three ways: `list.filter { }`, `list |> filter { }` and `filter(list) { }`.
16. Lambdas passed to map functions (`filter`, `map`, `forEach`, ...) get two parameters: `{ key, value -> }`.
17. `for i, item in list` gives the index too; `for key, value in map` loops over a map.
18. `null`, `?.` and `??` arrived early (M4), because map lookups need them. They're checked while the
    program runs for now; M6 adds compile-time null safety.
19. Named arguments and default values work for functions and data types: `Config(port = 3000)`.
    Unnamed arguments must come before named ones.
20. `data` and `enum` types are declared at the top level of a file, and can be used before their declaration.
    Data types have no body; add methods with extension functions: `fn User.greet(): String = ...`.
21. In patterns, lowercase names bind a variable (`Circle(r)`), and uppercase names refer to variants,
    types or constants (`Red`, `PI`). A misspelled variant like `Rde` is an error, not a silent catch-all.
22. A variant pattern without parentheses matches any value of that variant: `Circle -> "a circle"`.
23. Patterns: `_`, literals, negative numbers, ranges (`0..<13`, `'a'..'z'`), names, variants and data types
    with nested patterns (`Login(User(name, _))`), plus guards: `Rect(w, h) if w == h`.
24. `match` without a subject checks conditions: `match { x > 0 -> "positive", _ -> "other" }`.
    Branches go on separate lines, or are separated by commas on one line.
25. A branch after `->` is an expression, a single statement (`break`, `return x`, `x = 1`) or a `{ }` block.
26. When two enums share a variant name, the plain name is ambiguous and must be written `Shape.Empty`.
27. Use `_` for the catch-all branch; `else` is not allowed in `match`.

### Type checking (M6)

28. The whole program is type-checked before it runs. All errors are reported at once (up to 10), and
    nothing runs if there are any.
29. Every `match` must cover every case: all variants of an enum, `true` and `false`, `null` for nullable
    values, or have a `_ ->` branch. Branches with a guard (`if ...`) don't count.
30. Smart casts: after `if x != null`, `if x == null { return }`, `x != null && ...` or `x is String`,
    `x` has the narrower type. This works for `let` variables and parameters, not `var`.
31. Lambda parameters need a type unless the call they're passed to provides it:
    `list.map { it * 2 }` works, but `let add = { a, b -> a + b }` must be `{ a: Int, b: Int -> a + b }`.
32. Int and Float don't convert automatically: `let x: Float = 1` is an error (write `1.0`).
    Arithmetic that mixes them gives a Float.
33. Enum variants have their enum's type (`Circle(1.0)` is a `Shape`), so their fields are read with `match`.
34. Generics: `fn first<T>(...)`, `data Pair<A, B>(...)`, `enum Option<T> { ... }`. A variant that doesn't
    use a type parameter fits any of them: `None` is an `Option<Int>`, an `Option<String>`, ...
35. Empty collections like `mutableMapOf()` learn their types from how they're used later.
36. A function with `= expr` and no return type gets its type from the expression. A recursive one needs
    an explicit return type.

### Classes (M7)

37. `class Name(let x: Int, var y: Int, z: Int)`: `let`/`var` constructor parameters become properties.
    Plain ones (`z`) are only visible in property initializers, `init { }` blocks and the superclass call.
38. Classes are final unless declared `open class`. Methods can only be overridden if they are `open fn`.
    Overriding always needs `override` (also for interface methods), and an `override fn` is itself open.
39. One superclass, called with its constructor (`: Animal(name)`), plus any number of interfaces.
    Interfaces contain only methods, with or without a default body.
40. Objects are compared by identity. They print as `Dog(name=Rex, energy=10)` unless they define `toString()`.
41. Inside a method, members can be used without `this.`. Local names come first, then members of `this`,
    then top-level names.
42. Extension functions: `fn String.shout()`, `fn List<T>.second<T>()`. They work as methods, in pipes
    (`"hey" |> shout`) and as plain calls. Class members win over extensions; user extensions win over built-ins.
43. `super.method()` calls the superclass's version.
44. Classes can't be used as `match` patterns; use `is` in a match without a subject.
45. Data types never change (use `copy`); classes can have `var` properties.

### Errors (M8)

46. `Result<T, E>` with `Ok(value)` and `Err(error)` is written in Zyn itself, in the *prelude*: Zyn code
    every program can use (`src/main/kotlin/zyn/Prelude.kt`). A program may define its own `Result`.
47. `try r` gives the value of an `Ok`. For an `Err`, it returns that `Err` from the current function at once.
    It only works in a `fn` with a declared `Result` return type whose error type fits; not in lambdas or
    at the top level.
48. `"42".toInt()` returns `Result<Int, String>`; `toIntOrNull()` returns `Int?`.
49. Result helpers: `getOrElse`, `getOrNull`, `errorOrNull`, `isOk`, `isErr`, `map`, `mapErr`, `andThen`, `unwrap`.
50. `panic(message)` stops the program with an error. It's for bugs, not for expected failures (use Result).

### Diagnostics (M10)

57. Unknown names suggest a close match: "String has no member 'lenght'. Did you mean 'length'?".
    This covers variables, functions, types, members, named arguments, variants and module members.
58. Warnings don't stop the program: unused variables, `var`s that never change (use `let`), and unused loop
    variables and pattern bindings (use `_`). Names starting with `_` and top-level variables aren't warned about.

59. `zyn repl` reads, checks and runs one entry at a time. Each entry is a new scope over the previous ones,
    so names can be redefined. Expressions show their value; an entry that fails is forgotten.

### Changes to the tour since it was written

- `text.toInt()?` became `try text.toInt()` (decision 7).
- `version += 1` was removed from the top level, because a file with `fn main()` may only declare things there.
- `Animal`'s `open fn speak()` became `override fn speak()`, because it implements `Speaker.speak` (decision 38).
- The new warnings (decision 58) found that `var names = mutableListOf<String>()` should be `let`, and that
  two demo loops and two demo variables were never used.

### Modules and tests (M9)

51. `import geometry.{Point, distance}` brings names in; `import geometry` brings the module, used as
    `geometry.distance(...)`. Types can only be imported by name (`{Point}`).
52. Module paths start at the project folder (the folder of the file being run): `import library.books`
    loads `library/books.zyn`, whichever file the import is in.
53. Imports come first in a file. Everything at a module's top level can be imported.
54. Importing an enum brings its variants too. Each module runs once, the first time it's imported.
    Files that import each other in a circle are an error.
55. `test "name" { ... }` blocks are checked but skipped by `zyn run`. `zyn test file.zyn` runs the file's
    declarations and `let`s (not its loose code or `main`), then each test on its own: a failing or crashing
    test doesn't stop the others. The exit code is 1 if any test failed.
56. `assert(condition)`, `assert(condition, message)` and `assertEq(actual, expected)` work in tests and in
    normal code.

## 4. Execution model (decided)

- **Stage 1:** tree-walking interpreter (runs the AST directly). Simple, and gets programs running fast.
- **Later (optional):** bytecode VM, or compile to JVM bytecode for speed.

## 5. Implementation plan (decided)

- **Host language:** Kotlin (JVM), built with Gradle. *(decided)*
- **Pipeline:** source → Lexer (tokens) → Parser (AST) → Resolver → Type checker → Interpreter
- **CLI:** `zyn run file.zyn`, `zyn test file.zyn`, `zyn repl`

## 6. Milestones

1. **M1: Calculator.** ✅ Lexer, parser, interpreter for numbers, math, `let`/`var`, `println`.
2. **M2: Control flow.** ✅ `if`, `while`, `for`, ranges, booleans, strings with interpolation.
3. **M3: Functions.** ✅ `fn`, return values, recursion, closures/lambdas, pipe `|>`.
4. **M4: Collections.** ✅ Lists and maps, plus a few built-ins (`filter`, `map`, `count`).
5. **M5: Data types.** ✅ `data`, enums with data, `match`.
6. **M6: Type checker.** ✅ Static types with inference, null safety, generics.
7. **M7: Classes.** ✅ Classes, interfaces, inheritance, extension functions.
8. **M8: Errors.** ✅ `Result`, `try` propagation.
9. **M9: Modules and tests.** ✅ `import`, `test` blocks, `zyn test`.
10. **M10: Polish.** REPL, nice error messages, VS Code syntax highlighting.

---

# Part 2: Compiling to the JVM (proposed)

Goal: `zyn build` turns Zyn code into real JVM `.class`/`.jar` files, as fast as Kotlin, which can use
Java libraries and can be loaded as **Minecraft (Paper) plugins**.

Baseline before starting: `fib(27)` plus a 3-million-step loop takes 1.37 s with the interpreter
and 0.06 s as Java.

## How it fits together

```
.zyn → Lexer → Parser → Type checker ──→ Interpreter      (zyn run, zyn repl: quick, no build step)
                              │
                              └──→ Compiler → .class files → .jar   (zyn build: fast, Java interop, plugins)
                                     │
                                     └── uses zyn-runtime.jar (the standard library, Result, ...)
```

- The type checker records the type of every expression, which the compiler needs.
- The compiler writes JVM bytecode with **ASM**, the standard library for this (Kotlin's compiler uses it too).
- The interpreter stays: it powers `zyn repl` and quick runs, and it's the reference the compiler is tested
  against. Every existing test runs on **both** and must give the same output.

## How Zyn maps to the JVM

| Zyn | JVM |
|---|---|
| A file | A class with static methods (`geometry.zyn` → `GeometryKt`-style class) |
| `Int`, `Float`, `Bool`, `Char` | `long`, `double`, `boolean`, `char` (boxed when generic or nullable) |
| `String` | `java.lang.String` |
| `List`, `Map` | `java.util.List`, `java.util.Map`, so they work with Java code directly |
| `class`, `interface` | JVM classes and interfaces |
| `data` | A final class with `equals`, `hashCode`, `toString`, `copy` |
| `enum` with data | An abstract class with one subclass per variant |
| Lambdas | `invokedynamic`, like Java lambdas; captured `var`s are boxed |
| Generics | Erased to `Object`, like Java |
| `match` | `instanceof` checks and jumps |
| `try` | Check for `Err`, return it early |

## Java interop

- Java classes are imported like Zyn modules: `import org.bukkit.entity.Player`. A `.zyn` file with that
  path wins; otherwise it's looked up as a Java class.
- The type checker reads Java classes (methods, fields, constructors, superclasses) from the classpath.
- Nullability: Java values annotated `@Nullable` are nullable (`Player?`), `@NotNull` ones aren't.
  Paper's API is annotated this way. Unannotated values are treated as not null, but checked when they arrive.
- Numbers: Zyn's `Int` converts to Java's `int`/`short`/`byte` and `Float` to `float` automatically when calling
  Java, with an overflow check.
- Zyn classes can extend Java classes (`JavaPlugin`) and implement Java interfaces (`Listener`).
- Annotations: `@EventHandler fn onJoin(...)`.

## Minecraft plugins

```zyn
import org.bukkit.plugin.java.JavaPlugin
import org.bukkit.event.Listener
import org.bukkit.event.EventHandler
import org.bukkit.event.player.PlayerJoinEvent

@Plugin(name = "Hello", version = "1.0")
class HelloPlugin : JavaPlugin(), Listener {
    override fn onEnable() {
        server.pluginManager.registerEvents(this, this)
    }

    @EventHandler
    fn onJoin(event: PlayerJoinEvent) {
        event.player.sendMessage("Welcome, {event.player.name}!")
    }
}
```

`zyn build --plugin` produces a jar with `plugin.yml` generated from `@Plugin`, and the Zyn runtime included.
Target: Paper on Java 21.

## Milestones

| # | Milestone | Done when |
|---|---|---|
| C1 | Compiler skeleton | Numbers, `let`/`var`, `if`, loops, functions and `println` compile to a `.class` that `java` runs |
| C2 | Strings and collections | Interpolation, lists, maps, ranges, the standard library (`zyn-runtime.jar`) |
| C3 | Lambdas and closures | Lambdas, captured variables, pipes, higher-order functions |
| C4 | Data types | `data`, enums with data, `match`, null safety at runtime |
| C5 | Classes | Classes, interfaces, inheritance, extension functions, generics |
| C6 | Everything else | `Result`/`try`, modules, tests. **The whole test suite passes on both backends** |
| J1 | Java interop | Import and use Java classes; extend Java classes; annotations |
| J2 | Minecraft | `zyn build --plugin`, a working Paper plugin, tested on a real server |

## Decisions to confirm

1. Java classes use the same `import` as Zyn modules (no special syntax).
2. Zyn `List`/`Map` become `java.util` collections in compiled code.
3. Paper on Java 21 as the Minecraft target.
4. Plugin info comes from an `@Plugin(...)` annotation on the main class.
