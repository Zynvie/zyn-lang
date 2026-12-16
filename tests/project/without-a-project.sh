$ZYN run
echo "run: $?"
echo 'println("solo")' > solo.zyn
$ZYN run solo.zyn
echo "solo: $?"
$ZYN test
echo "test: $?"
$ZYN build
echo "build: $?"
