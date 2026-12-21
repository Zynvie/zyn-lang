# zyn init --from server, cli, library or paper-plugin: Zyn's own templates, whose projects test (and run) as they are
export ZYN_HOME="$PWD/home"
export GIT_CEILING_DIRECTORIES="$PWD"
quiet() { grep -v '^Picked up\|^NOTE: Picked up' | tr -d '\r'; }
echo "== server (the port's default, asked for)"
printf '\n' | $ZYN init --from server web
echo "init: $?"
(cd web && find . -type f | LC_ALL=C sort && cat config.toml && $ZYN test 2>&1 | quiet)
echo "== cli"
$ZYN init --from cli greet
echo "init: $?"
cd greet
find . -type f | LC_ALL=C sort
$ZYN test 2>&1 | quiet
$ZYN run -- Ada Linus --loud --times 2
$ZYN run -- --help
$ZYN run -- --times lots
echo "bad option: $?"
cd ..
echo "== library"
$ZYN init --from library words -Pgroup=dev.emir
echo "init: $?"
(cd words && find . -type f | LC_ALL=C sort && cat build.zyn && $ZYN test 2>&1 | quiet)
echo "== paper-plugin"
$ZYN init --from paper-plugin mc-hello -PpaperVersion=1.21.11-R0.1-SNAPSHOT
echo "init: $?"
(cd mc-hello && find . -type f | LC_ALL=C sort && cat build.zyn resources/plugin.yml)
echo "== mistakes"
$ZYN init --from nothing-like-it x
echo "unknown: $?"
$ZYN init --from cli --ref v1 x
echo "ref: $?"
