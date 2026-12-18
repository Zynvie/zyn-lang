# A project's own Java files in src/: compiled with javac before the Zyn code, which can use them
export ZYN_HOME="$PWD/home"
export GIT_CEILING_DIRECTORIES="$PWD"
quiet() { grep -v '^Picked up\|^NOTE: Picked up' | tr -d '\r'; }
mkdir -p app/src/com/example/util && cd app
printf 'project {\n    name = "mixed"\n}\n' > build.zyn
cat > src/com/example/Greeter.java <<'Z'
package com.example;

import com.example.util.Shout;

public class Greeter {
    private final String name;

    public Greeter(String name) {
        this.name = name;
    }

    public String greet() {
        return Shout.loud("Hello, " + name);
    }
}
Z
cat > src/com/example/util/Shout.java <<'Z'
package com.example.util;

public class Shout {
    public static String loud(String text) {
        return text.toUpperCase() + "!";
    }
}
Z
cat > src/main.zyn <<'Z'
jimport com.example.Greeter

fn main() {
    println(Greeter("Zyn").greet())
}
Z
echo "== run"
$ZYN run 2>&1 | quiet
echo "== again: not compiled again"
$ZYN run 2>&1 | quiet
echo "== build"
$ZYN build 2>&1 | quiet
java -jar build/mixed-0.1.0.jar 2>&1 | quiet
echo "== a mistake in the Java"
sed 's/return text.toUpperCase/int n = "x"; return text.toUpperCase/' src/com/example/util/Shout.java > Shout.java && mv Shout.java src/com/example/util/Shout.java
$ZYN run > out.txt 2>&1
echo "run: $?"
quiet < out.txt
