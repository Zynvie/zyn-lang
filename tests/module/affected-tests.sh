# zyn test --changed and --affected-by: only the test files a change affects (changed, or importing a changed file)
mkdir -p shop/src/util && cd shop
printf 'project {\n    name = "shop"\n}\n' > build.zyn
cat > src/util/money.zyn <<'ZYN'
fn cents(x: Int): String = "{x / 100}.{x % 100}"
ZYN
cat > src/util/text.zyn <<'ZYN'
fn shout(s: String): String = s.uppercase()
ZYN
cat > src/cart.zyn <<'ZYN'
import util.money.{cents}

fn total(xs: List<Int>): String = cents(xs.sum())

test "total" { assert(total([150, 250]) == "4.0") }
ZYN
cat > src/greet.zyn <<'ZYN'
/// Shouts.
///
/// ```zyn
/// import util.text.{shout}
/// assert(shout("a") == "A")
/// ```
fn hello() {}

test "greet" { assert(true) }
ZYN
cat > src/checkout.zyn <<'ZYN'
import cart.{total}

test "checkout" { assert(total([100]) == "1.0") }
ZYN
echo "money:"
$ZYN test --affected-by src/util/money.zyn --list
echo "text (through a doc example):"
$ZYN test --affected-by src/util/text.zyn --list
echo "build.zyn:"
$ZYN test --affected-by build.zyn --list
$ZYN test --affected-by src/util/money.zyn
echo "exit $?"
$ZYN test --list 2>&1 | head -1
echo "exit $?"
git init -q . && git -c core.autocrlf=false add -A && git -c user.email=a@b -c user.name=a commit -qm init
$ZYN test --changed
echo "exit $?"
echo "// more" >> src/util/text.zyn
$ZYN test --changed
echo "exit $?"
