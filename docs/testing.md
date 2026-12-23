# Testing

Tests are part of the language: a `test` block with a name, in any file, checked like the rest of the program.

```zyn test
fn add(a: Int, b: Int): Int = a + b

test "adding" {
    assertEq(add(2, 3), 5)
    assertEq(add(-1, 1), 0)
}

test "adding is the same both ways" {
    for a in -3..3 {
        assertEq(add(a, 10), add(10, a))
    }
}
```

Run them with `zyn test`:

```bash
zyn test math.zyn
```

`zyn run` skips test blocks, so tests can sit right next to the code they test. To run just one, name it:

```bash
zyn test --only "adding" math.zyn
```

Editors run them from the code too: "▶ Run test" above each test in VS Code, ▶ in the gutter in IntelliJ.

## Assertions

| Function | Fails when |
|---|---|
| `assert(condition)` | `condition` is false |
| `assert(condition, message)` | `condition` is false, with your message |
| `assertEq(actual, expected)` | the two aren't equal; shows both |

When `assert(condition)` fails without a message, it shows what each part of the condition was, so the reason is right there:

```zyn test
let items = [1, 2, 3]

test "room for one more" {
    assert(items.size + 1 <= 3)
}
```

Each part is worked out once, as it would be anyway, so a condition with side effects behaves the same. Parts that weren't reached (the right side of an `&&` whose left side was false) aren't shown. This works in programs too, not only in tests.

## When a test fails

Each test runs on its own: a failing (or crashing) test is reported, and the others still run. `zyn test` ends with exit code 1 if any test failed, so it works in scripts and CI. In a project, it also writes [JUnit reports](projects.md#test-reports) that CI services show.

```zyn test
fn average(numbers: List<Int>): Int = numbers.sum() / numbers.size

test "average of a few numbers" {
    assertEq(average([2, 4, 6]), 4)
}

test "average of fractions" {
    assertEq(average([1, 2]), 2)
}

test "average of nothing" {
    assertEq(average([]), 0)
}
```

## Snapshots

`assertSnapshot(value)` checks a value against what it was the last time the test ran: its *snapshot*. The first run writes the snapshot, and later runs fail if the value changed, showing the old and new text. It suits values that are long to write out by hand, like a report or a rendered page:

```zyn ignore
fn receipt(items: Map<String, Int>): String =
    items.map({ name, price -> "{name}: {price}" }).joinToString("\n")

test "a receipt" {
    assertSnapshot(receipt(["tea": 3, "cake": 4]))
}
```

The snapshots of `shop.zyn`'s tests are kept in `__snapshots__/shop.zyn.snap` beside it, named after their tests, as text that's easy to read in a review. Check the file in with the tests. When a change is on purpose, `zyn test --update` writes the changed snapshots anew:

```bash
zyn test --update shop.zyn
```

A value is compared as text (what `"{value}"` shows), and `assertSnapshot` goes directly in a test (or a [test for each case](#a-test-for-each-case), where each case has its own snapshot).

## Before and after each test

A `beforeEach` block runs before every test of the file, and an `afterEach` block after every test, even one that failed. They set up and clean up what the tests share:

```zyn test
let cart = mutableListOf<String>()

beforeEach {
    cart.clear()
    cart.add("tea")
}

afterEach {
    println("cart had {cart.size}")
}

test "adding" {
    cart.add("cake")
    assertEq(cart.size, 2)
}

test "starts with tea" {
    assertEq(cart.first(), "tea")
}
```

A failure in `beforeEach` fails the test, and a failure in `afterEach` fails a test that had passed. A file has at most one of each.

## A test for each case

`test "name" for x in [...]` runs the same test once for each value of a list, as tests of their own. `{x}` in the name shows the value's code:

```zyn test
fn isLeapYear(year: Int): Bool = (year % 4 == 0 && year % 100 != 0) || year % 400 == 0

test "{year} is a leap year" for year in [2000, 2024, 1996] {
    assert(isLeapYear(year))
}

test "{year} isn't" for year in [1900, 2023] {
    assert(!isLeapYear(year))
}
```

A case with several values is taken apart like in a [destructuring declaration](data-and-enums.md#destructuring), and each name can go in the test's name:

```zyn test
test "{a} + {b} is {sum}" for (a, b, sum) in [(a: 1, b: 2, sum: 3), (a: 2, b: 2, sum: 4)] {
    assertEq(a + b, sum)
}
```

More than a few cases are easier to read as a [table](collections.md#tables):

```zyn test
test "{a} + {b} is {sum}" for (a, b, sum) in table<Int, Int, Int> {
    a  | b | sum
    1  | 2 | 3
    2  | 2 | 4
    -5 | 5 | 0
} {
    assertEq(a + b, sum)
}
```

With one name for the whole row, `for row in table<...>`, its values are `row.a` and `row.sum`, in the test's name too (`{row.a}`).

Without `{...}` in the name, each test's name ends with its case, like `adds [Pair(1, 2)]`. The cases are written as a list (`[...]`) or a table so the tests are known before they run.

## Property tests

A test with `for all` names values instead of listing them: Zyn makes them, and runs the test with 100 sets of them, small ones first. It checks a *property*, something true of every value, rather than a few examples:

```zyn test
test "reversing twice gives the list back" for all (items: List<Int>) {
    assertEq(items.reversed().reversed(), items)
}

test "a word is as long as its letters" for all (word: String) {
    assertEq(word.toList().size, word.length)
}
```

Values are made from the types: numbers (with edge cases like `0`, `-1` and the largest `Int`), text (with letters beyond ASCII), lists, sets, maps, nullable types, and your own data types, enums and distinct types, which are made field by field, the same way [serialization](serialization.md) reads them (with a [`where` condition](functions.md#where-conditions), only values it holds for).

When the test fails, the values are made smaller, as long as it still fails, so the failure shows the simplest values it fails for:

```zyn test
fn largest(items: List<Int>): Int {
    var best = 0
    for i in items {
        if i > best {
            best = i
        }
    }
    return best
}

test "largest is in the list" for all (items: List<Int>) {
    if items.isNotEmpty() {
        assert(items.contains(largest(items)))
    }
}
```

```text
  ✗ largest is in the list
      Assertion failed: Failed for:
          items = [-1]
      (on try 12, then made smaller 1 time)
      items.contains(largest(items))
          items = [-1]
          largest(items) = 0
      Seed 7: zyn test --seed 7 makes the same values again
```

Each run makes new values, so a run can find what an earlier one missed. The seed shown makes the same values again, to check a fix with: `zyn test --seed 7 shapes.zyn`. `--tries 1000` tries more values in each property test (100 by default).

Classes and functions can't be made: a property test that names one is a compile error.

## Fakes

Code that talks to the outside world (a mail server, a database, a sensor) is easier to test through an interface, with a stand-in for it in tests. `fake<Clock>(...)` makes one without writing a class: each method you name runs the function you give for it, and every call is kept:

```zyn test
interface Clock {
    fn now(): Int
    fn sleep(ms: Int): Unit
}

fn waitAndRead(clock: Clock): Int {
    clock.sleep(5)
    return clock.now()
}

test "sleeping moves the clock on" {
    var time = 100
    let clock = fake<Clock>(now = { -> time }, sleep = { ms -> time += ms })
    assertEq(waitAndRead(clock), 105)
    assertEq("{callsOf(clock)}", "[sleep(5), now()]")
}
```

Each function takes the method's values and gives what it returns; the compiler checks it against the method, so `now = { -> "noon" }` is an error. A method you don't name does nothing if it returns `Unit`, gives `null` if it can, and otherwise stops the test with a message that says which method was called. Methods with a body keep theirs, and the methods of the interfaces it extends are there too.

`callsOf(fake)` lists the calls made so far, oldest first, and `callsOf(fake, "send")` only the calls to `send`. Each is a `FakeCall`, with the method's `name` and its `args`, shown like `send("ada", 3)`:

```zyn test
data Mail(to: String, text: String)

interface Mailer {
    fn send(mail: Mail): Bool
}

fn welcome(mailer: Mailer, names: List<String>): Int = names.count({ n -> mailer.send(Mail(n, "Welcome!")) })

test "welcomes everyone it can" {
    let mailer = fake<Mailer>(send = { mail -> mail.to != "bob" })
    assertEq(welcome(mailer, ["ada", "bob"]), 1)
    assertEq(callsOf(mailer, "send").map({ c -> c.args[0] }), [Mail("ada", "Welcome!"), Mail("bob", "Welcome!")])
}
```

Any interface declared at the top level of a file can be faked, generic ones too (`fake<Store<User>>(...)`). In an editor, completion inside `fake<Clock>(` lists the methods to give.

## Time in tests

Code that waits makes tests slow, and code that asks for the time gives a different answer each day. In `withClock` from `std.time` the clock stands still, and `advance` moves it, so three hours take no time:

```zyn test
import std.concurrent.{every}
import std.time.{advance, hours, withClock}

test "the job runs every hour" {
    withClock {
        var runs = 0
        every(1.hours) { runs += 1 }
        advance(3.hours)
        assert(runs == 3)
    }
}
```

`advance` stops at each moment that something waits for, in order, and lets it go on at exactly that time. It returns once everything that went on is waiting again or done, so the test always sees the same state.

The block and the tasks it starts all go by this clock: `now()`, `today()`, `sleep` and `measureTime`, and `every`, `daily`, `timeout`, `retry` and waiting with a timeout from `std.concurrent`. The rest of the program keeps the real one. The clock starts at the time it is, or where you say:

```zyn test
import std.time.{advance, days, today, withClock, Date}

data Offer(name: String, ends: Date)

fn Offer.isOpen(): Bool = today() <= ends

test "an offer ends after its last day" {
    let offer = Offer("Spring sale", Date(2026, 3, 31))
    withClock(Date(2026, 3, 30).at(12, 0).toInstant()) {
        assert(offer.isOpen())
        advance(1.days)
        assert(offer.isOpen())
        advance(1.days)
        assert(!offer.isOpen())
    }
}
```

A `sleep` in the block itself moves the clock too, and so does waiting for a task that sleeps: when every task waits, the clock goes to the next moment one of them waits for. Code can be tested as it is:

```zyn test
import std.concurrent.{retry}
import std.time.{measureTime, minutes, withClock}

test "retry waits longer each time" {
    withClock {
        var tries = 0
        let took = measureTime {
            retry(4, {
                tries += 1
                assert(tries == 4)
            }, delay = 1.minutes)
        }
        assertEq(took, 7.minutes)
    }
}
```

When the block ends, the jobs and tasks that still wait are stopped. If a task failed and nothing awaited it, `withClock` fails with its error.

Only waiting that goes through the standard library counts. A task that waits for a program, for input or for an answer from the network is busy, and the clock stands still until it's done.

## Examples in doc comments

A ```` ```zyn ```` example in a `///` comment is a test too: `zyn test` runs each one, so the examples in your docs can't go out of date.

```zyn
/// The area of a square with sides of [side].
///
/// ```zyn
/// assertEq(area(3), 9)
/// ```
fn area(side: Int): Int = side * side
```

The test is named after what the comment documents (`area example`, then `area example 2` for a second one), so `zyn test --only "area example"` runs just that one. An example sees the file's declarations and imports, and can add imports of its own at its top. A mistake in an example is shown at its line in the file, like any other.

Examples marked ```` ```zyn ignore ````, and examples in other languages (```` ```text ````, ```` ```json ````), aren't run. `zyn doc` shows all of them.

## Benchmarks

A `bench` block is code to time. `zyn bench` runs each one over and over and shows how long one run takes:

```zyn ignore
fn fib(n: Int): Int = if n < 2 { n } else { fib(n - 1) + fib(n - 2) }

bench "fib 15" {
    fib(15)
}

bench "sort 1000 numbers" {
    (0..<1000).map({ i -> (i * 7919) % 1000 }).sorted()
}
```

```text
$ zyn bench --native fib.zyn
Running 2 benchmarks in fib.zyn
  fib 15                  4.35 µs/run  ±5.8%  (69,632 runs)
  sort 1000 numbers       84.9 µs/run  ±5.0%  (3,584 runs)
```

Each bench is warmed up first, then timed in batches for about a second (`--time 3` for three). The `±` is how much the batches differ: a big one means the timing is noisy, so run it again or for longer. `--only "fib 15"` times just one, and `--native` or `--jvm` time the compiled program, which is what matters for speed: the interpreter is much slower. To see which functions a slow program spends its time in, [profile it](#finding-slow-code).

`zyn bench` runs the file's declarations and benches, not its `main`, tests or loose code; `zyn run` and `zyn test` leave the benches out.

## Finding slow code

`zyn profile` runs a program and then shows which of its functions took the time, so you know what's worth making faster:

```zyn
data Word(text: String, count: Int)

fn countWords(words: List<String>): List<Word> {
    let found = mutableListOf<Word>()
    for word in words {
        let i = placeOf(found, word)
        if i < 0 {
            found.add(Word(word, 1))
        } else {
            found[i] = Word(word, found[i].count + 1)
        }
    }
    return found
}

fn placeOf(found: List<Word>, text: String): Int {
    for i, word in found {
        if word.text == text {
            return i
        }
    }
    return -1
}

fn makeWords(n: Int): List<String> = (0..<n).map({ i -> "word{i * 7919 % 1001}" })

fn main() {
    println("{countWords(makeWords(2000)).size} different words")
}
```

```text
$ zyn profile --native words.zyn
1001 different words

Profile of words.zyn, compiled: 11.6 ms

  own time       with calls       calls
   6.80 ms 59%      6.80 ms 59%   2,000  placeOf (words.zyn:16)
   4.53 ms 39%      11.3 ms 98%       1  countWords (words.zyn:3)
    266 µs  2%       266 µs  2%       1  makeWords (words.zyn:25)

Where the time went:

   11.6 ms 100%  main
   11.3 ms  98%    countWords
   6.80 ms  59%      placeOf  (2,000 calls)
    266 µs   2%    makeWords

(--all shows the rest too)
```

A function's **own time** leaves out the functions it calls, and the other column has them: `placeOf` is what's slow here, since it looks through all the words so far for each new one. (A map from each word to its count wouldn't.) The second part shows the same time by who called what.

- Time spent waiting (for `sleep`, a lock, another task, a program or the network) isn't a function's: it's in the first line, as in `11.6 ms, and 2.00 s waiting`.
- What a lambda or the standard library does counts as the function's that uses it.
- With several [tasks](concurrent.md), their times are added up, under `tasks` in the second part.
- For a server, or another program that runs until it's stopped, press Ctrl+C: the profile shows then.
- In VS Code, the command *Zyn: Profile file* does it for the open file; in IntelliJ, a Zyn run configuration with the command `profile`.
- Like `zyn run`, it interprets the program unless `--native` or `--jvm` is given. What's slow in one can be fast in another, so profile the one you'll use.
- What took less than 1% isn't shown, unless you ask for it: `zyn profile --all words.zyn`.

Counting the calls takes a little time itself, which is left out of the numbers as well as it can be. The profile goes to stderr, so the program's output can still go to a file.

## Slow and flaky code

A test of something that might hang can put a time limit on it with [`timeout`](concurrent.md#retrying-and-time-limits) from `std.concurrent`, and code that fails now and then (like a request over the network) can be tried again with `retry`:

```zyn ignore
import std.concurrent.{retry, timeout}
import std.time.{seconds}

test "the server answers" {
    let page = timeout(5.seconds, { retry(3, { download(url) }) })
    assert(page.contains("Welcome"))
}
```

## What runs in test mode

`zyn test` sets up the file's declarations and top-level `let`s and `var`s, then runs each test. Loose statements and `main` don't run, so a program's tests don't start the program.

```zyn test
let taxRate = 0.25

fn withTax(price: Float): Float = price * (1.0 + taxRate)

fn main() {
    println("This doesn't run in tests")
}

test "tax" {
    assertEq(withTax(100.0), 125.0)
}
```

## Coverage

`zyn test --coverage` runs the tests and then shows which lines of your code they ran: for each file, the share of its lines that ran, and the ones that didn't.

```
$ zyn test --coverage
Running 3 tests in src/shop.zyn
  ✓ total of a basket
  ✓ empty basket
  ✓ discount

3 passed, 0 failed

Coverage: 90% of lines (18 of 20)
  src/shop.zyn        100%
  src/util/money.zyn   75%   not run: 12-13
LCOV: build/coverage/lcov.info
```

The lines counted are those of the statements in functions, methods, `init` blocks and lambdas, as they run in the tests. The tests themselves don't count, and neither does code at the top of a file, which `zyn test` doesn't run.

It also writes the coverage as LCOV, which CI services and editor extensions read: to `build/coverage/lcov.info` in a project, and to `.zyn/coverage/lcov.info` in the current folder otherwise. In VS Code, "Run with Coverage" in the Test Explorer shows it in the editor: lines that ran and lines that didn't are marked in the gutter, and each file's share is shown in the explorer.

Coverage is measured as the tests run with the interpreter, so it can't be used with `--jvm` or `--native`, and a file that uses Java (which always runs on the JVM) isn't measured.

## Only the tests a change affects

In a big project, running every test after each change takes a while. `zyn test --changed` runs only the test files the uncommitted changes affect: a file you changed, and every file that imports one, directly or through other files (the imports in its [doc examples](#examples-in-doc-comments) count too). It asks git which files changed, so the project has to be in a git repository:

```
$ zyn test --changed
Running 1 test in src/greet.zyn
  ✓ shout

1 passed, 0 failed
```

`zyn test --affected-by src/util/text.zyn` does the same for the files you name instead. Add `--list` to see which test files would run without running them. A change to anything that isn't a `.zyn` source file, like `build.zyn` or `zyn.lock`, could affect any test, so then every test runs.

Outside a project, both look for test files in the current folder and the folders in it.

In VS Code, turn on the watch button in the Test Explorer (or "Run Tests in Watch Mode" on a test): each time you save a `.zyn` file, the tests it affects run again.

## Testing compiled code

`zyn test --jvm` and `zyn test --native` compile the program first and run the tests compiled, to check it behaves the same there.

## Tests in their own file

A test file can import the code it tests:

```zyn file=shop.zyn
data Item(name: String, price: Int)

fn total(items: List<Item>): Int = items.sumOf { it.price }
```

```zyn test
import shop.{Item, total}

test "total of a basket" {
    assertEq(total([Item("tea", 3), Item("cake", 4)]), 7)
}

test "empty basket" {
    assertEq(total([]), 0)
}
```
