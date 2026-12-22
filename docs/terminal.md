# Terminal

`std.terminal` colors and styles text for a terminal, asks questions, shows progress bars and spinners, finds out how big the terminal is, and moves the cursor.

## Colors and styles

`red`, `green`, `yellow`, `blue`, `magenta`, `cyan`, `white`, `black` and `gray` color text, and `bold`, `dim`, `italic` and `underline` style it. They wrap the text in the codes terminals understand, so the result is a String to print or build on. Styles inside styles work: the outer color comes back after an inner one ends.

```zyn
import std.terminal.{red, green, bold}

println(red("error") + ": " + bold("disk full"))
println(green("built, with " + red("1 warning") + " to look at"))
```

(This page's output isn't a terminal, so it shows the text without colors, as a file would get it.)

Colors only go into the text when the output goes to a terminal. Piped into a file or another program, the text stays plain, so logs and test output don't fill up with codes. The environment can decide too: `NO_COLOR` (set to anything) turns colors off, and `FORCE_COLOR` turns them on without a terminal. `setColors(true)` or `setColors(false)` decides for the program itself, as below, and `colorsOn()` says what was decided.

`styled` sets several at once, with a background, and any color as `Rgb(red, green, blue)`:

```zyn
import std.terminal.{Color, styled, stripStyles, visibleLength, setColors}

setColors(true)
let banner = styled(" ZYN ", color = Color.White, background = Color.Rgb(120, 60, 200), bold = true)
println(stripStyles(banner))
println(visibleLength(banner))
```

`stripStyles` takes the codes out again, and `visibleLength` counts only the characters that show, for lining up columns of colored text.

## Asking questions

`ask` writes a question and gives the answer typed. A `default` is shown in brackets and taken when nothing is typed, and a `check` gives what's wrong with an answer (or `null` when it's fine), so the question is asked again:

```zyn
import std.terminal.{ask, confirm, choose}

let name = ask("Project name", default = "hello")
let port = ask("Port", default = "8080", check = { a -> if a.toIntOrNull() == null { "a number, like 8080" } else { null } })
let size = choose("Size", ["small", "medium", "large"], default = 1)
if confirm("Create {name} on port {port}, {size}?", default = true) {
    println("Creating {name}")
}
```

`confirm` takes y, yes, n or no, in any case, and shows its default as `[Y/n]` or `[y/N]`. `choose` numbers its options from 1 and takes a number or an option's name; `show` says how an option is written, for options that aren't strings.

`askSecret` asks without showing what's typed, for a password or an API key, and gives a [Secret](serialization.md#secrets), so the answer prints as `***` until `reveal()` is called:

```zyn check
import std.terminal.{askSecret}

let token = askSecret("API token")
println("Got {token}")
```

Answers can be piped in, one a line, as a script or a test does. When the output isn't a terminal, each answer is written after its question, so what was asked can be read back. When the input ends before an answer, the default is taken, or, without one, the program stops with which question wasn't answered.

## Progress

A `ProgressBar` shows how far along some work is, and is drawn again in place as it goes:

```
Copying ██████████████████░░░░░░░░░░░░░░░░░░░░░░  45% 113/250 · 6s left
```

`advance()` counts one more step done (or `advance(5)`, five), `set(n)` says how many, and `done()` ends the bar. `withProgress` makes a bar for a block and ends it after the block, even when the block fails; tasks running at once can all advance the same bar:

```zyn
import std.terminal.{withProgress, forEachWithProgress}

let files = ["a.txt", "b.txt", "c.txt"]
let total = withProgress(files.size, "Measuring") { bar ->
    var sum = 0
    for f in files {
        sum += f.length
        bar.advance()
    }
    sum
}
println(total)
files.forEachWithProgress("Checking", { f -> assert(f.endsWith(".txt")) })
```

`withSpinner` is for work that can't tell how far along it is: a spinner turns next to the label while the block runs, then the line says ✓, or ✗ if the block failed. It gives what the block gives:

```zyn
import std.terminal.{withSpinner}

let answer = withSpinner("Thinking") { 6 * 7 }
println(answer)
```

When the output isn't a terminal (a file, a pipe, a CI log), nothing is drawn again and again: a progress bar writes one line when it's done, like `Copying: done (3/3)`, and a spinner writes its label once. The spinner and the bar share the line with the output, so they're best for work that doesn't print anything itself meanwhile.

## The terminal's size

`terminalSize()` gives the terminal's columns and rows, or `null` when the output doesn't go to a terminal. `terminalWidth()` gives just the columns, or 80 (or what you pass) when it can't tell. `isTerminal()` says whether the output goes to a terminal at all:

```zyn
import std.terminal.{isTerminal, terminalSize, terminalWidth}

println(isTerminal())
println(terminalSize())
println("-".repeat(terminalWidth(40)))
```

## The cursor and the screen

`clearLine()` clears the line the cursor is on and goes back to its start, so a line can be written again and again, as a progress bar is. `clearScreen()` clears the whole terminal, `moveCursor(column, row)` puts the cursor anywhere (counted from 1 at the top left), and `hideCursor()` and `showCursor()` hide it while something redraws:

```zyn
import std.terminal.{clearLine, hideCursor, showCursor}
import std.time.{sleep, milliseconds}

hideCursor()
for percent in (0..100).step(25) {
    clearLine()
    print("[" + "#".repeat(percent / 5) + " ".repeat(20 - percent / 5) + "] {percent}%")
    sleep(10.milliseconds)
}
println()
showCursor()
```

On Windows, native Zyn programs turn on the console's support for these codes when they start, so they work there too.
