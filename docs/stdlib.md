# Standard library

Every function Zyn has built in, generated from the list the type checker itself uses, so nothing is missing. The first sections can be used in every file; the [std modules](#std-modules) at the end are imported, like `import std.fs.{readFile}` or `import std.math.*`.
They're written as Zyn signatures; a few things in them aren't syntax you write yourself:

- `fn Iterable<T>.map<T, R>(...)` is a function called on a value: `list.map { ... }`. `Iterable` stands for `List`, `MutableList`, `Set`, `MutableSet` and `Range`.
- `vararg items: T` takes any number of arguments.
- `<N: Number>` means `Int` or `Float`. `<T: Comparable>` means a type that can be compared with `<`: `Int`, `Float`, `String`, `Char`, `Bool`, enums without data, and types with an [`operator fn compareTo`](collections.md#sorting).
- Several signatures under one name are overloads: the one that fits the arguments is used.

Functions called on a value also work in a pipe and as plain calls: `list.sorted()`, `list |> sorted` and `sorted(list)` are the same.

{{stdlib}}
