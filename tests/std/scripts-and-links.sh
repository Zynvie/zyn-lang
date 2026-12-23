# What a script may read and write is where a path really is, so links don't lead out of it
case "$(uname -s)" in
    MINGW* | MSYS*)
        # (On Windows, only administrators make links)
        cat "$(dirname "$0")/scripts-and-links.windows"
        exit 0
        ;;
esac
mkdir in out own
echo ok >in/ok.txt
echo '{"key": "secret"}' >out/secret.json
echo 'fn hidden(): String = "outside!"' >out/lib.zyn
ln -s ../out in/link
ln -s ../ok.txt in/link-to-nothing
ln -s ok.txt in/fine
ln -s ../out own/outside
ln -s ../out/lib.zyn own/linked.zyn
ln -s ../out/secret.json own/linked.json
cat >own/files.zyn <<'Z'
import std.fs.*

fn reads(path: String): String = readFile(path).getOrElse("(not there)").trim()
fn writes(path: String): String = "{writeFile(path, "from the script")}"
fn lists(path: String): String = "{listFiles(path)}"
fn walks(path: String): String = "{walkFiles(path)}"
Z
printf 'import linked.{hidden}\n\nfn f(): String = hidden()\n' >own/link.zyn
printf 'import outside.lib.{hidden}\n\nfn f(): String = hidden()\n' >own/folder-link.zyn
printf 'data P from "linked.json"\n\nfn f(): String = "{P(key = "a")}"\n' >own/sample-link.zyn
cat >main.zyn <<'Z'
import std.script.*

fn shown(name: String, r: Result<String, String>) {
    println("{name}: {r.mapErr({ why -> why.lines()[0] })}")
}

fn main() {
    let mod = Script("own/files.zyn", allow = [readFiles("in"), writeFiles("in")])
    for path in ["in/ok.txt", "in/fine", "in/link/secret.json", "in/link/../in/ok.txt", "in/link-to-nothing"] {
        shown("reads {path}", mod.call<String>("reads", path))
    }
    for path in ["in/link/new", "in/link-to-nothing", "in/new"] {
        shown("writes {path}", mod.call<String>("writes", path))
    }
    shown("lists in/link", mod.call<String>("lists", "in/link"))
    shown("walks in", mod.call<String>("walks", "in"))
    for name in ["link", "folder-link", "sample-link"] {
        shown(name, Script("own/{name}.zyn").call<String>("f"))
    }
    // What the program gives by a link's name is what's at its end
    println(Script("own/files.zyn", allow = [readFiles("in/link")]).call<String>("reads", "out/secret.json"))
}
Z
$ZYN run --interpret main.zyn 2>&1
ls in out
