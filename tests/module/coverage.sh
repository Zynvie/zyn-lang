# zyn test --coverage: the lines of functions, methods, init blocks and lambdas that the tests ran, and LCOV
cat > shop.zyn <<'ZYN'
data Box(n: Int)

fn Box.twice(): Int = n * 2

class Counter(var count: Int) {
    init {
        println("made")
    }
    fn add(): Int {
        count += 1
        return count
    }
}

fn describe(x: Int): String {
    if x > 100 {
        return "big"
    }
    let doubled = [1, 2].map({ p ->
        p * 2
    })
    return match x {
        0 -> "zero"
        _ -> "small {doubled.size}"
    }
}

fn unused(): Int {
    return 1
}

test "some" {
    assert(describe(0) == "zero")
    assert(Box(2).twice() == 4)
    assert(Counter(0).add() == 1)
}
ZYN
$ZYN test --coverage shop.zyn
echo "exit $?"
cat .zyn/coverage/lcov.info | sed 's|^SF:.*/|SF:|'
$ZYN test --coverage --native shop.zyn 2>&1 | head -1
