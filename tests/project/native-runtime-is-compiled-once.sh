# zyn build --native compiles Zyn's runtime once, keeps it in $ZYN_HOME/cache/native, and uses it for every program
export ZYN_HOME="$PWD/home"
echo 'fn main() { println("one") }' > one.zyn
echo 'fn main() { println("two") }' > two.zyn
$ZYN build --native one.zyn | sed "s/\.exe$//"
$ZYN build --native two.zyn | sed "s/\.exe$//"
./one
./two
ls home/cache/native/*/ | grep -c '\.a$'
