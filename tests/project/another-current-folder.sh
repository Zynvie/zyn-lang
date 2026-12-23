# An editor (or another program) can start zyn in a folder without telling it in PWD, which still names another one: zyn
# works in the folder it's in
mkdir -p here/lib elsewhere
echo 'fn word(): String = "found"' >here/lib/words.zyn
cat >here/app.zyn <<'E'
import lib.words.{word}

fn main() {
    println(word())
}
E
echo 'fn main() { println(nope) }' >here/bad.zyn
outside=$(pwd)/elsewhere
cd here
PWD=$outside "$ZYN" check app.zyn
PWD=$outside "$ZYN" run app.zyn
PWD=$outside "$ZYN" build app.zyn -o app.jar
ls ../elsewhere
# Errors name files from the folder it's in
PWD=$outside "$ZYN" check bad.zyn 2>&1 | grep -e '-->'
cd ..
PWD=$outside "$ZYN" -C here run app.zyn
