# build.zyn's properties, java, resources, buildInfo and jar blocks, and zyn clean
export ZYN_HOME="$PWD/home"
# The project isn't in a git repository (the one this runs in is above it)
export GIT_CEILING_DIRECTORIES="$PWD"
quiet() { grep -v '^Picked up\|^NOTE: Picked up'; }
# A jar's files, with the JDK's jar (Windows' Git Bash has no unzip)
files() { jar tf "$1" | tr -d '\r'; }
mkdir -p app/src app/resources/docs && cd app
# buildFile [java version] [more of the resources block]
buildFile() {
cat > build.zyn <<Z
project {
    name = "settings"
    version = property("appVersion", "0.0.1")
}

java {
    version = ${1:-17}
}

resources {
    placeholder("greeting", property("greeting"))$2
}

buildInfo {
    let API_URL = "https://{property("region", "eu")}.example.com"
    let RETRIES = 3
}

jar {
    exclude("**/*.md")
    manifest("Implementation-Title", "Settings")
    sourcesJar = true
}
Z
}
buildFile
cat > src/main.zyn <<'Z'
import buildinfo.{NAME, VERSION, GROUP, COMMIT, API_URL, RETRIES}

fn main() {
    println("{NAME} {VERSION} {GROUP} {API_URL} {RETRIES} commit: {COMMIT != null}")
}
Z
printf 'name: ${name}\nversion: ${version}\ngreeting: ${greeting}\nleft: ${unknown} $notone ${\n' > resources/plugin.yml
echo '# Notes' > resources/docs/notes.md
printf 'binary\000${version}' > resources/data.bin

echo "== a property that isn't set"
$ZYN project > out 2>&1
echo "exit $?"
sed "s|$ZYN_HOME|ZYN_HOME|" out
echo "== from zyn.properties, the environment, and -P"
printf '# The project'"'"'s\ngreeting = hi from the file\n' > zyn.properties
$ZYN project | grep placeholder
ZYN_PROP_GREETING="hi from the environment" $ZYN project | grep placeholder
ZYN_PROP_GREETING="hi from the environment" $ZYN project -Pgreeting=hi | grep placeholder
echo "== the user's own properties come last"
mkdir -p "$ZYN_HOME" && printf 'region=us\ngreeting=hi from home\n' > "$ZYN_HOME/zyn.properties"
$ZYN project | grep 'placeholder\|buildInfo'
echo "== a mistake in zyn.properties"
echo 'oops' >> zyn.properties
$ZYN project 2>&1
echo "exit $?"
printf 'greeting=hi\n' > zyn.properties

echo "== buildinfo"
$ZYN run
$ZYN run --jvm -PappVersion=2.0 2>&1 | quiet
git init -q && git -c user.email=a@b.c -c user.name=a commit -q --allow-empty -m first
$ZYN run

echo "== the jar"
$ZYN build 2>&1 | quiet
files build/settings-0.0.1.jar | grep -v '^zyn/\|^zynproject/'
(mkdir -p unpacked && cd unpacked && jar xf ../build/settings-0.0.1.jar plugin.yml META-INF/MANIFEST.MF data.bin && tr -d '\r' < plugin.yml && tr -d '\r' < META-INF/MANIFEST.MF | grep -v '^$' && tr '\000' '0' < data.bin && echo)
files build/settings-0.0.1-sources.jar
java -jar build/settings-0.0.1.jar 2>&1 | quiet
echo "== the same code makes the same jar"
cp build/settings-0.0.1.jar first.jar
sleep 2
touch resources/plugin.yml src/main.zyn
$ZYN build > /dev/null 2>&1
cmp first.jar build/settings-0.0.1.jar && echo same

echo "== placeholders = false"
buildFile 17 '
    placeholders = false'
$ZYN build > /dev/null 2>&1
(cd unpacked && jar xf ../build/settings-0.0.1.jar plugin.yml && tr -d '\r' < plugin.yml | head -1)

echo "== a newer Java than there is"
buildFile 999
$ZYN run --jvm 2>&1 | quiet | grep -o 'Error: this project requires Java 999+'
echo "exit $?"
$ZYN run
echo "interpreted: $?"

echo "== zyn clean"
$ZYN clean
ls build 2>&1 | sed 's/.*: //'
$ZYN clean
