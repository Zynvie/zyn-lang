# Compiled programs are kept, and one whose code only moved shows the lines it has now
export ZYN_HOME="$PWD/home"
printf 'fn main() {\n    println([1][5])\n}\n' > app.zyn
$ZYN run --jvm app.zyn 2>&1 | grep -- "-->"
printf '// Moved\n\nfn main() {\n    println([1][5])\n}\n' > app.zyn
$ZYN run --jvm app.zyn 2>&1 | grep -- "-->"
