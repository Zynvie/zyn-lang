# Strict mode (project { strict = true } or --strict: warnings are errors), zyn check of a whole project, and the
# JUnit reports zyn test writes to build/test-results
mkdir -p app/src/util && cd app
printf 'project {\n    name = "app"\n}\n' > build.zyn
printf 'import util.sums.{total}\n\nfn main() {\n    let unused = 1\n    println(total([1, 2]))\n}\n' > src/main.zyn
cat > src/util/sums.zyn <<'Z'
fn total(xs: List<Int>): Int {
    var sum = 0
    for x in xs {
        sum += x
    }
    return sum
}

test "adds up" {
    assertEq(total([1, 2, 3]), 6)
}

test "is wrong <on purpose>" {
    println("checking & more")
    assertEq(total([1]), 2)
}
Z
echo "--- check"
$ZYN check
echo "check: $?"
$ZYN check --strict
echo "check --strict: $?"
$ZYN run --strict
echo "run --strict: $?"
$ZYN run
echo "run: $?"
printf 'project {\n    name = "app"\n    strict = true\n}\n' > build.zyn
$ZYN build
echo "build (strict project): $?"
$ZYN check src/main.zyn
echo "check a file (strict project): $?"
$ZYN project | grep strict
echo "--- reports"
$ZYN test > /dev/null
echo "test: $?"
ls build/test-results
cat build/test-results/TEST-util.sums.xml
printf 'fn broken(): Int = "no"\n\ntest "broken" {\n    assertEq(broken(), 1)\n}\n' > src/util/broken.zyn
$ZYN test > /dev/null 2>&1
echo "test: $?"
ls build/test-results
cat build/test-results/TEST-util.broken.xml
echo "--- a bad setting"
printf 'project {\n    name = "app"\n    strict = "yes"\n}\n' > build.zyn
$ZYN run
echo "run: $?"
