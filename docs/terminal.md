# Terminal

`std.terminal` colors and styles text for a terminal, finds out how big the terminal is, and moves the cursor.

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

## The terminal's size

`terminalSize()` gives the terminal's columns and rows, or `null` when the output doesn't go to a terminal. `terminalWidth()` gives just the columns, or 80 (or what you pass) when it can't tell. `isTerminal()` says whether the output goes to a terminal at all:

```zyn
import std.terminal.{isTerminal, terminalSize, terminalWidth}

println(isTerminal())
println(terminalSize())
println("-".repeat(terminalWidth(40)))
```

## The cursor and the screen

`clearLine()` clears the line the cursor is on and goes back to its start, so a line can be written again and again, like a progress bar. `clearScreen()` clears the whole terminal, `moveCursor(column, row)` puts the cursor anywhere (counted from 1 at the top left), and `hideCursor()` and `showCursor()` hide it while something redraws:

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
