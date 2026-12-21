# Every error code's examples: the one with the mistake gets an error with that code, and the other none
$ZYN explain --examples examples || exit 1
cd examples
for wrong in *-wrong.zyn; do
    code=${wrong%-wrong.zyn}
    $ZYN check $wrong 2>&1 | head -1 | grep -q "\[$code\]" || { echo "$code: its mistake doesn't give $code"; $ZYN check $wrong; }
    $ZYN check $code-right.zyn > /dev/null 2>&1 || { echo "$code: its fixed example has errors"; $ZYN check $code-right.zyn; }
done
echo checked
$ZYN explain z201 | head -3
$ZYN explain "Type error: Unknown variable 'x'" | head -1
$ZYN explain Z9999
echo "exit $?"
