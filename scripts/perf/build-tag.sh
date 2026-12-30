#!/usr/bin/env bash
# Builds the benchmark app of an older tag, so two versions can be timed by the same app id.
# Usage: build-tag.sh <tag> [output folder]     for example: build-tag.sh v0.2.0-rc.7
#
# It makes a temporary git worktree of the tag, applies only the benchmark build changes (android/build.gradle.kts and
# android/src/benchmark) from this checkout, builds `:android:assembleBenchmark`, copies the APK out as
# rafiq-benchmark-<tag>.apk and removes the worktree. It installs nothing and never touches your phone.
# Run it from a checkout that has the benchmark build, such as main.
set -euo pipefail

tag="${1:?Usage: build-tag.sh <tag> [output folder]}"
repo="$(git -C "$(dirname "$0")" rev-parse --show-toplevel)"
name="$(basename "$repo")"
out="${2:-$repo/build/perf/apks}"
safe="$(echo "$tag" | tr -c 'A-Za-z0-9.\n' '-')"

git -C "$repo" rev-parse --verify --quiet "$tag^{commit}" >/dev/null || {
  echo "build-tag.sh: no tag or commit named $tag. Try: git fetch --tags" >&2
  exit 2
}

# The commit that first added the benchmark scripts. Its parent is what the benchmark changes were made against.
first="$(git -C "$repo" log --diff-filter=A --format=%H -- scripts/perf/fake-bridge.py | tail -1)"
[ -n "$first" ] || { echo "build-tag.sh: this checkout has no scripts/perf history" >&2; exit 2; }

if [ -n "${WORKTREE_ROOT:-}" ] && [ -d "$WORKTREE_ROOT" ]; then
  dest="$WORKTREE_ROOT/$name/perf-tag-$safe"
else
  dest="$(dirname "$repo")/$name-perf-tag-$safe"
fi
[ ! -e "$dest" ] || { echo "build-tag.sh: $dest exists. Remove it with: git worktree remove --force $dest" >&2; exit 2; }
mkdir -p "$(dirname "$dest")" "$out"
git -C "$repo" worktree add -q --detach "$dest" "$tag"
trap 'git -C "$repo" worktree remove --force "$dest" >/dev/null 2>&1 || true' EXIT

git -C "$repo" diff "$first^" HEAD -- android/build.gradle.kts android/src/benchmark > "$dest/benchmark.patch"
(cd "$dest" && git apply --index benchmark.patch) || {
  echo "build-tag.sh: the benchmark build changes do not apply to $tag" >&2
  exit 2
}
rm -f "$dest/benchmark.patch"

if [ -f "$repo/local.properties" ]; then
  cp "$repo/local.properties" "$dest/local.properties"
else
  echo "sdk.dir=${ANDROID_HOME:?set ANDROID_HOME or create local.properties}" > "$dest/local.properties"
fi

(cd "$dest" && timeout 1200 ./gradlew --console=plain -q :android:assembleBenchmark)
apk="$out/rafiq-benchmark-$safe.apk"
cp "$dest/android/build/outputs/apk/benchmark/android-benchmark.apk" "$apk"
echo "$apk"
