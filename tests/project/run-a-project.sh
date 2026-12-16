printf 'project {\n    name = "greeter"\n    version = "1.2.0"\n}\n' > build.zyn
mkdir -p src/util
cat > src/main.zyn <<'Z'
import util.names.{everyone}

fn main(args: List<String>) {
    println("Hello, {everyone()} {args}")
}
Z
printf 'fn everyone(): String = "all"\n\ntest "names" {\n    assertEq(everyone(), "all")\n}\n\ntest "fails" {\n    assertEq(everyone(), "some")\n}\n' > src/util/names.zyn
$ZYN run a b
echo "run: $?"
cd src/util
$ZYN run -- --x
echo "inside: $?"
cd ../..
$ZYN test
echo "test: $?"
$ZYN test --only names
echo "only: $?"
