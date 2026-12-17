# Getting started

This page installs Zyn, runs a first program and shows the three ways of running it.

## Install Zyn

Zyn is written in Zyn. Its repository has the C its compiler makes of itself, so building the `zyn` command takes
only [Zig](https://ziglang.org)'s C compiler, which `pip install ziglang` installs (or download it from Zig's site):

```bash
git clone https://github.com/Zynvie/zyn-lang.git
cd zyn-lang
pip install ziglang
compiler/bootstrap/build.sh
```

This makes the `zyn` command in `compiler/build`. Add that folder to your `PATH` so you can type `zyn` anywhere:

```bash
export PATH="$PWD/compiler/build:$PATH"   # in ~/.bashrc or ~/.zshrc to keep it
zyn --version
```

On Windows, run `compiler/bootstrap/build.sh` in Git Bash, and add `compiler\build` to your `Path`; it holds a `zyn.exe`.

Running programs and building native executables needs nothing more. Programs that use Java classes, and
`zyn build` (which makes jars), need a **JDK 17 or newer** (any JDK, 25 included).

> [!TIP]
> After pulling a newer version of Zyn, run `compiler/bootstrap/build.sh` again to update the `zyn` command.

## Your first program

Make a file called `hello.zyn`:

```zyn
println("Hello, world!")
```

and run it:

```bash
zyn run hello.zyn
```

`zyn hello.zyn` does the same. There's nothing to compile first: `zyn run` checks the whole program for mistakes, then runs it.

## Scripts and `main`

A file can be a *script*, with code at the top level that runs from top to bottom, like the program above.
Bigger programs have a `main` function instead, which runs after the file's declarations are set up:

```zyn
let greeting = "Hello"

fn greet(name: String): String = "{greeting}, {name}!"

fn main() {
    println(greet("Zyn"))
}
```

A file with `fn main()` can only *declare* things at the top level (`fn`, `let`, `var`, types and `test` blocks): loose statements like `println(...)` must go in `main`.

## Mistakes are found before running

Zyn checks the types of the whole program before running any of it, and shows where the mistake is:

```zyn error
fn double(x: Int): Int = x * 2

println(double("four"))
```

It also suggests what you might have meant:

```zyn error
let count = 3
println(cuont)
```

## Projects

When a program grows into several files or needs libraries, make it a project:

```bash
zyn init my-app
cd my-app
zyn run
```

A project has a `build.zyn` listing its libraries, which Zyn downloads from Maven repositories. See [Projects and dependencies](projects.md).

## Command-line arguments

What comes after the file goes to the program. `main` can take the arguments as a `List<String>`:

```zyn args="Ada Grace"
fn main(args: List<String>) {
    for name in args {
        println("Hello, {name}!")
    }
}
```

`args()` gives them anywhere, also in scripts. See [Command line](command-line.md#program-arguments).

## Three ways to run

| Command | What it does | Good for |
|---|---|---|
| `zyn run app.zyn` | Checks and interprets the program | Trying things, scripts |
| `zyn build app.zyn` | Compiles to `app.jar`, run with `java -jar app.jar` | Speed, Java libraries |
| `zyn build --native app.zyn` | Compiles to an executable that needs no Java | Shipping small, fast tools |

They print exactly the same thing for the same program. `zyn run --jvm` and `zyn run --native` compile and run in one step.

## The REPL

`zyn repl` lets you type Zyn and see results at once. Each line can use what the earlier lines defined:

```text
$ zyn repl
Zyn 0.1.0. Type :help for help, :quit to leave.
zyn> let xs = [3, 1, 2]
zyn> xs.sorted()
[1, 2, 3]
zyn> fn square(x: Int): Int = x * x
zyn> square(12)
144
```

## Editors

Zyn has a language server, so editors show errors as you type, types on hover, go to definition and completion. There's an extension for VS Code and a plugin for IntelliJ IDEA: see [Editors and tools](editors.md).

## Next steps

- [Basic syntax](basic-syntax.md): the whole language on one page.
- [Projects and dependencies](projects.md): programs with several files and Java libraries.
- [Functions](functions.md), [Collections](collections.md) and [Null safety](null-safety.md) for the everyday parts.
- `examples/tour.zyn` in the repository uses every feature in one program.
