# A script: its #! line is skipped (and kept by zyn fmt), and // dep: lines must name libraries
cat > hello.zyn <<'ZYN'
#!/usr/bin/env zyn
// Says hello
let who = "scripts"
println("Hello, {who}!")
ZYN
$ZYN run hello.zyn
cp hello.zyn formatted.zyn
$ZYN fmt formatted.zyn > /dev/null
cmp hello.zyn formatted.zyn && echo "fmt keeps the #! line"
cat > bad.zyn <<'ZYN'
#!/usr/bin/env zyn
// dep: gson
println(1)
ZYN
$ZYN run bad.zyn
echo "exit $?"
cat > repo.zyn <<'ZYN'
// dep: com.example:lib:1.0
// repo: ftp://example.com
println(1)
ZYN
$ZYN run repo.zyn
echo "exit $?"
