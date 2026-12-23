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
   Command-line arguments: `fn main(args: List<String>)` gets them, and `args()` from `std.system` returns them
   anywhere (scripts too). `zyn run app.zyn a b c` passes what comes after the file; built programs
   (`java -jar app.jar a b c`, `./app a b c`) get theirs.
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
    every program can use (`lib/prelude.zyn`). A program may define its own `Result`.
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

- **Host language:** Kotlin (JVM), built with Gradle, at first. Zyn itself since it could compile itself (see
  "Compiling itself"); the Kotlin compiler is gone. *(decided)*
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
10. **M10: Polish.** REPL, nice error messages, VS Code syntax highlighting (`editors/vscode`). ✅
    Since then: a language server (`zyn lsp`) that runs the real parser and type checker on every change, for errors
    as you type, hover, go to definition, completion and an outline, in any editor that speaks LSP. Used by the
    VS Code extension and by an IntelliJ plugin (`editors/intellij/plugin`), which adds a file type, highlighting,
    comments and brace matching, and connects the server through IntelliJ's built-in LSP support (2025.2.1+;
    tested in headless IntelliJ 2025.2 and 2026.3, including the real server's errors reaching the editor).

---

# Part 2: Compilers

Zyn has two compilers, sharing the parser and type checker:

- **JVM**: `zyn build` makes a jar. It can use Java libraries (and so make Minecraft plugins).
- **Native**: `zyn build --native` makes an executable that needs no Java, through C and Zig.

They're built in lockstep: each milestone is done for both, and every program must print the same on the
interpreter, the JVM and native.

## The JVM compiler

Goal: `zyn build` turns Zyn code into real JVM `.class`/`.jar` files, about as fast as Kotlin, that can use
any Java library. Zyn stays a general-purpose language: nothing in it is specific to one kind of program.
(Minecraft plugins are one thing this makes possible; they'll be an example project, not a feature.)

Speed (`fib(27)` plus a 3-million-step loop): interpreter 1.37 s, JVM 0.08 s, native 0.01 s, Java 0.06 s.

### How it fits together

```
.zyn → Lexer → Parser → Type checker ──→ Interpreter      (zyn run, zyn repl: quick, no build step)
                              │
                              └──→ Compiler → Java source → javac → .jar   (zyn build: fast, uses Java libraries)
                                     │
                                     └── uses the Zyn runtime (zyn.runtime: printing, errors, the standard library)
```

- The type checker records the type of every expression, which the compiler needs.
- The compiler writes Java source, which the JDK's javac compiles (in the Java helper, `compiler/java/ZynJava.java`).
  The first compiler, in Kotlin, wrote bytecode with ASM; Zyn has no bytecode library, and javac checks what it gets.
- The runtime is written in plain Java (`runtime/jvm/`), so compiled programs need nothing else.
- The interpreter stays: it powers `zyn repl` and quick runs, and it's the reference the compiler is tested
  against: programs must print the same thing on both.

### How Zyn maps to the JVM

| Zyn | JVM |
|---|---|
| A file `geometry.zyn` | A class `GeometryZyn` with static methods and fields (`utils/text.zyn` → `utils/TextZyn`) |
| The prelude (`Result`, `toInt`, ...) | A class `ZynPrelude`, compiled into every program |
| Imports | Each imported file's `zyn$init()` runs its top-level code once, the first time it's imported (like the interpreter). Uses of another file's names are static calls and field reads on its class |
| `test` blocks | Static methods `test$0()`, `test$1()`, ...; `zyn test --jvm` runs them through `Zyn.runTests` |
| `Int`, `Float`, `Bool`, `Char` | `long`, `double`, `boolean`, `char` (boxed when generic or nullable) |
| `String` | `java.lang.String` |
| `List`, `Map` | `java.util.List`, `java.util.Map`, so they work with Java code directly *(decided)* |
| `class`, `interface` | JVM classes and interfaces with their own names (`Dog`, or `utils.Dog` in `utils/text.zyn`), with public fields. Classes without their own `toString()` get one printing `Dog(name=Rex, legs=4)`, like the interpreter |
| Overriding | Overrides use the JVM signature of the topmost declaration, so a generic interface method (`fn get(): T`) and its `Int` override dispatch correctly |
| Extension functions | Static methods taking the receiver first |
| `data`, enum variants | A `zyn.runtime.Record`: a shape (type name, variant name, field names) and the values. Like the interpreter, so printing, `==` and `copy` behave the same |
| Lambdas | A small class per lambda extending `zyn.runtime.Fn`; captured values are fields, captured `var`s are shared `Ref` cells |
| Generics | Erased to `Object`, like Java |
| `match` | `instanceof` checks and jumps |
| `try` | Check for `Err`, return it early |
| `fn main()` with loose code beside it | The same runtime error as the interpreter, when the program starts |

Bytecode targets **Java 17**, so it runs on Java 17 and newer.

### Java interop

- Java classes have an import of their own, `jimport` *(decided; it replaced sharing `import` with Zyn files, which
  hid which names were Java)*: `jimport java.util.{UUID, Random}`, `jimport org.example.Thing`. `import` is only
  for Zyn files, and says so when it's given a Java class. `as` renames a class (`jimport java.util.List as JList`);
  a class whose name Zyn already uses (`StringBuilder`, `List`, `Map`, ...) must be renamed, so a name always
  means one thing. `--classpath` adds jars and folders; the JDK's classes are always there.
- The type checker reads Java classes through reflection: constructors (`Random(42)`), static members
  (`Math.max(1, 2)`, `Integer.MAX_VALUE`), methods and public fields, including generic ones (`ArrayList<String>()`).
  Java types are named by their full name inside the checker and shown by their short one.
- Types: `int`/`long`/`short`/`byte` (and boxed) → `Int`, `double`/`float` → `Float`, `boolean` → `Bool`,
  `char` → `Char`, `String` → `String`, `Object` → `Any`, `java.util.List`/`Map` → `MutableList`/`MutableMap`
  (parameters accept read-only ones too), arrays → `List` (copied in and out), `void` → `Unit`.
- Numbers: Zyn's 64-bit `Int` passed to an `int`, `short` or `byte` is checked: too big is a runtime error.
  Overloads are chosen by how well the arguments fit (`println(long)` over `println(int)` for an `Int`).
- Getters read like properties, as in Kotlin: `event.player` calls `getPlayer()`, `player.isOp` calls `isOp()`.
  Setters too: `date.time = 0` calls `setTime(0)`. A call with parentheses always means a method, so `ex.shutdown()`
  isn't the value of `isShutdown()`.
- The JDK's results that are `null` for "nothing" (`Map.get`, `Queue.poll`, `readLine()`, `System.getenv`, ...) are
  nullable, from a list in the Java helper (compiler/java/ZynJava.java), since the JDK doesn't annotate them.
- Java enums' constants are patterns (`DayOfWeek.MONDAY ->`), and a `match` on one must name every constant or have `_`.
  Inside a class extending a Java class, `server` means `getServer()`.
- Nullability: results annotated `@Nullable` (any annotation with that name, also ones only kept in the class file,
  like JetBrains' annotations that Paper uses; those are read from the class files) are nullable. Other object results
  are treated as not null and checked when they arrive, except where null is allowed anyway (`let x: T? = map.get(k)`,
  or a result that isn't used). Parameters of object types accept null unless annotated `@NotNull`.
- Lambdas and function values can be passed where Java wants an interface with one abstract method
  (`Runnable`, `Comparator<T>`, `Consumer<T>`, ...): `Thread { println("hi") }`, `list.sort { a, b -> ... }`.
- Zyn classes can extend Java classes (calling their constructors) and implement Java interfaces. Overriding a
  Java method checks the parameters; when Java's signature differs from Zyn's (`int` vs `long`), the compiler adds a
  bridge method with Java's signature. A class must implement the abstract methods it inherits.
- Annotations, as a general JVM feature, on classes, methods, fns and properties:
  `@EventHandler fn onJoin(event: PlayerJoinEvent)`, `@Deprecated(since = "2")`. Values are constants: numbers,
  strings, booleans, Java enum constants and lists of them. An annotated method with Java-typed parameters gets a
  twin with the real parameter classes in its signature (Java tools look for those), which carries the annotations.
- Zyn classes are JVM classes with their own names, in their file's package (like Kotlin), not nested in the file's
  class: tools that load classes by name (`plugin.yml`, frameworks) can be given a plain name *(decided)*. A project's
  classes are all in the package `zynproject.<project>` (`-` → `_`), or `<group>.<project>` when build.zyn sets a
  group, so projects never mix with each other or with Zyn's own `zyn.runtime`. Single files have no package.
  A class can't be named like a file's class (`AppZyn`) or another class of its folder; the compiler says so.
- A file's top-level code runs once, in `zyn$init()`: when the program starts, when it's imported, or when Java
  first uses one of its classes (a server creating a plugin's class), so top-level values are always set up.
- A missing class on the classpath is an error that names the class, not a crash.
- `--classpath` entries can be `libs/*` (every jar in a folder) or `libs/**` (also in subfolders).
- Programs that use Java run through the JVM compiler, also with `zyn run`; the interpreter, the REPL and the
  native compiler can't use Java (they say so).

### Building

- `zyn build app.zyn` makes `app.jar`. By default the Zyn runtime is included, so `java -jar app.jar` just works.
- `--classpath lib1.jar:lib2.jar` compiles against Java libraries (they aren't copied into the jar).
- Files in a `resources/` folder next to the program are copied into the jar (config files, images, ...).

### Projects and dependencies

- A folder with a `build.zyn` is a project *(decided)*. The build file is Zyn code, like Gradle's Kotlin build
  files, read with Zyn's parser but **declarative**: `project { name, version, main }`,
  `repositories { mavenCentral(), mavenLocal(), maven(url) }`, `dependencies { implementation(...),
  compileOnly(...), testImplementation(...) }` with `"group:artifact:version"` or `files(...)`, and `let`s of
  plain values. It can't run code. Mistakes are errors with positions and suggestions, like in programs.
- Commands find the project from the current folder up. In a project, `zyn run`, `zyn test` (every source file's
  tests) and `zyn build` (`build/<name>-<version>.jar`) take no file; a file given inside a project uses its
  libraries (`zyn build src/tool.zyn` → `build/tool.jar`). Outside projects, single files work as before.
  Imports start from the main file's folder (`src/`). `zyn init` makes a project, `zyn deps` shows the tree.
- Maven dependencies are resolved with Maven's rules, by Zyn's own resolver (`compiler/src/maven.zyn`; the first
  compiler used Apache Maven Resolver): transitive dependencies, parent POMs, managed versions, BOMs, nearest-wins
  conflicts, scopes and snapshots work as in Maven. Kinds map to
  Maven scopes: implementation → compile, compileOnly → provided, testImplementation → test. Compiling uses
  compile + provided, running compile + runtime, tests everything; the jar bundles what running uses.
- Only build.zyn's repositories are used: repositories declared in POMs (and Central from Maven's super POM) are
  ignored, like Gradle. A missing POM is an error, not "no dependencies". Downloads go to `~/.zyn/maven`.
- `zyn.lock` lists every artifact with its scope, size, SHA-256 and path. While its key (a hash of build.zyn's
  repositories and dependencies) matches, nothing is resolved: runs start at once and work offline; missing jars
  are fetched by exact version (snapshots included) and checked against their SHA-256.
- `zyn build` makes a fat jar: program, runtime, resources, then the libraries' contents. Service files are
  merged, signatures and module-info dropped, the first copy of a duplicate wins (with a warning for classes).
  No relocation (shading) yet.
- The language server finds each file's project and uses its libraries; build.zyn is checked as a build file,
  with completion per block. Dependencies are resolved when the project's first file is checked (at once while
  zyn.lock is up to date), and again when build.zyn is saved.
- `zyn check` in a project, and the language server, check each source file on its own. Of the project's files that
  it imports, only the declarations are checked there (what's inside their functions is checked in their turn), so the
  work grows with the size of the project, not with how much its files import each other. Imported files are read once
  each. Code that runs while compiling (`comptime`) can call anything, so a program with some is checked whole.

## The native compiler

```
.zyn → Lexer → Parser → Type checker → C code → Zig (zig cc) → app / app.exe
```

- Zyn compiles to C, which **Zig's C compiler** turns into machine code. C is readable (the generated code
  can be inspected), and Zig gives the same behavior on every system and builds for other systems:
  `zyn build --native --target windows` makes a Windows `.exe` on Linux.
- Zig is found through `$ZYN_ZIG`, `zig` on the PATH, Zyn's own copy, or `python3 -m ziglang`. If there's none,
  **Zyn downloads it** once into `~/.zyn/zig/0.17.1` (`$ZYN_HOME` changes where): the Zig project's official
  builds as published on PyPI (the `ziglang` package), one zip per system, unpacked directly (no Python needed).
  Zyn pins the version and each file's SHA-256, so it only runs the exact files it was built with.
  `ZYN_NO_ZIG_DOWNLOAD=1` turns this off. Systems: Linux and macOS (x86-64 and ARM), Windows x86-64.
- The runtime is C (`runtime/`): strings, printing, Zyn's Int rules, errors with line numbers,
  Java-identical number formatting, collections, and the standard library (`zyn_std.c`, mirroring `Std.java`).
  Tests check that both runtimes have every built-in, with matching types.
- Programs run on a thread with a 512 MB stack, and count nested calls, so deep recursion works and endless
  recursion gives a Zyn error instead of a crash.
- Lists, maps, nullable and generic values are `ZynVal`s: a tag plus the value (like the JVM's boxed objects,
  but numbers don't need allocating). Maps keep insertion order with a hash index (one
  of up to 8 entries has none: looking through them is quicker).
- Strings are UTF-8 and indexed by character. `uppercase`/`lowercase` and `isLetter` handle ASCII and
  Latin-1 (é → É), not every alphabet yet.
- Lambdas are a C function plus a `ZynFn` holding what they captured; captured `var`s live in heap cells.
  Nested fns are stored the same way, in cells made before the block runs, so they can call each other.
- `data` values and enum variants are `ZynRecord`s (a `ZynShape` plus values), like on the JVM.
- Objects of classes are `ZynObject`s: a `ZynClass` plus their fields (the superclass's first). Every method
  name in the program gets a slot number, and each class has a table of which C function runs for each slot,
  so overriding works; `super.method()` calls the function directly. Methods take and return `ZynVal`s, which
  also makes generic classes simple. Extension functions are ordinary C functions taking the receiver first.
  `match` becomes pattern tests that `goto` the next branch when something doesn't match.
- A program's files (the prelude, imported files, the main file) become one C file; a big program's (over 1.5
  million characters of C) become several, which are compiled at the same time and kept until their C changes, so
  building again after a small change compiles just a part. Names of other files get a
  prefix (`zf_m2_distance`); each imported file has a `zyn_init_N()` that runs its code once. Line numbers
  in the C code carry the file's number (`ZYN_FILE_LINES`), so errors name the right file.
- `zyn test --native` builds an executable that runs the tests; errors in a test jump back to the test runner
  (setjmp/longjmp) instead of ending the program.
- Memory is managed by a **conservative mark-and-sweep garbage collector** (`zyn_gc.c`). It treats every
  word on the stack, in the program's globals (which the generated code registers) and inside objects as a
  possible pointer, so the C code needs no bookkeeping. Small objects live in 256 KB chunks of same-sized
  slots, big ones in regions of their own; a table from 256 KB segments to chunks makes "does this word point
  into the heap?" quick, including pointers into the middle of an object. Strings and number arrays aren't
  scanned. A collection happens after max(32 MB, the live heap) of new allocations, so the heap stays within
  about twice what's live. `ZYN_GC_STATS=1` prints what it did; `ZYN_GC_THRESHOLD=<bytes>` collects more often
  (the tests run every native program this way, to check that nothing in use is ever freed).
- Native programs can't use Java libraries.

### From interpreted to native while a program runs

`zyn run` interprets, so a program starts at once, but that's far slower than native code. So a program that's busy for a
second is compiled in the background (`NativeRun` in `main.zyn`, `interp/takeover.zyn`), and what comes out takes over.

Moving a running program's variables and calls from one to the other would need both to agree on every detail of them.
Instead, the interpreter writes down what the program gets from outside (what's read, typed, the time, random numbers, ...)
and what it does (prints, writes), in order. The native program runs from the start, gets those answers instead of asking
again, and skips what was done already. Zyn programs do the same thing given the same answers, so it ends up exactly where
the interpreter is, and it's so much faster that this takes no time. Then the interpreter stops, and it goes on.

- Every call is checked to be the one the interpreter made, by its name and arguments. If it isn't, the native program
  ends without having done anything, and the interpreter goes on.
- What only one program can have (tasks, connections, running programs, signals) can't be handed over: a program that starts
  one stays interpreted. A program that was compiled in an earlier run starts natively, whatever it does.
- `runtime/zyn_takeover.c` has both sides. A program built for this includes `zyn_takeover.h`, where the built-ins that ask
  for or do something check for an answer first; other native programs don't have any of it.
- `ZYN_SWITCH_AT=N` hands a program over before the Nth thing it does, so tests can switch anywhere.

### Scripts

A program can run Zyn code with only the access it gives (`std.script`). Such a script is always checked and interpreted,
since only the interpreter can count its steps, watch its memory and say no to a built-in. So a compiled program that
imports `std.script` has the checker and the interpreter in it (`compiler/src/engine.zyn`): compiled as a program of its
own, with other names for all it declares, once for each target, and kept in `~/.zyn`.

- `lib/std/script.zyn` is Zyn code that runs on both sides. Only null, Bools, numbers, text, lists, maps and functions of
  those go from one to the other, copied; each side turns them into values of its own types. The compiler gives it the
  types at each call, as it does for `decodeJson<User>`.
- `interp/guard.zyn` decides about every built-in by its name, and refuses the ones it doesn't know. The tests check that
  each one in `lib/signatures.txt` is named there.
- A limit can't be caught: once a script is stopped, `runCatching`, `defer` and the program's functions in between all end.
- Something that does much in one step (`"x".repeat(n)`, a list from a range, sorting long texts) is checked before it's
  done. The lexer, the parser and the checker look at the limits as they go too (`limits.zyn`): a few lines can have types
  that double at each step.
- File access is checked with a path's real place, after links. A script's imports, samples and `comptime` code follow the
  same rules as the script when it runs.
- All of a program's scripts take turns, as interpreted tasks do, and their steps are counted for the time limit only while
  they run.

### Compiling itself

`compiler/` is Zyn written in Zyn: lexer, parser, type checker, interpreter, C and JVM generators, the language
server, the formatter, projects and Maven. It was written step by step beside the first compiler (in Kotlin), and
each step had to give the same tokens, syntax trees, type errors and warnings, and byte-for-byte the same C, for
every Zyn file in the repository, every docs example and every program in the tests. The Kotlin compiler built it
(stage 1); the C it then made of itself (stage 2) had to be what the Kotlin compiler made, and the compiler built
from that C had to make the same C again (stage 3). Then the Kotlin compiler was removed.

`compiler/bootstrap/zyn.c` is that C, committed, so `zyn` is built with only Zig (`compiler/bootstrap/build.sh`,
which also checks stage 3; `--update` writes it again after the source changes). With the C runtime, the Java
runtime and the Java helper inside it (`gen/runtime.zyn`, `gen/jvmruntime.zyn`, `check/javahelper.zyn`), it needs
no files of its own when it runs. Its errors that stop the work (syntax errors, mistakes in build.zyn) are panics
that `report.catchingErrors` catches with `runCatching`, so a command can go on with its other files.

### Testing the compilers

Every program in `tests/` runs with the interpreter, and with `--native` and `--jvm` also built natively and
compiled for the JVM (`tests/run.zyn`); all must print what its `.expected` file says and end with its exit code.
Compiled programs' error messages aren't compared: they know an error's line, not its column.

Two files may each declare a type of the same name: the checker gives each declared type a key, its name, or
for a later file's type of a name already taken, the name and the file's module (`Point@grid`, shown in errors as
`grid.Point`). Types are compared by key, the generators name C structs and JVM classes after it (`Box$grid`), and
`is` checks compare it at run time; printed values keep the plain name. The interpreter looks a type's name up
where it's written. A program's own `Result` hides the prelude's.

## Milestones (each for both compilers)

| # | Milestone | JVM | Native |
|---|---|---|---|
| 1 | Numbers, strings, variables, `if`, loops, functions | ✅ C1 | ✅ N1 |
| 2 | Lists, maps, ranges, `null`, the standard library without lambdas | ✅ C2 | ✅ N2 |
| 3 | Lambdas, closures, pipes, the rest of the standard library | ✅ C3 | ✅ N3 |
| 4 | `data`, enums with data, `match` | ✅ C4 | ✅ N4 |
| 5 | Classes, interfaces, inheritance, extension functions, generics | ✅ C5 | ✅ N5 |
| 6 | `Result`/`try`, modules, tests: **the whole test suite passes on all three** | ✅ C6 | ✅ N6 |
| 7 | Garbage collector | (the JVM has one) | ✅ N7 |
| 8 | Java interop: Java classes, annotations, `--classpath`, resources | ✅ J1 | (JVM only) |
| 9 | Example: a Minecraft plugin in Zyn, tested on a real server | ✅ J2 (Paper 1.21.11) | (JVM only) |
| 10 | `zyn build --native` without the user installing Zig (Zyn downloads it) | | ✅ N8 |
| 11 | The native compiler written in Zyn compiles itself, and `zyn build --native` uses it | | ✅ N9 |
