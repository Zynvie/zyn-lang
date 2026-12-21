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
| Methods | Extension functions | In the body |
| Inheritance | No | `open` classes and interfaces |
| In `match` patterns | Yes | No (use `is`) |
