# zyn init --from: a template (a folder or a git repository whose build.zyn has a template block) copied into a new
# project, with each ${key} filled in: from -Pkey=value, what zyn init asks, or the placeholder's default
export ZYN_HOME="$PWD/home"
export GIT_CEILING_DIRECTORIES="$PWD"
# Git for Windows turns LF into CRLF (and says so) unless told not to
export GIT_CONFIG_COUNT=1 GIT_CONFIG_KEY_0=core.autocrlf GIT_CONFIG_VALUE_0=false
here=$(pwd -W 2>/dev/null || pwd)
tidy() { grep -v '^Picked up\|^NOTE: Picked up' | tr -d '\r' | sed -e "s|$here|DIR|g" -e "s|$PWD|DIR|g" -e "s|file:///DIR|file://DIR|g"; }
case "$here" in
    /*) url="file://$here/starter" ;;
    *) url="file:///$here/starter" ;;
esac
mkdir -p 'starter/src/${package}' starter/resources && cd starter
cat > build.zyn <<'Z'
// A starter app
template {
    description = "An app with its code in src/${package}"
    placeholder("package", "app")
    placeholder("author")
}

project {
    name = "${name}"
    version = "0.1.0"
}
Z
printf 'import ${package}.greet.{hello}\n\n// By ${author}\nfn main() {\n    println(hello("${name}"))\n}\n' > src/main.zyn
printf 'fn hello(who: String): String = "Hello from " + who\n' > 'src/${package}/greet.zyn'
printf 'PNG\000\001 ${name}' > resources/icon.png
echo "build/" > .gitignore
mkdir -p build && echo "left behind" > build/junk.txt
cd ..
echo "--- from a folder, with -P"
$ZYN init --from starter tools -Ppackage=kit -Pauthor=Ann | tidy
(cd tools && find . -type f | LC_ALL=C sort && cat build.zyn src/main.zyn && cmp resources/icon.png ../starter/resources/icon.png && echo 'icon.png: copied as it is' && $ZYN run)
echo "--- asking"
printf '\nBob\n' | $ZYN init --from starter asked | tidy
echo
ls asked/src
grep By asked/src/main.zyn
echo "--- from git"
(cd starter && git init -q && git add -A && git -c user.email=t@example.com -c user.name=T commit -q -m "First" && git tag v1)
$ZYN init --from "$url" --ref v1 fromgit -Pauthor=Cy < /dev/null | tidy
(cd fromgit && $ZYN run)
echo "--- mistakes"
$ZYN init --from starter nobody < /dev/null 2>&1 | tidy
$ZYN init --from starter other -Pauthor=x -Pcolor=red < /dev/null 2>&1 | tidy
$ZYN init --from tools again 2>&1 | tidy
$ZYN init --from missing x 2>&1 | tidy
$ZYN init --from starter tools -Pauthor=x 2>&1 | tidy
