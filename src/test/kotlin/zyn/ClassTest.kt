package zyn

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

class ClassTest {
    private fun run(source: String): String {
        val out = StringBuilder()
        val err = StringBuilder()
        val code = Backends.run(source.trimIndent(), "test.zyn", { out.append(it) }, { err.append(it) })
        assertEquals(0, code, "Program failed:\n$err")
        return out.toString()
    }

    private fun typeError(source: String): String {
        val err = StringBuilder()
        val code = Backends.run(source.trimIndent(), "test.zyn", {}, { err.append(it) })
        assertEquals(65, code, "Expected a type or syntax error, but got exit code $code:\n$err")
        return err.toString()
    }

    @Test
    fun `classes with properties and methods`() {
        val program = """
            class Counter(let name: String, var count: Int = 0) {
                var history = mutableListOf<Int>()

                fn increment(by: Int = 1) {
                    count += by
                    history.add(count)
                }

                fn describe(): String = "{name} is at {count}"
            }
            let c = Counter("clicks")
            c.increment()
            c.increment(5)
            println(c.describe())
            println(c.count)
            println(c.history)
            c.count = 100
            println(this_is_fine())
            fn this_is_fine(): String = "ok"
        """
        assertEquals("clicks is at 6\n6\n[1, 6]\nok\n", run(program))
    }

    @Test
    fun `objects print their properties`() {
        assertEquals("Point(x=1, y=2)\n", run("class Point(let x: Int, let y: Int)\nprintln(Point(1, 2))"))
    }

    @Test
    fun `toString can be overridden`() {
        val program = """
            class Money(let cents: Int) {
                fn toString(): String = "${'$'}{cents / 100}.{cents % 100}"
            }
            println(Money(1250))
            println("Total: {Money(399)}")
        """
        assertEquals("$12.50\nTotal: $3.99\n", run(program))
    }

    @Test
    fun `init blocks and constructor parameters`() {
        val program = """
            class Temperature(celsius: Float) {
                let fahrenheit = celsius * 9 / 5 + 32
                var label = ""
                init {
                    label = if celsius > 25 { "warm" } else { "cool" }
                }
            }
            let t = Temperature(30.0)
            println(t.fahrenheit)
            println(t.label)
        """
        assertEquals("86.0\nwarm\n", run(program))
    }

    @Test
    fun `inheritance and overriding`() {
        val program = """
            interface Speaker {
                fn speak(): String
                fn greet(): String = "I say: {speak()}"
            }

            open class Animal(let name: String) : Speaker {
                var energy = 10
                override fn speak(): String = "..."
                fn eat() {
                    energy += 5
                }
            }

            class Dog(name: String) : Animal(name) {
                override fn speak(): String = "{name} says woof"
            }

            class Cat(name: String) : Animal(name) {
                override fn speak(): String = super.speak() + " (purr)"
            }

            let rex = Dog("Rex")
            rex.eat()
            println(rex.speak())
            println(rex.energy)
            println(rex.greet())

            let animals: List<Animal> = [rex, Cat("Tom")]
            for a in animals {
                println(a.speak())
            }
            let speakers = [Dog("A"), Cat("B")]
            println(speakers.map { it.name })
        """
        assertEquals("Rex says woof\n15\nI say: Rex says woof\nRex says woof\n... (purr)\n[A, B]\n", run(program))
    }

    @Test
    fun `is checks and smart casts with classes`() {
        val program = """
            open class Shape
            class Circle(let r: Float) : Shape()
            class Square(let side: Float) : Shape()

            fn area(s: Shape): Float = match {
                s is Circle -> 3.0 * s.r * s.r
                s is Square -> s.side * s.side
                _ -> 0.0
            }
            println(area(Circle(1.0)))
            println(area(Square(2.0)))
        """
        assertEquals("3.0\n4.0\n", run(program))
    }

    @Test
    fun `generic classes`() {
        val program = """
            class Box<T>(let value: T) {
                fn map<R>(f: (T) -> R): Box<R> = Box(f(value))
                fn get(): T = value
            }
            class Stack<T> {
                let items = mutableListOf<T>()
                fn push(item: T) { items.add(item) }
                fn pop(): T? {
                    if items.isEmpty() { return null }
                    return items.removeAt(items.size - 1)
                }
            }
            let b = Box(21).map { it * 2 }
            let n: Int = b.get()
            println(n)
            let s = Stack<String>()
            s.push("a")
            s.push("b")
            println(s.pop())
            println(s.pop())
            println(s.pop())
        """
        assertEquals("42\nb\na\nnull\n", run(program))
    }

    @Test
    fun `objects are compared by identity`() {
        val program = """
            class Thing(let id: Int)
            let a = Thing(1)
            let b = Thing(1)
            println(a == a)
            println(a == b)
        """
        assertEquals("true\nfalse\n", run(program))
    }

    @Test
    fun `extension functions`() {
        val program = """
            fn String.shout(): String = this.uppercase() + "!"
            fn String.whisper(): String = lowercase() + "..."
            fn Int.isEven(): Bool = this % 2 == 0
            fn List<T>.second<T>(): T = this[1]
            data User(name: String, age: Int)
            fn User.isAdult(): Bool = age >= 18

            println("hey".shout())
            println("HEY".whisper())
            println(4.isEven())
            println("hey" |> shout)
            println(shout("pipes"))
            println([10, 20, 30].second())
            println(User("Tim", 12).isAdult())
            println([1, 2, 3, 4].filter { it.isEven() })
        """
        assertEquals("HEY!\nhey...\ntrue\nHEY!\nPIPES!\n20\nfalse\n[2, 4]\n", run(program))
    }

    @Test
    fun `extensions with the same name on different types`() {
        val program = """
            fn String.describe(): String = "text: {this}"
            fn Int.describe(): String = "number: {this}"
            println("a".describe())
            println(5.describe())
        """
        assertEquals("text: a\nnumber: 5\n", run(program))
    }

    // ---- Errors ----

    @Test
    fun `classes must be open to be extended`() {
        assertContains(typeError("class A\nclass B : A()"), "'A' isn't open")
    }

    @Test
    fun `methods must be open to be overridden`() {
        val program = """
            open class A {
                fn f(): Int = 1
            }
            class B : A() {
                override fn f(): Int = 2
            }
        """
        assertContains(typeError(program), "'f' in A isn't open")
    }

    @Test
    fun `override is required`() {
        val program = """
            open class A {
                open fn f(): Int = 1
            }
            class B : A() {
                fn f(): Int = 2
            }
        """
        assertContains(typeError(program), "Mark it 'override'")
        assertContains(typeError("class A {\n  override fn f(): Int = 1\n}"), "doesn't override anything")
    }

    @Test
    fun `overrides must match`() {
        val program = """
            interface Shape {
                fn area(): Float
            }
            class Sq : Shape {
                override fn area(): Int = 1
            }
        """
        assertContains(typeError(program), "must match the version in Shape")
    }

    @Test
    fun `interface methods must be implemented`() {
        assertContains(typeError("interface Speaker {\n  fn speak(): String\n}\nclass Rock : Speaker"), "Rock must implement 'speak' from Speaker")
    }

    @Test
    fun `interfaces can't be created`() {
        assertContains(typeError("interface I {\n  fn f(): Int\n}\nlet x = I()"), "is an interface, so it can't be created")
    }

    @Test
    fun `let properties can't change`() {
        assertContains(typeError("class P(let x: Int)\nlet p = P(1)\np.x = 2"), "declared with 'let'")
        assertContains(typeError("class P(let x: Int) {\n  fn reset() { x = 0 }\n}"), "declared with 'let'")
    }

    @Test
    fun `data fields can't change`() {
        assertContains(typeError("data P(x: Int)\nlet p = P(1)\np.x = 2"), "Use copy(x = ...)")
    }

    @Test
    fun `plain constructor parameters are not properties`() {
        assertContains(typeError("class P(x: Int)\nprintln(P(1).x)"), "P has no member 'x'")
    }

    @Test
    fun `this outside a class`() {
        assertContains(typeError("println(this)"), "'this' can only be used inside a class or extension function")
    }

    @Test
    fun `subclass fits where the superclass is expected`() {
        val program = """
            open class Animal
            class Dog : Animal()
            fn feed(a: Animal): String = "fed"
            println(feed(Dog()))
        """
        assertEquals("fed\n", run(program))
        assertContains(typeError("open class Animal\nclass Dog : Animal()\nfn walk(d: Dog) { }\nwalk(Animal())"), "must be Dog, but got Animal")
    }
}
