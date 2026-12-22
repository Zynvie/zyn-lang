# Logging

`std.log` writes messages about what a program is doing to the error output, each with the time and how much it matters:

```zyn check
import std.log.{logInfo, Logger}

logInfo("Starting")
let db = Logger("db")
db.warn("Slow query: 2.5 s")
```

```text
2026-03-14 09:26:53.589 INFO  Starting
2026-03-14 09:26:53.590 WARN  [db] Slow query: 2.5 s
```

## Levels

There are four levels, from least to most important: `logDebug`, `logInfo`, `logWarn` and `logError`. Messages below the current level are left out; it's `Info` unless `setLogLevel` changes it. `LogLevel.Debug` shows everything, and `LogLevel.Off` nothing. `logLevel()` says what it is now:

```zyn
import std.log.*

setLogTime(false)
setLogOutput({ line -> println(line) })

logDebug("not shown")
logInfo("shown")
setLogLevel(LogLevel.Debug)
logDebug("shown now")
setLogLevel(LogLevel.Error)
logWarn("not shown")
logError("shown")
println(logLevel())
```

## Named loggers

A `Logger` puts its name in each of its lines, so the messages of each part of a program can be told apart. It has `debug`, `info`, `warn` and `error`, and follows the same level:

```zyn
import std.log.{Logger, setLogTime, setLogOutput}

setLogTime(false)
setLogOutput({ line -> println(line) })

let http = Logger("http")
let cache = Logger("cache")
http.info("GET /users")
cache.warn("Miss for users:1")
```

## Context for a block

`withLogContext` adds fields to every line logged while its block runs, including lines from the [tasks](concurrent.md) the block starts. A server handling many requests at once can give each request's lines its id, so they can be picked out later:

```zyn
import std.log.{logInfo, setLogTime, setLogOutput, withLogContext}

setLogTime(false)
setLogOutput({ line -> println(line) })

withLogContext(["request": "7f3a", "user": "Ada Lovelace"]) {
    logInfo("Order placed")
    withLogContext(["step": 2]) {
        logInfo("Paid")
    }
}
logInfo("Next")
```

Each field goes at the end of the line as `name=value`, with the value in quotes if it has a space, a quote or an `=` in it. A block inside another has the fields of both, and a name given again takes its new value. The fields end with the block, even when the block fails, and the block's value is what `withLogContext` gives. A [Secret](serialization.md#secrets) shows as `***`, like everywhere else.

## Where lines go

`setLogTime(false)` leaves the date and time out of each line (for tests, or a system that adds its own). `setLogOutput` sends each line to a function instead of the error output, to write it to a file, say. `setLogOutput({ line -> eprintln(line) })` goes back.

Logging is safe from [tasks running at once](concurrent.md): each line is written whole, so lines never mix.
