# Timing the app on a phone

These scripts put numbers on how fast Rafiq feels, on a real phone, so a change can be judged by them.

The app talks to a fake bridge that replays one fixed long session, so every run sees the same load. A host script drives the phone over adb and writes a table.

## What is here

| File | What it does |
|---|---|
| `fake-bridge.py` | Serves a fixed session of about 5k or 50k events, and streams a long markdown reply with two busy subagents on request. Standard library only. |
| `run.sh` | Drives the phone: cold open, warm reopen after 3 s and 30 s, 60 s of streaming, scroll up and Load older, memory. Writes a markdown table. |
| `summarize.py` | Makes the table and checks a budget file. |
| `ui.py` | Finds text on the phone's screen. |
| `make-test-ca.sh` | For an emulator only: makes a throwaway certificate authority, so the app can trust the fake bridge over HTTPS. |
| `budget.example` | A budget file to copy. |

## The benchmark build

`./gradlew :android:assembleBenchmark` builds a release-like app. It is not debuggable, has no R8 yet, is signed with the debug key and can be profiled with `adb shell`. Its id is `ai.tatawur.rafiq.benchmark`, so it installs beside your real app.

The APK is at `android/build/outputs/apk/benchmark/android-benchmark.apk`.

To see which Compose code the compiler can skip, add `-Prafiq.composeReports=true`. The reports land in `android/build/compose_compiler/`.

## Run it on your phone

The phone reaches the fake bridge over your tailnet, so the certificate is a real one.

1. On your Mac, start the fake bridge: `python3 -I scripts/perf/fake-bridge.py --events 5000`. Use `--events 50000` for the large session.
2. Put HTTPS in front of it: `tailscale serve --bg --https=8741 http://127.0.0.1:8741`.
3. Install the app you want to time. For a release APK, use `adb install -r rafiq-0.1.0.apk`. For the benchmark build, use `adb install -r android/build/outputs/apk/benchmark/android-benchmark.apk`.
4. Open the app and pair it with the fake bridge. The address is `https://<your mac>.<tailnet>.ts.net:8741` and the code is `ABCD-EFGH`. Each app id keeps its own pairing, so do this once per app.
5. Keep the phone awake, on the charger or above 30% battery, and cool. Turn off animations only if you do so for every run.
6. Run `scripts/perf/run.sh --label "main benchmark"`. Add `--package ai.tatawur.rafiq` to time a release APK.

The script refuses to start above 38 C or below 30% battery, and stops if the phone gets too hot half way.

## Reading the result

The report has a median and a p90 for each measure. Compare builds only from the same phone, the same fixture and the same battery range.

Opens are timed from the tap to the end of the conversation showing. If the app writes the `RafiqPerf` log marks (`chat_open`, `chat_settled`), their gap is used. Otherwise the script polls the screen, which is accurate to about a second. The report says which one it used.

Frame times come from `dumpsys gfxinfo`, which the script resets before each step.

## Budgets

Copy `budget.example` and pass it with `--budget`. The script exits 1 when a median or p90 is over its limit, or when a budgeted measure has no data. Exit 2 is a bad setup and 3 is a phone that is too hot or too low on battery.

## Smoke test on the emulator

Emulator numbers prove the script works. They are never a gate.

1. `scripts/perf/make-test-ca.sh <folder>`.
2. `./gradlew :android:assembleBenchmark -Prafiq.perfCa=<folder>/ca.pem`. The app then trusts that one extra certificate authority.
3. Start the fake bridge with `--cert <folder>/server.pem --key <folder>/server.key`, then `adb reverse tcp:8741 tcp:8741`.
4. Install the APK and open `rafiq://pair?url=https://localhost:8741&code=ABCD-EFGH` with `adb shell am start -a android.intent.action.VIEW -d '<link>'`. Tap Connect.
5. Run `run.sh` with small counts, for example `--cold 2 --warm 2 --stream-seconds 10`.

Do not build the APK you time on a phone with `-Prafiq.perfCa`.

## The fixture

`fake-bridge.py` follows the shape of `client/src/test/kotlin/ai/tatawur/rafiq/client/LongSession.kt`: conversations split by `conversation_started`, turns with a prompt, tool calls with long output, a subagent every twelfth turn and a reply. If the wire protocol changes, the app stops decoding the events. Run the emulator smoke test after a protocol change.

Control port (loopback only, default 8742): `POST /perf/fresh` gives the session a new id so the app has no cached copy, `POST /perf/stream?seconds=60` starts the streamed reply, `POST /perf/reset` drops what was streamed and `POST /perf/status` reports the state.
