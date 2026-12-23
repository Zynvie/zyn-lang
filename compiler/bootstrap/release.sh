#!/bin/sh
# Builds the files of a Zyn release from zyn.c, with Zig (which compiles for every system from this one):
#
#     compiler/bootstrap/release.sh [FOLDER]     (compiler/build/release if no FOLDER is given)
#
# For each system: zyn-<system>.tar.gz (zyn-<system>.zip on Windows) with the zyn executable and LICENSE. Then
# SHA256SUMS, their checksums, and version.txt, the version (lib/version.txt). install.sh, install.ps1 and
# zyn upgrade download these from a GitHub release. The Linux builds are static (musl), so they run on any Linux.
#
# Zig is found as in build.sh: $ZYN_ZIG, `zig` on the PATH, the one Zyn downloaded (~/.zyn/zig) or
# `python3 -m ziglang`. Run build.sh first: it checks that zyn.c is up to date with the source.
set -eu

here=$(cd "$(dirname "$0")" && pwd)
compiler=$(dirname "$here")
repo=$(dirname "$compiler")
out=${1:-$compiler/build/release}
zyn_home=${ZYN_HOME:-$HOME/.zyn}

if [ -n "${ZYN_ZIG:-}" ]; then
    set -- "$ZYN_ZIG"
elif command -v zig >/dev/null 2>&1; then
    set -- zig
elif [ -x "$zyn_home/zig/0.17.1/ziglang/zig" ]; then
    set -- "$zyn_home/zig/0.17.1/ziglang/zig"
elif python3 -m ziglang version >/dev/null 2>&1; then
    set -- python3 -m ziglang
else
    echo "Zig isn't installed. Install it with:  pip install ziglang" >&2
    exit 1
fi

version=$(tr -d '\r\n' < "$repo/lib/version.txt")
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cp "$repo"/runtime/zyn.h "$repo"/runtime/zyn_std.h "$repo"/runtime/*.c "$work"/
cp -R "$repo/runtime/tls" "$work/tls"
cp "$here/zyn.c" "$work/program.c"

# Zyn's name for each system, and Zig's
targets="linux-x86_64:x86_64-linux-musl linux-aarch64:aarch64-linux-musl macos-x86_64:x86_64-macos
macos-aarch64:aarch64-macos windows-x86_64:x86_64-windows-gnu windows-aarch64:aarch64-windows-gnu"

echo "Building zyn $version for every system ..."
pids=""
for target in $targets; do
    system=${target%%:*}
    case $system in windows-*) exe=zyn.exe; libs="-lm -lws2_32 -lcrypt32 -lbcrypt" ;; *) exe=zyn; libs="-lm" ;; esac
    mkdir -p "$work/$system"
    # Each in the background: a build takes a minute, on one core. zyn has TLS (from runtime/tls) for zyn run.
    (cd "$work" && "$@" cc -target "${target#*:}" -O2 -s -std=gnu11 -w -DZYN_TLS -Itls/include -Itls/library \
        -o "$system/$exe" program.c zyn.c zyn_values.c zyn_std.c zyn_gc.c zyn_system.c zyn_net.c zyn_zip.c zyn_profile.c zyn_takeover.c zyn_tls.c \
        tls/library/*.c $libs && echo "  $system") &
    pids="$pids $!"
done
failed=false
for pid in $pids; do
    wait "$pid" || failed=true
done
if $failed; then
    echo "A build failed" >&2
    exit 1
fi

rm -rf "$out"
mkdir -p "$out"
# Absolute, as the archives are made from inside the builds' folders
out=$(cd "$out" && pwd)
for target in $targets; do
    system=${target%%:*}
    rm -f "$work/$system"/*.pdb
    cp "$repo/LICENSE" "$work/$system/"
    case $system in
        windows-*)
            if command -v zip >/dev/null 2>&1; then
                (cd "$work/$system" && zip -q "$out/zyn-$system.zip" zyn.exe LICENSE)
            else
                (cd "$work/$system" && python3 -m zipfile -c "$out/zyn-$system.zip" zyn.exe LICENSE)
            fi
            ;;
        *) tar -czf "$out/zyn-$system.tar.gz" -C "$work/$system" zyn LICENSE ;;
    esac
done
if command -v sha256sum >/dev/null 2>&1; then
    (cd "$out" && sha256sum zyn-* > SHA256SUMS)
else
    (cd "$out" && shasum -a 256 zyn-* > SHA256SUMS)
fi
echo "$version" > "$out/version.txt"
echo "Done: $out"
ls -l "$out"
