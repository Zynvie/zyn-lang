# Mistakes in the docs: nothing is built, and each one is listed
REPO=$(cd "$(dirname "$ZYN")/../.." && pwd)
cp -R "$REPO/lib" lib
mkdir -p docs/assets
printf 'Start\n  index\n  missing\n' > docs/toc.txt
printf 'No title here, and a [broken link](nowhere.md) and [another](index.md#nope).\n' > docs/index.md
printf '# Not listed\n' > docs/extra.md
mkdir -p docs2/assets
printf 'Start\n  a\n  b\n  c\n  d\n  e\n' > docs2/toc.txt
printf '# A\n\n```zyn\nprintln(nope)\n```\n' > docs2/a.md
printf '# B\n\n```zyn error\nprintln(1)\n```\n' > docs2/b.md
printf '# C\n\n```zyn\nfn f() {\n  var x = 1\n  println(x)\n}\nf()\n```\n' > docs2/c.md
printf '# D\n\n```zyn nonsense\nprintln(1)\n```\n' > docs2/d.md
printf '# E\n\n```zyn\nprintln(1)\n' > docs2/e.md
$ZYN run "$REPO/compiler/src/docsite.zyn" docs out --compiler "$ZYN"
echo "exit: $?"
$ZYN run "$REPO/compiler/src/docsite.zyn" docs2 out --compiler "$ZYN"
echo "exit: $?"
test -e out || echo "Nothing was built"
