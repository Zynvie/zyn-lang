echo '{"a": 1,, }' > bad.json
echo '[1, 2]' > numbers.json
echo '{"2026-01-01": 2}' > days.json
echo '5' > five.yaml
echo 'a = ' > bad.toml
echo 'text' > notes.txt
echo '{"main": {"temp": 1}, "main ": {"temp": 2}, "Main": {"wind": 1}}' > names.json
try() {
    printf "$1" > main.zyn
    $ZYN check main.zyn
    echo "check: $?"
}
try 'data A from "nope.json"\n'
try 'data A from "bad.json"\n'
try 'data A from "bad.toml"\n'
try 'data A from "numbers.json"\n'
try 'data A from "days.json"\n'
try 'data A from "five.yaml"\n'
try 'data A from "notes.txt"\n'
try 'data A from\n'
try 'data A from ""\n'
try 'data A from "{1}.json"\n'
try 'data A from "names.json"\nclass AMain\n'
try 'data A from "names.json"\nfn main() {\n    println(A(AMain(1), AMain2(2), AMain3(3)).main.tmp)\n}\n'

# An import's sample is checked too, and a project's clean files are checked again when a sample changes
mkdir -p src/api && echo 'project {
    name = "shop"
}' > build.zyn
echo '{"count": 1}' > src/api/answer.json
echo 'data Answer from "answer.json"' > src/api/models.zyn
echo 'import api.models.{Answer}

fn main() {
    println(Answer(3).count + 1)
}' > src/main.zyn
$ZYN check
$ZYN run
$ZYN check
echo '{"count": "one"}' > src/api/answer.json
$ZYN check
echo "check: $?"
rm src/api/answer.json
$ZYN check
echo "check: $?"
