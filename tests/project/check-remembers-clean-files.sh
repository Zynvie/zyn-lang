# zyn check remembers the files it found clean, with what they import, in .zyn/check-cache, and checks only what a
# change can affect. Files with warnings or errors are checked each time. zyn lsp adds the files it finds clean
export ZYN_HOME="$PWD/home"
export GIT_CEILING_DIRECTORIES="$PWD"
# The clean files, each with the files its check read (the hashes left out)
cache() { tail -n +3 .zyn/check-cache | tr -d '\r' | awk -F'\t' '{ line = $1 ":"; for (i = 2; i <= NF; i += 2) line = line " " $i; print line }'; }
mkdir -p app/src/util && cd app
printf 'project {\n    name = "app"\n}\n' > build.zyn
printf 'fn shout(s: String): String = s.uppercase()\n' > src/util/text.zyn
printf 'import util.text.{shout}\n\nfn main() {\n    println(shout("hi").length + 1)\n}\n' > src/main.zyn
printf 'fn lonely() {\n    let unused = 1\n}\n' > src/other.zyn
$ZYN check
echo "check: $?"
cache
echo "== again: other.zyn's warning is shown again"
$ZYN check
echo "check: $?"
echo "== util/text.zyn changes: main.zyn is checked again, though it didn't change"
printf 'fn shout(s: String): Int = s.length\n' > src/util/text.zyn
$ZYN check
echo "check: $?"
cache
printf 'fn shout(s: String): String = s\n' > src/util/text.zyn
$ZYN check
echo "check: $?"
cache
echo "== a changed build.zyn starts afresh"
printf 'project {\n    name = "app"\n    version = "2.0.0"\n}\n' > build.zyn
head -1 .zyn/check-cache
$ZYN check > /dev/null 2>&1
cache
echo "== zyn lsp adds the files it finds clean"
rm -rf .zyn
send() { printf 'Content-Length: %s\r\n\r\n%s' "$(printf '%s' "$1" | wc -c | tr -d ' ')" "$1"; }
dir="$(pwd)"
{
    send '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"rootUri":"file://'"$dir"'/"}}'
    send '{"jsonrpc":"2.0","method":"textDocument/didOpen","params":{"textDocument":{"uri":"file://'"$dir"'/src/util/text.zyn","languageId":"zyn","version":1,"text":"fn shout(s: String): String = s\n"}}}'
    send '{"jsonrpc":"2.0","id":2,"method":"textDocument/references","params":{"textDocument":{"uri":"file://'"$dir"'/src/util/text.zyn"},"position":{"line":0,"character":4},"context":{"includeDeclaration":false}}}'
    send '{"jsonrpc":"2.0","id":3,"method":"shutdown"}'
    send '{"jsonrpc":"2.0","method":"exit"}'
} | $ZYN lsp > /dev/null
echo "lsp: $?"
# main.zyn, which isn't open, is checked and remembered with what it imports (on Windows, where the URIs above don't
# match the files' paths, text.zyn is too)
cache | grep '^src/main.zyn'
