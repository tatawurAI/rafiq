#!/usr/bin/env bash
# Times the Rafiq app on a phone over adb, against the fixed session that scripts/perf/fake-bridge.py serves.
# See scripts/perf/README.md for the setup. Needs: adb, curl, python3, perl (all on a stock Mac with the SDK tools).
#
# Usage: run.sh --label <text> [options]
#   --label TEXT        What is installed, for the report, for example "v0.1.0 benchmark". Required.
#   --package ID        App id to measure. Must end in .benchmark: this never touches your real app. Default
#                       ai.tatawur.rafiq.benchmark.
#   --serial ID         adb device, when more than one is attached.
#   --control URL       The fake bridge's control port. Default http://127.0.0.1:8742.
#   --steps LIST        Comma list of cold,warm,stream,scroll. Default all.
#   --cold N            Cold runs. Default 5.
#   --warm N            Warm runs for each of the 3 s and 30 s waits. Default 10.
#   --stream-seconds N  Length of the streamed reply. Default 60.
#   --done-regex RE     Screen text that shows when the end of the session is on screen. Default the fixture's last reply.
#   --open-timeout N    Seconds to wait for it before the run fails. Default 60.
#   --poll-only         Time opens by polling the screen even when the app logs RafiqPerf marks. Use it to compare
#                       builds where some lack the marks (old tags have none). Both sides must use it.
#   --swipes N          Swipes up in the scroll step; about 5 rows each. Default 40.
#   --budget FILE       Fail (exit 1) when a median or p90 is over the limits in FILE. See summarize.py.
#   --out FILE          Where to write the report. Default build/perf/<time>-<label>.md.
#   --max-temp-c N      Refuse to start or go on when the battery is hotter than this. Default 38.
#   --min-battery N     Refuse when the battery is below this percent. Default 30.
# Exit status: 0 ok, 1 a budget was exceeded, 2 bad setup, 3 the phone is too hot or too low.
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
repo="$(cd "$here/../.." && pwd)"
package=ai.tatawur.rafiq.benchmark
activity=ai.tatawur.rafiq.MainActivity
serial=""
control=http://127.0.0.1:8742
steps=cold,warm,stream,scroll
cold_runs=5
warm_runs=10
stream_seconds=60
swipes=40
poll_only=0
done_regex='Step [0-9]+ is faster now'
open_timeout=60
budget=-
label=""
out=""
max_temp=38
min_battery=30

die() { echo "run.sh: $2" >&2; exit "$1"; }

while [ $# -gt 0 ]; do
  if [ "$1" = --poll-only ]; then poll_only=1; shift; continue; fi
  [ $# -ge 2 ] || die 2 "$1 needs a value"
  case "$1" in
    --label) label="$2" ;;
    --done-regex) done_regex="$2" ;;
    --open-timeout) open_timeout="$2" ;;
    --package) package="$2" ;;
    --serial) serial="$2" ;;
    --control) control="$2" ;;
    --steps) steps="$2" ;;
    --cold) cold_runs="$2" ;;
    --warm) warm_runs="$2" ;;
    --stream-seconds) stream_seconds="$2" ;;
    --swipes) swipes="$2" ;;
    --budget) budget="$2" ;;
    --out) out="$2" ;;
    --max-temp-c) max_temp="$2" ;;
    --min-battery) min_battery="$2" ;;
    *) die 2 "unknown option $1" ;;
  esac
  shift 2
done
[ -n "$label" ] || die 2 "--label is required"
case "$package" in *.benchmark) ;; *) die 2 "--package must be a benchmark app id (ending in .benchmark), never your real app" ;; esac
[ "$budget" = - ] || [ -f "$budget" ] || die 2 "budget file $budget not found"
command -v adb >/dev/null || die 2 "adb not found; set PATH to the SDK's platform-tools"
curl -fsS -m 5 -XPOST "$control/perf/status" >/dev/null || die 2 "the fake bridge's control port $control does not answer"

adbc() { if [ -n "$serial" ]; then adb -s "$serial" "$@"; else adb "$@"; fi; }
now_ms() { perl -MTime::HiRes=time -e 'printf "%d\n", time*1000'; }
work="$(mktemp -d "${TMPDIR:-/tmp}/rafiq-perf.XXXXXX")"
cleanup() {
  # The pid file, because the logcat is started inside a command substitution, a subshell.
  [ -f "$work/logcat.pid" ] && kill "$(cat "$work/logcat.pid")" 2>/dev/null || true
  rm -rf "$work"
}
trap cleanup EXIT
# An empty value is not recorded, so summarize.py sees a missing run and fails.
record() { if [ -n "$2" ]; then echo "$2" >> "$work/$1.txt"; fi; }
# Like measure, for a setup step whose output is not a measurement.
must() {
  "$@" >/dev/null || exit $?
}
# Runs a measuring function in a subshell, and stops the whole script when it fails: `die` alone only ends the
# subshell. Usage: measure <metric> <function> [args].
measure() {
  local metric="$1" value
  shift
  value="$("$@")" || exit $?
  record "$metric" "$value"
}

battery_field() { adbc shell dumpsys battery | tr -d '\r' | awk -F': *' -v k="$1" '$1 ~ "^ *"k"$" {print $2; exit}'; }

check_battery() {
  local level temp
  level="$(battery_field level)"
  temp="$(battery_field temperature)"
  [ -n "$level" ] && [ -n "$temp" ] || die 2 "could not read the battery from the phone"
  if [ "$level" -lt "$min_battery" ]; then die 3 "battery is at $level%, below $min_battery%. Charge it and run again."; fi
  if [ $((temp)) -gt $((max_temp * 10)) ]; then
    die 3 "battery is at $((temp / 10)).$((temp % 10)) C, above $max_temp C. Let it cool and run again."
  fi
}

ui_dump() { adbc exec-out uiautomator dump /dev/tty > "$work/ui.xml" 2>/dev/null || true; }
# Prints "x y" of the first node whose text matches, polling up to $2 seconds.
ui_wait() {
  local deadline=$(( $(now_ms) + $2 * 1000 ))
  while [ "$(now_ms)" -lt "$deadline" ]; do
    ui_dump
    if python3 -I "$here/ui.py" find "$work/ui.xml" "$1"; then return 0; fi
  done
  return 1
}
tap() { adbc shell input tap "$1" "$2"; }

launch() {
  adbc shell am force-stop "$package"
  local result
  result="$(adbc shell am start -W -n "$package/$activity" | tr -d '\r')"
  echo "$result" | awk '/TotalTime/ {print $2}'
}

# Opens the session row at "$1 $2" and prints the milliseconds until the bottom of the chat shows. When the app
# logs RafiqPerf marks (chat_open, chat_settled) their gap is used. Otherwise the phone is polled, which is
# accurate to about a second.
open_and_time() {
  : > "$work/marks.txt"
  adbc logcat -c
  # Started as a plain command, not through adbc, so $! is the adb process itself and kill reaches it.
  adb ${serial:+-s "$serial"} logcat -v epoch -s RafiqPerf:I > "$work/marks.txt" &
  logcat_pid=$!
  echo "$logcat_pid" > "$work/logcat.pid"
  local start end
  start="$(now_ms)"
  tap "$1" "$2"
  if ! ui_wait "$done_regex" "$open_timeout" >/dev/null; then
    kill "$logcat_pid" 2>/dev/null || true
    die 2 "the end of the session never showed. Is the fake bridge serving it, and is the phone paired?"
  fi
  end="$(now_ms)"
  kill "$logcat_pid" 2>/dev/null || true
  wait "$logcat_pid" 2>/dev/null || true
  rm -f "$work/logcat.pid"
  local opened settled
  opened="$(awk '/chat_open/ {print $1}' "$work/marks.txt" | tail -1)"
  settled="$(awk '/chat_settled/ {print $1}' "$work/marks.txt" | tail -1)"
  if [ "$poll_only" = 0 ] && [ -n "$opened" ] && [ -n "$settled" ]; then
    echo "marks" > "$work/mode.txt"
    awk -v a="$opened" -v b="$settled" 'BEGIN {printf "%d\n", (b - a) * 1000}'
  else
    echo "ui-poll (about 2 s resolution)" > "$work/mode.txt"
    echo $((end - start))
  fi
}

fresh_session() { curl -fsS -m 30 -XPOST "$control/perf/fresh" >/dev/null; }

# Launches cold and waits for the list row. Prints the launch time, and leaves the row's position in $work/row.txt.
launch_to_list() {
  local launch_ms
  launch_ms="$(launch)"
  ui_wait 'weather-app' 60 > "$work/row.txt" || {
    if ui_wait 'Connect to your server' 2 >/dev/null; then die 2 "the app is not paired. See scripts/perf/README.md."; fi
    die 2 "the session list never showed"
  }
  echo "$launch_ms"
}

gfx_read() { # prefix
  local text
  text="$(adbc shell dumpsys gfxinfo "$package" | tr -d '\r')"
  record "$1_jank_pct" "$(echo "$text" | sed -n 's/^Janky frames: [0-9]* (\([0-9.]*\)%).*/\1/p' | head -1)"
  record "$1_p50_ms" "$(echo "$text" | sed -n 's/^50th percentile: \([0-9]*\)ms/\1/p' | head -1)"
  record "$1_p90_ms" "$(echo "$text" | sed -n 's/^90th percentile: \([0-9]*\)ms/\1/p' | head -1)"
  record "$1_p99_ms" "$(echo "$text" | sed -n 's/^99th percentile: \([0-9]*\)ms/\1/p' | head -1)"
}

has_step() { case ",$steps," in *",$1,"*) return 0 ;; *) return 1 ;; esac; }

adbc get-state >/dev/null 2>&1 || die 2 "no phone found over adb"
adbc shell pm path "$package" >/dev/null || die 2 "$package is not installed on the phone"
check_battery
model="$(adbc shell getprop ro.product.model | tr -d '\r')"
started_level="$(battery_field level)"
started_temp="$(battery_field temperature)"
events="$(curl -fsS -m 5 -XPOST "$control/perf/status" | python3 -I -c 'import json,sys; print(json.load(sys.stdin)["events"])')"
adbc shell input keyevent KEYCODE_WAKEUP
adbc shell wm dismiss-keyguard 2>/dev/null || true

if has_step cold; then
  echo "cold: $cold_runs runs" >&2
  for _ in $(seq 1 "$cold_runs"); do
    check_battery
    fresh_session
    measure launch_ms launch_to_list
    measure cold_open_ms open_and_time $(cat "$work/row.txt")
    sleep 3
    record pss_kb "$(adbc shell dumpsys meminfo "$package" | tr -d '\r' | awk '/TOTAL PSS:/ {print $3; exit}')"
  done
fi

if has_step warm; then
  # The session is already cached by the cold step, or here by one open.
  fresh_session
  must launch_to_list
  must open_and_time $(cat "$work/row.txt")
  for wait_s in 3 30; do
    echo "warm after ${wait_s} s: $warm_runs runs" >&2
    for _ in $(seq 1 "$warm_runs"); do
      check_battery
      adbc shell input keyevent KEYCODE_BACK
      ui_wait 'weather-app' 30 > "$work/row.txt" || die 2 "back from the chat did not reach the session list"
      sleep "$wait_s"
      measure "warm${wait_s}_open_ms" open_and_time $(cat "$work/row.txt")
    done
  done
fi

if has_step stream; then
  echo "stream: ${stream_seconds} s" >&2
  check_battery
  fresh_session
  must launch_to_list
  must open_and_time $(cat "$work/row.txt")
  sleep 3
  adbc shell dumpsys gfxinfo "$package" reset >/dev/null
  curl -fsS -m 10 -XPOST "$control/perf/stream?seconds=$stream_seconds" >/dev/null
  sleep $((stream_seconds + 3))
  gfx_read stream
fi

if has_step scroll; then
  echo "scroll: $swipes swipes" >&2
  check_battery
  fresh_session
  must launch_to_list
  must open_and_time $(cat "$work/row.txt")
  sleep 3
  adbc shell dumpsys gfxinfo "$package" reset >/dev/null
  for _ in $(seq 1 "$swipes"); do
    adbc shell input swipe 540 700 540 2000 120
    sleep 0.2
  done
  gfx_read scroll
  if older="$(ui_wait 'Load older' 5)"; then
    start="$(now_ms)"
    tap $older
    while ui_wait 'Load older' 1 >/dev/null && [ $(( $(now_ms) - start )) -lt 20000 ]; do :; done
    record load_older_ms $(( $(now_ms) - start ))
  fi
fi

expect=()
if has_step cold; then expect+=(--expect "launch_ms=$cold_runs" --expect "cold_open_ms=$cold_runs" --expect "pss_kb=$cold_runs"); fi
if has_step warm; then expect+=(--expect "warm3_open_ms=$warm_runs" --expect "warm30_open_ms=$warm_runs"); fi
if has_step stream; then expect+=(--expect stream_jank_pct=1 --expect stream_p50_ms=1 --expect stream_p90_ms=1 --expect stream_p99_ms=1); fi
if has_step scroll; then expect+=(--expect scroll_jank_pct=1 --expect scroll_p90_ms=1); fi

mode="$(cat "$work/mode.txt" 2>/dev/null || echo "not measured")"
[ -n "$out" ] || out="$repo/build/perf/$(date +%Y%m%d-%H%M%S)-$(echo "$label" | tr -c 'A-Za-z0-9\n' '-').md"
mkdir -p "$(dirname "$out")"
ended_level="$(battery_field level)"
ended_temp="$(battery_field temperature)"
status=0
python3 -I "$here/summarize.py" "$work" "$budget" ${expect[@]+"${expect[@]}"} \
  "Build=$label ($package)" \
  "Repository commit=$(git -C "$repo" rev-parse --short HEAD 2>/dev/null || echo unknown)" \
  "Phone=$model" \
  "Battery at start=$started_level% at $((started_temp / 10)).$((started_temp % 10)) C" \
  "Battery at end=$ended_level% at $((ended_temp / 10)).$((ended_temp % 10)) C" \
  "Session=$events events, replayed by fake-bridge.py" \
  "Open timing=$mode" \
  "Date=$(date -u +%Y-%m-%dT%H:%MZ)" | tee "$out" || status=$?
echo "Report: $out" >&2
exit "$status"
