# Zyn

A statically typed, general-purpose programming language with a Kotlin/Java feel and a few twists:
pipes (`|>`), `match` with data-carrying enums, null safety, errors as values, and built-in `test` blocks.

Zyn source files use the `.zyn` extension.

```zyn
enum Shape {
    Circle(radius: Float)
    Rect(width: Float, height: Float)
}

fn area(shape: Shape): Float = match shape {
    Circle(r)  -> 3.14 * r * r
    Rect(w, h) -> w * h
}

fn main() {
    [Circle(2.0), Rect(3.0, 4.0)]
        |> map { area(it) }
        |> println
}
```

## Status

In design. The interpreter is written in Kotlin.

- [DESIGN.md](DESIGN.md): the language design and roadmap
- [examples/tour.zyn](examples/tour.zyn): a tour of every planned feature
