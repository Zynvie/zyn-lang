# Command line

Everything the `zyn` command does. `zyn --help` prints a summary.

## Commands

| Command | What it does |
|---|---|
| `zyn run app.zyn [args...]` | Checks and runs a program. What comes after the file goes to the program |
| `zyn app.zyn [args...]` | The same as `zyn run` |
| `zyn test app.zyn` | Runs the program's `test` blocks |
| `zyn profile app.zyn` | Runs the program, and shows [which functions took the time](testing.md#finding-slow-code) |
| `zyn bench app.zyn` | Times the program's [`bench` blocks](testing.md#benchmarks) |
| `zyn build app.zyn` | Compiles the program to `app.jar` |
| `zyn build --native app.zyn` | Compiles the program to an executable that needs no Java |
| `zyn init [name]` | Makes a [project](projects.md): a `build.zyn` and `src/main.zyn` |
| `zyn init --from <template> [name]` | Makes a project from a [template](projects.md#starting-from-a-template): one of Zyn's (`server`, `cli`, `library`, `paper-plugin`), a folder or a git repository's URL |
| `zyn check [app.zyn]` | Checks a program for errors and warnings without running it; in a project without a file, all its files |
| `zyn explain [CODE]` | Says more about an [error code](error-codes.md), like `zyn explain Z0201`; without a code, lists them |
| `zyn doc` | In a project: writes its [API pages](projects.md#api-pages) to `build/doc` |
| `zyn deps` | In a project: resolves its dependencies and shows them as a tree |
| `zyn publish [--local]` | In a project: uploads its library to the repositories of its [publishing block](projects.md#publishing-a-library) |
| `zyn clean` | In a project: deletes its `build/` folder |
| `zyn prepare [--again]` | In a project: makes the files of its [prepare block](projects.md#preparing-files) (with `--again`, even if they're there) |
| `zyn task NAME` | In a project: runs one of its [tasks](projects.md#tasks) |
| `zyn tasks` | In a project: lists its tasks |
| `zyn project [FOLDER]` | Shows the project as its `build.zyn` describes it: name, version, main file, modules, repositories (credentials hidden) and dependencies |
| `zyn fmt [files...]` | Formats `.zyn` files in Zyn's style (see [Formatting](#formatting)) |
| `zyn repl` | Type Zyn and see results at once |
| `zyn lsp` | Runs the language server, for editors (over stdin and stdout) |
| `zyn dap` | Runs the [debugger](editors.md#debugging), for editors (over stdin and stdout) |
| `zyn -C FOLDER ...` | Runs the rest of the command, and the program it starts, as if started in `FOLDER` |
| `zyn --version` | Shows Zyn's version |
| `zyn upgrade [version]` | Replaces `zyn` with the newest [release](https://github.com/Zynvie/zyn-lang/releases), or the version given (`0.2.0`) |

## Running programs

```bash
zyn run app.zyn
zyn run --jvm app.zyn       # compile to JVM bytecode first, then run
zyn run --native app.zyn    # compile to a native executable first, then run
```

Options go before the file: everything after the file is the program's.

### Long programs

`zyn run` starts a program at once, by interpreting it. One that's still busy after a second is also compiled to a [native](native.md) program, in the background. When that's ready, it takes over: it goes on where the program was, many times faster. Nothing is printed twice, no file is written twice and no question is asked twice. Running the program again starts the native one right away, until one of its files changes.

A program that has started [tasks](concurrent.md), connections or other programs (with `startProcess`) by then stays with the interpreter to its end. It's compiled all the same, for the next time you run it.

The compiled programs are in `~/.zyn/run`, and are deleted after a month. `zyn run --interpret` leaves all of this out. So does a computer without [Zig](native.md#nothing-to-install): `zyn run` doesn't download it, but it's there once you've built any native program.

In a [project](projects.md), leave out the file: `zyn run`, `zyn test` and `zyn build` work on the project, from any folder inside it, with its dependencies. There, `zyn run a b` passes `a b` to the program, and `zyn run -- --verbose` passes arguments that look like options. In a project with [modules](projects.md#modules), `zyn build :app` works on the module `app`, and `zyn -C folder build` runs any command as if it had been started in `folder`.

| Option | For | What it does |
|---|---|---|
| `--jvm` | `run`, `test`, `bench`, `profile` | Compile to JVM bytecode and run that, instead of interpreting |
| `--interpret` | `run` | Interpret the program to its end: see [long programs](#long-programs) |
| `--full-trace` | `run`, `test`, `build` | Runtime errors show the calls inside the standard library too: see [stack traces](errors.md#stack-traces) |
| `--trace` | `run`, `test` | Shows every call of the program's functions as it happens, and what it gave. `--trace=total,Account` shows only those of `total` and of the type `Account`: see [seeing every call](errors.md#seeing-every-call) |
| `--strict` | `run`, `test`, `build`, `check` | Warnings are errors: stop with exit code 65 if there are any (see [strict mode](projects.md#strict-mode)) |
| `--unchecked` | `run`, `test`, `build` | Leave out the checks of [`where` conditions](functions.md#where-conditions) |
| `--only "name"` | `test`, `bench` | Run only the test (or bench) with this name (for tests in a project without a file: wherever it is) |
| `--coverage` | `test` | Show which lines the tests ran, and write them as LCOV: see [coverage](testing.md#coverage) |
| `--changed` | `test` | Run only the tests the uncommitted changes (as git sees them) affect: see [testing](testing.md#only-the-tests-a-change-affects) |
| `--affected-by <file>` | `test` | Run only the tests a change to this file affects. Give it more than once for several files |
| `--list` | `test` | With `--changed` or `--affected-by`: print the test files that would run, instead of running them |
| `--all` | `profile` | Show every function, also those that took almost no time: see [finding what's slow](testing.md#finding-slow-code) |
| `--time <seconds>` | `bench` | Time each bench for about this long (1 second by default) |
| `--update` | `test` | Write the [snapshots](testing.md#snapshots) of `assertSnapshot` that changed anew, instead of failing |
| `--seed <number>` | `test` | Make the same values for [property tests](testing.md#property-tests) as the run that showed this seed |
| `--tries <number>` | `test` | How many sets of values each [property test](testing.md#property-tests) tries (100 by default) |
| `--native` | `run`, `test`, `bench`, `profile`, `build` | Compile to a native executable (Zig is downloaded if needed, see [Native programs](native.md)) |
| `--classpath <jars>` | `run`, `test`, `build` | Java libraries to use, separated by `:` (`;` on Windows). `libs/*` means every jar in `libs`, `libs/**` also those in its subfolders |
| `-o <file>` | `build` | Where to write the jar or executable (by default next to the `.zyn` file) |
| `--no-runtime` | `build` | Leave Zyn's runtime out of the jar (for when something else provides it) |
| `--debug` | `build --native` | An executable for a C debugger like lldb or gdb, whose breakpoints and stack traces use your `.zyn` files and lines: see [Native programs](native.md) |
| `--target <system>` | `build --native` | Build for another system: `linux`, `windows`, `macos`, `linux-arm` or `macos-arm`. Several, separated by commas (or `all`), build an executable for each, named after it (`app-linux`, `app-windows.exe`) |
| `--offline` | `run`, `test`, `build`, `deps` | In a project (or a [script](#scripts) with libraries): don't download anything, use what's already there |
| `--update` | `deps` | Check the repositories for newer snapshots |
| `--outdated` | `deps` | Show the libraries that have newer versions |
| `--why <library>` | `deps` | Show how a library comes into the project, and which version is used |
| `--ref <ref>` | `init --from` | The tag, branch or commit of a git template |
| `-Pkey=value` | `init --from` | A template's placeholder, instead of being asked for it |
| `-Pkey=value` | `run`, `test`, `build`, `deps`, `publish`, `prepare`, `task`, `project` | In a project: sets a [property](projects.md#properties) |
| `--again` | `prepare` | Make the prepared files again, even if they're there |
| `-o <folder>` | `doc` | Where to write the API pages (by default `build/doc`) |

Programs that use [Java classes](java-interop.md) always run through the JVM compiler, also with a plain `zyn run`.

## Scripts

A single `.zyn` file can be a script: with a `#!` line at its top, and the file made executable (`chmod +x`), it runs as a command of its own. It can use Maven libraries without a project too, listed in the comments at its top:

```zyn ignore
#!/usr/bin/env zyn
// Prints a list as JSON
// dep: com.google.code.gson:gson:2.11.0

jimport com.google.gson.Gson

fn main() {
    println(Gson().toJson(listOf(1, 2, 3)))
}
```

```bash
./to-json.zyn
```

Each `// dep: group:name:version` line is a library, as `implementation(...)` would be in a [build file](projects.md#dependencies), with the libraries it needs. They come from Maven Central, and from the repositories of `// repo: https://...` lines. The first run downloads them; later runs use the versions it picked (its `zyn.lock` is kept in Zyn's own folder, `~/.zyn/scripts`). The lines only count in the comments before the first line of code, and only outside a project, where `build.zyn` lists the dependencies. Editors use the libraries too.

## Program arguments

The arguments come after the file. `fn main(args: List<String>)` gets them, and `args()` returns them anywhere in the program:

```zyn args="report.txt --verbose"
fn main(args: List<String>) {
    if args.isEmpty() {
        println("Usage: app <file> [--verbose]")
        return
    }
    let verbose = args.contains("--verbose")
    println("Reading {args[0]}, verbose: {verbose}")
}
```

```zyn args="1 2 3"
import std.system.{args}

// A script: args() works without main too
let numbers = args().map { it.toIntOrNull() ?? 0 }
println("The sum is {numbers.sum()}")
```

Built programs get theirs the usual way: `java -jar app.jar a b` and `./app a b`.

### Reading options

For more than an argument or two, `CommandLine` from `std.cli` reads flags, options with values and positional arguments, and makes the help text from them:

```zyn args="report.txt -v --format=csv"
import std.cli.{CommandLine}
import std.system.{args}

let cli = CommandLine("report", "Summarizes a log file.")
    .flag("verbose", short = "v", help = "Say more")
    .option("format", short = "f", help = "text or csv", default = "text")
    .argument("file", help = "The log to read")
let options = cli.parseOrExit(args())
println("Reading {options.argument("file")} as {options.option("format")}, verbose: {options.flag("verbose")}")
println(cli.help())
```

Options can be written `--format csv`, `--format=csv`, `-f csv` or `-fcsv`, and flags grouped, like `-vq`; after `--`, everything is a positional argument. A mistake, like an unknown option or a missing argument, makes `parseOrExit` say what's wrong and exit with code 2, and `-h` or `--help` shows the help and exits with 0. `parse` gives a `Result` instead, for a program that handles mistakes itself.

A program with several jobs, like `git commit` and `git push`, gives each a `CommandLine` of its own with `command`. The first positional argument picks one, and what comes after it is read with that one:

```zyn args="add milk --count 2"
import std.cli.{CommandLine}
import std.system.{args}

let cli = CommandLine("shop", "Keeps a shopping list.")
    .command(CommandLine("add", "Adds an item").argument("item").option("count", default = "1"))
    .command(CommandLine("list", "Shows the list"))
let parsed = cli.parseOrExit(args())
match parsed.command {
    "add" -> println("Adding {parsed.commandArgs().option("count")} x {parsed.commandArgs().argument("item")}")
    "list" -> println("The list is empty")
    _ -> println(cli.help())
}
```

### Options as a data type

`parseArgs<Options>(args())` reads the options straight into a data type, whose fields are the options: `fontSize` is `--font-size`, a `Bool` field is a flag (and `--no-color` turns off a field `color`, for one that's `true` by default), and a list can be given more than once. Values are read as the fields' types, so a number that isn't one is a mistake, said as `--port: expected an Int, found "abc"`. A field with a default can be left out, and so can one that can be `null`; the others must be given. A field's comment says what it's for in the help (or `@Help("...")`, for a field that shares its line), `@Short("v")` gives it a one-letter name, and `@Positional` reads it from the positional arguments instead, in order (a list takes all that are left):

```zyn args="access.log errors.log -v --top 5 --level warn"
import std.cli.{parseArgsOrExit}
import std.system.{args}

enum Level { debug, info, warn }

data Options(
    // The logs to read
    @Positional files: List<String>,
    // Say more
    @Short("v") verbose: Bool = false,
    @Help("How many lines to show") top: Int = 10,
    level: Level = Level.info,
    output: String? = null,
)

let options = parseArgsOrExit<Options>(args(), name = "logs", description = "Summarizes log files.")
println(options)
```

```
Options(files=[access.log, errors.log], verbose=true, top=5, level=warn, output=null)
```

`-h` or `--help` shows the help made from the fields, with the defaults that are plain values, and exits:

```
Usage: logs [options] <files>...

Summarizes log files.

Arguments:
  <files>  The logs to read

Options:
  -v, --verbose                  Say more
      --top <int>                How many lines to show (default: 10)
      --level <debug|info|warn>   (default: info)
      --output <text>
  -h, --help                     Shows this help
```

A field can also be a type that's [written as text](serialization.md#types-written-as-text), like a `Duration` (`--every 90s`) or a `Date` (`--since 2026-12-01`) of [std.time](time.md).

A field of an enum whose variants hold data is a subcommand, like `git commit`: each variant is a command (`ClearAll` is `clear-all`), its fields are that command's own options, and its comment is the command's help:

```zyn args="add 'buy milk' --priority 5"
import std.cli.{parseArgsOrExit}
import std.system.{args}

enum Action {
    // Adds an item
    Add(@Positional text: String, priority: Int = 3),
    // Takes an item off the list
    Remove(@Positional id: Int, force: Bool = false),
    // Shows the list
    List,
}

data Todo(file: String = "todo.txt", action: Action)

let todo = parseArgsOrExit<Todo>(args(), name = "todo")
match todo.action {
    Add(text, priority) -> println("Adding {text} at {priority}")
    Remove(id, _) -> println("Removing {id}")
    List -> println("Listing {todo.file}")
}
```

```
Adding buy milk at 5
```

Options before the command are the program's own (`todo --file work.txt list`), and the ones after it are the command's. `todo --help` lists the commands, and `todo add --help` shows what `add` takes.

`parseArgsOrExit` says what's wrong and exits with code 2 on a mistake, as `CommandLine.parseOrExit` does; `parseArgs` gives a `Result` instead. Settings that can also come from a config file or the environment are better read with [loadConfig](serialization.md#loading-settings), which reads flags too.

## Reading input

`readLine()` reads the next line that's typed (or piped in: `zyn run app.zyn < names.txt`), without its line
ending. Once the input has ended it gives `null`, so a loop can read until then:

```zyn input="Ada\nGrace\n"
import std.io.{readLine}

println("Who's there?")
var name = readLine()
while name != null {
    println("Hello, {name}!")
    name = readLine()
}
```

What was printed before is shown before the program waits, so a prompt with `print` (no line break) works too.
`readInput()` reads all the rest of the input at once, and `readInput(n)` exactly `n` bytes of it, for formats that
say how long the next part is (`"é".utf8Size()` is how many bytes a string takes). `inputReady()` is true when some input
has arrived (or the input has ended), so reading won't wait: a program can keep working and only read when there's
something to read.

## Exit codes

| Code | Meaning |
|---|---|
| 0 | Everything went well |
| 1 | `zyn test`: some tests failed; `zyn fmt --check`: some files aren't formatted; `zyn explain`: there's no such error code; or `main` ended with an `Err` (see [`try`](errors.md#passing-errors-on-with-try)) |
| 64 | The command was used wrongly |
| 65 | The program (or `build.zyn`) has errors, found before it ran (or warnings, in [strict mode](projects.md#strict-mode)) |
| 66 | A file or folder that was named isn't there |
| 69 | A project's dependencies couldn't be downloaded |
| 70 | The program stopped with an error while running (`panic`, a failed `assert`, an index out of bounds, ...) |
| 71 | A bug in Zyn itself |
| 73 | `zyn init`: there's already a project in that folder |

Programs see these too: a program that panics ends with 70, whether interpreted, a jar or native. A program chooses its own exit code with `exit(code)` from `std.system` (see [Files and programs](files.md#the-program-itself)).

## Where imports are found

`import utils.text` loads `utils/text.zyn` from the folder of the file you run, from whichever file the import is in. In a [project](projects.md), imports start from the folder of its main file (`src/`). `jimport java.util.UUID` imports a Java class. See [Modules](modules.md).

## Building

```bash
zyn build app.zyn                    # app.jar, run with: java -jar app.jar
zyn build -o dist/tool.jar app.zyn
zyn build --native app.zyn           # app (app.exe on Windows)
zyn build --native --target windows app.zyn
```

A `resources/` folder next to the program is copied into the jar as it is (configuration files, images, a plugin's `plugin.yml`). See [The JVM](jvm.md) and [Native programs](native.md).

## Formatting

`zyn fmt` rewrites `.zyn` files in Zyn's one style, like `gofmt` for Go: there's nothing to configure. It changes
only spaces, indentation and blank lines, never the code itself, its line breaks, its comments or what's inside
strings.

| Command | What it formats |
|---|---|
| `zyn fmt` | In a project: its source files and `build.zyn`. Elsewhere: the `.zyn` files in this folder and below |
| `zyn fmt app.zyn src/` | The files named, and the `.zyn` files in the folders named |
| `zyn fmt --check` | Nothing: lists the files that aren't formatted, with exit code 1 if there are any (for CI) |

The style:

- 4 spaces of indentation per level. Lines inside brackets are one level deeper than the line that opened them, and
  a line that continues the one before (after an operator, or starting with `.`, `?.`, `|>`, `??`, `&&` or `||`)
  one more.
- One space around operators, after commas and colons, inside `{ }` on one line, and between words. No space in
  `0..10`, `List<Int>`, `foo(x)`, `list[0]`, `a.b`, `-x`, `!x` or `import a.{B, C}`.
- At most two blank lines in a row, none right after `{` or before `}`, and a line break at the end of the file.
- Comments at the end of a line keep their distance from the code, so comments lined up stay lined up; so do the
  `->` of a `match`'s branches.

```zyn ignore
// before
fn sign(n:Int):String{
  if n>0 {return "positive"}
      return match n{
    0->"zero"
    _ ->"negative" }
}
for i in -1 ..1{println( sign(i) )}
```

```zyn
// after zyn fmt
fn sign(n: Int): String {
    if n > 0 { return "positive" }
    return match n {
        0 -> "zero"
        _ -> "negative" }
}
for i in -1..1 { println(sign(i)) }
```

Line breaks stay where they are: `zyn fmt` never joins or splits lines, so `"negative" }` keeps its `}`.

A file with a syntax error isn't formatted: `zyn fmt` names it and leaves it as it is (exit code 65).

Editors format with the same rules through the language server: see [Editors](editors.md).

## Environment variables

| Variable | What it does |
|---|---|
| `ZYN_ZIG` | The `zig` program to use for native builds |
| `ZYN_HOME` | Where Zyn keeps what it downloads: Zig, and projects' Maven libraries (by default `~/.zyn`) |
| `ZYN_NO_ZIG_DOWNLOAD=1` | Never download Zig; native builds need one installed |
| `ZYN_GC_STATS=1` | Native programs print what their garbage collector did |
| `ZYN_GC_THRESHOLD=<bytes>` | Native programs collect garbage after this many bytes (for testing) |
| `ZYN_BIG_PROGRAM=<characters>` | Native programs whose C is longer than this are compiled as several C files at the same time (1500000 by default) |
| `ZYN_RELEASES` | Where `zyn upgrade` looks for releases instead of GitHub: a mirror laid out the same way, or a folder as a `file:` URL |
| `ZYN_LSP_QUIET_MS` | How long the language server waits for the editor to be quiet before checking, in milliseconds (250 unless set) |
