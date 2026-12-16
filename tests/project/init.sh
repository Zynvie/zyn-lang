$ZYN init fresh
echo "init: $?"
cat fresh/.gitignore
cat fresh/build.zyn
cat fresh/src/main.zyn
cd fresh
$ZYN run
echo "run: $?"
$ZYN test
echo "test: $?"
cd ..
$ZYN init fresh
echo "again: $?"
