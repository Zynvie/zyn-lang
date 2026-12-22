#!/bin/sh
# Installs zyn, the Zyn command, on Linux and macOS:
#
#     curl -fsSL https://raw.githubusercontent.com/Zynvie/zyn-lang/main/install.sh | sh
#     curl -fsSL https://raw.githubusercontent.com/Zynvie/zyn-lang/main/install.sh | sh -s -- 0.2.0   (a version)
#
# It downloads the release for this system from GitHub, checks it against the release's SHA256SUMS, and puts zyn in
# ~/.zyn/bin ($ZYN_INSTALL to choose another folder). $ZYN_RELEASES can name another place laid out as GitHub's
# releases are. On Windows, use install.ps1 instead.
set -eu

releases=${ZYN_RELEASES:-https://github.com/Zynvie/zyn-lang/releases}
releases=${releases%/}
dir=${ZYN_INSTALL:-$HOME/.zyn/bin}
version=${1:-}
version=${version#v}

fail() {
    echo "Error: $1" >&2
    exit 1
}

case "$(uname -s)" in
    Linux) os=linux ;;
    Darwin) os=macos ;;
    MINGW*|MSYS*|CYGWIN*) fail "on Windows, install Zyn with install.ps1 (in PowerShell): irm https://raw.githubusercontent.com/Zynvie/zyn-lang/main/install.ps1 | iex" ;;
    *) fail "there are no Zyn releases for $(uname -s) (they're for Linux, macOS and Windows)" ;;
esac
case "$(uname -m)" in
    x86_64|amd64) cpu=x86_64 ;;
    aarch64|arm64) cpu=aarch64 ;;
    *) fail "there are no Zyn releases for $(uname -m) processors (they're for x86_64 and arm64)" ;;
esac
# A Mac with Apple silicon can run this script translated (Rosetta), where uname says x86_64
if [ "$os" = macos ] && [ "$cpu" = x86_64 ] && [ "$(sysctl -n sysctl.proc_translated 2>/dev/null || echo 0)" = 1 ]; then
    cpu=aarch64
fi
system="$os-$cpu"
archive="zyn-$system.tar.gz"
if [ -n "$version" ]; then
    release="$releases/download/v$version"
else
    release="$releases/latest/download"
fi

download() {
    if command -v curl >/dev/null 2>&1; then
        curl -fsL -o "$2" "$1"
    elif command -v wget >/dev/null 2>&1; then
        wget -q -O "$2" "$1"
    else
        fail "downloading needs curl or wget"
    fi
}

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

echo "Downloading zyn${version:+ $version} for $system ..."
download "$release/$archive" "$work/$archive" || fail "there's no $archive at $release. The versions are at $releases"
download "$release/SHA256SUMS" "$work/SHA256SUMS" || fail "couldn't download $release/SHA256SUMS, to check the download"

expected=$(awk -v name="$archive" '$2 == name || $2 == "*" name { print $1 }' "$work/SHA256SUMS")
if command -v sha256sum >/dev/null 2>&1; then
    actual=$(sha256sum "$work/$archive" | awk '{ print $1 }')
else
    actual=$(shasum -a 256 "$work/$archive" | awk '{ print $1 }')
fi
[ -n "$expected" ] && [ "$expected" = "$actual" ] || fail "the download isn't the file the release lists in SHA256SUMS"

mkdir -p "$work/unpacked" "$dir"
tar -xzf "$work/$archive" -C "$work/unpacked"
[ -f "$work/unpacked/zyn" ] || fail "$archive has no zyn in it"
chmod +x "$work/unpacked/zyn"
# Copied next to the old one first, so the last step is a rename (which a running zyn doesn't mind)
cp "$work/unpacked/zyn" "$dir/zyn.new"
mv -f "$dir/zyn.new" "$dir/zyn"

echo "Installed $("$dir/zyn" --version) in $dir/zyn"
case ":$PATH:" in
    *":$dir:"*) ;;
    *)
        case "${SHELL:-}" in
            */fish) line="fish_add_path $dir"; file="~/.config/fish/config.fish" ;;
            */zsh) line="export PATH=\"$dir:\$PATH\""; file="~/.zshrc" ;;
            *) line="export PATH=\"$dir:\$PATH\""; file="~/.bashrc" ;;
        esac
        echo
        echo "$dir isn't on your PATH. To type zyn anywhere, add this line to $file, then open a new terminal:"
        echo
        echo "    $line"
        ;;
esac
echo
echo "Native builds need Zig: zyn downloads it the first time it needs it. Programs that use Java need a JDK 21+."
