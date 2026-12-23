# Classes and interfaces

Classes hold data and behavior together, and can change over time. For values that never change, a [data type](data-and-enums.md) is often simpler.

## Classes

A class's constructor parameters come after its name. Parameters marked `let` or `var` become properties:

```zyn
class Counter(let name: String, var count: Int) {
    fn increment() {
        count += 1
    }

    fn report(): String = "{name}: {count}"
}

let clicks = Counter("clicks", 0)
clicks.increment()
clicks.increment()
println(clicks.report())
println(clicks.count)
```

Objects are made by calling the class like a function: `Counter("clicks", 0)`. There is no `new`.

### Properties

Properties can also be declared in the body. `let` properties can't change after the object is made; `var` ones can:

```zyn
class Account(let owner: String, opening: Int) {
    var balance = opening
    let history = mutableListOf<Int>()

    fn deposit(amount: Int) {
        balance += amount
        history.add(amount)
    }
}

let account = Account("Ada", 100)
account.deposit(50)
account.deposit(25)
println("{account.owner} has {account.balance}, after {account.history}")
```

A constructor parameter without `let` or `var` (like `opening` above) is only visible while the object is set up: in property values, `init` blocks and the superclass call.

`private` members can only be used inside the class, and `protected` ones also in its subclasses (and the files of its folder; see [Visibility](modules.md#visibility)):

```zyn
class Counter(private var count: Int) {
    fn next(): Int {
        count += 1
        return count
    }
}

let c = Counter(0)
c.next()
println(c.next())
```

`c.count` outside the class would be an error: `The property 'count' is private in Counter: only Counter itself can use it`.

### Properties with a getter

A property with `get()` stores nothing: it's worked out each time it's read, from the rest of the object. Its type has to be written:

```zyn
class Basket {
    private let prices = mutableListOf<Int>()
    let total: Int get() = prices.sum()
    let isEmpty: Bool get() = prices.isEmpty()

    fn add(price: Int) {
        prices.add(price)
    }
}

let basket = Basket()
basket.add(3)
basket.add(4)
println("{basket.total} {basket.isEmpty}")
```

It's read like any property, without parentheses. The getter can be a block too, and go on a line of its own:

```zyn
class Rect(let width: Int, let height: Int) {
    let shape: String
        get() {
            if width == height {
                return "square"
            }
            return "rectangle"
        }
}

println(Rect(2, 3).shape)
```

A `var` also has a `set(value)`, which runs when the property is given a new value. There's still nowhere for the value to go by itself, so the setter decides what it changes:

```zyn
class Temperature(var celsius: Float) {
    var fahrenheit: Float
        get() = celsius * 9.0 / 5.0 + 32.0
        set(value) {
            celsius = (value - 32.0) * 5.0 / 9.0
        }
}

let outside = Temperature(20.0)
println(outside.fahrenheit)
outside.fahrenheit = 32.0
println(outside.celsius)
outside.fahrenheit += 9.0
println(outside.celsius)
```

To check or watch a property that does store something, keep the value in a private one beside it: `private var kept = 0`.

### Lazy properties

A `lazy let` is worked out the first time it's read, not when the object is made, and then kept:

```zyn
class Report(let rows: List<Int>) {
    lazy let total: Int = sum()

    fn sum(): Int {
        println("adding up")
        return rows.sum()
    }
}

let report = Report([3, 4, 5])
println("made")
println(report.total)
println(report.total)
```

`lazy let` works at the top level of a file too, for a value that's costly to make and may not be needed. A lazy value is set once, by its value, so there's no `lazy var`, and assigning to one is an error. It's worked out once even when several [tasks](concurrent.md) read it at the same moment: the others wait for the first one.

### Init blocks

`init { }` runs when an object is made, after the properties above it are set:

```zyn
class Temperature(let celsius: Float) {
    init {
        if celsius < -273.15 {
            panic("colder than absolute zero")
        }
    }

    fn fahrenheit(): Float = celsius * 9.0 / 5.0 + 32.0
}

println(Temperature(21.0).fahrenheit())
```

### The order things are set in

Making an object runs its superclass's constructor, and then its own properties and `init` blocks, from top to bottom. So a line can't use a property that's declared below it:

```zyn error
class Page(let words: List<String>) {
    let title = "{mark} {words.first()}"
    let mark = "#"
}
```

A method can use every property, wherever it's declared. If a line of the constructor calls it too early, the program stops with an error that says which property has no value yet:

```zyn error
open class Widget {
    let label = describe()
    open fn describe(): String = "a widget"
}

class Button(let text: String) : Widget() {
    override fn describe(): String = "a button that says {text}"
}

println(Button("OK").label)
```

Here `Widget`'s constructor runs before `text` is set. Making `label` a property with a getter, or a `lazy let`, solves it. A `lazy let` can be used from any line, since it's worked out when it's needed.

### This

Inside a class, its members can be used without `this.`. Use `this` when a local name hides a member, or to pass the object along:

```zyn
class Node(let value: Int) {
    var next: Node? = null

    fn append(value: Int): Node {
        let node = Node(value)
        this.next = node
        return node
    }
}

let head = Node(1)
head.append(2).append(3)
println(head.next?.next?.value)
```

### Printing and equality

Objects print their properties, unless the class has its own `toString()`. `==` on objects compares identity: whether both sides are the same object.

```zyn
class Point(let x: Int, let y: Int)

class Money(let cents: Int) {
    fn toString(): String = "{cents / 100}.{cents % 100} euros"
}

let p = Point(1, 2)
let same = p
println(p)
println(p == same)
println(p == Point(1, 2))
println(Money(1250))
```

An `operator fn compareTo` gives a class an order, for `<` and `>` and for [sorting](collections.md#sorting).

### Where conditions

`where` after a class's header is a condition on its properties, by name. It's checked when an object is made, and again whenever one of its `var` properties is set, from outside or from a method. Properties can have their own conditions too, with `it` for the value (see [where conditions](functions.md#where-conditions)):

```zyn
class Counter(var count: Int where it >= 0, let limit: Int) where count <= limit {
    fn add(n: Int) {
        count += n
    }
}

let c = Counter(0, 10)
c.add(4)
println(c.count)
println(runCatching({ -> c.add(20) }))
```

```
4
Err(Counter needs count <= limit, but got count = 24, limit = 10)
```

The error points at the line that set the property: `count += n` here. A setting that fails leaves the property as it was. Inside `init`, the class's condition isn't checked until the object is made, so `init` can set properties one at a time.

## Inheritance

Classes are *final* unless declared `open`. A class extends one superclass, calling its constructor:

```zyn
open class Animal(let name: String) {
    open fn sound(): String = "..."
    fn introduce(): String = "{name} says {sound()}"
}

class Dog(name: String) : Animal(name) {
    override fn sound(): String = "woof"
}

class Puppy(name: String) : Animal(name) {
    override fn sound(): String = "yip"
}

let animals: List<Animal> = [Dog("Rex"), Puppy("Bit")]
for a in animals {
    println(a.introduce())
}
```

Only `open` methods can be overridden, and overriding always says `override`. An `override fn` is open itself.

### Super

`super.method()` calls the superclass's version of a method:

```zyn
open class Greeter {
    open fn greet(name: String): String = "Hello, {name}"
}

class LoudGreeter : Greeter() {
    override fn greet(name: String): String = super.greet(name).uppercase() + "!"
}

println(LoudGreeter().greet("Ada"))
```

### Abstract classes

An `abstract class` is a superclass that can't be made itself, only extended. Its `abstract fn`s have no body, and every subclass must implement them, while its other methods can use them:

```zyn
abstract class Shape(let name: String) {
    abstract fn area(): Float
    fn describe(): String = "{name} with area {area()}"
}

class Square(let side: Float) : Shape("square") {
    override fn area(): Float = side * side
}

class Rect(let w: Float, let h: Float) : Shape("rectangle") {
    override fn area(): Float = w * h
}

let shapes: List<Shape> = [Square(3.0), Rect(2.0, 5.0)]
for s in shapes {
    println(s.describe())
}
```

An abstract class is open, so it doesn't need `open`. Unlike an interface, it can have a constructor, properties and `init` blocks. `Shape("x")` is an error: `'Shape' is abstract, so it can't be made itself: make one of its subclasses`.

## Interfaces

An interface lists methods a class promises to have. Methods can have a default body:

```zyn
import std.math.{PI}

interface Shape {
    fn area(): Float
    fn describe(): String = "a shape with area {area()}"
}

class Square(let side: Float) : Shape {
    override fn area(): Float = side * side
}

class Circle(let radius: Float) : Shape {
    override fn area(): Float = PI * radius * radius
    override fn describe(): String = "a circle"
}

let shapes: List<Shape> = [Square(2.0), Circle(1.0)]
for s in shapes {
    println(s.describe())
}
```

A class can implement any number of interfaces, after its superclass: `class Dog(name: String) : Animal(name), Pet, Comparable`. A class must implement every method that has no default body:

```zyn error
interface Speaker {
    fn speak(): String
}

class Mute : Speaker {
}
```

### Sealed interfaces and classes

A `sealed interface` (or `sealed class`) can only be implemented in its own file, so the compiler knows every type that implements it. A [`match`](pattern-matching.md#sealed-types) over it then needs no `_ ->` branch, and adding a new subtype makes every match that misses it an error:

```zyn
sealed interface Expr

class Num(let value: Int) : Expr
class Add(let left: Expr, let right: Expr) : Expr
class Neg(let inner: Expr) : Expr

fn eval(e: Expr): Int = match e {
    n: Num -> n.value
    a: Add -> eval(a.left) + eval(a.right)
    n: Neg -> -eval(n.inner)
}

println(eval(Add(Num(2), Neg(Num(5)))))
```

A sealed class is abstract: only its subclasses are made. A sealed interface can extend another, and a match over the outer one covers the inner one's types by covering it or each of them.

## Objects

An `object` is a class with exactly one value, made the first time it's used. Its name is that value:

```zyn
object Counter {
    var count = 0

    fn next(): Int {
        count += 1
        return count
    }
}

println(Counter.next())
println(Counter.next())
println(Counter.count)
```

An object can implement interfaces and extend classes like any class (`object Quiet : Logger { ... }`), and can be passed where they're expected. It has no constructor: there's only one, and nobody calls it.

### Companion objects

A class's `companion object` holds what belongs to the class rather than to each value, like factory functions and shared constants. They're used through the class's name:

```zyn
class User(let name: String) {
    companion object {
        let defaultName = "guest"
        fn guest(): User = User(defaultName)
    }
}

println(User.guest().name)
println(User.defaultName)
```

## Generic classes

```zyn
class Box<T>(let value: T) {
    fn map<R>(f: (T) -> R): Box<R> = Box(f(value))
}

class Stack<T> {
    let items = mutableListOf<T>()
    fn push(item: T) { items.add(item) }
    fn pop(): T? = if items.isEmpty() { null } else { items.removeAt(items.size - 1) }
}

println(Box(21).map { it * 2 }.value)

let stack = Stack<String>()
stack.push("a")
stack.push("b")
println(stack.pop())
println(stack.pop())
println(stack.pop())
```

Type parameters can have bounds, as in functions: `class Shelf<T: Shape>(let items: List<T>)` holds only shapes, and `Shelf<Int>` is an error.

## Type checks

`is` checks whether an object is of a class, and smart-casts it:

```zyn
open class Vehicle
class Bike : Vehicle() {
    fn ring(): String = "ring ring"
}

let v: Vehicle = Bike()
if v is Bike {
    println(v.ring())
}
println(v is Vehicle)
```

## Classes or data types?

| | `data` | `class` |
|---|---|---|
| Can change | No (use `copy`) | Yes, with `var` properties |
| `==` compares | The values | Identity (the same object) |
| Methods | In the body, or extension functions | In the body, or extension functions |
| Inheritance | No | `open` classes and interfaces |
| In `match` patterns | Yes | No (use `is`) |
