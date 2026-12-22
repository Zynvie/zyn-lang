# What zyn says to commands it can't do, and -C, which starts it in another folder
says() { "$ZYN" "$@" 2>&1 | grep '^Error' ; }
says nonsense
says chek
says check a.zyn b.zyn
says check --fast
says tokens
"$ZYN" build --help | head -1
"$ZYN" explain "Expected a value of type Int, but got String" | head -1

mkdir -p other lib/src
cat > other/app.zyn <<'EOF'
import std.fs.{readFile, writeFile}

fn main() {
    println(readFile("note.txt"))
    writeFile("made.txt", "made").unwrap()
}
EOF
echo 'fn main() {}' > app.zyn
echo hello > other/note.txt
"$ZYN" -C other run app.zyn
ls other
says build --native --target foo app.zyn
says build --native --target windows-arm,linux app.zyn
"$ZYN" -C nowhere run app.zyn
echo "exit $?"

# A library whose only file has tests in it, as a project and as a module
printf 'project {\n    name = "lib"\n    version = "1"\n}\n' > lib/build.zyn
cat > lib/src/a.zyn <<'EOF'
fn shout(s: String): String = s.uppercase() + "!"

test "shout" {
    assertEq(shout("a"), "A!")
}
EOF
"$ZYN" -C lib build
echo "exit $?"
printf 'project {\n    name = "all"\n    version = "1"\n}\n\nmodules("lib")\n' > build.zyn
"$ZYN" fmt :lib --check
echo "exit $?"
