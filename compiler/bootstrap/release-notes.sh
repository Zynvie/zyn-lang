#!/bin/sh
# Prints the notes of a release: VERSION's section of CHANGELOG.md, then how to install Zyn. The release workflow
# uses it for the GitHub release, and stops if the version has no section, or an empty one:
#
#     compiler/bootstrap/release-notes.sh VERSION [REPOSITORY]
#
# VERSION is as in lib/version.txt (1.0.0), or Unreleased to see what the next release would say. REPOSITORY
# (owner/name) is where install.sh and install.ps1 are downloaded from: Zynvie/zyn-lang if not given.
set -eu

version=$1
repository=${2:-Zynvie/zyn-lang}
here=$(cd "$(dirname "$0")" && pwd)
changelog=$(dirname "$(dirname "$here")")/CHANGELOG.md

# From "## VERSION" (alone, or followed by a space and a date) to the next "## "
changes=$(awk -v heading="## $version" '
    $0 == heading || index($0, heading " ") == 1 { found = 1; next }
    found && /^## / { exit }
    found { print }
' "$changelog" | sed -e '/./,$!d')

if [ -z "$(printf '%s' "$changes" | tr -d '[:space:]')" ]; then
    echo "CHANGELOG.md has no section for $version: add \"## $version\" with what changed (the \"Unreleased\" section, renamed)" >&2
    exit 1
fi

printf '%s\n\n' "$changes"
cat <<NOTES
## Installing

On Linux or macOS:

\`\`\`bash
curl -fsSL https://raw.githubusercontent.com/$repository/main/install.sh | sh
\`\`\`

On Windows, in PowerShell:

\`\`\`powershell
irm https://raw.githubusercontent.com/$repository/main/install.ps1 | iex
\`\`\`

Already have Zyn? Run \`zyn upgrade\`.
NOTES
