# substitute(...) in the dependencies block: a Maven library replaced by local jars or another Maven library,
# wherever it is in the tree, and a git library replaced by a project in a folder
export ZYN_HOME="$PWD/home"
export GIT_CEILING_DIRECTORIES="$PWD"
# Git for Windows turns LF into CRLF (and says so) unless told not to
export GIT_CONFIG_COUNT=1 GIT_CONFIG_KEY_0=core.autocrlf GIT_CONFIG_VALUE_0=false
REPO="$PWD/repo"
here=$(pwd -W 2>/dev/null || pwd)
tidy() { grep -v '^Picked up\|^NOTE: Picked up\|^  Downloaded\|^Resolving' | tr -d '\r' | sed -e "s|$here|DIR|g" -e "s|$PWD|DIR|g" -e "s|file:///DIR|file://DIR|g" -e "s|$REPO|REPO|g"; }
commit() { git -c user.email=test@example.com -c user.name=Test commit -q "$@"; }
case "$here" in
    /*) repoUrl="file://$here/repo"; url="file://$here/words" ;;
    *) repoUrl="file:///$here/repo"; url="file:///$here/words" ;;
esac
# publish g:a:v [dependencies' XML]: a POM, and a jar with a marker file
publish() {
    g=${1%%:*}; rest=${1#*:}; a=${rest%%:*}; v=${rest#*:}
    dir="$REPO/$(echo "$g" | tr . /)/$a/$v"
    mkdir -p "$dir"
    printf '<project><modelVersion>4.0.0</modelVersion><groupId>%s</groupId><artifactId>%s</artifactId><version>%s</version><dependencies>%s</dependencies></project>\n' "$g" "$a" "$v" "$2" > "$dir/$a-$v.pom"
    rm -rf jarfiles && mkdir -p jarfiles/markers && echo "$a $v" > "jarfiles/markers/$a-$v.txt"
    (cd jarfiles && jar cf "$dir/$a-$v.jar" . 2>/dev/null)
    rm -rf jarfiles
}
dep() { g=${1%%:*}; r=${1#*:}; a=${r%%:*}; v=${r#*:}; echo "<dependency><groupId>$g</groupId><artifactId>$a</artifactId><version>$v</version></dependency>"; }
markers() { jar tf "$1" | tr -d '\r' | grep -o 'markers/[^ ]*' | sed 's/markers\///; s/\.txt$//' | sort | tr '\n' ' '; echo; }

publish org.demo:b:1.0
publish org.demo:b:2.0
publish org.demo:a:1.0 "$(dep org.demo:b:1.0)"
mkdir -p mine/markers && echo mine > mine/markers/my-b.txt && (cd mine && jar cf ../my-b.jar markers)
mkdir -p app/src && cd app
echo 'fn main() { println("hi") }' > src/main.zyn
appBuild() { printf 'repositories {\n    maven("%s")\n}\n\ndependencies {\n    implementation("org.demo:a:1.0")\n    %s\n}\n' "$repoUrl" "$1" > build.zyn; }
echo "== a library of a library, replaced by local jars"
appBuild 'substitute("org.demo:b", files("../my-b.jar"))'
$ZYN deps 2>&1 | tidy
$ZYN build > /dev/null 2>&1 && markers build/app-0.1.0.jar
grep 'org.demo:b' zyn.lock
$ZYN project 2>&1 | grep substitute | tidy
echo "== by another version"
appBuild 'substitute("org.demo:b", "org.demo:b:2.0")'
$ZYN deps 2>&1 | tidy
$ZYN build > /dev/null 2>&1 && markers build/app-0.1.0.jar
echo "== a library of build.zyn's"
printf 'repositories {\n    maven("%s")\n}\n\ndependencies {\n    implementation("org.demo:b:1.0")\n    substitute("org.demo:b", files("../my-b.jar"))\n}\n' "$repoUrl" > build.zyn
$ZYN deps 2>&1 | tidy
$ZYN build > /dev/null 2>&1 && markers build/app-0.1.0.jar
echo "== a git library, replaced by a folder"
cd .. && mkdir -p words/src && cd words
echo 'fn word(): String = "from git"' > src/word.zyn
printf 'project {\n    name = "words"\n}\n' > build.zyn
git init -q && git add -A && commit -m "First" && git tag v1
cd .. && cp -r words my-words && rm -rf my-words/.git && echo 'fn word(): String = "from my folder"' > my-words/src/word.zyn
cd app
printf 'import words.word.{word}\n\nfn main() {\n    println(word())\n}\n' > src/main.zyn
printf 'dependencies {\n    implementation(git("%s", "v1"))\n    substitute("%s", project("../my-words"))\n}\n' "$url" "$url" > build.zyn
$ZYN run 2>&1 | tidy
printf 'dependencies {\n    implementation(git("%s", "v1"))\n}\n' "$url" > build.zyn
$ZYN run 2>&1 | tidy
echo "== mistakes"
sub() { printf 'dependencies {\n    %s\n}\n' "$1" > build.zyn; $ZYN run 2>&1 | tidy; }
sub 'substitute("org.demo:b:1.0", files("../my-b.jar"))'
sub 'substitute("org.demo:b", project("../my-words"))'
sub 'substitute("https://example.com/words.git", files("../my-b.jar"))'
sub 'substitute("org.demo:b")'
printf 'repositories {\n    maven("%s")\n}\n\ndependencies {\n    implementation("org.demo:a:1.0")\n    substitute("org.demo:b", files("../nope.jar"))\n}\n' "$repoUrl" > build.zyn
$ZYN run 2>&1 | tidy
