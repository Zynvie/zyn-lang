# exclude(...) (for one library's libraries, and everywhere), platform(...) BOMs, zyn deps --why and --outdated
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
# publish g:a:v [dependencies' XML] [packaging] [more POM XML]: a POM, and (for a jar) a jar with a marker file
publish() {
    g=${1%%:*}; rest=${1#*:}; a=${rest%%:*}; v=${rest#*:}
    dir="$REPO/$(echo "$g" | tr . /)/$a/$v"
    mkdir -p "$dir"
    printf '<project><modelVersion>4.0.0</modelVersion><groupId>%s</groupId><artifactId>%s</artifactId><version>%s</version><packaging>%s</packaging>%s<dependencies>%s</dependencies></project>\n' "$g" "$a" "$v" "${3:-jar}" "$4" "$2" > "$dir/$a-$v.pom"
    if [ "${3:-jar}" = jar ]; then
        rm -rf jarfiles && mkdir -p jarfiles/markers && echo "$a $v" > "jarfiles/markers/$a-$v.txt"
        (cd jarfiles && jar cf "$dir/$a-$v.jar" . 2>/dev/null)
        rm -rf jarfiles
    fi
    versions=""
    for d in "$REPO/$(echo "$g" | tr . /)/$a"/*/; do versions="$versions<version>$(basename "$d")</version>"; done
    echo "<metadata><groupId>$g</groupId><artifactId>$a</artifactId><versioning><versions>$versions</versions></versioning></metadata>" > "$REPO/$(echo "$g" | tr . /)/$a/maven-metadata.xml"
}
dep() { g=${1%%:*}; r=${1#*:}; a=${r%%:*}; v=${r#*:}; echo "<dependency><groupId>$g</groupId><artifactId>$a</artifactId><version>$v</version></dependency>"; }
markers() { jar tf "$1" | tr -d '\r' | grep -o 'markers/[^ ]*' | sed 's/markers\///; s/\.txt$//' | grep . | sort | tr '\n' ' '; echo; }

publish org.demo:log:1.0
publish org.demo:log:2.0
publish org.demo:json:1.0 "$(dep org.demo:log:1.0)"
publish org.demo:http:1.0 "$(dep org.demo:json:1.0)$(dep org.demo:log:1.0)"
publish org.demo:http:1.1-beta1 "$(dep org.demo:json:1.0)"
publish org.demo:http:1.2 "$(dep org.demo:json:1.0)"
publish org.demo:bom:1.0 "" pom "<dependencyManagement><dependencies>$(dep org.demo:json:1.0)$(dep org.demo:log:2.0)</dependencies></dependencyManagement>"
mkdir -p app/src && cd app
echo 'fn main() { println("hi") }' > src/main.zyn
appBuild() { printf 'repositories {\n    maven("%s")\n}\n\ndependencies {\n%s\n}\n' "$repoUrl" "$1" > build.zyn; }
echo "== without exclusions"
appBuild '    implementation("org.demo:http:1.0")'
$ZYN deps 2>&1 | tidy
echo "== zyn deps --why"
$ZYN deps --why org.demo:log 2>&1 | tidy
$ZYN deps --why json 2>&1 | tidy
$ZYN deps --why org.demo:nope 2>&1 | tidy
echo "== a library's library left out"
appBuild '    implementation("org.demo:http:1.0") {
        exclude("org.demo:json")
    }'
$ZYN deps 2>&1 | tidy
$ZYN project 2>&1 | grep implementation
echo "== left out everywhere"
appBuild '    implementation("org.demo:http:1.0")
    exclude("org.demo:log")'
$ZYN deps 2>&1 | tidy
$ZYN build > /dev/null 2>&1 && markers build/app-0.1.0.jar
echo "== a BOM: versions for libraries without one, and for libraries of libraries"
appBuild '    implementation(platform("org.demo:bom:1.0"))
    implementation("org.demo:json")'
$ZYN deps 2>&1 | tidy
$ZYN build > /dev/null 2>&1 && markers build/app-0.1.0.jar
echo "== zyn deps --outdated"
cd .. && mkdir -p words/src && cd words
echo 'fn word(): String = "hi"' > src/word.zyn
printf 'project {\n    name = "words"\n}\n' > build.zyn
git init -q && git add -A && commit -m "First" && git tag v1.0.0 && git tag v1.1.0 && git tag v2.0.0-rc1 && git tag latest
cd ../app
appBuild "    implementation(\"org.demo:http:1.0\")
    implementation(\"org.demo:log:2.0\")
    implementation(git(\"$url\", \"v1.0.0\"))"
$ZYN deps --outdated 2>&1 | tidy
appBuild '    implementation("org.demo:http:1.2")'
$ZYN deps --outdated 2>&1 | tidy
echo "== mistakes"
appBuild '    implementation("org.demo:json")'
$ZYN deps 2>&1 | tidy
appBuild '    implementation(files("x.jar")) {
        exclude("org.demo:json")
    }'
$ZYN deps 2>&1 | tidy
appBuild '    exclude("org.demo")'
$ZYN deps 2>&1 | tidy
appBuild '    implementation(platform("org.demo:bom"))'
$ZYN deps 2>&1 | tidy
$ZYN deps --outdated --offline 2>&1 | tidy
