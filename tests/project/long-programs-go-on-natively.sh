# zyn run interprets a program, and builds it in the background once it has been busy for a while. The native program
# then goes on where the interpreter is. ZYN_SWITCH_AT=N does that before the Nth thing the program does
ZYN_SWITCH_LOG=1
export ZYN_SWITCH_LOG
cat >steps.zyn <<'Z'
import std.fs.{appendFile, deleteFile, readFile, writeFile}
import std.io.{readLine}
import std.random.{randomInt}
import std.system.{args, env, executablePath, exit}
import std.time.{now}

class Entry(let name: String, var visits: Int)

fn main() {
    let begun = now()
    let entries = mutableMapOf<String, Entry>()
    writeFile("log.txt", "begun\n")
    while true {
        let name = readLine() ?? break
        entries.getOrPut(name, { -> Entry(name, 0) }).visits += 1
        appendFile("log.txt", "{name}\n")
        println("{name}: {entries[name]?.visits} {readFile("log.txt").unwrap().lines().size}")
    }
    let numbers = (1..5).map({ _ -> randomInt(1000) })
    eprintln("{args()} {env("GREETING") ?? "no greeting"} {(executablePath() ?? "").endsWith(".zyn")}")
    appendFile("log.txt", "{numbers}\n")
    println(readFile("log.txt").unwrap().contains("{numbers}"))
    println(now() >= begun)
    print("no line break")
    deleteFile("log.txt")
    defer {
        println(", bye")
    }
    exit(entries.size)
}
Z
steps() {
    printf 'ada\nbob\nada\nlast' | GREETING=hi "$ZYN" run "$@" steps.zyn one 'two 2'
    echo "exit code $?"
}
steps --interpret >interpreted.out 2>interpreted.err
cat interpreted.out interpreted.err
for n in 0 1 2 3 4 5 8 13 16 21 24 26; do
    ZYN_SWITCH_AT=$n steps >out 2>err
    grep native err
    sed '/^(native/d' err | cmp - interpreted.err && cmp out interpreted.out
done
# (A variable set for a call of a shell function stays set in some shells)
unset ZYN_SWITCH_AT
echo "The next time:"
steps 2>&1 >out | grep native
cmp out interpreted.out
steps --interpret 2>&1 | grep native

echo "By itself:"
cat >busy.zyn <<'Z'
import std.fs.{appendFile}

fn fib(n: Int): Int = if n < 2 { n } else { fib(n - 1) + fib(n - 2) }

fn main() {
    var sum = 0
    for i in 1..160 {
        sum += fib(20) + i
        if i % 40 == 0 {
            appendFile("busy.txt", "{i} ")
            println("{i} {sum}")
        }
    }
    let xs = [1, 2, 3]
    println(xs[sum % 2 + 4])
}
Z
"$ZYN" run busy.zyn 2>&1 | sed 's/after [0-9]* calls/after some calls/; s/busy.zyn:15:[0-9]*/busy.zyn:15/; /^ *| *^$/d'
cat busy.txt
echo
echo "Once it has changed:"
sed 's/160/40/; s/fib(20)/fib(2)/' busy.zyn >changed.zyn
mv changed.zyn busy.zyn
"$ZYN" run busy.zyn 2>&1 | head -1

echo "With a task, it stays:"
cat >task.zyn <<'Z'
import std.concurrent.{spawn}

fn main() {
    println("before")
    let task = spawn { 42 }
    println("after {task.await()}")
}
Z
ZYN_SWITCH_AT=2 "$ZYN" run task.zyn
ZYN_SWITCH_AT=1 "$ZYN" run task.zyn
