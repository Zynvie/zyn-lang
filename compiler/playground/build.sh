#!/bin/sh
# Builds compiler/build/zyn.wasm, the docs site's playground: compiler/src/playground.zyn (Zyn's checker and
# interpreter) compiled to WebAssembly for WASI, which docs/assets/playground-worker.js runs in the browser.
#
#     compiler/playground/build.sh
#
# It needs compiler/build/zyn (compiler/bootstrap/build.sh builds it), Zig (found like the bootstrap finds it), and
# Node.js, for Binaryen's wasm-opt from npm. wasm-opt's --spill-pointers puts pointers that WebAssembly would keep
# out of sight in local variables on the C stack, where the garbage collector looks for them.
set -eu

here=$(cd "$(dirname "$0")" && pwd)
compiler=$(dirname "$here")
runtime="$compiler/../runtime"
out="$compiler/build"
zyn_home=${ZYN_HOME:-$HOME/.zyn}
binaryen=binaryen@132.0.0

if [ -n "${ZYN_ZIG:-}" ]; then
    zig="$ZYN_ZIG"
elif command -v zig >/dev/null 2>&1; then
    zig=zig
elif [ -x "$zyn_home/zig/0.17.1/ziglang/zig" ]; then
    zig="$zyn_home/zig/0.17.1/ziglang/zig"
elif python3 -m ziglang version >/dev/null 2>&1; then
    zig="python3 -m ziglang"
else
    echo "Zig isn't installed. Install it with:  pip install ziglang" >&2
    exit 1
fi

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cp "$runtime"/zyn.h "$runtime"/zyn_std.h "$runtime"/zyn.c "$runtime"/zyn_values.c "$runtime"/zyn_std.c \
    "$runtime"/zyn_gc.c "$runtime"/zyn_system.c "$runtime"/zyn_net.c "$runtime"/zyn_zip.c "$runtime"/zyn_profile.c "$runtime"/zyn_takeover.c "$work"/

echo "Compiling playground.zyn to C ..."
(cd "$compiler/src" && "$out/zyn" c playground.zyn > "$work/program.c")

# setjmp and longjmp (for runCatching and errors) use WebAssembly's exceptions, whose tag C can't define
cat > "$work/longjmp.s" <<'EOF'
.globl __c_longjmp
.tagtype __c_longjmp i32
__c_longjmp:
EOF

echo "Compiling it to WebAssembly ..."
flags="-target wasm32-wasi -O2 -std=gnu11 -w -mllvm -wasm-enable-sjlj -mexception-handling"
(cd "$work" && $zig cc $flags -o playground.wasm program.c zyn.c zyn_values.c zyn_std.c zyn_gc.c zyn_system.c \
    zyn_net.c zyn_zip.c zyn_profile.c zyn_takeover.c longjmp.s -lm -Wl,-z,stack-size=67108864)

# In two runs: in one, wasm-opt (itself WebAssembly, so with at most 4 GB) runs out of memory
features="--enable-exception-handling --enable-bulk-memory --enable-sign-ext --enable-nontrapping-float-to-int --enable-mutable-globals"
echo "Spilling pointers (wasm-opt) ..."
npx --yes --package="$binaryen" wasm-opt "$work/playground.wasm" $features --spill-pointers -o "$work/spilled.wasm"
echo "Optimizing (wasm-opt) ..."
npx --yes --package="$binaryen" wasm-opt "$work/spilled.wasm" $features -O2 --strip-debug -o "$out/zyn.wasm"
echo "Done: $out/zyn.wasm"
