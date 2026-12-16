mkdir src && echo 'println(1)' > src/main.zyn
try() {
    printf "$1" > build.zyn
    $ZYN run
    echo "run: $?"
}
try 'dependencies {\n    implemntation("a:b:1")\n}\n'
try 'project {\n  nmae = "x"\n}\n'
try 'dependecies {\n}\n'
try 'dependencies {\n  implementation("gson")\n}\n'
try 'var v = "1"\n'
try 'println("hi")\n'
try 'repositories {\n  maven("repo.example.com")\n}\n'
try 'project {\n  name = 3\n}\n'
try 'project {\n  name = "a"\n}\nproject {\n}\n'
try 'dependencies {\n  implementation("a:b:{nope}")\n}\n'
try 'fn f() {}\n'
try 'project {\n  version = "1"\n  oops = "x"\n}\n'
