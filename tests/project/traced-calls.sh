# zyn run --trace shows the calls of the program's functions, the same interpreted, natively and on the JVM
cat > app.zyn <<'EOF'
import std.concurrent.{spawn}
import std.system.{exit}

data Money(cents: Int) {
    operator fn plus(other: Money): Money = Money(cents + other.cents)
    fn toString(): String = "${cents}"
}

interface Shape {
    fn area(): Float
    fn describe(): String = "area {area()}"
}

open class Base(let n: Int) : Shape {
    override fn area(): Float = 1.5
    open fn step(by: Int = 2): Int = n + by
}

class Derived : Base(3) {
    override fn step(by: Int): Int = super.step(by) * 2
}

class Account(let owner: String, let key: Secret<String>) {
    var balance = 0
    let label: String get() = "{owner}: {balance}"
    var cents: Int
        get() = balance * 100
        set(value) { balance = value / 100 }

    fn deposit(amount: Int) {
        check(amount)
        balance += amount
    }

    private fn check(amount: Int) {
        assert(amount > 0, "Not an amount: {amount}")
    }
}

class Node(let name: String) {
    var parent: Node? = null
    let children = mutableListOf<Node>()

    fn add(child: Node): Node {
        child.parent = this
        children.add(child)
        return child
    }
}

class Broken {
    fn toString(): String = panic("no text")
}

enum Level {
    Low, High
    fn next(): Level = if this == Low { High } else { Low }
}

object Registry {
    let names = mutableListOf<String>()
    fn register(name: String) { names.add(name) }
}

fn total(numbers: List<Int>): Int {
    var sum = 0
    for n in numbers {
        sum = add(sum, n)
    }
    return sum
}

fn add(a: Int, b: Int): Int = a + b
fn String.shout(): String = uppercase() + "!"
fn Account.report(): String = "report of {label}"
fn T.twice<T>(): List<T> = [this, this]
fn hello(name: String) { println("Hello, {name}") }
fn first<T>(items: List<T>): T? = if items.isEmpty() { null } else { items[0] }
fn size(value: Any?): Int = "{value}".length
fn many(a: Int, vararg rest: Int): Int = a + rest.size
fn named(a: Int, b: Int = a + 1): Int = a * b
fn give<R>(block: () -> R): R = block()
fn owner(account: Account): String = account.owner
fn takes(b: Broken): Int = listOf(b).size

@Memo
fn fib(n: Int): Int = if n < 2 { n } else { fib(n - 1) + fib(n - 2) }

fn outer(n: Int): Int {
    fn inner(k: Int): Int = k * 2
    return inner(n) + inner(1)
}

fn careful(n: Int): Int = runCatching({ risky(n) }).getOrElse(-1)

fn risky(n: Int): Int {
    defer { closing(n) }
    if n > 1 {
        panic("too risky")
    }
    return n
}

fn closing(n: Int) { assert(n > 0) }

fn leave() {
    println("leaving")
    done()
}

fn done() { exit(3) }

fn main() {
    println(total([2, 3]))
    hello("Ada")
    "a\nb\"c".shout()
    println(Money(5) + Money(6))
    Money(5).twice()
    let d = Derived()
    d.step()
    d.describe()
    d.twice()
    let a = Account("Bo", Secret("sk-123"))
    a.deposit(5)
    a.cents = 700
    println(a.cents)
    a.report()
    owner(a)
    outer(4)
    fib(3)
    first((1..100).toList())
    first(listOf<String>())
    size('\n')
    size(["a": 1])
    size("0123456789".repeat(20))
    many(1, 2, 3)
    named(3)
    give({ println("in a block") })
    give({ null })
    takes(Broken())
    careful(1)
    careful(2)
    Level.Low.next()
    Registry.register("x")
    let root = Node("root")
    root.add(Node("leaf"))
    [3, 1].map({ n -> named(n) })
    spawn({ add(5, 6) }).await()
    leave()
}
EOF
cat > fails.zyn <<'EOF'
fn price(n: Int): Int {
    assert(n > 0, "n must be positive")
    return n * 2
}

class Cart {
    var sum = 0
    fn add(n: Int) { sum += price(n) }
}

fn reset(cart: Cart) { cart.sum = 0 }

let cart = Cart()

beforeEach { reset(cart) }

test "adds" {
    cart.add(2)
    assert(cart.sum == 4)
}

test "fails" {
    price(3)
    cart.add(0)
}

fn main() {
    cart.add(0)
}
EOF

# (The interpreter's errors have a column too)
traced() {
    unset JAVA_TOOL_OPTIONS _JAVA_OPTIONS
    "$ZYN" "$@" > "$out" 2>&1
    echo "exit $?" >> "$out"
    sed -i.bak -e 's/\(--> [a-z]*\.zyn:[0-9]*\):[0-9]*$/\1/' -e '/^ *| *^$/d' "$out"
}
for mode in "" --native --jvm; do
    out="run$mode.txt"; traced run $mode --trace app.zyn &
    out="fails$mode.txt"; traced run $mode --trace fails.zyn &
    out="test$mode.txt"; traced test $mode --trace fails.zyn &
    out="only$mode.txt"; traced run $mode --trace=Money,add,Account.deposit app.zyn &
    wait
done
for what in run only fails test; do
    echo "== $what"
    cat "$what.txt"
    cmp "$what.txt" "$what--native.txt"
    cmp "$what.txt" "$what--jvm.txt"
done
echo "== what it prints, without the trace"
"$ZYN" run --trace app.zyn 2> trace.txt
"$ZYN" run --trace= app.zyn
echo "exit $?"
