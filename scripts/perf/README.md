# Timing the app on a phone

These scripts put numbers on how fast Rafiq feels, on a real phone, so a change can be judged by them.

The app talks to a fake bridge that replays one fixed long session, so every run sees the same load. A host script drives the phone over adb and writes a table.

## What is here

| File | What it does |
|---|---|
| `fake-bridge.py` | Serves a fixed session of about 5k or 50k events, and streams a long markdown reply with two busy subagents on request. With `--extras` it also serves a Terminal and the cards the long session lacks. Standard library only. |
| `run.sh` | Drives the phone: cold open, warm reopen after 3 s and 30 s, 60 s of streaming, scroll up and Load older, memory. Writes a markdown table. |
| `summarize.py` | Makes the table and checks a budget file. |
| `ui.py` | Finds text on the phone's screen. |
| `build-tag.sh` | Builds the benchmark app of an older tag. |
| `make-test-ca.sh` | For an emulator only: makes a throwaway certificate authority, so the app can trust the fake bridge over HTTPS. |
| `wire-check.sh` | Checks that R8 left the wire format alone, inside the installed benchmark app. |
| `capture-profile.sh` | Records the app's baseline profile, `android/src/main/baseline-prof.txt`. |
| `budget.example` | A budget file to copy. |

## The benchmark build

`./gradlew :android:assembleBenchmark` builds a release-like app. It is not debuggable, runs through R8 and carries the baseline profile like a release, is signed with the debug key and can be profiled with `adb shell`. Its id is `ai.tatawur.rafiq.benchmark`, so it installs beside your real app and has its own pairing and data.

The APK is at `android/build/outputs/apk/benchmark/android-benchmark.apk`.

To see which Compose code the compiler can skip, add `-Prafiq.composeReports=true`. The reports land in `android/build/compose_compiler/`.

## Older versions

To time an older version, build its benchmark app: `scripts/perf/build-tag.sh v0.2.0-rc.7`. It makes a temporary worktree of the tag, applies only the benchmark build changes, builds, copies the APK to `build/perf/apks/rafiq-benchmark-<tag>.apk` and removes the worktree. It installs nothing.

Every benchmark app has the same id, so you compare versions one after another on the same phone.

## Run it on your phone

Never install, uninstall or pair your real app (`ai.tatawur.rafiq`) for this. A release build of an older version cannot be installed over a newer one, and removing the real app wipes your pairing and key. `run.sh` refuses any id that does not end in `.benchmark`.

The phone reaches the fake bridge over your tailnet, so the certificate is a real one.

1. On your Mac, start the fake bridge: `python3 -I scripts/perf/fake-bridge.py --events 5000`. Use `--events 50000` for the large session. Leave it running.
2. Put HTTPS in front of it: `tailscale serve --bg --https=8741 http://127.0.0.1:8741`.
3. Build what you want to time: `./gradlew :android:assembleBenchmark` for this checkout, and `scripts/perf/build-tag.sh <tag>` for each older version.
4. For each APK in turn:
   1. Remove the previous benchmark app: `adb uninstall ai.tatawur.rafiq.benchmark`. This removes only the benchmark app and its pairing. Versions can store data differently, so start clean each time.
   2. Install the APK: `adb install android/build/outputs/apk/benchmark/android-benchmark.apk`, or the file from `build/perf/apks/`.
   3. Open the app and pair it with the fake bridge. The address is `https://<your mac>.<tailnet>.ts.net:8741` and the code is `ABCD-EFGH`.
   4. Keep the phone awake and cool, and above 30% battery. Run `scripts/perf/run.sh --label "<version> benchmark" --poll-only`.
5. When you are done, stop the fake bridge and turn the proxy off: `tailscale serve --https=8741 off`.

Use `--poll-only` whenever you compare builds. Old versions do not log the `RafiqPerf` marks that newer ones do, and a number from marks cannot be compared with a number from polling.

## Reading the result

The report has a median and a p90 for each measure. Compare builds only from the same phone, the same fixture and the same battery range.

Opens are timed from the tap to the end of the conversation showing. If the app writes the `RafiqPerf` log marks (`chat_open`, `chat_settled`), their gap is used. Otherwise, and always with `--poll-only`, the script polls the screen, which has a floor of about 2 s. The report says which one it used.

The cold step is process-cold: the app process is stopped and started again, and the session has a new id, so the app has no cached copy of it. The app may still download it before you tap, as it does for you.

A run fails when it loses samples. If an open never reaches the end of the session, the script stops with exit 2. If a measure ends with fewer values than runs, the table says so and the exit status is 1.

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

## Release build checks

The release build runs through R8, which shrinks and renames the code. These checks need an emulator or a test phone, so CI does not run them. Run them after you change `android/proguard-rules.pro`, a library version, or the wire protocol.

### The wire format after R8

`wire-check.sh` installs the benchmark app and runs `WireCheck` inside it (`android/src/benchmark/kotlin/ai/tatawur/rafiq/perf/WireCheck.kt`). Because the check is part of the app, R8 shrinks it together with the app, and it runs exactly the code a release runs. It decodes every sample in `android/src/benchmark/assets/wire-samples.txt`, encodes it again and compares the fields. It fails when a sample decodes to an unknown payload, which is how a broken serializer shows in the app, and when a payload, content block or terminal message kind has no sample.

1. `./gradlew :android:assembleBenchmark`
2. `scripts/perf/wire-check.sh`. It prints `WIRE CHECK PASSED` and exits 0, or lists what failed and exits 1.

When you add a payload kind or a wire type, add a sample line for it. The check tells you which one is missing.

### A smoke run

On an emulator, set up as in the smoke test above, but start the fake bridge with `--extras`. Pair, open the session, scroll up to the earlier conversation and Load older, then `curl -XPOST http://127.0.0.1:8742/perf/stream?seconds=20` for a streamed reply and `curl -XPOST http://127.0.0.1:8742/perf/extras` for an approval, a sign-in, a preview, open ports, a changed file and an image. Answer the approval and open Terminal. The Terminal screen is a secure window, so a screenshot of it is black: read it with `adb shell uiautomator dump` instead. If the app crashes, `adb logcat` shows the stack trace with renamed classes. Turn it back into source names with `retrace` from the SDK's `cmdline-tools` and the `mapping.txt` of that build: `retrace android/build/outputs/mapping/benchmark/mapping.txt crash.txt`.

### The baseline profile

`android/src/main/baseline-prof.txt` lists the classes and methods that run when you start the app to the session list, open a long session, scroll, Load older and watch a reply stream in. The build compiles it into the APK, and Android compiles that code ahead of time. Record it again after a large change to those paths:

1. Set up the emulator and the fake bridge as in the smoke test, and pair the benchmark app.
2. Build the benchmark app without R8: `./gradlew :android:assembleBenchmark -Prafiq.profileCapture=true -Prafiq.perfCa=<folder>/ca.pem`. A profile must name classes as the source does. R8 renames them in the release build through its mapping.
3. `scripts/perf/capture-profile.sh`. It drives the journeys with `run.sh` three times, asks Android which code ran (Android 14 or later), and writes the file.
4. Commit the new `baseline-prof.txt`.

Record it again after a large refactor of start-up, the session list, the chat or streaming, and otherwise every few releases. Code that moved or was renamed since the last capture is missing from it, and the profile only helps code it names. The whole run, with the emulator set up and the app paired:

```sh
./gradlew :android:assembleBenchmark -Prafiq.profileCapture=true -Prafiq.perfCa=<folder>/ca.pem
scripts/perf/capture-profile.sh
```

## The fixture

`fake-bridge.py` follows the shape of `client/src/test/kotlin/ai/tatawur/rafiq/client/LongSession.kt`: conversations split by `conversation_started`, turns with a prompt, tool calls with long output, a subagent every twelfth turn and a reply. If the wire protocol changes, the app stops decoding the events. Run the emulator smoke test after a protocol change.

Control port (loopback only, default 8742): `POST /perf/fresh` gives the session a new id so the app has no cached copy, `POST /perf/stream?seconds=60` starts the streamed reply, `POST /perf/reset` drops what was streamed and `POST /perf/status` reports the state.
