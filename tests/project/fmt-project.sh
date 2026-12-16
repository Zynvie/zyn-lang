printf 'project {\n  name="app"\n}\n' > build.zyn
mkdir src
printf 'fn main() {\nprintln(1+2)\n}\n' > src/main.zyn
printf 'fn twice(x:Int):Int = x*2\n' > src/util.zyn
printf 'let x = (1 +\n' > src/broken.zyn
printf 'let  outside = 1\n' > notes.zyn
$ZYN fmt --check
echo "check: $?"
cat src/util.zyn
$ZYN fmt
echo "fmt: $?"
cat build.zyn src/main.zyn src/util.zyn notes.zyn
rm src/broken.zyn
$ZYN fmt --check
echo "check: $?"
$ZYN fmt notes.zyn
echo "notes: $?"
cat notes.zyn
$ZYN fmt missing.zyn
echo "missing: $?"
