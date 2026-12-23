# Editors and tools

Zyn comes with a language server, `zyn lsp`, which gives editors what they need: errors as you type, the type of anything under the mouse, go to definition, completion and an outline of the file. The same type checker that runs your programs drives it, so the editor sees exactly the errors `zyn run` would.

## VS Code

The extension is in `editors/vscode` in the repository. It adds syntax highlighting and starts `zyn lsp`. To install it from the repository:

```bash
cd editors/vscode
npx @vscode/vsce package
code --install-extension zyn-*.vsix
```

The extension starts the `zyn` it finds on your `PATH`; the `zyn.path` setting can point it elsewhere. See `editors/vscode/README.md`.

| Setting | Default | What it does |
|---|---|---|
| `zyn.path` | `zyn` | The `zyn` command that runs the language server and the debugger |
| `zyn.classpath` | | Jars with Java classes your programs import, like `--classpath` (`libs/*`), relative to the workspace folder. In a [project](projects.md), they come on top of its dependencies |
| `zyn.inlayHints.types` | on | Types after names that don't spell theirs out (`let total: Int`) |
| `zyn.inlayHints.parameterNames` | on | Parameter names before arguments whose meaning isn't clear from the call |
| `zyn.organizeImportsOnSave` | off | Organize imports each time a `.zyn` file is saved: remove unused ones and sort them |
| `zyn.hotReloadOnSave` | on | While debugging, saving a `.zyn` file puts its new code into the running program: see [Hot reload](#hot-reload) |
| `zyn.referencesLens` | on | "N references" above functions, methods and types; click it to see them |

## IntelliJ IDEA

The plugin in `editors/intellij/plugin` uses IntelliJ's built-in LSP support (IntelliJ IDEA 2026.1.4 or newer, any edition, and the other JetBrains IDEs) and adds highlighting of its own. Build it (with a JDK 25) and install it from disk:

```bash
cd editors/intellij/plugin
./gradlew buildPlugin
```

Then *Settings → Plugins → ⚙ → Install Plugin from Disk…* and pick the zip in `build/distributions`. See `editors/intellij/README.md`.

### What IntelliJ shows

IntelliJ uses the language server for errors, completion (with auto-imports), quick documentation, parameter info, go to declaration, type declaration and implementation (with gutter icons for overrides), find usages, rename, quick fixes, intentions and refactorings (Alt+Enter), optimize imports, folding, inlay hints, semantic highlighting, the structure view, call and type hierarchies, highlighting of a name's uses, extend selection, "Go to Symbol", and Reformat Code for a file or a selection. The "N references" counts open IntelliJ's usages popup. Formatting as you type is off unless you turn it on in *Settings → Languages & Frameworks → Zyn*. *Settings → Tools → Actions on Save → Optimize imports* organizes imports on save. Running and debugging programs and tests is the plugin's own: ▶ next to `fn main` and each `test`, and Run on a `.zyn` file's context menu (debugging needs IntelliJ 2026.3 or newer; see [Debugging](#debugging)). A Zyn run configuration (*Run → Edit Configurations → + → Zyn*) runs any zyn command: pick `build`, `profile`, `deps`, `publish`, `task`, ... under *Command* and give its options, like `--native -o app`.

### Indentation

Both editors indent like Java and Kotlin: with 4 spaces that act like a tab. Tab puts in 4 spaces, Backspace in a line's indentation takes out 4, Enter inside `()`, `[]` or `{}` indents the new line (and puts the closing bracket on the line after it), and a closing bracket typed on a line of its own goes back to its opening line's indentation. It's typing help only, not formatting: nothing else in the file changes.

## Other editors

Any editor with LSP support can use Zyn: start `zyn lsp` for `.zyn` files. It talks JSON-RPC over stdin and stdout.

| Feature | What you get |
|---|---|
| Diagnostics | Errors and warnings while typing, also from files the open one imports, and in a project from its files that aren't open. Unfinished code doesn't hide the rest: every syntax error is shown, and the rest of the file is still checked. Unused names, code that's never reached and redundant `?.` and `??` are grayed out; uses of what's deprecated (marked `@Deprecated`, in Zyn or Java) are struck out, in completion too. In a project, public functions, methods and types that no file of the project uses are grayed out too, once the whole project is checked (not in a library, whose declarations are for other code; not `main`, overrides, operator functions or anything with an annotation a framework may call). Editors that ask for problems (pull diagnostics, `textDocument/diagnostic`) are given them when they ask, and told to ask again when another file's edit changes them |
| Hover | Types of variables and expressions, signatures of functions with their parameters' default values, where a name comes from (another module, a `std` module, built in, or a Java class), and what it's for: the `//` comment above a declaration, a built-in's description, and whether a Java method may return null. On an operator like `+` used with an `operator fn`, the function it calls (and go to definition goes there). On Java classes, methods, constructors and fields: the Javadoc and the parameters' real names, when the JDK's sources or the library's `-sources.jar` are there |
| Signature help | While typing a call: its parameters, the one you're on highlighted (also for named arguments), and the overloads |
| Go to definition | Also into other files, and into Java: on a Java class, method, constructor or field it opens the Java source, from the JDK's sources or a library's `-sources.jar` (downloaded from the project's repositories the first time). A class with no sources opens as its signatures |
| Go to type definition | From a value to the declaration of its type |
| Go to implementations | From an interface or open class to the classes that implement or extend it; from a method to its overrides; from a Java class or interface to the project's Zyn classes that extend or implement it |
| Rename | A name and every use of it in the project: other files, imports, named arguments (`User(age = 3)`, `copy(age = 4)`). It refuses keywords, built-ins and Java names, and a name the file already declares |
| Completion | Members after any expression (`users.first().`, `it.` in a lambda, `"text".`), with types and signatures; enum variants, a module's declarations and Java's static members after their name; Java getters as properties (`year` for `getYear()`); the names visible at the cursor (not other functions' locals); where a type goes (after `name:`, `):`, `is`, `as`, inside `List<…>`, in a union or a function type), types only: the built-in ones (`String`, `Int`, `List`, `Map`, ...), the file's and imported ones, type parameters first, and Java classes and other files' types with their import |
| Smarter completion | Named arguments inside a call (`User(name = …)`, `copy(age = …)`); after `import`, modules and folders, after `jimport`, Java packages and classes, and inside `{ }` what a module or package offers; keywords only where they fit: declarations at the top level and in class bodies, statements where one starts, `return` in functions, `break` and `continue` in loops, `else` after a `}`, `in` after `for x`, and only operators like `is`, `in` and `and` right after a value; snippets for `fn`, `class`, `test`, `for`, `if` and `while`, and live templates: `main`, `fori`, `iter`, `ifn`, `inn`, `soutv`, `todo`, `match`, `data`, `enum`, `interface` and `init`; ranking: names of the type wanted at the cursor first (an argument's parameter type, a declared variable's type), then locals and parameters, members of `this`, the file's declarations, imported ones and built-ins, keywords, and last what needs an import; functions with their parentheses, the cursor between them (also for auto-imported ones), and functions that take only a lambda with braces instead: `forEach { }`; docs for the selected item (the `//` comment above a declaration, a built-in's description, or a Java class's or member's Javadoc); in a class body, `override fn` and the methods the class could override (its Zyn and Java supertypes'), written out with their parameters |
| Postfix templates | After `value.`: `match`, which writes a `match` on the value with a branch for each case (an enum's variants with their fields, `true`/`false`, `null`); `if`, `else`, `while` and `not` on a `Bool`; `for` on a list, set, map, range or string, and `fori` on an `Int` or a list (`for i in 0..<items.size`); `try` on a `Result`; `par` and `arg`, which put the value in parentheses or in a call; `nn` and `null` (`if value != null { }`) on a nullable value; and `let`, `var`, `return` and `println` on anything |
| Auto-import | Completion offers names you haven't imported yet: Java classes (from the JDK and your libraries, the common packages first), and functions, types and values of your project's other files, including extension functions after a value of their type. Picking one adds the `import` (or `jimport`), into an existing `import x.{...}` line where it fits |
| Inspections | About 40 [inspections](#inspections), from parameters that are never used and `x == x` to `if` chains that could be a `match`. Each diagnostic carries its inspection's id; hints (simpler forms) are shown faintly |
| Quick fixes | Each hint's rewrite (`if c \{ true \} else \{ false \}` → `c`, `size == 0` → `isEmpty()`, `x = x + 1` → `x += 1`, an `if` chain → `match`, ...), and on every warning and hint, "Suppress for this function" and "Suppress in this file". On an unknown name: "Import `UUID` from java.util" (each possible import, when there are several). "Change to `count`" where Zyn suggests a name. `var` that never changes → `let`. An unused name → `_name`, or `_` for loop and pattern variables. A missing `override` → added. `.` on a nullable value → `?.`. A `match` missing cases → the missing branches. A class missing an interface's (or a Java class's) methods → their declarations, to fill in. A call to a function or class that doesn't exist → "Create function `combine`" or "Create class `Point`", with parameters named and typed from the arguments. A redundant `?.` → `.`; a redundant `??` → removed; code that's never reached → removed. On a type mismatch: convert with `toString()`, `toInt()` or `toFloat()`, `?? 0` for a nullable value, change the variable's type or the function's return type to what's given, or add a missing return type. Assigning to a `let` → `var`. A missing argument → added (`p = 0`). Overriding a class that isn't open → make it (or the method) `open`; `override` with nothing to override → removed; a private name used from another file → made public; `()` on a property → removed |
| Intentions | At the cursor, from the light bulb (Alt+Enter in IntelliJ): add or remove a variable's type (`let n: Int = …`), add a function's return type, convert `"a" + x + "b"` to string interpolation, invert an `if` (negating the condition and swapping the branches), replace an `if`/`else if` chain on one value with a `match` and back, override a method of a supertype from inside a class, flip `==`, `<`, `&&`, `+` and `*` operands, De Morgan's laws (`!(a || b)` ↔ `!a && !b`), number literals as hexadecimal, binary or decimal, merge nested `if`s and split `&&` into nested `if`s, an `if` that checks for null → `??`, an `if` alone in an `else` → `else if`, remove an `if` keeping its body, add `else`, `for` ↔ `forEach`, `it` ↔ a named lambda parameter, add or remove argument names, put arguments on separate lines or one line, make a declaration private, protected, public, open or final, convert a function to a block body or an expression body, and `let` → `var` |
| Refactorings | Select an expression: "Extract variable" (`let number = price * count` before the statement, with a name from what it calls or its type) or "Extract function" (a new function after the one it's in, taking what it uses as parameters). Select whole statements: "Extract function", which returns the one variable they declare that the code after them uses. "Inline variable" on a `let` (each use becomes its value, in parentheses where needed) and "Inline call" on a call of a function (one expression, or several statements when it's called as a statement). "Introduce constant" (`let TIMEOUT = 1500` at the top level, also for every place with the same value), "Introduce parameter" (a new parameter with the value as its default, so calls stay the same) and "Introduce property" (in a class) for a selected expression. On a class: "Extract interface" (its public methods, with `override` added). On a method: "Pull up" into the class or interface it extends, and "Push down" into the classes of the file that extend its class. On a parameter: move it left or right, or remove it if the function doesn't use it, with every call in the project changed to match. On a declaration nothing uses: delete it, with its imports in other files. In VS Code, "Change signature…" on a function's name asks for its new parameters (and return type), prefilled with the ones it has: reorder, rename or remove them, or add ones with a default value, and every call in the project is changed to match (by name where the order no longer fits). "Move to another file…" on a top-level declaration's name asks for the file to move it to (`util/shapes.zyn`, or the module `util.shapes`; made if it's missing): it goes there with its comment, that file imports what it uses, the files that imported it import it from its new place, and the old file imports it if it still uses it. Each is only offered where it keeps the program doing the same thing: not to extract code that changes a `var` of the function or `return`s from it, not to inline a value that reads a `var`. Edits to other files are shown for a look before they're made in editors that can (VS Code's refactor preview). After editing a declaration's name, a quick fix on it (or on a use that's now unknown) renames its uses to match |
| Renaming files | Renaming or moving a `.zyn` file or a folder in an editor that tells the server first (VS Code does) changes the imports of it, and the moved files' own imports, to match |
| Source actions | "Import all missing names" (those with one possible import) and "Organize imports" (remove unused, sort, put a package's classes on one line) |
| Organize imports on save | Off unless you turn it on: the `organizeImportsOnSave` setting (`zyn.organizeImportsOnSave` in VS Code). Note that it also removes an import you've added but not used yet. Adding an import never needs it: completion and quick fixes already put the new import in order, on its package's line if there is one |
| References | "3 references" above functions, methods and types, counting uses in the whole project (an `import` of the name counts too); click it to see them. The counts are worked out in the background, so typing isn't slowed down: after an edit, the last counts stay until the new ones are ready. Above interfaces, open classes and the methods they let you override, "2 implementations" counts the classes and overrides; click it to see them. Setting `referencesLens` turns both off |
| Multi-root workspaces | Each folder of the workspace is its own project: workspace symbols look through all of them, and folders added or removed while the editor is open are followed |
| Find references | Every use of a name in the whole project, including files that aren't open. On a Java class, its uses as a type, constructor calls and its `jimport` (alias included) |
| Highlight | The other uses of the name under the cursor, in the same file. On a function's `fn` or a `return`, the function's exit points: its `fn` and each of its `return`s. On `for`, `while`, `break` or `continue`, the loop and each `break` and `continue` of it |
| Document symbols | An outline of the file, nested: types with their properties and methods, enums with their variants, data types with their fields, functions and tests with the functions and types declared inside them; with signatures, and deprecated ones struck out |
| Project symbols | "Go to symbol in workspace": every declaration of the project, by name (letters in order: `hlpr` finds `helper`) |
| Call hierarchy | Who calls a function (grouped by the function they're in), and what it calls |
| Type hierarchy | The classes and interfaces a class extends or implements, and the ones that extend or implement it, across the project. Java classes and interfaces are in it too, with their own supertypes, opening at their sources |
| Document links | The module of an `import` line links to its file |
| Linked editing | Renaming a local variable or parameter as you type edits its other uses in the function too. In VS Code it's off unless `"editor.linkedEditing": true` |
| Inlay hints | Inferred types after `let x`, lambda parameters and loop variables (not where the value makes them obvious), `it: Int ->` in a lambda that uses `it`, the return type of a function with an expression body (`fn half(n: Int) = n / 2`), the type after each line of a call chain that goes on on the next line, and parameter names before literal arguments: `greet("Ada", times: 3)`. Settings `inlayHints.types` and `inlayHints.parameterNames` turn them off |
| Semantic highlighting | Colors from the type checker: functions, methods, parameters, local variables, properties, classes, data types, interfaces, enums and their cases, type parameters, modules; built-ins marked as such, `let` values as read-only, `var` ones as mutable (VS Code underlines them, as IntelliJ does for Kotlin), and deprecated ones as deprecated. Soft keywords (`operator`, `vararg`, `as`, `get`, `init`) are colored as keywords where they act as one, and stay plain names elsewhere. After an edit, only what changed is sent, and editors can ask for just the lines on screen |
| Run and Run test | In VS Code, "▶ Run" above `fn main` (or a script's first line) and "▶ Run test" above each `test` block, run in a terminal, with "Debug" next to them (see [Debugging](#debugging)). VS Code's Testing view lists every file's tests: run or debug one, a file's, or all of them there, and see which passed, with a failure's message at its line; in IntelliJ, ▶ in the gutter next to them, with a Zyn run configuration, and Debug next to Run in IntelliJ 2026.3 and newer |
| Formatting | "Format document" in `zyn fmt`'s style (see [Formatting](command-line.md#formatting)), or only the selected lines. In VS Code, `"editor.formatOnSave": true` formats on every save |
| Formatting as you type | Off unless you turn it on (`"editor.formatOnType": true` in VS Code, a checkbox in IntelliJ's Zyn settings): after `}`, the block it closes is formatted, and after Enter, the line it ended. A file with a syntax error is left as it is |
| Folding, expand selection | Fold blocks, multi-line argument lists and strings, comment runs and imports; expand the selection from a word through the brackets around it, its line and its blocks |

### How checking works

- **When you pause.** An edit doesn't start a check right away. The server waits until the editor has been quiet for a quarter of a second, then checks the files the edit affects: the edited one, and the open files that import it. If you start typing again (or the editor asks for something, like completion) while a check runs, the check stops and starts over at the next pause, so the server never makes you wait for a check of text that's already out of date.
- **Requests use the newest text.** Hover, completion, go to definition and the like check the file first if it changed since its last check. Requests that look through the whole project (find references, rename, workspace symbols, call and type hierarchies, change signature, the reference counts) first check every open file that's waiting. They can take a while in a big project, so the editor can cancel them when it no longer needs the answer.
- **Files that aren't open.** In a [project](projects.md), once the open files are checked, the server checks the project's other files too, so their errors show in the Problems view (VS Code) or the Problems tool window (IntelliJ) without opening them. Editors that show progress show "Checking *project*" while it runs. Each file is checked once, and again only when it or a file it imports changes, so after the first time this takes moments. Outside projects, only the open files and the files they import are checked.
- **What's read again.** Imported files are parsed once and kept while their text stays the same, and so are the `std` modules. Editors send only the part of a file that changed, and say when files change outside the editor (a `git checkout`, another program), so the files importing them are checked again.

`ZYN_LSP_QUIET_MS` sets how long the server waits for the editor to be quiet, in milliseconds (250 unless set).

## Debugging

`zyn dap` is a debugger for editors that speak the Debug Adapter Protocol, like VS Code. It runs the program in Zyn's interpreter, so it needs nothing else installed; programs that use Java classes run on the JVM instead (see below). You can:

- stop at breakpoints, also with a condition (`total > 100`), a hit count (`5` or `>= 5` stops from the fifth time on, `% 3` every third time), or as a logpoint that prints a message instead (`sum is {sum}`, with Zyn's string templates)
- stop when a function is called: a function breakpoint with its name (`square`, or a method's: `area` or `Box.area`), also with a condition or a hit count
- step over, into and out of functions, and pause a program that's running (in a loop that never ends, say)
- see the call stack, each frame's local variables and the module's top-level values, and look inside lists, maps, data values and objects
- see each task the program started (`spawn` in [std.concurrent](concurrent.md)) as a thread of its own, with its own call stack, and step in it
- evaluate Zyn in the debug console, and hover over a name to see its value. The console can also change a variable: `count = 0`; so can "Set Value" on a variable, a list's item or an object's field, which takes any Zyn expression
- stop when an error is about to end the program (on by default), or when `runCatching` is about to catch one
- go back in time: step back, and run backwards to the last breakpoint (see [Going back in time](#going-back-in-time))
- change the code while the program runs: save a file, and it goes on with the new code (see [Hot reload](#hot-reload))
- restart the program (VS Code's ⟳), keeping the breakpoints
- debug a file's tests, or one test
- attach to a JVM that's already running, such as a server with a Zyn plugin

In VS Code, "Debug" next to "▶ Run" (and "Debug test" next to "▶ Run test") starts it; so does F5 in a `.zyn` file. A `launch.json` configuration can say more:

```json
{
    "type": "zyn",
    "request": "launch",
    "name": "Debug the server",
    "program": "${workspaceFolder}/server.zyn",
    "args": ["--port", "8080"],
    "stopOnEntry": false
}
```

`program` can also be a project's folder, to debug its main file. `"test": true` runs the file's tests, and `"testName"` only the one with that name. `cwd` is the folder the program runs in (the workspace folder if not given).

While debugging, the program's output goes to the debug console, and its input reads as already ended.

### Hot reload

While a program is being debugged, saving a `.zyn` file puts its new code into the program, which goes on running. Nothing starts again: a server keeps its connections, a game its players, and every variable and object what it holds. The next call of a function runs what you just wrote.

```zyn
fn greeting(name: String): String = "Hello, {name}!"
```

Change `"Hello` to `"Welcome` here, save, and the program says `Welcome` from the next call on. The debug console says what was reloaded:

```text
Reloaded: greeting()
```

VS Code reloads when you save, unless the `zyn.hotReloadOnSave` setting is off, and the ⚡ button in the debug toolbar (*Zyn: Reload the changed code*) saves everything and reloads. IntelliJ reloads when it saves files, which it also does by itself, unless you turn that off in *Settings → Languages & Frameworks → Zyn*. *Reload Changed Zyn Code*, in the debugger's toolbar and under *Run → Debugging Actions*, does it on request. Code with errors stays out, and the program goes on with what it had.

What can change:

- what functions, methods, lambdas and tests do. Objects that are already there get their methods' new code, and lambdas made earlier run theirs
- new functions, methods, types, enum cases, variables, imports and files
- top-level `let`s whose value is plain, like `let LIMIT = 10 * SIZE`: they're worked out again. Other variables keep the value they have, and the console says so
- the program while it's paused: a function that's running finishes with its old code, and its next call runs the new one. That goes for `main()` too, so a change to its own loop takes a restart, but not one in the functions it calls

Some changes don't fit a running program: other properties for a class or fields for a data type that's in use, a variable with another type, or another parameter for a function that running code goes on calling. Then nothing changes, and the editor says why and offers to restart:

```text
Not reloaded: Player has other properties now, or extends something else. Restart the program to run its new code
```

All of this works the same way on the JVM, also when attached to a program that was already running, like a server with a Zyn plugin (`program` has to be in the configuration, and the files have to be what the jar was built from when you attach). There, a function can also get other parameters while old code still runs: that code goes on calling the old one.

### Going back in time

The debugger keeps the program's past: at each line it runs, the call stack and the variables of the innermost frames, as they were then. So when the program stops, you can go back to see how it got there. In VS Code, "Step Back" goes back a line (over the calls it made, like "Step Over" the other way), and "Reverse" runs backwards to the last line with a breakpoint. The call stack and the variables show what they were at that point, and the debugger says how many steps back it is.

From the past, the usual steps and "Continue" go forward again, through what was recorded, to the present. Past the present, the program runs on as usual. A bug found five lines too late, then, is a few steps back, not a restart away.

The past is what was recorded, not the program itself, so it has limits:

- it can be looked at, not changed: "Set Value" and the debug console's code only work in the present. The console still shows a variable's value from its name
- breakpoints' conditions and hit counts aren't worked out going backwards: any line with a breakpoint stops it
- a value shows as it was made, without calling its own `toString()`
- the last 10,000 to 20,000 lines are kept, with the variables of the 10 innermost frames, values to 3 levels inside and 50 items in each

Keeping the past slows debugging a little. To turn it off for a launch, add `"timeTravel": false` to its configuration. The JVM's debugger doesn't keep the past.

### On the JVM

A program that uses Java classes (with `jimport`, or a project with Maven dependencies) is debugged on the JVM, the way `zyn run` runs it; `"jvm": true` does that for any program. Everything above works there too, with Java objects shown by their `toString()`. "Set Value" changes a variable or a Zyn object's `var` field (not a list's item). The debug console understands less than in the interpreter: names, fields, Java getters and methods without arguments (`queue.size()`), indexing, arithmetic, comparisons, `&&`, `||`, `!` and `name = value`. Conditions and logpoints use the same. After a pause (rather than a breakpoint or a step), Java methods can't be called, so step once to see a Java object's `toString()`.

To debug a program that's already running, start its JVM with a debug port:

```
java -agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=5005 -jar server.jar
```

Then attach to it, with `program` set to the project (or file) the jar was built from:

```json
{
    "type": "zyn",
    "request": "attach",
    "name": "Attach to the server",
    "program": "${workspaceFolder}",
    "hostName": "localhost",
    "port": 5005
}
```

Breakpoints in the project's files work as soon as their classes load. Stopping the debugger detaches and leaves the JVM running.

In IntelliJ IDEA 2026.3 and newer, the plugin debugs through IntelliJ's own debugger: click in the gutter of a `.zyn` file to add a breakpoint, then Debug (the bug icon) on a Zyn run configuration whose command is `run` or `test`, or Debug from the ▶ next to `fn main` or a `test`. Breakpoints can have conditions, hit counts and log messages; function breakpoints are under *Run → View Breakpoints → + → Zyn Function Breakpoints*. The program stops when an error is about to end it. Stepping, the call stack, variables, evaluating, the threads and Set Value work as above; going back in time is VS Code's for now. Saving files puts their new code into the program ([Hot reload](#hot-reload)). Older IntelliJ versions run Zyn programs but don't debug them.

Other editors start `zyn dap` and talk to it over stdin and stdout; the launch and attach arguments are the ones above. For hot reload, they send it a request of its own, `hotReload`, without arguments. The answer has `reloaded` (true or false), `broken` (true if the code has errors), `changed` (the names of what changed) and `message` (what to tell the user, or empty).

## Projects

In a [project](projects.md), the language server uses the project's libraries, so classes from Maven dependencies type-check and complete as you type. It checks `build.zyn` too, with completion for what each block can have. When `build.zyn` is saved, the project is read again; new libraries download in the background, and then open files are checked again. The same happens when the project's `.java` files change, so their classes are compiled again and the Zyn code using them sees the change. A `java { version }` newer than the Java Zyn uses is underlined, since building would stop.

## Warnings

Besides errors, the checker warns about things that are probably mistakes. Warnings don't stop a program:

```zyn warning
fn total(prices: List<Int>): Int {
    var sum = 0
    let unused = "never read"
    for p in prices { sum += p }
    return sum
}

println(total([1, 2, 3]))
```

Unused variables, `var`s that never change (use `let`), and unused loop variables and pattern names (use `_`) are reported. Names starting with `_` are never warned about.

The checker also points out code that can't do anything:

```zyn warning
fn label(name: String): String {
    let shown = name ?? "nobody"
    if name == null { return "?" }
    return shown.uppercase()
    println("done")
}

println(label("Ada"))
```

`name` is a `String`, which is never null, so `?? "nobody"` never runs and `name == null` is always false; `?.` on a value that's never null is reported the same way. Statements after a `return`, `break`, `continue` or a call to a function that never returns (like `panic`) are never reached, and neither is a `match` case once the ones above it cover everything. Using something marked `@Deprecated`, in Zyn or in Java, is reported too. Values that come from Java are left out of the null warnings: a Java method can return null whatever its type says.

## Inspections

Warnings are part of a bigger set of *inspections*: checks for code that works, but is probably a mistake or could be simpler. Each has an id. Some are warnings; the rest are *hints*, for code with a simpler form, which editors show faintly (VS Code: dots under the code) with a quick fix to rewrite it:

```zyn check
fn isAdult(age: Int): Bool {
    if age >= 18 {
        return true
    }
    return false
}

fn describe(items: List<String>): String {
    if items.size == 0 {
        return "nothing"
    }
    return "first: " + items.first()
}

println(isAdult(20))
println(describe(["a"]))
```

Here the editor offers `return age >= 18`, `items.isEmpty()` and `"first: {items.first()}"`. `zyn check` lists hints too; `zyn run`, `zyn build` and `zyn test` show only warnings, and [strict mode](projects.md#strict-mode) makes warnings errors, not hints.

| Inspection | Level | What it finds |
|---|---|---|
| `unused-variable` | warning | A variable, loop variable or pattern name that's never used |
| `unused-private` | warning | A private function, property or value that's never used |
| `unused-public` | hint | A public function, method or type that no file of the project uses (shown in editors once the whole project is checked; not in libraries) |
| `unused-parameter` | warning | A function parameter that's never used |
| `unused-lambda-parameter` | hint | A lambda parameter that's never used: it can be named _ |
| `unused-import` | warning | An import whose names aren't used |
| `unused-expression` | warning | An expression whose value is thrown away, like `a + b` on its own line |
| `assigned-never-read` | warning | A variable that's assigned but whose value is never read |
| `unreachable-code` | warning | Code after return, break, continue or panic, which never runs, and match cases that can't be reached |
| `var-could-be-let` | warning | A var that never changes |
| `redundant-cast` | warning | `as` to the type the value already has |
| `redundant-elvis` | warning | `??` after a value that can't be null |
| `redundant-safe-call` | warning | `?.` on a value that can't be null |
| `null-check-always` | warning | A null check whose answer is always the same |
| `identical-branches` | warning | An if or match whose branches all do the same thing |
| `constant-condition` | warning | A condition that's always true or always false |
| `empty-range` | warning | A range like 5..1 that has no numbers in it |
| `self-assignment` | warning | `x = x`, which does nothing |
| `self-comparison` | warning | `x == x` and the like, which always give the same answer |
| `duplicate-condition` | warning | A condition already checked by an earlier branch, or written twice |
| `slow-regex` | warning | A regex that can take very long on some texts |
| `deprecated` | warning | A use of something marked `@Deprecated` (see [Deprecating](functions.md#deprecating)) |
| `unnecessary-local` | hint | A value that's only returned right after it's made |
| `redundant-return` | hint | `return` at the end of a function that returns nothing |
| `redundant-else` | hint | `else` after an if branch that always leaves |
| `redundant-parentheses` | hint | Parentheses that change nothing |
| `redundant-string-template` | hint | "{s}" for a string s |
| `redundant-to-string` | hint | toString() on a string, or inside a string template |
| `redundant-unit-return-type` | hint | `: Unit` on a function, which is what no return type means |
| `empty-block` | hint | An if, else or loop with nothing in it |
| `if-to-boolean` | hint | `if c { true } else { false }`, which is just c |
| `boolean-simplification` | hint | `x == true`, `!(a == b)` and other Bool expressions with a simpler form |
| `if-chain-to-match` | hint | An if/else if chain comparing one value with constants |
| `if-null-to-elvis` | hint | `if x != null { x } else { y }`, which is x ?? y |
| `size-zero-to-isEmpty` | hint | `size == 0` and `length == 0`, which are isEmpty() |
| `negated-isEmpty` | hint | `!x.isEmpty()`, which is x.isNotEmpty() |
| `filter-first` | hint | `filter { }.first()` and the like, which is one call: first { } |
| `assign-to-compound` | hint | `x = x + 1`, which is x += 1 |
| `range-check` | hint | `x >= a && x <= b`, which is x in a..b |
| `block-to-expression-body` | hint | A function body that's only `return value`: fn f() = value |
| `string-concatenation` | hint | `"a" + x + "b"`, which reads better as a template |
| `shadowed-name` | hint | A local name that hides another one of the same function |
| `naming-convention` | hint | Names that don't follow Zyn's conventions (UpperCamelCase types, lowerCamelCase functions and values) |
| `unknown-inspection` | warning | @Suppress or build.zyn naming an inspection that doesn't exist |

### Turning them off

`@Suppress` with inspection ids turns them off for a function, class or property, and `@file:Suppress` at the top of a file for all of it. Editors offer both as quick fixes on each warning and hint:

```zyn check
@file:Suppress("string-concatenation")

@Suppress("unused-parameter")
fn handle(event: String, time: Int) {
    println("got " + event)
}

handle("click", 0)
```

In a project, the `inspections` block of `build.zyn` sets the level of any inspection for every file: `off`, `hint`, `warning` or `error` (see [inspections](projects.md#inspections)). Editors and `zyn check` use the same levels.
