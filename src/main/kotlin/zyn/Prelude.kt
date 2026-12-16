package zyn

/**
 * The prelude: Zyn code that every program can use, written in Zyn itself.
 * It runs before the program, in a scope between the built-ins and the program's own names,
 * so a program can define its own `Result` if it wants to.
 */
val PRELUDE = """
// The result of something that can fail: Ok with a value, or Err with an error.
enum Result<T, E> {
    Ok(value: T)
    Err(error: E)
}

fn Result<T, E>.isOk<T, E>(): Bool = this is Ok
fn Result<T, E>.isErr<T, E>(): Bool = this is Err

// The value, or [default] if this is an Err
fn Result<T, E>.getOrElse<T, E>(default: T): T = match this {
    Ok(value) -> value
    Err(_) -> default
}

fn Result<T, E>.getOrNull<T, E>(): T? = match this {
    Ok(value) -> value
    Err(_) -> null
}

fn Result<T, E>.errorOrNull<T, E>(): E? = match this {
    Ok(_) -> null
    Err(error) -> error
}

// Changes the value of an Ok; an Err stays as it is
fn Result<T, E>.map<T, E, R>(transform: (T) -> R): Result<R, E> = match this {
    Ok(value) -> Ok(transform(value))
    Err(error) -> Err(error)
}

// Changes the error of an Err; an Ok stays as it is
fn Result<T, E>.mapErr<T, E, F>(transform: (E) -> F): Result<T, F> = match this {
    Ok(value) -> Ok(value)
    Err(error) -> Err(transform(error))
}

// Runs the next step if this is Ok
fn Result<T, E>.andThen<T, E, R>(next: (T) -> Result<R, E>): Result<R, E> = match this {
    Ok(value) -> next(value)
    Err(error) -> Err(error)
}

// The value, or stops the program if this is an Err
fn Result<T, E>.unwrap<T, E>(): T = match this {
    Ok(value) -> value
    Err(error) -> panic("unwrap() was called on Err({error})")
}

fn String.toInt(): Result<Int, String> {
    let n = toIntOrNull()
    if n == null {
        return Err("'{this}' is not a whole number")
    }
    return Ok(n)
}

fn String.toFloat(): Result<Float, String> {
    let n = toFloatOrNull()
    if n == null {
        return Err("'{this}' is not a number")
    }
    return Ok(n)
}

// ---- Files and folders: paths are relative to the folder the program runs in ----

// Unit, the value of Ok in Result<Unit, String>
fn __done(): Unit {}

// A file's text (UTF-8)
fn readFile(path: String): Result<String, String> {
    let r = __readFile(path)
    if r[0] == "ok" {
        return Ok(r[1])
    }
    return Err(r[1])
}

// Writes [text] to a file (UTF-8), replacing what it had
fn writeFile(path: String, text: String): Result<Unit, String> {
    let error = __writeFile(path, text)
    if error != null {
        return Err(error)
    }
    return Ok(__done())
}

// The names of the files and folders in a folder, sorted
fn listFiles(path: String): Result<List<String>, String> {
    let r = __listFiles(path)
    if r[0] == "ok" {
        return Ok(r.drop(1))
    }
    return Err(r[1])
}

// Makes a folder, and the folders it's in if they're missing. Fine if it's already there.
fn makeDirectory(path: String): Result<Unit, String> {
    let error = __makeDirectory(path)
    if error != null {
        return Err(error)
    }
    return Ok(__done())
}

// Deletes a file, or an empty folder
fn deleteFile(path: String): Result<Unit, String> {
    let error = __deleteFile(path)
    if error != null {
        return Err(error)
    }
    return Ok(__done())
}

// ---- Error output ----

// Prints a value to the error output (stderr), without a line break
fn eprint(value: Any?): Unit {
    __eprint("{value}")
}

// Prints a value and a line break to the error output (stderr), where messages about problems go
fn eprintln(value: Any?): Unit {
    __eprint("{value}\n")
}

// ---- Running other programs ----

// How a program that runCommand ran ended: its exit code, and what it printed
data CommandResult(exitCode: Int, output: String, errorOutput: String)

// Runs a program (the first item: a name found on the PATH, or a path) with arguments (the rest), waits for it
// to end, and returns what it printed. No shell is involved, so arguments need no quoting.
fn runCommand(command: List<String>): Result<CommandResult, String> {
    let r = __runCommand(command)
    if r[0] == "ok" {
        return Ok(CommandResult(r[1].toIntOrNull() ?? -1, r[2], r[3]))
    }
    return Err(r[1])
}

// Runs a program like runCommand, but attached to this one's input and outputs: what it prints shows up as it
// prints it, and it can read what's typed. Waits for it to end and returns its exit code.
fn runAttached(command: List<String>): Result<Int, String> {
    let r = __runAttached(command)
    if r[0] == "ok" {
        return Ok(r[1].toIntOrNull() ?? -1)
    }
    return Err(r[1])
}

// ---- Errors ----

// Runs [block] and gives its value, or Err with the message of the runtime error that stopped it (a panic, a failed
// assert, an index out of bounds, ...) instead of ending the program. exit() still ends it.
fn runCatching<T>(block: () -> T): Result<T, String> {
    let value = mutableListOf<T>()
    let error = __catch({ value.add(block()) })
    if error != null {
        return Err(error)
    }
    return Ok(value[0])
}

// ---- Building long strings ----

// Collects pieces of text and joins them once at the end: quicker than adding strings together in a loop
class StringBuilder {
    var parts = mutableListOf<String>()
    // The number of characters so far
    var length = 0

    // Adds a value's text (as "{value}" would show it)
    fn append(value: Any?): StringBuilder {
        let text = "{value}"
        parts.add(text)
        length += text.length
        return this
    }

    // Adds a value's text and a line break
    fn appendLine(value: Any?): StringBuilder {
        append(value)
        return append("\n")
    }

    fn isEmpty(): Bool = length == 0

    fn clear() {
        parts.clear()
        length = 0
    }

    fn toString(): String {
        if parts.size > 1 {
            let whole = parts.joinToString("")
            parts.clear()
            parts.add(whole)
        }
        return if parts.isEmpty() { "" } else { parts[0] }
    }
}
"""

/** The file name the prelude's code has (in error messages, and for the compilers). */
const val PRELUDE_FILE = "<prelude>"

/** The prelude, parsed. */
fun preludeProgram(): List<Stmt> = Parser(Lexer(PRELUDE, file = PRELUDE_FILE).tokenize()).parseProgram()
