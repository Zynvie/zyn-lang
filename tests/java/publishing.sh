# zyn publish: a library (two files with the same name in different folders), its POM, checksums and
# maven-metadata.xml, snapshots, ~/.m2, a Zyn program and a Java one using it, and credentials for private
# repositories (over HTTP, for publishing and for downloading)
export ZYN_HOME="$PWD/home"
export HOME="$PWD/userhome"
export GIT_CEILING_DIRECTORIES="$PWD"
# Git for Windows turns LF into CRLF (and says so) unless told not to
export GIT_CONFIG_COUNT=1 GIT_CONFIG_KEY_0=core.autocrlf GIT_CONFIG_VALUE_0=false
here=$(pwd -W 2>/dev/null || pwd)
case "$here" in
    /*) fileUrl="file://$here" ;;
    *) fileUrl="file:///$here" ;;
esac
tidy() {
    grep -v '^Picked up\|^NOTE: Picked up\|^  Downloaded\|^Resolving\|^Downloading' | tr -d '\r' | sed -e "s|$here|DIR|g" -e "s|$PWD|DIR|g" -e "s|file:///DIR|file://DIR|g" \
        -e 's|[0-9]\{14\}|TIME|g' -e 's|[0-9]\{8\}\.[0-9]\{6\}|STAMP|g' -e "s|localhost:[0-9]*|localhost:PORT|g"
}
files() { (cd "$1" && find . -type f | sed 's|^\./||' | LC_ALL=C sort); }

# Libraries others use: org.demo:log:1.0 and org.demo:api:1.0, and a BOM
mkdir -p empty repo/org/demo/bom/1.0
for a in log api; do
    mkdir -p repo/org/demo/$a/1.0
    printf '<project><modelVersion>4.0.0</modelVersion><groupId>org.demo</groupId><artifactId>%s</artifactId><version>1.0</version></project>\n' $a > repo/org/demo/$a/1.0/$a-1.0.pom
    (cd empty && jar cf ../repo/org/demo/$a/1.0/$a-1.0.jar . 2>/dev/null)
done
printf '<project><modelVersion>4.0.0</modelVersion><groupId>org.demo</groupId><artifactId>bom</artifactId><version>1.0</version><packaging>pom</packaging><dependencyManagement><dependencies><dependency><groupId>org.demo</groupId><artifactId>log</artifactId><version>1.0</version></dependency></dependencies></dependencyManagement></project>\n' > repo/org/demo/bom/1.0/bom-1.0.pom

mkdir -p lib/src/text lib/src/fmt && cd lib
echo 'fn shout(s: String): String = s.uppercase() + "!"' > src/text/util.zyn
printf 'import text.util.{shout}\n\nfn banner(s: String): String = "== " + shout(s) + " =="\n' > src/fmt/util.zyn
printf 'test "banner" {\n    assertEq(1, 1)\n}\n' > src/fmt/tests.zyn
libBuild() {
    printf 'project {\n    group = "%s"\n    version = "%s"\n}\n\nrepositories {\n    maven("%s/repo")\n}\n\ndependencies {\n    implementation(platform("org.demo:bom:1.0"))\n    implementation("org.demo:log") {\n        exclude("org.demo:other")\n    }\n    compileOnly("org.demo:api:1.0")\n}\n%s' "$1" "$2" "$fileUrl" "$3" > build.zyn
}

echo "== no publishing block"
libBuild dev.example 1.0.0 ""
$ZYN publish 2>&1 | tidy

echo "== no group"
libBuild zynproject 1.0.0 'publishing {
    mavenLocal()
}
'
$ZYN publish 2>&1 | tidy

echo "== nowhere to publish to"
libBuild dev.example 1.0.0 'publishing {
    description = "Text helpers"
}
'
$ZYN publish 2>&1 | tidy

echo "== published to a folder and ~/.m2"
libBuild dev.example 1.0.0 "publishing {
    artifactId = \"text-helpers\"
    description = \"Text helpers\"
    url = \"https://example.com/text-helpers\"
    license(\"MIT\", \"https://opensource.org/licenses/MIT\")
    developer(\"Ada\", \"ada@example.com\")
    repository(\"$fileUrl/published\")
    mavenLocal()
}
"
$ZYN project 2>&1 | grep '^publish\|^license' | tidy
$ZYN publish 2>&1 | tidy
files ../published
cat ../published/dev/example/text-helpers/1.0.0/text-helpers-1.0.0.pom
cat ../published/dev/example/text-helpers/maven-metadata.xml | tidy
jar tf ../published/dev/example/text-helpers/1.0.0/text-helpers-1.0.0.jar | tr -d '\r' | grep '^dev/.*class$'
(mkdir -p manifest && cd manifest && jar xf ../../published/dev/example/text-helpers/1.0.0/text-helpers-1.0.0.jar META-INF/MANIFEST.MF && tr -d '\r' < META-INF/MANIFEST.MF)
jar tf ../published/dev/example/text-helpers/1.0.0/text-helpers-1.0.0-sources.jar | tr -d '\r' | grep zyn
sum=$(cat ../published/dev/example/text-helpers/1.0.0/text-helpers-1.0.0.pom.sha1)
[ ${#sum} = 40 ] && echo "sha1 has 40 digits"
files "$HOME/.m2"
cat "$HOME/.m2/repository/dev/example/text-helpers/maven-metadata-local.xml" | tidy

echo "== a second version: the metadata lists both"
sed -i.bak 's/1.0.0/1.1.0/' build.zyn && rm -f build.zyn.bak
$ZYN publish --local 2>&1 | tidy
$ZYN publish 2>&1 | tidy
grep '<version>\|<latest>\|<release>' ../published/dev/example/text-helpers/maven-metadata.xml

echo "== snapshots: named by time and build number"
sed -i.bak 's/1.1.0/1.2.0-SNAPSHOT/' build.zyn && rm -f build.zyn.bak
$ZYN publish 2>&1 | tidy
$ZYN publish 2>&1 | tidy
files ../published/dev/example/text-helpers/1.2.0-SNAPSHOT | grep -v -E '\.(md5|sha256|sha512)$' | tidy
cat ../published/dev/example/text-helpers/1.2.0-SNAPSHOT/maven-metadata.xml | tidy
grep '<version>\|<latest>\|<release>' ../published/dev/example/text-helpers/maven-metadata.xml
cd ..

echo "== a Zyn program and a Java one use it"
mkdir -p app/src && cd app
printf 'jimport dev.example.lib.fmt.UtilZyn\n\nfn main() {\n    println(UtilZyn.banner("hi"))\n}\n' > src/main.zyn
printf 'repositories {\n    maven("%s/published")\n    maven("%s/repo")\n}\n\ndependencies {\n    implementation("dev.example:text-helpers:1.1.0")\n}\n' "$fileUrl" "$fileUrl" > build.zyn
$ZYN run 2>&1 | tidy
$ZYN build 2>&1 | tidy
java -jar build/app-0.1.0.jar 2>&1 | tidy
cd ..
mkdir -p java && printf 'public class Use {\n    public static void main(String[] args) {\n        System.out.println(dev.example.lib.text.UtilZyn.shout("from java"));\n    }\n}\n' > java/Use.java
helpers="published/dev/example/text-helpers/1.0.0/text-helpers-1.0.0.jar"
javac -d java java/Use.java -cp "$helpers" 2>&1 | tidy
sep=":"; case "$here" in /*) ;; *) sep=";" ;; esac
java -cp "java$sep$helpers" Use 2>&1 | tidy

echo "== a private repository over HTTP"
cat > Server.java <<'J'
import com.sun.net.httpserver.HttpServer;
import java.io.File;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.util.Base64;

// Serves the folder served/ over HTTP: GET and PUT, with the username "ada" and password "secret" (or the token
// "t0ken") for everything. Writes its port to port.txt, and ends when a file named stop appears (kill doesn't reach
// java.exe from Git Bash on Windows), or after five minutes
public class Server {
    public static void main(String[] args) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        String basic = "Basic " + Base64.getEncoder().encodeToString("ada:secret".getBytes());
        server.createContext("/", exchange -> {
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            File file = new File("served" + exchange.getRequestURI().getPath());
            // Read what's sent first, even when it's refused: answering first can break the client's upload
            byte[] sent = exchange.getRequestBody().readAllBytes();
            int status;
            byte[] body = new byte[0];
            if (auth == null) status = 401;
            else if (!auth.equals(basic) && !auth.equals("Bearer t0ken")) status = 403;
            else if (exchange.getRequestMethod().equals("PUT")) {
                file.getParentFile().mkdirs();
                Files.write(file.toPath(), sent);
                status = 201;
            } else if (file.isFile()) {
                body = Files.readAllBytes(file.toPath());
                status = 200;
            } else status = 404;
            exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        Files.writeString(new File("port.txt").toPath(), "" + server.getAddress().getPort());
        long end = System.currentTimeMillis() + 300_000;
        while (!new File("stop").exists() && System.currentTimeMillis() < end) Thread.sleep(100);
        System.exit(0);
    }
}
J
mkdir -p served
java Server.java > server.log 2>&1 &
server=$!
stop="$PWD/stop"
trap 'touch "$stop"; kill $server 2>/dev/null' EXIT
for i in $(seq 1 400); do [ -s port.txt ] && break; sleep 0.2; done
port=$(cat port.txt)
cd lib
withRepo() {
    libBuild dev.example "$1" "publishing {
    artifactId = \"text-helpers\"
    repository(\"http://localhost:$port/private/\") $2
}
"
}
echo "-- without credentials"
withRepo 2.0.0 ""
$ZYN publish 2>&1 | tidy
echo "-- a property that isn't set"
withRepo 2.0.0 '{
        username = property("repoUser")
        password = property("repoPassword")
    }'
$ZYN project 2>&1 | grep '^publish to' | tidy
$ZYN publish 2>&1 | tidy
echo "-- the wrong password"
$ZYN publish -PrepoUser=ada -PrepoPassword=nope 2>&1 | tidy
echo "-- the right one"
$ZYN project -PrepoUser=ada -PrepoPassword=secret 2>&1 | grep '^publish to' | tidy
ZYN_PROP_REPOPASSWORD=secret $ZYN publish -PrepoUser=ada 2>&1 | tidy
files ../served | grep -v -E '\.(md5|sha256|sha512)$'
echo "-- a token"
withRepo 2.0.1 '{
        token = property("repoToken")
    }'
$ZYN publish -PrepoToken=t0ken 2>&1 | tidy
grep '<version>' ../served/private/dev/example/text-helpers/maven-metadata.xml
cd ../app
echo "-- downloading from it"
appBuild() { printf 'repositories {\n    maven("http://localhost:%s/private/")%s\n    maven("%s/repo")\n}\n\ndependencies {\n    implementation("dev.example:text-helpers:2.0.0")\n}\n' "$port" "$1" "$fileUrl" > build.zyn; }
appBuild ""
$ZYN run 2>&1 | tidy
appBuild ' {
        username = property("repoUser")
        password = property("repoPassword")
    }'
$ZYN run 2>&1 | tidy
$ZYN run -PrepoUser=ada -PrepoPassword=secret 2>&1 | tidy
echo "-- mistakes"
appBuild ' {
        username = "ada"
    }'
$ZYN run 2>&1 | tidy
appBuild ' {
        token = "a"
        username = "b"
        password = "c"
    }'
$ZYN run 2>&1 | tidy
appBuild ' {
        user = "ada"
    }'
$ZYN run 2>&1 | tidy
cd ..

echo "== modules: zyn publish at the root publishes the modules with a publishing block"
mkdir -p multi/core/src multi/app/src && cd multi
printf 'project {\n    group = "dev.example"\n    version = "3.0.0"\n}\n\nmodules("core", "app")\n' > build.zyn
echo 'fn twice(n: Int): Int = n * 2' > core/src/math.zyn
printf 'publishing {\n    repository("%s/published")\n}\n' "$fileUrl" > core/build.zyn
printf 'import math.{twice}\n\nfn main() {\n    println(twice(21))\n}\n' > app/src/main.zyn
printf 'dependencies {\n    implementation(project(":core"))\n}\n' > app/build.zyn
$ZYN publish 2>&1 | tidy
ls ../published/dev/example/core/3.0.0 | grep -v -E '\.(md5|sha1|sha256|sha512)$'
$ZYN publish :app 2>&1 | tidy
