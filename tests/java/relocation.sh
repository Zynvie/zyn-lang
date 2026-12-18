# relocate("from", "to") in the jar block: a library's package moved in the jar, in its classes, the program's,
# and service files. Class names in plain strings aren't
export ZYN_HOME="$PWD/home"
REPO="$PWD/repo"
here=$(pwd -W 2>/dev/null || pwd)
quiet() { grep -v '^Picked up\|^NOTE: Picked up\|^  Downloaded\|^Resolving' | tr -d '\r'; }
case "$here" in
    /*) repoUrl="file://$here/repo" ;;
    *) repoUrl="file:///$here/repo" ;;
esac
# A library, org.demo:shout:1.0: a class, an interface with a service, and a generic signature
mkdir -p lib/org/demo/shout lib/META-INF/services
cat > lib/org/demo/shout/Shout.java <<'J'
package org.demo.shout;

import java.util.List;
import java.util.ServiceLoader;

public class Shout {
    public static String loud(String text) {
        return text.toUpperCase() + "!";
    }

    public static List<Shout> many() {
        return List.of(new Shout());
    }

    public static String voice() {
        return ServiceLoader.load(Voice.class).findFirst().map(Voice::name).orElse("none");
    }

    public static String byName() {
        try {
            return Class.forName("org.demo.shout.Shout").getName();
        } catch (ClassNotFoundException e) {
            return "not found: " + e.getMessage();
        }
    }
}
J
printf 'package org.demo.shout;\n\npublic interface Voice {\n    String name();\n}\n' > lib/org/demo/shout/Voice.java
printf 'package org.demo.shout;\n\npublic class Deep implements Voice {\n    public String name() {\n        return "deep";\n    }\n}\n' > lib/org/demo/shout/Deep.java
echo 'org.demo.shout.Deep' > lib/META-INF/services/org.demo.shout.Voice
(cd lib && javac -d . org/demo/shout/*.java 2>&1 | quiet && mkdir -p "$REPO/org/demo/shout/1.0" && jar cf "$REPO/org/demo/shout/1.0/shout-1.0.jar" org/demo/shout/*.class META-INF/services)
printf '<project><modelVersion>4.0.0</modelVersion><groupId>org.demo</groupId><artifactId>shout</artifactId><version>1.0</version></project>\n' > "$REPO/org/demo/shout/1.0/shout-1.0.pom"
mkdir -p app/src && cd app
cat > src/main.zyn <<'Z'
jimport org.demo.shout.Shout

fn main() {
    println(Shout.loud("hello"))
    println(Shout.many().size)
    println(Shout.voice())
    println(Shout.byName())
}
Z
printf 'repositories {\n    maven("%s")\n}\n\ndependencies {\n    implementation("org.demo:shout:1.0")\n}\n\njar {\n    relocate("org.demo.shout", "dev.app.libs.shout")\n}\n' "$repoUrl" > build.zyn
echo "== zyn run: as it is"
$ZYN run 2>&1 | quiet
echo "== the jar: moved"
$ZYN build 2>&1 | quiet
jar tf build/app-0.1.0.jar | tr -d '\r' | grep 'shout\|Voice\|Deep' | LC_ALL=C sort
(mkdir -p unpacked && cd unpacked && jar xf ../build/app-0.1.0.jar META-INF/services && ls META-INF/services && cat META-INF/services/* | tr -d '\r')
java -jar build/app-0.1.0.jar 2>&1 | quiet
$ZYN project 2>&1 | grep relocate
echo "== mistakes"
printf 'jar {\n    relocate("org.demo.shout")\n}\n' > build.zyn
$ZYN project 2>&1 | quiet
printf 'jar {\n    relocate("org.demo.shout", "dev.app/libs")\n}\n' > build.zyn
$ZYN project 2>&1 | quiet
