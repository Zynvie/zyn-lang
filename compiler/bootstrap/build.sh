#!/bin/sh
# Builds zyn, Zyn's compiler, from zyn.c: the C it made of its own source. It takes nothing but Zig.
# Then it checks the new compiler: it must turn its own source into that very same C.
#
#     compiler/bootstrap/build.sh            builds compiler/build/zyn (zyn.exe on Windows, in Git Bash)
#     compiler/bootstrap/build.sh --update   also writes zyn.c again from the source, if it changed
#
# Zig is found as $ZYN_ZIG, `zig` on the PATH, the one Zyn downloaded (~/.zyn/zig) or `python3 -m ziglang`.
set -eu

here=$(cd "$(dirname "$0")" && pwd)
compiler=$(dirname "$here")
runtime="$compiler/../runtime"
out="$compiler/build"
zyn_home=${ZYN_HOME:-$HOME/.zyn}
case "$(uname -s)" in
    MINGW*|MSYS*|CYGWIN*) zyn="$out/zyn.exe" ;;
    *) zyn="$out/zyn" ;;
esac

if [ -n "${ZYN_ZIG:-}" ]; then
    set -- "$@" -- "$ZYN_ZIG"
elif command -v zig >/dev/null 2>&1; then
    set -- "$@" -- zig
elif [ -x "$zyn_home/zig/0.17.1/ziglang/zig" ]; then
    set -- "$@" -- "$zyn_home/zig/0.17.1/ziglang/zig"
elif [ -x "$zyn_home/zig/0.17.1/ziglang/zig.exe" ]; then
    set -- "$@" -- "$zyn_home/zig/0.17.1/ziglang/zig.exe"
elif python3 -m ziglang version >/dev/null 2>&1; then
    set -- "$@" -- python3 -m ziglang
else
    echo "Zig isn't installed. Install it with:  pip install ziglang" >&2
    echo "or download it from https://ziglang.org/download and put it on your PATH (or set ZYN_ZIG to it)." >&2
    exit 1
fi

# The options before "--", then the Zig command after it
update=false
while [ "$1" != "--" ]; do
    case "$1" in
        --update) update=true ;;
        *) echo "Unknown option: $1" >&2; exit 2 ;;
    esac
    shift
done
shift

mkdir -p "$out"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cp "$runtime"/zyn.h "$runtime"/zyn_std.h "$runtime"/*.c "$work"/
cp -R "$runtime/tls" "$work/tls"
cp "$here/zyn.c" "$work/program.c"
# zyn has TLS, for programs that zyn run runs, from the copy of Mbed TLS in runtime/tls
libs="-lm"
case "$(uname -s)" in
    MINGW*|MSYS*|CYGWIN*) libs="-lm -lws2_32 -lcrypt32 -lbcrypt" ;;
esac

echo "Building zyn from zyn.c ..."
# zyn.c is compiled in eight parts at the same time (see ZYN_PARTS in it), next to the runtime
flags="-O2 -std=gnu11 -w -DZYN_TLS -Itls/include -Itls/library"
pids=""
for i in 0 1 2 3 4 5 6 7; do
    (cd "$work" && "$@" cc $flags -DZYN_PARTS=8 -DZYN_PART="$i" -c -o "part$i.o" program.c) &
    pids="$pids $!"
done
for pid in $pids; do
    wait "$pid"
done
(cd "$work" && "$@" cc $flags -o "$zyn" part?.o zyn.c zyn_values.c zyn_std.c zyn_gc.c zyn_system.c zyn_net.c zyn_zip.c zyn_profile.c zyn_takeover.c \
    zyn_tls.c tls/library/*.c $libs)

# compiler/src/check/builtins.zyn and gen/runtime.zyn hold lib/ and runtime/: they must be up to date
if $update; then
    (cd "$compiler/src" && "$zyn" run embed.zyn)
else
    (cd "$compiler/src" && "$zyn" run embed.zyn --check)
fi

echo "Checking that it compiles itself to the same C ..."
(cd "$compiler/src" && "$zyn" c main.zyn > "$work/again.c")
if cmp -s "$here/zyn.c" "$work/again.c"; then
    echo "Done: $zyn"
elif $update; then
    cp "$work/again.c" "$here/zyn.c"
    echo "The source has changed since zyn.c was made: it's written again. Run this once more to build from it."
else
    echo "The compiler's source has changed since zyn.c was made, so this compiler is the older one." >&2
    echo "Run with --update to write zyn.c again from the source." >&2
    exit 1
fi
