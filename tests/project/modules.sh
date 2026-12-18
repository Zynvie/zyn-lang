# A project with modules: modules("core", "app") in the root build.zyn, project(":core"), zyn <command> :name,
# one zyn.lock and zyn.properties for all of them, and runtimeOnly
export ZYN_HOME="$PWD/home"
export GIT_CEILING_DIRECTORIES="$PWD"
# Git for Windows turns LF into CRLF (and says so) unless told not to
export GIT_CONFIG_COUNT=1 GIT_CONFIG_KEY_0=core.autocrlf GIT_CONFIG_VALUE_0=false
here=$(pwd -W 2>/dev/null || pwd)
tidy() { grep -v '^Picked up\|^NOTE: Picked up' | tr -d '\r' | sed -e "s|$here|DIR|g" -e "s|$PWD|DIR|g" -e "s|file:///DIR|file://DIR|g" -e 's|git [0-9a-f]\{40\}|git COMMIT|'; }
commit() { git -c user.email=test@example.com -c user.name=Test commit -q "$@"; }
case "$here" in
    /*) url="file://$here/words" ;;
    *) url="file:///$here/words" ;;
esac
mkdir -p words/src && cd words
echo 'fn cheer(): String = "Enjoy"' > src/cheer.zyn
printf 'project {\n    name = "words"\n}\n' > build.zyn
git init -q && git add -A && commit -m "First" && git tag v1
cd ..
mkdir -p shop/core/src shop/app/src && cd shop
printf 'project {\n    name = "shop"\n    version = "2.0.0"\n}\n\nmodules("core", "app")\n' > build.zyn
echo 'greeting=Welcome' > zyn.properties
: > core/build.zyn
echo 'fn price(cents: Int): String = "{cents / 100}.{cents % 100}"' > core/src/money.zyn
printf 'import money.{price}\n\ntest "prices" {\n    assertEq(price(1250), "12.50")\n}\n' > core/src/money_test.zyn
cat > app/build.zyn <<Z
dependencies {
    implementation(project(":core"))
    implementation(git("$url", "v1"))
}

buildInfo {
    let GREETING = property("greeting")
}
Z
cat > app/src/main.zyn <<'Z'
import core.money.{price}
import words.cheer.{cheer}
import buildinfo.{GREETING, VERSION}

fn main() {
    println("{GREETING}! Version {VERSION}: that's {price(1999)}. {cheer()}")
}
Z
echo "== one module"
$ZYN run :app 2>&1 | tidy
$ZYN test :core 2>&1 | tidy
echo "== in a module's folder"
(cd app && $ZYN run 2>&1 | tidy)
(cd app && $ZYN project 2>&1 | tidy)
echo "== every module"
$ZYN test 2>&1 | tidy
$ZYN build 2>&1 | tidy
$ZYN build :app --native > /dev/null 2>&1 && ./app/build/app | tidy
$ZYN project 2>&1 | grep module | tidy
echo "== one zyn.lock"
ls app core | grep lock
grep -v '^#' zyn.lock | tidy
echo "== mistakes"
$ZYN run 2>&1 | tidy
$ZYN run :nope 2>&1 | tidy
printf 'dependencies {\n    implementation(project(":cor"))\n}\n' > app/build.zyn
$ZYN run :app 2>&1 | tidy
printf 'dependencies {\n    implementation(project(":core"))\n}\n' > app/build.zyn
printf 'modules("x")\n' > core/build.zyn
$ZYN run :app 2>&1 | tidy
: > core/build.zyn
printf 'modules("core", "app", "web")\n' > build.zyn
$ZYN run :app 2>&1 | tidy
printf 'modules("core", "core")\n' > build.zyn
$ZYN project 2>&1 | tidy
printf 'dependencies {\n    implementation(project(":core"))\n}\n' > ../words/build.zyn
(cd ../words && $ZYN project 2>&1 | tidy)
echo "== runtimeOnly: on the classpath when running, but not when compiling"
cd .. && mkdir -p hidden/demo runtime/src && cd runtime
printf 'package demo;\n\npublic class Hidden {\n}\n' > ../hidden/demo/Hidden.java
(cd ../hidden && javac -d . demo/Hidden.java && jar cf ../hidden.jar demo/Hidden.class)
printf 'dependencies {\n    runtimeOnly(files("../hidden.jar"))\n}\n' > build.zyn
cat > src/main.zyn <<'Z'
jimport java.lang.Class as JClass

fn main() {
    println(JClass.forName("demo.Hidden").getSimpleName())
}
Z
$ZYN run 2>&1 | tidy
$ZYN project 2>&1 | grep runtimeOnly | tidy
printf 'jimport demo.Hidden\n\nfn main() {\n}\n' > src/main.zyn
$ZYN run 2>&1 | tidy
