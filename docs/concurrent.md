# Concurrency

`std.concurrent` runs code at the same time. A task is a thread of its own, so tasks run on all of the computer's cores, and a task that waits (for a program, a file or `sleep`) doesn't hold up the others.

## Tasks

`spawn { }` starts a task and gives a `Task`; `await()` waits for it to end and gives its value:

```zyn
import std.concurrent.{spawn}

fn isPrime(n: Int): Bool {
    if n < 2 {
        return false
    }
    var d = 2
    while d * d <= n {
        if n % d == 0 {
            return false
        }
        d += 1
    }
    return true
}

fn countPrimes(range: Range): Int = range.count { n -> isPrime(n) }

let low = spawn { countPrimes(0..<50_000) }
let high = spawn { countPrimes(50_000..<100_000) }
println(low.await() + high.await())
```

Both halves are counted at the same time, so on a computer with two free cores this takes about half as long. `awaitAll(tasks)` waits for a list of tasks and gives their values in order, and `cpuCount()` says how many cores there are. `isDone()` says whether a task has ended, without waiting for it.

For the common case of doing the same work on every item of a list, `mapConcurrently` starts the tasks, shares out the items and puts the results back in order:

```zyn
import std.concurrent.{mapConcurrently}

let sizes = listOf("small.txt", "medium.txt", "large.txt").mapConcurrently { name -> name.length * 100 }
println(sizes)
```

It runs at most 64 tasks at once; `maxTasks` changes that.

## When a task fails

An error in a task, like an index out of bounds or a `panic`, stops just that task. `await()` then fails with the same error, and `awaitResult()` gives it as an `Err`:

```zyn
import std.concurrent.{spawn}

let task = spawn { listOf(1, 2, 3)[10] }
println(task.awaitResult())
```

The program waits for every task it started before it ends. If a task failed and nothing awaited it, the program shows the error once it ends, and exits with code 70, as if the error had happened outside a task.

`awaitAll(tasks)` and `list.mapConcurrently { ... }` wait for all of their tasks, also when one fails. Then they fail with the error of the first in the list that did.

## Sharing data

Tasks see the same variables and objects as the code that started them. Reading shared data is fine; but when more than one task changes the same data at once, the changes can get lost, or a list or map can break. A `Lock` lets one task at a time run the code that changes it:

```zyn
import std.concurrent.*

let lock = Lock()
let words = mutableMapOf<String, Int>()
let tasks = listOf("a b a", "b c", "a c c").map { line ->
    spawn {
        for word in line.split(" ") {
            lock.withLock { words[word] = (words[word] ?? 0) + 1 }
        }
    }
}
awaitAll(tasks)
println(words.map { word, n -> "{word}: {n}" }.sorted())
```

`withLock` lets go of the lock when its code ends, even if the code fails. Keep the code inside short: the other tasks wait for it. `tryLock()` takes the lock only if it's free, and says whether it did, for work that can be skipped or done later; call `unlock()` after it.

For a single number there's `AtomicInt`, whose changes each happen whole:

```zyn
import std.concurrent.*

let visits = AtomicInt()
awaitAll((1..4).map { _ -> spawn { repeat(1000) { visits.incrementAndGet() } } })
println(visits)
```

Besides `incrementAndGet()`, it has `decrementAndGet()`, `get()`, `set(n)`, `addAndGet(n)` and `compareAndSet(expected, newValue)`, which sets the new value only if the number is still the expected one, and says whether it did.

> [!WARNING]
> Zyn doesn't stop two tasks from changing the same data without a lock, just as Go and Java don't. If tasks share something that changes, guard it with a `Lock`, pass it through a `Channel`, or give each task its own data and combine the results after `await()`.

## Channels

A `Channel` passes values from tasks that send them to tasks that receive them, in order. It's often simpler than a lock: each value has one owner at a time.

```zyn
import std.concurrent.*

let jobs = Channel<Int>(capacity = 10)
let producer = spawn {
    for n in 1..5 {
        jobs.send(n * n)
    }
    jobs.close()
}
jobs.forEach { n -> println("got {n}") }
producer.await()
```

`receive()` waits for the next value and gives `null` once the channel is closed and empty; `tryReceive()` doesn't wait. With a `capacity`, `send` waits while that many values are waiting to be received, so a fast sender can't run far ahead of a slow receiver. Without one, `send` never waits.

## Waiting for a change

A `Condition` lets tasks wait until something changes. A task waits while holding the condition's lock (`wait()` lets go of it while waiting), and another task calls `notify()` or `notifyAll()` after the change:

```zyn
import std.concurrent.*

let lock = Lock()
let changed = Condition(lock)
var ready = false

let waiter = spawn {
    lock.withLock {
        while !ready {
            changed.wait()
        }
    }
    "ready!"
}
lock.withLock {
    ready = true
    changed.notifyAll()
}
println(waiter.await())
```

Check what you wait for in a loop, as above: another task may have got there first. `wait(timeout)` waits for at most a `Duration`, and gives `false` if it timed out.

Mistakes that would make a task wait forever are errors instead: locking a lock the task holds already, unlocking one it doesn't hold, and waiting or notifying without the condition's lock.

## Retrying and time limits

`retry` runs code again when it fails, for work that fails now and then, like a request to a busy server. It gives the first value that works; if every try fails, it fails with the last error. `delay` waits between tries, twice as long each time (`backoff` changes how much longer):

```zyn
import std.concurrent.{retry}
import std.time.{milliseconds}

var tries = 0

fn connect(): String {
    tries += 1
    if tries < 3 {
        panic("busy")
    }
    return "connected after {tries} tries"
}

fn main() {
    println(retry(5, { connect() }, delay = 10.milliseconds))
}
```

`timeout` fails if code takes longer than it should, which also keeps a [test](testing.md) of something slow from hanging:

```zyn test
import std.concurrent.{timeout}
import std.time.{seconds}

test "answers quickly" {
    assertEq(timeout(2.seconds, { 6 * 7 }), 42)
}
```

The code runs in a task of its own. One that takes too long isn't stopped: `timeout` stops waiting for it, and it ends on its own, or when the program does.

## Scheduling

`every` runs a job again and again, in a task of its own: the first time an interval from now (or right away, with `startNow = true`), and then every interval. `daily` runs one every day at a time of day, as clocks show it where the program runs (`"03:00"`, or `"17:30:15"` with seconds):

```zyn check
import std.concurrent.{every, daily}
import std.time.{minutes, hours}

fn cleanOldSessions() {}
fn refreshCache() {}
fn backUpDatabase() {}

fn main() {
    every(5.minutes) { cleanOldSessions() }
    every(1.hours, startNow = true) { refreshCache() }
    daily(at = "03:00") { backUpDatabase() }
}
```

The jobs run alongside the rest of the program, which keeps running while any is scheduled. Each gives a `ScheduledJob`: `cancel()` stops it (a run that's going on finishes), and `runCount()` says how many runs have finished:

```zyn
import std.concurrent.{every}
import std.time.{milliseconds, sleep}

fn main() {
    let job = every(10.milliseconds, startNow = true) { println("tick") }
    while job.runCount() < 3 {
        sleep(5.milliseconds)
    }
    job.cancel()
}
```

A run that fails writes its error to stderr, and the next run still happens. Runs of a job never overlap: one that takes longer than the interval makes the job skip the turns it missed instead of catching up. On Ctrl+C or SIGTERM no more runs start, and one that's going on gets up to 30 seconds to finish before the program's [`onShutdown`](files.md#shutting-down-cleanly) blocks run.

A test doesn't have to wait for a job: with [`withClock`](testing.md#time-in-tests), `advance(3.hours)` takes no time.

## In each backend

Natively and on the JVM, tasks are threads that run at the same time on every core. `zyn run` runs tasks too, and they wait for programs, input and `sleep` at the same time, but the interpreter runs the code of one task at a time, switching between them often: a program gives the same results, but only gets faster from tasks once it's built.
