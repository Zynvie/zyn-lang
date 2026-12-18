# Zyn libraries used as source: project("../lib") and git("url", "ref"), imported by their project's name
export ZYN_HOME="$PWD/home"
export GIT_CEILING_DIRECTORIES="$PWD"
# Git for Windows turns LF into CRLF (and says so) unless told not to
export GIT_CONFIG_COUNT=1 GIT_CONFIG_KEY_0=core.autocrlf GIT_CONFIG_VALUE_0=false
here=$(pwd -W 2>/dev/null || pwd)
tidy() { grep -v '^Picked up\|^NOTE: Picked up' | tr -d '\r' | sed -e "s|$here|DIR|g" -e "s|$PWD|DIR|g" -e "s|file:///DIR|file://DIR|g" -e 's|git [0-9a-f]\{40\}|git COMMIT|'; }
commit() { git -c user.email=test@example.com -c user.name=Test commit -q "$@"; }
case "$here" in
    /*) url="file://$here/text-utils" ;;
    *) url="file:///$here/text-utils" ;;
esac
mkdir -p text-utils/src/inner colors/src app/src
printf 'project {\n    name = "text-utils"\n}\n\ndependencies {\n    implementation(project("../colors"))\n}\n' > text-utils/build.zyn
cat > text-utils/src/strings.zyn <<'Z'
import inner.helper.{exclaim}
import colors.names.{favorite}

fn shout(text: String): String = exclaim(text.uppercase()) + " (in {favorite()})"
Z
echo 'fn exclaim(text: String): String = text + "!"' > text-utils/src/inner/helper.zyn
printf 'project {\n    name = "colors"\n}\n' > colors/build.zyn
echo 'fn favorite(): String = "green"' > colors/src/names.zyn
cat > app/src/main.zyn <<'Z'
import text_utils.strings.{shout}

fn main() {
    println(shout("hello"))
}
Z
appBuild() { printf 'project {\n    name = "app"\n}\n\ndependencies {\n    implementation(%s)\n}\n' "$1" > build.zyn; }
cd app
echo "== a library in another folder (and its library)"
appBuild 'project("../text-utils")'
$ZYN run 2>&1 | tidy
$ZYN run --jvm 2>&1 | tidy
$ZYN build --native > /dev/null 2>&1 && ./build/app | tidy
$ZYN project 2>&1 | grep implementation | tidy
echo "== a git library at a tag"
cd ../text-utils
printf 'project {\n    name = "text-utils"\n}\n' > build.zyn
printf 'import inner.helper.{exclaim}\n\nfn shout(text: String): String = exclaim(text.uppercase())\n' > src/strings.zyn
git init -q && git add -A && commit -m "First" && git tag v1
sed 's/+ "!"/+ "!!"/' src/inner/helper.zyn > h && mv h src/inner/helper.zyn && commit -am "Louder"
cd ../app
appBuild "git(\"$url\", \"v1\")"
$ZYN run 2>&1 | tidy
grep -v '^#' zyn.lock | tidy
echo "== locked: not fetched again"
$ZYN run 2>&1 | tidy
echo "== the default branch"
appBuild "git(\"$url\")"
$ZYN run 2>&1 | tidy
grep '^git' zyn.lock | tidy
echo "== mistakes"
appBuild "git(\"$url\", \"v9\")"
$ZYN run 2>&1 | tidy
appBuild 'project("../colors/src")'
$ZYN run 2>&1 | tidy
appBuild 'project("../text-utils")'
printf 'project {\n    name = "text-utils"\n}\n\ndependencies {\n    implementation(project("../colors"))\n}\n' > ../text-utils/build.zyn
printf 'project {\n    name = "colors"\n}\n\ndependencies {\n    implementation(project("../text-utils"))\n}\n' > ../colors/build.zyn
$ZYN run 2>&1 | tidy
appBuild 'git("text-utils")'
$ZYN run 2>&1 | tidy
printf 'project {\n    name = "app"\n}\n\ndependencies {\n    compileOnly(project("../colors"))\n}\n' > build.zyn
$ZYN run 2>&1 | tidy
echo "== a runtime error in a library shows its line of code (interpreted, and on the JVM)"
printf 'project {\n    name = "colors"\n}\n' > ../colors/build.zyn
printf 'fn favorite(): String = "green"\n\nfn pick(n: Int): String = ["red", "green"][n]\n' > ../colors/src/names.zyn
appBuild 'project("../colors")'
printf 'import colors.names.{pick}\n\nfn main() {\n    println(pick(5))\n}\n' > src/main.zyn
$ZYN run 2>&1 | tidy
$ZYN run --jvm 2>&1 | tidy
