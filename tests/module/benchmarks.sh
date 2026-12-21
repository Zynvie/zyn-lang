# zyn bench times the bench blocks (instead of main), and zyn run and zyn test leave them out
cat > fib.zyn <<'ZYN'
fn fib(n: Int): Int = if n < 2 { n } else { fib(n - 1) + fib(n - 2) }

bench "fib 10" {
    fib(10)
}

bench "a \"quoted\" \{name\}" {
    fib(5)
}

fn main() {
    println(fib(20))
}

test "fib" {
    assertEq(fib(10), 55)
}
ZYN
# Times vary: only the shape of each line is checked
$ZYN bench --time 0.05 fib.zyn | sed -E 's/ +[0-9][0-9.,]* (ns|µs|ms|s)\/run  ±[0-9.]+%  \([0-9,]+ runs?\)/ TIME/'
$ZYN bench --time 0.05 --only "fib 10" fib.zyn | sed -E 's/ +[0-9][0-9.,]* (ns|µs|ms|s)\/run  ±[0-9.]+%  \([0-9,]+ runs?\)/ TIME/'
$ZYN bench --only nope fib.zyn
echo "exit $?"
$ZYN run fib.zyn
$ZYN test fib.zyn
printf 'fn main() {}\n' > none.zyn
$ZYN bench none.zyn
printf 'bench "x" {}\nbench "x" {}\n' > twice.zyn
$ZYN check twice.zyn
echo "exit $?"
printf 'fn f() {\n    bench "y" {}\n}\n' > nested.zyn
$ZYN check nested.zyn
echo "exit $?"
