# zyn profile runs a program and shows which of its functions took the time, interpreted, natively and on the JVM.
# The times differ each time, so only the big one's place is checked, and which calls were counted
mkdir -p lib
cat > lib/words.zyn <<'EOF'
let KNOWN = listOf("a", "b")

fn isKnown(word: String): Bool = KNOWN.contains(word)
EOF
cat > app.zyn <<'EOF'
import lib.words.{isKnown}
import std.concurrent.{spawn}
import std.system.{args, exit}
import std.time.{milliseconds, sleep}

class Counter {
    var count = 0
    var half: Int
        get() = count / 2
        set(value) { count = value * 2 }

    fn add(n: Int): Int {
        count += n
        return burn(n)
    }
}

let SIZE = (args().getOrNull(0)?.toIntOrNull() ?? 1) * 400

// Takes much longer than everything else together
fn burn(times: Int): Int {
    var x = 7
    for i in 1..times * SIZE {
        x = (x * 31 + i) % 1000003
    }
    return x
}

fn fib(n: Int): Int = if n < 2 { n } else { fib(n - 1) + fib(n - 2) }
fn isEven(n: Int): Bool = n == 0 || isOdd(n - 1)
fn isOdd(n: Int): Bool = n != 0 && isEven(n - 1)

fn fails(n: Int): Int {
    if n == 0 {
        panic("no more")
    }
    return fails(n - 1)
}

fn main() {
    let counter = Counter()
    for i in 1..30 {
        counter.add(i)
    }
    counter.half = counter.half + 1
    println("{counter.count} {fib(10)} {isEven(10)} {isKnown("b")}")
    println(runCatching({ fails(3) }).isErr())
    println(["1", "2"].map({ s -> isKnown(s) }))
    spawn({ burn(2) }).await()
    sleep(20.milliseconds)
    if args().contains("exit") {
        exit(3)
    }
    if args().contains("fail") {
        fails(1)
    }
}
EOF

# The report, with its times left out: which function took the most, then the functions with their calls, by name
masked() {
    sed -E -e 's/[0-9.]+ (ns|µs|ms|s|min)/TIME/g' -e 's/ +[0-9]+%/ %/g' "$1" > lines.txt
    grep "^Profile of" lines.txt
    awk '/own time/ { table = 1; next } table && NF > 1 { sub(/^ *TIME % *TIME %/, ""); print "first:", $0; exit }' lines.txt | tr -s ' '
    awk '/own time/ { table = 1; next } /^Where/ { table = 0 } table && NF > 1 { sub(/^ *TIME % *TIME %/, ""); print }' lines.txt | tr -s ' ' | LC_ALL=C sort
    echo "calls:"
    awk '/^Where/ { calls = 1; next } calls && NF > 1' lines.txt | sed -E -e 's/^ *TIME %//' | LC_ALL=C sort
}

for how in "" --native --jvm; do
    # (The compiled ones are faster, so they do more)
    size=$([ -z "$how" ] && echo 1 || echo 200)
    "$ZYN" profile $how --all app.zyn $size > "out$how.txt" 2> "report$how.txt"
    echo "exit $?"
done
cat out.txt
masked report.txt
cmp out.txt out--native.txt && cmp out.txt out--jvm.txt
masked report.txt | sed 1d > a.txt
for how in --native --jvm; do
    # (Not head -1: with its output closed early, sort never ends in Git Bash)
    masked "report$how.txt" | sed -n 1p
    masked "report$how.txt" | sed 1d | diff a.txt - && echo "the same calls"
done

echo "== without --all"
"$ZYN" profile app.zyn 2>&1 | tail -1

echo "== exit() and errors"
for how in "" --native --jvm; do
    "$ZYN" profile $how app.zyn 1 exit > out.txt 2> report.txt
    echo "exit $? $(grep -c "^Profile of" report.txt) $(grep -c "burn (app.zyn:21)" report.txt)"
    "$ZYN" profile $how app.zyn 1 fail > out.txt 2> report.txt
    echo "exit $? $(grep -c "^Profile of" report.txt) $(grep -c "burn (app.zyn:21)" report.txt)"
    grep "Runtime error" report.txt
done

echo "== in a project"
mkdir -p project/src
echo 'project { name = "demo" }' > project/build.zyn
printf 'fn work(): Int = (1..50000).sum()\nfn main() {\n    println(work())\n}\n' > project/src/main.zyn
(cd project && "$ZYN" profile 2>&1 | sed -E -e 's/[0-9.]+ (ns|µs|ms|s)/TIME/g' | grep -o "1250025000\|Profile of.*\|work (.*")

echo "== mistakes"
"$ZYN" profile
echo "exit $?"
"$ZYN" profile missing.zyn
echo "exit $?"
