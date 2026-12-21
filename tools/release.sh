#!/usr/bin/env bash
# Cuts a SupaFile release: bumps the version, writes the changelog section and
# the release-notes file, commits, tags and pushes. One command instead of the
# nine-step sequence in docs/DEVELOPING.md.
#
# Usage:
#   tools/release.sh 1.4.2 "Short one-line summary for the release page"
#
# Run it from a clean master that already contains everything being shipped.
# It pushes the commit and the tag; the tag push is what starts the release
# workflow, so nothing is published until that lands.
set -euo pipefail

usage() {
    cat >&2 <<'EOF'
Usage: tools/release.sh <version> "<summary>"

  <version>  semver without a leading "v", e.g. 1.4.2
  <summary>  one sentence for the top of the release notes

Example:
  tools/release.sh 1.4.2 "Sorting is faster on large folders and the Vault remembers your view."
EOF
    exit 64
}

[[ $# -eq 2 ]] || usage
version=${1#v}
summary=$2

if [[ ! "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
    echo "Version must look like 1.4.2 (got: $1)" >&2
    exit 64
fi

cd "$(dirname "$0")/.."

# A release is cut from master and only from master: the tag has to point at a
# commit that is already on the branch, or the release page links to code that
# only exists locally.
branch=$(git rev-parse --abbrev-ref HEAD)
if [[ "$branch" != "master" ]]; then
    echo "Releases are cut from master; you are on '$branch'." >&2
    echo "Merge your work first, then re-run this on master." >&2
    exit 1
fi

if [[ -n "$(git status --porcelain)" ]]; then
    echo "Working tree is not clean. Commit or stash first:" >&2
    git status --short >&2
    exit 1
fi

git fetch --quiet origin
if ! git rev-parse --verify --quiet "origin/master" >/dev/null; then
    echo "origin/master not found; check the remote name." >&2
    exit 1
fi
if [[ "$(git rev-parse HEAD)" != "$(git rev-parse origin/master)" ]]; then
    echo "Local master and origin/master differ. Pull or push first." >&2
    exit 1
fi

if git rev-parse --verify --quiet "refs/tags/v$version" >/dev/null; then
    echo "Tag v$version already exists." >&2
    exit 1
fi

gradle_file=app/build.gradle.kts
current_name=$(sed -n 's/^ *versionName *= *"\(.*\)"$/\1/p' "$gradle_file")
current_code=$(sed -n 's/^ *versionCode *= *\([0-9]*\)$/\1/p' "$gradle_file")

if [[ -z "$current_name" || -z "$current_code" ]]; then
    echo "Could not read versionCode/versionName from $gradle_file." >&2
    exit 1
fi

# Compare as version numbers so 1.4.10 correctly beats 1.4.9.
newest=$(printf '%s\n%s\n' "$current_name" "$version" | sort -V | tail -1)
if [[ "$version" == "$current_name" ]]; then
    echo "Version is already $version." >&2
    exit 1
fi
if [[ "$newest" != "$version" ]]; then
    echo "$version is older than the current $current_name." >&2
    exit 1
fi

if [[ ! -f CHANGELOG.md ]]; then
    echo "CHANGELOG.md not found; run this from the repository root." >&2
    exit 1
fi

if grep -q "^## \[$version\]" CHANGELOG.md; then
    echo "CHANGELOG.md already has a section for $version." >&2
    exit 1
fi

next_code=$((current_code + 1))
today=$(date +%Y-%m-%d)
notes="docs/release-notes/v$version.md"

if [[ -e "$notes" ]]; then
    echo "$notes already exists." >&2
    exit 1
fi

echo "Releasing $version (versionCode $current_code -> $next_code)"

# 1. Bump the version.
sed -i.bak \
    -e "s/^\( *\)versionCode *= *$current_code$/\1versionCode = $next_code/" \
    -e "s/^\( *\)versionName *= *\"$current_name\"$/\1versionName = \"$version\"/" \
    "$gradle_file"
rm -f "$gradle_file.bak"

if ! grep -q "versionName = \"$version\"" "$gradle_file"; then
    echo "Version bump did not apply to $gradle_file; aborting before anything else changes." >&2
    exit 1
fi

# 2. Start a changelog section. Anything already sitting under [Unreleased] moves
# into the new version, because that is what "unreleased" meant.
python3 - "$version" "$today" <<'PY'
import re
import sys

version, today = sys.argv[1], sys.argv[2]
path = "CHANGELOG.md"
with open(path, encoding="utf-8") as handle:
    text = handle.read()

heading = f"## [{version}] - {today}\n"
unreleased = re.search(r"^## \[Unreleased\]\n(.*?)(?=^## \[)", text, re.M | re.S)
if unreleased is None:
    raise SystemExit("Could not find a [Unreleased] section in CHANGELOG.md")

body = unreleased.group(1).strip("\n")
if body.strip():
    replacement = f"## [Unreleased]\n\n{heading}\n{body}\n\n"
else:
    replacement = (
        f"## [Unreleased]\n\n{heading}\n"
        "### Changed\n\n- TODO: describe what changed in this release.\n\n"
    )

text = text[: unreleased.start()] + replacement + text[unreleased.end():]
with open(path, "w", encoding="utf-8") as handle:
    handle.write(text)
print("Wrote CHANGELOG.md section for", version)
PY

# 3. Scaffold the release notes. The workflow publishes this file verbatim, so it
# has to exist before the tag is pushed or the page falls back to a PR list.
mkdir -p docs/release-notes
cat > "$notes" <<EOF
$summary

## Changed

- TODO: what a user will notice.

## Notes for this build

- Version code $next_code, version name $version.
- Installs over the previous release; the signing key is unchanged.

## Download

- \`SupaFile-v$version-arm64-v8a.apk\` — for any phone made since roughly 2016.
- \`SupaFile-v$version-armeabi-v7a.apk\` — for older 32-bit devices.

x86 phones and emulators are not supported.

## Install

1. Download the APK matching your phone from the release assets.
2. Allow installation from your browser or file manager when Android asks.
3. Open SupaFile and grant storage access when prompted.

Requires Android 10 (API 29) or newer. This build is signed with the same release key as earlier releases, so it installs over them.

## Verify the download

\`\`\`sh
sha256sum -c SHA256SUMS.txt
\`\`\`

Each asset also carries a build-provenance attestation:

\`\`\`sh
gh attestation verify SupaFile-v$version-arm64-v8a.apk --repo nyekeza/SupaFile
\`\`\`

## License

SupaFile is licensed under the GNU General Public License v3.0 (\`GPL-3.0-only\`). See [LICENSE](https://github.com/nyekeza/SupaFile/blob/master/LICENSE) for the full terms. Builds published before the GPL-3.0 transition were released under an earlier proprietary license.
EOF

# 4. Commit, tag, push. The tag push is what triggers the release workflow.
git add "$gradle_file" CHANGELOG.md "$notes"
git commit --quiet -m "Release $version"
git tag -a "v$version" -m "SupaFile $version"
git push --quiet origin master
git push --quiet origin "v$version"

echo
echo "Released $version."
echo "  commit : $(git rev-parse --short HEAD)"
echo "  tag    : v$version"
echo
echo "The release workflow is running. Watch it with:"
echo "  gh run watch \$(gh run list --workflow=release.yml --limit=1 --json databaseId -q '.[0].databaseId')"
echo
echo "Fill in the TODO markers in $notes before that run publishes, or"
echo "re-run the tag build afterwards with 'gh release edit v$version --notes-file $notes'."
