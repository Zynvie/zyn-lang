# The JVM

`zyn build` compiles a program to JVM bytecode, in a jar that runs on Java 21 or newer. Compiled programs are much faster than interpreted ones, about as fast as the same program in Java or Kotlin, and they can use any [Java library](java-interop.md). Zyn writes the program as Java source and compiles it with the JDK's `javac`, so building needs a JDK 21 or newer, while running the jar only needs Java.

## Building a jar

```bash
zyn build app.zyn
java -jar app.jar
```

The jar has Zyn's small runtime inside (plain Java, no Kotlin), so it needs nothing else. Arguments work as usual: `java -jar app.jar one two`.

| Option | What it does |
|---|---|
| `-o out/tool.jar` | Where to write the jar |
| `--no-runtime` | Leave the runtime out (when something else puts it on the classpath) |
| `--classpath libs/*` | Compile against Java libraries. They aren't copied into the jar |

In a [project](projects.md), `zyn build` needs no file and builds `build/<name>-<version>.jar`, with the project's `implementation` libraries inside, so `java -jar` runs it with nothing else.

To compile and run in one step, without keeping a jar: `zyn run --jvm app.zyn`. `zyn test --jvm app.zyn` runs the tests compiled.

## Resources

Files in a `resources/` folder next to the program are copied into the jar as they are, keeping their folders: configuration files, templates, images, or a plugin's `plugin.yml`.

```text
app.zyn
resources/
├── config.yml        → config.yml in the jar
└── images/logo.png   → images/logo.png in the jar
```

They're there when the program runs on the JVM too (`zyn run` and `zyn test`, with a Java library). A program reads them with [`readResource` and `readResourceText`](files.md#resources), which work the same way natively and in the interpreter, or as Java does, with `getResourceAsStream`.

## How fast

Running `fib(27)` and a 3-million-step loop:

| Way of running | Time |
|---|---|
| `zyn run` (interpreter) | 1.37 s |
| `zyn build`, then `java -jar` | 0.08 s |
| The same program in Java | 0.06 s |
| `zyn build --native` | 0.01 s |

The interpreter starts at once, so it's best for trying things. For a program that runs longer than a second or so, `zyn run` [goes on natively](command-line.md#long-programs) by itself.

## How Zyn maps to the JVM

Knowing this helps when Java code uses Zyn classes, as a plugin's server does.

| Zyn | JVM |
|---|---|
| A file `app.zyn` | A class `AppZyn`; `utils/text.zyn` becomes `utils.TextZyn` |
| Top-level functions | Static methods of the file's class |
| Top-level `let` and `var` | Static fields, set up the first time the file is used |
| `class Dog` in `app.zyn` | A class `Dog`, with public fields; in `utils/text.zyn` it's `utils.Dog` |
| A [project](projects.md#class-names-on-the-jvm)'s classes | All of the above in the package `zynproject.<project>`: `zynproject.hello_zyn.utils.Dog` |
| `Int`, `Float`, `Bool`, `Char` | `long`, `double`, `boolean`, `char` |
| `String` | `java.lang.String` |
| `List`, `Map`, `Set` | Objects that are a `java.util.List`, `java.util.Map` or `java.util.Set` |
| Lambdas | Objects of a small class; they also become Java interfaces like `Runnable` where those are expected |
| `data` types and enum cases | Objects of `zyn.runtime.Record` |
| Generics | Erased to `Object`, as in Java |

In the signatures Java code sees, only `long`, `double`, `boolean` and `char` are declared as what they are. Everything else is declared as `Object`, so Java code casts what it gets: `(String) AppZyn.title()`, `(java.util.List<?>) AppZyn.names()`.

The bytecode is for Java 21, or for the Java version a project's [java block](projects.md#java) names (`javac --release`), so a project can build on a new JDK for an older Java.
