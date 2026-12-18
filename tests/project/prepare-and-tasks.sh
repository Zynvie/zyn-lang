# build.zyn's prepare blocks (with their downloads in zyn.lock) and tasks
export ZYN_HOME="$PWD/home"
quiet() { grep -v '^Picked up\|^NOTE: Picked up'; }
# Paths and hashes that differ from run to run
here=$(pwd -W 2>/dev/null || pwd)
tidy() { quiet | tr -d '\r' | sed -e "s|$here|DIR|g" -e "s|$PWD|DIR|g" -e "s|file:///DIR|file://DIR|g" -e 's|stuff-[0-9-]*|stuff-HASH|g' -e 's|download [0-9a-f]\{64\} [0-9]*|download SHA SIZE|'; }
case "$here" in
    /*) url="file://$here/files.zip" ;;
    *) url="file:///$here/files.zip" ;;
esac
mkdir -p made/lib app/src && echo "a" > made/lib/a.txt
(cd made && jar cf ../files.zip lib)
cd app
echo 'fn main() { println("Hello from the app") }' > src/main.zyn
cat > build.zyn <<Z
project {
    name = "app"
}

prepare("stuff") {
    download("$url", "files.zip")
    unzip("files.zip", "out")
    run("jar", "cf", "again.jar", "-C", "out", ".")
}

dependencies {
    implementation(prepared("stuff", "again.jar"))
}

task("hello", "Runs the app") {
    zyn("run")
}

task("deploy", "Copies what was prepared") {
    dependsOn("hello")
    copy(prepared("stuff", "out"), "deployed/")
    copy("deployed/out/lib/a.txt", "a-copy.txt")
    delete("deployed")
}

task("fails") {
    run("java", "-cp", "nothing", "NoSuchClass")
}

task("loop") {
    dependsOn("loop")
}

task("needsProperty") {
    zyn("run", property("which"))
}
Z
echo "== tasks"
$ZYN tasks 2>&1 | tidy
echo "== project"
$ZYN project 2>&1 | grep 'prepare\|task\|files' | tidy
echo "== prepare"
$ZYN prepare 2>&1 | tidy
grep -v '^#' zyn.lock | tidy
ls -a "$ZYN_HOME"/prepared/stuff-*/ | tr -d '\r'
echo "== again, already prepared"
$ZYN prepare 2>&1 | tidy
echo "== task deploy"
$ZYN task deploy 2>&1 | tidy
cat a-copy.txt
ls deployed 2>&1 | sed 's/.*deployed.*/no deployed folder/'
echo "== run prepares what's missing"
rm -r "$ZYN_HOME/prepared"
$ZYN run 2>&1 | tidy
echo "== a download that changed"
echo "b" > ../made/lib/b.txt
(cd ../made && jar cf ../files.zip lib)
$ZYN prepare --again 2>&1 | tidy
ls "$ZYN_HOME/prepared" | wc -l | tr -d ' '
echo "== taken out of zyn.lock, it's downloaded again"
grep -v '^download' zyn.lock > lock && mv lock zyn.lock
$ZYN prepare 2>&1 | tidy
echo "== failing tasks"
$ZYN task fails 2>&1 | grep -v 'Error: Could not\|Caused by' | tidy
$ZYN task loop 2>&1 | tidy
$ZYN task needsProperty 2>&1 | tidy
$ZYN task nope 2>&1 | tidy
