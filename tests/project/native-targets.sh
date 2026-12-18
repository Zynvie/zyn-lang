# zyn build --native --target with several systems: an executable for each, named after it
echo 'fn main() { println("hi") }' > hi.zyn
$ZYN build --native --target linux,windows hi.zyn 2>&1 | tr -d '\r'
ls hi-linux hi-windows.exe
$ZYN build --native --target linux,windows -o x hi.zyn 2>&1 | head -1
