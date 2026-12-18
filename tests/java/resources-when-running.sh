# zyn run and zyn test on the JVM have resources/ on the classpath, as zyn build's jar has it inside
export ZYN_HOME="$PWD/home"
export GIT_CEILING_DIRECTORIES="$PWD"
quiet() { grep -v '^Picked up\|^NOTE: Picked up' | tr -d '\r'; }
mkdir -p app/src app/resources/texts single/resources && cd app
cat > build.zyn <<'Z'
project {
    name = "res"
    version = "1.0.0"
}
Z
cat > src/main.zyn <<'Z'
jimport java.lang.Thread
jimport java.util.Scanner

// A resource's first line
fn resource(name: String): String {
    let stream = Thread.currentThread().getContextClassLoader().getResourceAsStream(name)
    return if stream == null { "(no {name})" } else { Scanner(stream).nextLine() }
}

fn main() {
    println(resource("texts/greeting.txt"))
}

test "the resource is there" {
    assertEq(resource("texts/greeting.txt"), "Hello from res 1.0.0")
}
Z
echo 'Hello from ${name} ${version}' > resources/texts/greeting.txt
echo "== run: placeholders filled in, as in the jar"
$ZYN run 2>&1 | quiet
echo "== test"
$ZYN test 2>&1 | quiet
echo "== build"
$ZYN build 2>&1 | quiet
java -jar build/res-1.0.0.jar 2>&1 | quiet
echo "== a file outside a project: the resources folder next to it, as it is"
cd ../single
sed 's|texts/greeting.txt|note.txt|' ../app/src/main.zyn | grep -v assertEq > main.zyn
echo 'A note: ${name}' > resources/note.txt
$ZYN run main.zyn 2>&1 | quiet
