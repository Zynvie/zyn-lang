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
"""

/** The file name the prelude's code has (in error messages, and for the compilers). */
const val PRELUDE_FILE = "<prelude>"

/** The prelude, parsed. */
fun preludeProgram(): List<Stmt> = Parser(Lexer(PRELUDE, file = PRELUDE_FILE).tokenize()).parseProgram()
