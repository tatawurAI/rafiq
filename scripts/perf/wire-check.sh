#!/usr/bin/env bash
# Checks that R8 left the wire format alone, on an emulator or a test phone. Installs the benchmark APK, runs the
# WireCheck instrumentation inside it (android/src/benchmark/kotlin/ai/tatawur/rafiq/perf/WireCheck.kt) and prints
# its report. Build the APK first with ./gradlew :android:assembleBenchmark.
#
# Usage: wire-check.sh [--serial ID] [--apk FILE]
# Exit status: 0 passed, 1 failed, 2 bad setup.
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
repo="$(cd "$here/../.." && pwd)"
package=ai.tatawur.rafiq.benchmark
apk="$repo/android/build/outputs/apk/benchmark/android-benchmark.apk"
serial=""

die() { echo "wire-check.sh: $2" >&2; exit "$1"; }

while [ $# -gt 0 ]; do
  [ $# -ge 2 ] || die 2 "$1 needs a value"
  case "$1" in
    --serial) serial="$2" ;;
    --apk) apk="$2" ;;
    *) die 2 "unknown option $1" ;;
  esac
  shift 2
done

command -v adb >/dev/null || die 2 "adb not found; set PATH to the SDK's platform-tools"
[ -f "$apk" ] || die 2 "$apk not found. Run ./gradlew :android:assembleBenchmark first."
adbc() { if [ -n "$serial" ]; then adb -s "$serial" "$@"; else adb "$@"; fi; }
adbc get-state >/dev/null 2>&1 || die 2 "no phone or emulator found over adb"

# -r keeps the benchmark app's pairing and data. It never touches your real app, which has another id.
adbc install -r "$apk" >/dev/null || die 2 "could not install $apk"
report="$(adbc shell am instrument -w "$package/ai.tatawur.rafiq.perf.WireCheck" | tr -d '\r')"
echo "$report"
case "$report" in
  *"WIRE CHECK PASSED"*) exit 0 ;;
  *) exit 1 ;;
esac
