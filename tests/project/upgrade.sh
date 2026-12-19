# zyn upgrade on a copy of zyn, from releases laid out as GitHub's are, in a folder (as file: URLs)
REPO=$(cd "$(dirname "$ZYN")/../.." && pwd)
repo=$(cd "$REPO" && pwd -W 2>/dev/null || pwd)
export ZYN_HOME="$PWD/home"
here=$(pwd -W 2>/dev/null || pwd)
case "$here" in
    /*) export ZYN_RELEASES="file://$here/releases" ;;
    *) export ZYN_RELEASES="file:///$here/releases" ;;
esac
# (Hashes first: a version's dots match any character, so it could be found inside one)
tidy() { tr -d '\r' | sed -e 's|[0-9a-f]\{64\}|SHA|g' -e "s|$here|DIR|g" -e "s|$PWD|DIR|g" -e "s|$repo|REPO|g" -e "s|$REPO|REPO|g" -e "s|file:///DIR|file://DIR|g" \
    -e "s|$system|SYSTEM|g" -e "s|$current|CURRENT|g" -e 's|zyn\.exe|zyn|g'; }

case "$(uname -s)" in
    Linux) os=linux ;;
    Darwin) os=macos ;;
    *) os=windows ;;
esac
case "$(uname -m)" in
    x86_64|amd64) cpu=x86_64 ;;
    *) cpu=aarch64 ;;
esac
system="$os-$cpu"
exe=zyn
[ "$os" = windows ] && exe=zyn.exe
real="$ZYN"
[ -f "$ZYN.exe" ] && real="$ZYN.exe"
current=$("$real" --version | tr -d '\r' | sed 's/^zyn //')

# Release 9.9.9, whose "zyn" is a text file (it's only looked at, not run)
mkdir -p pkg releases/download/v9.9.9 releases/latest/download
echo "the zyn of 9.9.9" > "pkg/$exe"
if [ "$os" = windows ]; then
    (cd pkg && jar cfM ../releases/download/v9.9.9/zyn-$system.zip "$exe")
else
    tar -czf "releases/download/v9.9.9/zyn-$system.tar.gz" -C pkg "$exe"
fi
sums() { sha256sum "$@" 2>/dev/null || shasum -a 256 "$@"; }
(cd releases/download/v9.9.9 && sums zyn-* > SHA256SUMS)
fresh() { rm -rf bin && mkdir bin && cp "$real" "bin/$exe"; }
# Runs a command, with its output tidied and its exit code
try() { "$@" > out.txt 2>&1; code=$?; tidy < out.txt; echo "exit: $code"; }

echo "== zyn from Zyn's source isn't upgraded"
try "$ZYN" upgrade
echo "== the newest is this one"
fresh
echo "$current" > releases/latest/download/version.txt
try bin/zyn upgrade
echo "== the newest is older than this one (an unreleased build)"
echo "0.0.1" > releases/latest/download/version.txt
try bin/zyn upgrade
echo "== a version that isn't there"
try bin/zyn upgrade 9.9.8
echo "== a download that doesn't match SHA256SUMS"
cp releases/download/v9.9.9/SHA256SUMS sums.txt
sed 's/^[0-9a-f]*/0000000000000000000000000000000000000000000000000000000000000000/' sums.txt > releases/download/v9.9.9/SHA256SUMS
try bin/zyn upgrade 9.9.9
bin/zyn --version | tidy
cp sums.txt releases/download/v9.9.9/SHA256SUMS
echo "== the newest"
echo "9.9.9" > releases/latest/download/version.txt
try bin/zyn upgrade
cat "bin/$exe"
echo "== a given version (v is optional)"
fresh
try bin/zyn upgrade v9.9.9
cat "bin/$exe"
ls home
