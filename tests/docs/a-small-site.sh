# Builds a site of two pages with the docs generator, and shows parts of what it made
REPO=$(cd "$(dirname "$ZYN")/../.." && pwd)
cp -R "$REPO/lib" lib
mkdir -p docs/assets
echo "body {}" > docs/assets/style.css
printf 'Start\n  index | Overview\n  more\n' > docs/toc.txt
cat > docs/index.md <<'MD'
# Hello

The first page. See [more](more.md#numbers).

```zyn
println(1 + 2)
```

```zyn file=lib/greet.zyn
fn hi(name: String): String = "hi {name}"
```

```zyn args="Ada"
import lib.greet.{hi}
import std.system.{args}
println(hi(args()[0]))
```
MD
cat > docs/more.md <<'MD'
# More

## Numbers

> [!TIP]
> Numbers *add* up.

- one
- two

| a | b |
|---|---|
| `1` | **2** |

```zyn error
println(nope)
```

```zyn test
test "math" {
    assertEq(1 + 1, 2)
}
```
MD
$ZYN run "$REPO/compiler/src/docsite.zyn" docs out --compiler "$ZYN"
echo "exit: $?"
ls out out/assets
sed -n '/<article>/,/<\/article>/p' out/index.html out/more.html
cat out/assets/search-index.js
