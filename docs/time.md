# Dates and times

`std.time` has the clock, lengths of time, calendar dates and times of day. It works the same in every backend: the calendar math is Zyn's own, and only the clock and the computer's time zone come from the system.

## The clock

`now()` is the current moment as an `Instant`. `today()` is today's date where the program runs, and `localNow()` and `utcNow()` are the date and time of day there and in UTC:

```zyn no-output
import std.time.*

println(now())
println(today())
println(localNow().format("HH:mm"))
println(utcNow())
```

`measureTime { }` says how long its block took, and `sleep` waits:

```zyn no-output
import std.time.{measureTime, sleep, milliseconds}

let took = measureTime {
    sleep(50.milliseconds)
}
println("That took {took.format()}")
```

`measureTime` uses a clock that only ever goes forward, so it stays right even if the computer's clock is changed while it runs.

Tests of code that waits or asks for the time can use a clock of their own, which they move by hand: see [Time in tests](testing.md#time-in-tests).

## Lengths of time

A `Duration` is a length of time, down to the nanosecond. Make one from a number with a unit (`90.seconds`): `nanoseconds`, `microseconds`, `milliseconds`, `seconds`, `minutes`, `hours` or `days`; work with them using `+`, `-`, `*`, `/` and comparisons, and turn them back into numbers:

```zyn
import std.time.*

let timeout = 1.minutes + 30.seconds
println(timeout.format())
println(timeout.inWholeSeconds())
println((timeout * 2).format())
println(250.milliseconds.inSeconds())
println(3.days.format())
println((timeout - 2.minutes).isNegative())
println(timeout > 1.minutes)
```

`format()` writes a duration the short way for people, like `1.5s`, `2h 5m 30s` or `250µs`, leaving out digits nobody would miss. `"{timeout}"` writes it exactly, and `parseDuration` reads both back, for a timeout in a config file or one that's typed:

```zyn
import std.time.*

println(parseDuration("1h 30m"))
println(parseDuration("90s").unwrap() == 1.minutes + 30.seconds)
println(parseDuration("1.5h").unwrap().inWholeMinutes())
println(parseDuration("soon"))
```

The units are `d`, `h`, `m`, `s`, `ms`, `us` (or `µs`) and `ns`.

## Dates

A `Date` is a day on the calendar, with no time of day:

```zyn
import std.time.*

let launch = Date(2026, 12, 19)
println(launch.dayOfWeek())
println(launch.plusDays(13))
println(launch.plusMonths(2))
println(launch.daysUntil(Date(2027, 1, 1)))
println(launch < Date(2027, 1, 1))
println(isLeapYear(2028))
println(daysInMonth(2028, 2))
```

A `Date` is always a day that exists: `Date(2026, 2, 30)` stops the program, and [`parseDate`](#parsing) gives an `Err` for one, so use that for dates that come from users. Years go from -200000 to 200000.

Dates sort from the earliest to the latest, and so do the other types here: `dates.sorted()`, `tasks.sortedBy { it.due }`.

`dayOfWeek()` gives a `Weekday` (`Monday` to `Sunday`), `dayOfYear()` the day's number in its year (from 1), and `epochDay()` the number of days since 1970-01-01, handy for storing or comparing dates. `plusMonths` and `plusYears` keep the day when they can, and use the month's last day when they can't: a month after January 31 is February 28 (or 29).

## Dates with times

A `DateTime` is a date and a time of day at an offset from UTC (`offsetSeconds`, 0 for UTC). `date.at(hour, minute)` makes one in the computer's time zone; an `Instant`'s `toUtc()`, `toLocal()` and `atOffset(seconds)` show a moment wherever you want it:

```zyn
import std.time.*

let moment = parseInstant("2026-12-19T10:15:30Z").unwrap()
println(moment.toUtc().format())
println(moment.atOffset(5 * 3600 + 1800).format())
println((moment.toUtc() + 90.minutes).format())
println(moment.toUtc().dayOfWeek())
println(moment.toUtc().hour)
println(moment.until(parseInstant("2026-12-19T12:00:00Z").unwrap()).format())
```

When clocks are put forward for summer time, an hour is skipped: `at` with a time in it gives the time an hour later. When they're put back, an hour happens twice, and `at` gives the first one.

`<`, `>` and `sorted()` put `DateTime`s in the order they happen, whatever their offsets. `==` compares what they show, so the same moment at two offsets isn't equal: compare their `toInstant()` for that.

## Formatting

`format()` without a pattern writes the standard ISO 8601 form. A pattern spells out the parts you want:

```zyn
import std.time.*

let t = DateTime(2026, 12, 19, 21, 5, 9, 42, 3600)
println(t.format())
println(t.format("EEEE d MMMM yyyy"))
println(t.format("h:mm a"))
println(t.format("yyyy-MM-dd HH:mm:ss.SSS Z"))
println(t.format("'Week of' MMM d, ''yy"))
println(t.date().format("dd.MM.yy"))
```

| In a pattern | Gives |
|---|---|
| `yyyy`, `yy` | The year, `2026`; its last two digits, `26` |
| `M`, `MM`, `MMM`, `MMMM` | The month: `9`, `09`, `Sep`, `September` |
| `d`, `dd` | The day of the month: `5`, `05` |
| `E`, `EEEE` | The day of the week: `Sat`, `Saturday` |
| `H`, `HH` | The hour from 0 to 23 |
| `h`, `hh`, `a` | The hour from 1 to 12, and `AM` or `PM` |
| `m`, `mm`, `s`, `ss` | Minutes and seconds |
| `S`, `SS`, `SSS` | Tenths, hundredths, thousandths of a second |
| `X`, `Z` | The offset: `Z` or `+01:00`; `+0100` |
| `'text'` | That text as it is (`''` for a `'`) |

Letters that aren't in this table need quotes, so a mistake like `YYYY` stops the program instead of showing up in a date.

## Parsing

`parseDate`, `parseDateTime` and `parseInstant` read the ISO forms and give a `Result`, with what's wrong and where:

```zyn
import std.time.*

println(parseDate("2026-12-19"))
println(parseDate("2026-02-30"))
println(parseDateTime("2026-12-19 10:15Z").map { t -> t.format() })
println(parseDateTime("2026-12-19T10:15:30.5-08:00").map { t -> t.format("HH:mm:ss.SS X") })
println(parseInstant("2026-12-19T10:15:30+01:00").map { i -> i.epochMillis })
```

Printed or put in a string, the types here show the same ISO forms (`"{today()}"` is like `2026-12-19`), and that's also how they're written to and read from [JSON, config files and command lines](serialization.md): a data type can have a `Date` or a `Duration` among its fields.

The time can follow a `T` or a space, the seconds and their fraction can be left out, and the offset can be `Z`, `+01:00` or `+0100`. Without an offset, the time is taken to be in the computer's time zone.
