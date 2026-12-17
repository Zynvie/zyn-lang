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
try 'java {\n  version = 11\n}\n'
try 'java {\n  release = 21\n}\n'
try 'jar {\n  manifest("Main-Class", "x")\n}\n'
try 'dependencies {\n  implementation(propety("lib"))\n}\n'
try 'buildInfo {\n  let NAME = "x"\n}\n'
try 'resources {\n  placeholder("version", "2")\n}\n'
try 'prepare {\n}\n'
try 'prepare("server") {\n}\n'
try 'task("deploy") {\n  wait(1)\n}\n'
try 'task("deploy") {\n  dependsOn("build")\n}\n'
try 'dependencies {\n  implementation(prepared("server", "a.jar"))\n}\n'
try 'prepare("server") {\n  download("example.com/a.jar", "a.jar")\n}\n'
try 'prepare("server") {\n  unzip("../a.zip")\n}\n'
try 'task("a") {\n}\ntask("a") {\n}\n'
