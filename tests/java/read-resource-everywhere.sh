# readResource and readResourceText read resources/ in the interpreter, natively (built into the program, so it
# runs from anywhere) and on the JVM (from the jar), with a project's placeholders filled in everywhere
export ZYN_HOME="$PWD/home"
export GIT_CEILING_DIRECTORIES="$PWD"
quiet() { grep -v '^Picked up\|^NOTE: Picked up' | tr -d '\r'; }
mkdir -p app/src app/resources/images single/resources && cd app
cat > build.zyn <<'Z'
project {
    name = "res"
    version = "1.0.0"
}
Z
cat > src/main.zyn <<'Z'
import std.fs.{readResource, readResourceText}

fn main() {
    print(readResourceText("greeting.txt").unwrap())
    println(readResource("images/logo.bin").unwrap().toList())
    println(readResource("nothing.txt"))
}

test "resources" {
    assertEq(readResourceText("greeting.txt").unwrap(), "Hello from res 1.0.0\n")
}
Z
echo 'Hello from ${name} ${version}' > resources/greeting.txt
printf '\001\002\000\377' > resources/images/logo.bin
for mode in "" --native --jvm; do
    echo "== run ${mode:-interpreted}"
    $ZYN run $mode 2>&1 | quiet
done
echo "== test --native"
$ZYN test --native 2>&1 | quiet
echo "== the jar and the native program, run from another folder"
$ZYN build > /dev/null 2>&1
$ZYN build --native -o build/res > /dev/null 2>&1
mkdir -p ../away && cd ../away
java -jar ../app/build/res-1.0.0.jar 2>&1 | quiet
../app/build/res
echo "== a file outside a project: the resources folder next to it, as it is"
cd ../single
cat > main.zyn <<'Z'
import std.fs.{readResourceText}

fn main() {
    print(readResourceText("note.txt").unwrap())
}
Z
echo 'A note: ${name}' > resources/note.txt
for mode in "" --native --jvm; do
    $ZYN run $mode main.zyn 2>&1 | quiet
done
