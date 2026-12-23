# An imported file's top-level values are the program's to work out, also when a comptime let uses the file
cat >main.zyn <<'Z'
import settings.{double, name}

comptime let SIX = double(3)

fn main() {
    println("{SIX} {name()}")
}
Z
cat >settings.zyn <<'Z'
import std.fs.{writeFile}

let NAME = writeFile("made.txt", "Ada").map({ _ -> "Ada" }).unwrap()

fn double(n: Int): Int = n * 2

fn name(): String = NAME
Z
$ZYN check main.zyn 2>&1
ls
$ZYN run main.zyn 2>&1
ls
# One that can't be worked out is an error only where it's needed
cat >late.zyn <<'Z'
import others.{double, first}

comptime let SIX = double(3)
comptime let FIRST = first()

fn main() {
    println("{SIX} {FIRST}")
}
Z
cat >others.zyn <<'Z'
let names: List<String> = []
let FIRST = names[0]

fn double(n: Int): Int = n * 2

fn first(): String = FIRST
Z
$ZYN check late.zyn 2>&1
