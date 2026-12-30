#!/usr/bin/env bash
# Records the app's baseline profile (android/src/main/baseline-prof.txt) on an emulator or a test phone.
#
# It installs a benchmark app built without R8, drives the journeys a person starts with through run.sh (start to
# the session list, open a long session, scroll and Load older, a streamed reply), then asks Android which classes
# and methods ran, and writes them as the profile. R8 renames them in the release build through its mapping.
# See scripts/perf/README.md for the setup: the fake bridge must be running and the benchmark app paired with it.
#
# Usage: capture-profile.sh [--serial ID] [--apk FILE] [--rounds N]
#   --apk     The benchmark APK built with -Prafiq.profileCapture=true. Default the Gradle output.
#   --rounds  How many times to drive the journeys. Default 3.
# Exit status: 0 written, 2 bad setup or a journey failed.
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
repo="$(cd "$here/../.." && pwd)"
package=ai.tatawur.rafiq.benchmark
apk="$repo/android/build/outputs/apk/benchmark/android-benchmark.apk"
out="$repo/android/src/main/baseline-prof.txt"
serial=""
rounds=3

die() { echo "capture-profile.sh: $2" >&2; exit "$1"; }

while [ $# -gt 0 ]; do
  [ $# -ge 2 ] || die 2 "$1 needs a value"
  case "$1" in
    --serial) serial="$2" ;;
    --apk) apk="$2" ;;
    --rounds) rounds="$2" ;;
    *) die 2 "unknown option $1" ;;
  esac
  shift 2
done

command -v adb >/dev/null || die 2 "adb not found; set PATH to the SDK's platform-tools"
[ -f "$apk" ] || die 2 "$apk not found. Build it with ./gradlew :android:assembleBenchmark -Prafiq.profileCapture=true"
adbc() { if [ -n "$serial" ]; then adb -s "$serial" "$@"; else adb "$@"; fi; }
adbc get-state >/dev/null 2>&1 || die 2 "no phone or emulator found over adb"

# A minified APK has renamed classes, and a profile of those names matches nothing in the next build.
if ! unzip -p "$apk" 'classes*.dex' | LC_ALL=C grep -ac 'Lai/tatawur/rafiq/client/sync/SyncingSessionRepository;' >/dev/null; then
  die 2 "$apk looks minified. Build it with -Prafiq.profileCapture=true."
fi

# -r keeps the benchmark app's pairing. It never touches your real app, which has another id.
adbc install -r "$apk" >/dev/null || die 2 "could not install $apk"
# Start from no profile, so only what the journeys run is recorded.
adbc shell cmd package compile --reset "$package" >/dev/null

work="$(mktemp -d "${TMPDIR:-/tmp}/rafiq-profile.XXXXXX")"
trap 'rm -rf "$work"' EXIT
serial_args=()
[ -n "$serial" ] && serial_args=(--serial "$serial")
for round in $(seq 1 "$rounds"); do
  echo "round $round of $rounds" >&2
  "$here/run.sh" --label "profile capture" --poll-only --cold 2 --warm 1 --stream-seconds 15 --swipes 20 \
    --out "$work/round-$round.md" ${serial_args[@]+"${serial_args[@]}"} >/dev/null ||
    die 2 "the journeys failed in round $round; see run.sh's message above"
done

# profileinstaller's receiver tells the running app to write its profile now, instead of when ART gets to it.
adbc shell am start -W -n "$package/ai.tatawur.rafiq.MainActivity" >/dev/null
sleep 2
adbc shell am broadcast -a androidx.profileinstaller.action.SAVE_PROFILE \
  -n "$package/androidx.profileinstaller.ProfileInstallReceiver" >/dev/null
sleep 3
adbc shell pm dump-profiles --dump-classes-and-methods "$package" >/dev/null
raw="$(adbc shell cat "/data/misc/profman/$package-primary.prof.txt" | tr -d '\r')"
[ -n "$raw" ] || die 2 "Android wrote an empty profile. Is the app profileable, and on Android 14 or later?"

# Everything that ran, libraries included: AndroidX ships profiles of its own, but they cover far less than the app
# runs. Left out: the benchmark-only code. Sorted, so a new capture diffs cleanly.
{
  echo "# The app's baseline profile: what runs from start to the session list, opening a long session, scrolling,"
  echo "# Load older and a streamed reply. Written by scripts/perf/capture-profile.sh; do not edit by hand."
  echo "$raw" | grep -v '^#' | grep -v 'ai/tatawur/rafiq/perf/' | LC_ALL=C sort -u
} > "$out"
echo "Wrote $(grep -vc '^#' "$out") rules to $out" >&2
