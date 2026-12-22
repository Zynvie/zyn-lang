# In a project, zyn check and zyn lsp check each file on its own, and only look at the declarations of the files it
# imports. So a mistake inside a function is shown once, where it is, whoever imports the file
export ZYN_HOME="$PWD/home"
export GIT_CEILING_DIRECTORIES="$PWD"
mkdir -p app/src/util && cd app
printf 'project {\n    name = "app"\n}\n' > build.zyn
printf 'fn half(n: Int): Int = n / 2\n\nfn broken(): Int {\n    let label: String = 5\n    return label.length\n}\n\nfn inferred() = half(8)\n' > src/util/math.zyn
printf 'data Size(width: Int, height: Int = 1)\n\ncomptime fn area(s: Int): Int = square(s)\n\nfn square(n: Int): Int = n * n\n' > src/util/shapes.zyn
printf 'import util.math.{broken, half, inferred}\nimport util.shapes.{Size, area}\n\ncomptime let BIG = area(12)\n\nfn main() {\n    let s = Size(width = half(4), height = inferred())\n    println(s.height + broken() + BIG)\n}\n' > src/main.zyn
$ZYN check
echo "check: $?"
echo "== a file on its own is checked with all it imports"
$ZYN check src/main.zyn
echo "check: $?"
echo "== fixed"
printf 'fn half(n: Int): Int = n / 2\n\nfn broken(): Int = 5\n\nfn inferred() = half(8)\n' > src/util/math.zyn
$ZYN check
echo "check: $?"
$ZYN run
echo "== zyn lsp: named arguments in the open file name the fields of the imported type"
send() { printf 'Content-Length: %s\r\n\r\n%s' "$(printf '%s' "$1" | wc -c | tr -d ' ')" "$1"; }
# (On Windows, the path as Windows programs know it: file:///D:/dir)
dir="$(pwd -W 2>/dev/null || pwd)"
case "$dir" in /*) ;; *) dir="/$dir" ;; esac
text='import util.shapes.{Size}\n\nfn main() {\n    let s = Size(width = 2, height = 3)\n    println(s.width)\n}\n'
{
    send '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"rootUri":"file://'"$dir"'/"}}'
    send '{"jsonrpc":"2.0","method":"textDocument/didOpen","params":{"textDocument":{"uri":"file://'"$dir"'/src/main.zyn","languageId":"zyn","version":1,"text":"'"$text"'"}}}'
    send '{"jsonrpc":"2.0","id":2,"method":"textDocument/references","params":{"textDocument":{"uri":"file://'"$dir"'/src/main.zyn"},"position":{"line":3,"character":18},"context":{"includeDeclaration":true}}}'
    send '{"jsonrpc":"2.0","id":3,"method":"shutdown"}'
    send '{"jsonrpc":"2.0","method":"exit"}'
} | $ZYN lsp | tr -d '\r' | grep -o '{"id":2.*\|{"jsonrpc":"2.0","id":2.*' | grep -o 'src/[a-z/]*\.zyn\|"start":{[^}]*}'
echo "== a syntax error in a file that others import is shown once, with a blank line before the next problem"
printf 'fn area(s: Int): Int =\n\nlet x = 1\n' > src/util/shapes.zyn
printf 'import util.shapes.{area}\n\nfn half(n: Int): Int = area(n)\n\nfn broken(): Int = 5\n\nfn inferred() = half(8)\n' > src/util/math.zyn
printf 'fn wrong(): Int = "text"\n' > src/other.zyn
$ZYN check
echo "check: $?"
