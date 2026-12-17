# Maven dependencies from a repository made here (file:), resolved as Maven does: transitive dependencies, scopes,
# the nearest version winning, parent POMs with properties and managed versions, Gradle-style + versions, zyn.lock
export ZYN_HOME="$PWD/home"
REPO="$PWD/repo"
quiet() { grep -v '^Picked up\|^NOTE: Picked up'; }
# Libraries download in parallel, so in any order: these lines are sorted, and sizes left out
downloads() { grep '^  Downloaded' "$1" | sed 's/ ([^)]*)$//' | sort; grep -v '^  Downloaded' "$1" | quiet | sed "s|$REPO|REPO|g"; }

# publish g:a:v [dependencies' XML] [packaging] [more POM XML] [parent g:a:v]: a POM, and a jar with a marker file
publish() {
    g=${1%%:*}; rest=${1#*:}; a=${rest%%:*}; v=${rest#*:}
    dir="$REPO/$(echo "$g" | tr . /)/$a/$v"
    mkdir -p "$dir"
    parentXml=""
    if [ -n "$5" ]; then
        pg=${5%%:*}; pr=${5#*:}; pa=${pr%%:*}; pv=${pr#*:}
        parentXml="<parent><groupId>$pg</groupId><artifactId>$pa</artifactId><version>$pv</version></parent>"
    fi
    printf '<?xml version="1.0" encoding="UTF-8"?>\n<project xmlns="http://maven.apache.org/POM/4.0.0"><modelVersion>4.0.0</modelVersion>%s\n<groupId>%s</groupId><artifactId>%s</artifactId><version>%s</version><packaging>%s</packaging>\n%s<dependencies>%s</dependencies></project>\n' \
        "$parentXml" "$g" "$a" "$v" "${3:-jar}" "$4" "$2" > "$dir/$a-$v.pom"
    if [ "${3:-jar}" = jar ]; then
        rm -rf jarfiles && mkdir -p jarfiles/markers && echo "$a $v" > "jarfiles/markers/$a-$v.txt"
        if [ -d "extra-$a" ]; then cp -r "extra-$a"/. jarfiles/; fi
        (cd jarfiles && jar cf "$dir/$a-$v.jar" . 2>/dev/null)
        rm -rf jarfiles
    fi
    versions=""
    for d in "$REPO/$(echo "$g" | tr . /)/$a"/*/; do versions="$versions<version>$(basename "$d")</version>"; done
    echo "<metadata><groupId>$g</groupId><artifactId>$a</artifactId><versioning><versions>$versions</versions></versioning></metadata>" > "$REPO/$(echo "$g" | tr . /)/$a/maven-metadata.xml"
}
# dep g:a[:v] [scope] [optional]: a dependency's XML
dep() {
    g=${1%%:*}; r=${1#*:}; a=${r%%:*}; v=${r#*:}
    x="<dependency><groupId>$g</groupId><artifactId>$a</artifactId>"
    if [ "$v" != "$r" ]; then x="$x<version>$v</version>"; fi
    if [ -n "$2" ]; then x="$x<scope>$2</scope>"; fi
    if [ -n "$3" ]; then x="$x<optional>true</optional>"; fi
    echo "$x</dependency>"
}
# The libraries in a jar list, by their marker files
# A jar's files, with the JDK's jar (Windows' Git Bash has no unzip)
files() { jar tf "$1" | tr -d '\r'; }
markers() { for j in "$@"; do files "$j" | grep -o 'markers/[^ ]*' | sed 's/markers\///; s/\.txt$//'; done | sort | tr '\n' ' '; echo; }

publish org.demo:b:1.0
publish org.demo:b:2.0
publish org.demo:c:1.0
publish org.demo:t:1.0
publish org.demo:o:1.0
publish org.demo:f:1.0
# a depends on b (compile), c (runtime), t (test: not passed on) and o (optional: not passed on)
publish org.demo:a:1.0 "$(dep org.demo:b:1.0)$(dep org.demo:c:1.0 runtime)$(dep org.demo:t:1.0 test)$(dep org.demo:o:1.0 '' yes)"
# d → e → b:2.0, farther away than a → b:1.0: the nearest version wins
publish org.demo:e:1.0 "$(dep org.demo:b:2.0)"
publish org.demo:d:1.0 "$(dep org.demo:e:1.0)"
publish org.demo:api:1.0 "$(dep org.demo:f:1.0)"
# A parent POM with a property and a managed version
publish org.demo:parent:1.0 "" pom '<properties><fVersion>1.0</fVersion></properties><dependencyManagement><dependencies><dependency><groupId>org.demo</groupId><artifactId>f</artifactId><version>${fVersion}</version></dependency></dependencies></dependencyManagement>'
publish org.demo:child:1.0 "$(dep org.demo:f)" jar "" org.demo:parent:1.0
# A library with a service file and a signature (which only fits its own jar)
mkdir -p extra-greet/META-INF/services && echo demo.One > extra-greet/META-INF/services/demo.Plugin && echo signed > extra-greet/META-INF/LIB.SF
mkdir -p extra-other/META-INF/services && echo demo.Two > extra-other/META-INF/services/demo.Plugin
publish org.demo:greet:1.0
publish org.demo:other:1.0

mkdir -p app/src && cd app
cat > build.zyn <<Z
project {
    name = "app"
}

repositories {
    maven("file:$REPO/")
}

dependencies {
    implementation("org.demo:a:1.0")
    implementation("org.demo:d:1.0")
    compileOnly("org.demo:api:1.0")
    implementation("org.demo:child:1.0")
    implementation("org.demo:greet:1.0")
    implementation("org.demo:other:1.0")
}
Z
printf 'fn main() {\n    println("hi")\n}\n' > src/main.zyn
echo "== deps"
$ZYN deps > out 2>&1
echo "exit $?"
downloads out
grep -v '^inputs\|^#' zyn.lock | cut -d' ' -f1,2,5
echo "== build: the implementation libraries go into the jar"
$ZYN build 2>&1 | quiet
markers build/app-0.1.0.jar
(mkdir -p unpacked && cd unpacked && jar xf ../build/app-0.1.0.jar META-INF/services/demo.Plugin && tr -d '\r' < META-INF/services/demo.Plugin)
files build/app-0.1.0.jar | grep -c 'LIB.SF'
java -jar build/app-0.1.0.jar 2>&1 | quiet

echo "== the lock keeps the versions, and works without the repository"
mv "$REPO" "$REPO-gone"
$ZYN run > out 2>&1
echo "exit $?"
downloads out
echo "== on a new computer, locked jars are downloaded again"
mv "$REPO-gone" "$REPO"
rm -rf "$ZYN_HOME/maven"
$ZYN run > out 2>&1
downloads out
echo "== ... and checked"
rm -rf "$ZYN_HOME/maven"
mkdir -p ../extra-b && echo changed > ../extra-b/changed.txt
(cd .. && publish org.demo:b:1.0)
$ZYN run > out 2>&1
echo "exit $?"
downloads out
cd ..

echo "== + versions pick the newest match"
for v in 1.9 1.10 1.10.build.2-stable 2.0 26.3.build.99-stable 26.3.build.273-stable 26.3-pre-2.build.0-alpha; do publish "org.demo:v:$v"; done
for want in 26.3.build.+ 1.+ 2.+ 3.+; do
    rm -rf plus && mkdir -p plus/src && echo 'fn main() {}' > plus/src/main.zyn
    printf 'repositories {\n    maven("file:%s/")\n}\n\ndependencies {\n    implementation("org.demo:v:%s")\n}\n' "$REPO" "$want" > plus/build.zyn
    (cd plus && $ZYN deps 2>&1 | grep -v Downloaded | sed "s|$REPO|REPO|g")
done

echo "== a dependency that doesn't exist"
rm -rf none && mkdir -p none/src && echo 'fn main() {}' > none/src/main.zyn
printf 'repositories {\n    maven("file:%s/")\n}\n\ndependencies {\n    implementation("org.demo:a:1.0")\n    implementation("org.demo:nope:9.9")\n}\n' "$REPO" > none/build.zyn
cd none
$ZYN run > out 2>&1
echo "exit $?"
downloads out
ls zyn.lock 2>&1 | sed 's/.*: //'
