# Phone acceptance checklist

A maintainer runs this on a real phone once, for everything merged since the last phone test: push and approvals from notifications, pairing, the project picker, Chat for tmux sessions, files and changes, sign-in, links in a session and live previews. No automated test reaches a phone's notification shade, lock screen, camera, WebView or biometric prompt, so this is the only check of them.

It is the acceptance run for Milestones 3, 5, 7 Wave 2 and 8, and it points at the Milestone 4 run for the fold. Run it on a debug build first. Use the release build for the final pass.

## Before a release candidate is signed off

The release build runs through R8, which no emulator check covers for push. Do these on the phone with the signed release candidate APK, not a debug build, even when no other section is due. A fail blocks the sign-off.

| ID | Do | You should see | Result |
|---|---|---|---|
| RC-1 | Install the release candidate over your current app. Open Settings, then Notifications, and check the status. If it is not on, tap Set up. | The status says "On, through ntfy." (the name of your push app replaces ntfy). | [ ] pass [ ] fail |
| RC-2 | Force-stop Rafiq. Make the agent ask for an approval, for example "run `ls` in the project". | A notification "<session> needs you" arrives with the command and Approve and Deny. This proves the minified app decrypts a Web Push message. | [ ] pass [ ] fail |
| RC-3 | Tap Deny on that notification. | The notification becomes "Sent", then goes, and the session shows the approval answered. | [ ] pass [ ] fail |

## How to use it

Copy this file, or print it, and fill in the boxes. Each row has an ID, one thing to do, what you should see, and a result. Tick `pass` or `fail` for every row. A `fail` needs an issue before anything ships. Write the issue number next to the row.

A row that starts with "Question:" is not settled by the code or the docs. Do not guess. Note what you saw and report it, so the expected behaviour can be written down once it is decided.

Record these first.

| Item | Value |
|---|---|
| Date | |
| Commit or build | |
| Phone model and One UI version | |
| Bridge version (`/health` shows it, see [setup.md](../setup.md#check-from-another-device)) | |
| Tailscale version on your server | |
| Who ran it | |

Rows in sections 5 to 7 name exact on-screen text from the app. If the text on your phone differs, the row fails, because the text is the contract.

## 1. Setup

Covers what you build once before any other section. The commands are from [setup.md](../setup.md). Do not use others. Issues 16, 22, 23, 24, 25, 35.

Set up the test project first. All the examples use `weather-app`. Put it under a folder you list in `RAFIQ_PROJECT_ROOTS`.

```sh
mkdir -p /srv/weather-app && cd /srv/weather-app && git init
echo 'console.log("v1")' > app.js && echo '# weather-app' > README.md
mkdir many && for i in $(seq -w 1 600); do : > many/file-$i.txt; done   # more than 500 entries
git add . && git -c user.name=test -c user.email=test@example.com commit -m first
echo 'console.log("v2")' > app.js                 # a change that is not staged
echo 'one more line' >> README.md && git add README.md   # a staged change
echo 'new file' > notes.txt                        # a file git does not track
echo 'API_KEY=placeholder' > .env                  # a file named like a secret
head -c 2000 /dev/urandom > logo.bin               # a binary file
yes 'a=1;' | head -c 300000 | tr -d '\n' > bundle.min.js   # one line, 300 KB
mkdir -p /srv/notes-plain && echo hello > /srv/notes-plain/a.txt        # a folder outside git
```

| ID | Do | You should see | Result |
|---|---|---|---|
| SET-1 | Install the bridge ([install.md](../install.md)). On your server run `rafiq-bridge setup`. Answer `y` to each question, including the permission mode, and the preview slots (`RAFIQ_PREVIEW_SLOTS=8443:18443,10000:18444,8444:18445,8445:18446`). Setup proposes four slots when their four local ports are free, and fewer when another program holds one. | Setup prints the `tailscale serve --bg 8740` line and one `tailscale serve --bg --https=<port> http://127.0.0.1:<local>` line per slot, then a pairing code and QR code. | [ ] pass [ ] fail |
| SET-2 | Run the slot lines from SET-1 yourself, for example `tailscale serve --bg --https=8443 http://127.0.0.1:18443`. Then `tailscale serve status`. | Every slot port is listed, over HTTPS, for `box.example.ts.net`. Write the number of slots in the sign-off: PV-11 and PV-36 fill every one. | [ ] pass [ ] fail |
| SET-3 | Add `RAFIQ_PROJECT_ROOTS=/srv` to `bridge.conf` and restart the bridge. | The bridge starts. Its log names no setting as wrong. | [ ] pass [ ] fail |
| SET-4 | Build the test project from the commands above. | `git status` in `/srv/weather-app` shows a staged `README.md`, an unstaged `app.js`, and untracked `notes.txt`, `.env`, `logo.bin` and `bundle.min.js`. | [ ] pass [ ] fail |
| SET-5 | In `/srv/weather-app` run `npx vite` (or any dev server that serves a page and hot reloads). Leave it off for now if you want to start it from the agent in section 7. | The dev server listens on a port of your choice, on loopback or all addresses. | [ ] pass [ ] fail |
| SET-6 | Have two agent CLIs ready on your server. One signs in with a redirect to `http://localhost:<port>`. One prints a page and a code, such as `gh auth login`. Run both once in a plain shell, so you know they work and which one is which. The redirect CLI only helps if an ACP agent reports command output while it runs (see SI-1 and SI-2). | You can name both CLIs. Write their names in the sign-off. | [ ] pass [ ] fail |
| SET-7 | Install ntfy on your phone and allow its notifications. Allow notifications for Rafiq. | Both apps are in Android's notification settings with notifications on. | [ ] pass [ ] fail |
| SET-8 | Question: do the bridge and the app come from the same commit? Note both. | A mismatch can fail rows that belong to neither. | [ ] pass [ ] fail |

From here on, "a session" is one you start from the app in `/srv/weather-app`, with Claude Code.

## 2. Milestone 3: push, approvals, pairing, project picker, modes

Covers push through ntfy, notification actions, QR pairing, per-device pairing and revoking, the approval lock, the project folder picker and the mode chip. Issues 14, 16, 33, 35, 51. Releases are not part of a phone test.

### Pairing

| ID | Do | You should see | Result |
|---|---|---|---|
| M3-1 | On a fresh install, open the app. On your server run `rafiq-bridge pair --name phone-a`. In the app tap Scan the QR code. Allow the camera when asked. | The camera opens. Android asked for the camera only now. | [ ] pass [ ] fail |
| M3-2 | Scan the QR code from your terminal. | The address and pairing code fill in, and your server's name shows large with "Check that this is your server, then tap Connect:". Nothing has connected yet. | [ ] pass [ ] fail |
| M3-3 | Tap Connect. | The session list opens. Settings shows no pairing code. | [ ] pass [ ] fail |
| M3-4 | Scan a QR code that is not Rafiq's, for example any website's code. | "That QR code is not a Rafiq pairing code. Scan the one rafiq-bridge pair printed." | [ ] pass [ ] fail |
| M3-5 | Deny the camera. Then tap Scan the QR code again. | "Rafiq uses the camera only to scan the pairing code. You can type the address and code instead." You can still type both. | [ ] pass [ ] fail |
| M3-6 | Unpair in Settings. Open the phone's own camera app, point it at a new QR code from `rafiq-bridge pair --name phone-a2`, and tap its link. | Rafiq opens on the pairing screen with the address and code filled in. Nothing connects until you tap Connect. | [ ] pass [ ] fail |
| M3-7 | Type the address and a fresh code by hand, and tap Connect. | Pairing works the same as a scan. | [ ] pass [ ] fail |
| M3-8 | Open a `rafiq://pair` link while the phone is already paired. | The app ignores the link and says "This phone is already paired. To pair it with a server again, unpair it in Settings first." | [ ] pass [ ] fail |
| M3-9 | Enter a wrong code. | "That code is wrong, expired or already used. Run rafiq-bridge pair again for a new one." Enter the same used code a second time. Same message. | [ ] pass [ ] fail |

### Per-device pairing and revoking

| ID | Do | You should see | Result |
|---|---|---|---|
| M3-10 | Pair a second phone or emulator as `phone-b`. On your server run `rafiq-bridge devices`. | Both devices are listed with an id, a name, a last-seen time and active. | [ ] pass [ ] fail |
| M3-11 | Run `rafiq-bridge revoke <id of phone-b>` while phone-b has a session open. | Phone-b shows "Your server removed this phone. Pair it again to carry on." and the pairing screen. Phone-a stays connected. | [ ] pass [ ] fail |
| M3-12 | On phone-a, tap Unpair in Settings, then confirm "Unpair this phone?". | The pairing screen shows. `rafiq-bridge devices` lists phone-a as not active. | [ ] pass [ ] fail |
| M3-13 | Turn Tailscale off on the phone, then Unpair, then turn it on. | "This phone is unpaired, but your server could not be reached, so it still lists this device. Remove it there with rafiq-bridge revoke <id>." Run it. | [ ] pass [ ] fail |
| M3-14 | Pair phone-a again from M3-1. Revoke it from the server while the app is on the session list. | The connection banner or the pairing screen appears within a few seconds. The banner offers Pair again. | [ ] pass [ ] fail |

### Push through ntfy

| ID | Do | You should see | Result |
|---|---|---|---|
| M3-15 | In Settings, under Notifications, tap Set up. Follow ntfy if it asks. | The status says "On, through ntfy." (the name of your push app replaces ntfy). | [ ] pass [ ] fail |
| M3-16 | Question: with ntfy set to unrestricted battery use, how long after the agent asks does the notification arrive? Start an approval with the app closed and count. | Note the delay. [ADR 0010](../adr/0010-push-transport.md) describes the transport. | [ ] pass [ ] fail |
| M3-17 | Force-stop Rafiq (Settings, Apps, Rafiq, Force stop). Make the agent ask for an approval, for example "run `ls` in the project". | A notification "<session> needs you" arrives, with the command shown and Approve and Deny. | [ ] pass [ ] fail |
| M3-18 | Lock the phone and make the agent ask again. | The lock screen shows only "An agent needs you". No session name, no command. | [ ] pass [ ] fail |
| M3-19 | Tap Deny on the locked phone. | The notification becomes "Sent", then goes. The session shows the approval answered. | [ ] pass [ ] fail |
| M3-20 | Get another approval. On the lock screen tap Approve. | Android asks you to unlock. Nothing is approved yet. | [ ] pass [ ] fail |
| M3-21 | Unlock. | The Approve screen opens: "In <session>", "The full request", and the options. | [ ] pass [ ] fail |
| M3-22 | Tap an option. | The screen closes, the notification goes, and the session shows your answer. | [ ] pass [ ] fail |
| M3-23 | Get an approval with a command of several lines, for example two `echo` lines. Open the notification. | The notification says how many lines there are and "Tap Approve to read all of it." The Approve screen shows every line. | [ ] pass [ ] fail |
| M3-24 | Let a turn finish while the phone is locked. | "<session> finished" with a Reply action. The lock screen text is generic. | [ ] pass [ ] fail |
| M3-25 | Tap Reply, unlock, type "run the tests", send. | The notification shows "Sent". The message reaches the agent. | [ ] pass [ ] fail |
| M3-26 | Answer an approval in the app while its notification is still up. Tap the old notification's Approve. | "Already answered. Nothing was sent." or the notification is already gone. | [ ] pass [ ] fail |
| M3-27 | Turn Tailscale off on the phone and tap Deny on an approval notification. | "Your server could not be reached. Open Rafiq to try again." Turn Tailscale on again. | [ ] pass [ ] fail |
| M3-28 | In Android's notification settings for Rafiq, find the channels. | Approvals, Finished turns, Errors, and Answers from notifications. | [ ] pass [ ] fail |
| M3-29 | Switch off notifications for Rafiq in Android. Open Settings in the app. | "Notifications are off for Rafiq." and an Allow notifications button. | [ ] pass [ ] fail |
| M3-30 | Make a session stop with an error, for example by killing the agent process on your server. | A notification "<session> stopped with an error". Tapping it opens the session. | [ ] pass [ ] fail |

### The approval lock

| ID | Do | You should see | Result |
|---|---|---|---|
| M3-31 | In Settings turn on "Ask for your fingerprint or face before you answer an approval". | A fingerprint or face prompt. Passing it leaves the switch on. | [ ] pass [ ] fail |
| M3-32 | Get an approval. Tap Approve on the row in the session list. | A prompt "Answer an approval". Cancel it: nothing is sent and the approval stays. Tap again and pass it: the approval is answered. | [ ] pass [ ] fail |
| M3-33 | Tap Approve on a notification, unlock, and pick an option. | A prompt "Answer the approval". Passing it sends the answer. | [ ] pass [ ] fail |
| M3-34 | Unlock the phone with a fingerprint, and within 30 seconds approve something. | No second prompt, because the unlock counted. After 30 seconds the prompt comes back. | [ ] pass [ ] fail |
| M3-35 | Open a long command's approval card in a session. | The whole command shows with its line count, "Tap to see all" if it is long, and "Allow for this session adds: <rule>" for an option that adds one. | [ ] pass [ ] fail |
| M3-36 | Add a new fingerprint in Android settings. Return to the app and tap Approve. | Nothing is sent. "Your phone's fingerprints or face changed, so the approval lock turned off and nothing was sent." Settings shows the switch off. Turn it on again. | [ ] pass [ ] fail |
| M3-37 | Question: on a phone with no strong biometric enrolled, can you turn the approval lock on? | Note what the switch does and what the screen says. | [ ] pass [ ] fail |

### The project folder picker and the mode chip

| ID | Do | You should see | Result |
|---|---|---|---|
| M3-38 | Tap New session. | Agent, "Recent projects", "Browse your server", "Project folder on your server", Title (optional), "Permission mode" and Start session. | [ ] pass [ ] fail |
| M3-39 | Tap "Browse your server". | The folders under `/srv`, one level, names only. | [ ] pass [ ] fail |
| M3-40 | Open `weather-app`, tap "Use this folder". Then tap "Up one folder" from another level. | The folder shows in the project field. Up goes one level. Hidden folders are not listed. | [ ] pass [ ] fail |
| M3-41 | Type `/srv/weather-app` by hand. | "Folder found on your server." appears as you type, before you tap Start session. | [ ] pass [ ] fail |
| M3-42 | Type `weather-app` with no leading slash. Then type `/srv/nothing-here`. | "Start the path with /, from the top of your server's disk." Then "There is no folder at this path on your server." Start session is blocked: "Fix the project folder to start." | [ ] pass [ ] fail |
| M3-43 | Type `/etc`. | Question: the folder check does not name the system-folder rule. Note what it says, and what happens when you tap Start session. | [ ] pass [ ] fail |
| M3-44 | Start a session in `/srv/weather-app`. Start a second one. Open New session again. | "Recent projects" lists `weather-app` once. | [ ] pass [ ] fail |
| M3-45 | In New session, open "Permission mode". | "Your server's default" and the modes the agent offers. Pick "Your server's default". | [ ] pass [ ] fail |
| M3-46 | In the session header, look for the mode chip. | "Mode: default" (or your server's default). Ask for an edit: the agent asks first. | [ ] pass [ ] fail |
| M3-47 | Tap the mode chip. | "Change the mode" with the modes the agent offers, one marked "(current)". | [ ] pass [ ] fail |
| M3-48 | Switch the mode to one that accepts edits and ask for an edit. Switch back to the default. | The edit goes without asking in the first mode, and asks in the second. The chip shows the change. | [ ] pass [ ] fail |
| M3-49 | Set `RAFIQ_DEFAULT_MODES=claude-code=nonsense` in `bridge.conf`, restart the bridge, and start a session. Put the setting back afterwards. | The bridge refuses to start the session, rather than start it in a mode that might never ask ([setup.md](../setup.md#project-folders-and-permission-modes)). Question: what does the app show? | [ ] pass [ ] fail |
| M3-50 | Open a session that has an older mode no agent offers any more (skip if you cannot make one). | The session shows an error and stops. Its status detail says the agent came back in another permission mode and refused it. A prompt you send gets a conflict (409 `mode_not_restored`). | [ ] pass [ ] fail |

## 3. Milestone 7 Wave 2: chat for tmux sessions

Covers Chat for a tmux session, the hook offer, the window picker, scrollback and the Terminal toggle. Issues 41, 44, 56, 60 and the tmux Chat work. Terminal and its lock are covered in the [fold checklist](fold-checklist.md), so this section tests only what is new.

Set `RAFIQ_TERMINAL=1` and `RAFIQ_TMUX_SESSIONS=dev`, restart the bridge, and start Claude Code in a tmux session named `dev` in `/srv/weather-app`, with two windows.

| ID | Do | You should see | Result |
|---|---|---|---|
| TW-1 | Open the session list. | `dev` is listed with the agent running in it. | [ ] pass [ ] fail |
| TW-2 | Open `dev` before installing hooks. | Chat shows what Claude Code's session record holds, and an offer: "Chat for this session needs Rafiq hooks in the project. Nothing is written until you agree." with Review and "Not now". | [ ] pass [ ] fail |
| TW-3 | Try to send a message from Chat. | It is refused: "Chat needs Rafiq hooks in this project before you can send." | [ ] pass [ ] fail |
| TW-4 | Tap "Not now". Then open the session menu (More) and tap "Chat hooks". | The offer goes. The Chat hooks screen opens. | [ ] pass [ ] fail |
| TW-5 | Read the Chat hooks screen. | File (`.claude/settings.local.json` in the project), Events, "What the hook sends", and "The file after the change", in full. The trust note says to answer Claude Code's dialog at the desk. | [ ] pass [ ] fail |
| TW-6 | Nothing has been written yet. Check `cat /srv/weather-app/.claude/settings.local.json` on your server. | The file is missing, or is as it was. | [ ] pass [ ] fail |
| TW-7 | Tick "Also add the file to .git/info/exclude" and tap "Write these hooks". | "Hooks written. Chat shows replies from the next thing the agent does." The file exists. `git status` does not list it. | [ ] pass [ ] fail |
| TW-8 | At your desk, answer Claude Code's trust dialog if it shows. Then ask the agent for something from your phone. | Replies, tool steps and a progress line (Working, Writing a reply, Running <tool>) show in Chat as they happen. | [ ] pass [ ] fail |
| TW-9 | Send a message from Chat. | It shows as "Sent to your server", and appears at your desk in the pane. | [ ] pass [ ] fail |
| TW-10 | Send a message while the agent is busy. Then send a second. | The first shows "Queued. Your server types it when the agent is ready." Both are typed in order when the turn ends. | [ ] pass [ ] fail |
| TW-11 | Send three messages while the agent is busy, then a fourth. | The fourth is refused: "Three messages are already waiting. Try again when the agent is free." | [ ] pass [ ] fail |
| TW-12 | Type half a sentence at your desk and do not press Enter. Send from Chat. | "There is half-typed text in the terminal. Clear it at the desk or in Terminal." Nothing is typed. | [ ] pass [ ] fail |
| TW-13 | Open a permission dialog at your desk, then send from Chat. | "A question or permission dialog is open in the terminal. Answer it first." | [ ] pass [ ] fail |
| TW-14 | Make the agent ask for a command approval. | The approval shows on your phone and in the desk dialog. Answer on your phone: the session carries on and the desk dialog is no longer waiting. | [ ] pass [ ] fail |
| TW-15 | Make another approval and answer it at the desk first. | The first answer wins. The phone's card no longer offers an answer. | [ ] pass [ ] fail |
| TW-16 | Make an approval and leave it for 10 minutes. | "No answer from your phone in time. Answer at the desk: <command>". The desk dialog is still open. | [ ] pass [ ] fail |
| TW-17 | Make an approval for a command with a rule, for example `ls`. Pick "Allow for this session". Ask for the same command again. | The second run needs no approval. The card showed the rule before you tapped. | [ ] pass [ ] fail |
| TW-18 | Run `/model` from Chat. | It shows as "not confirmed", because Claude reports nothing until you pick at the desk. Pick at the desk. | [ ] pass [ ] fail |
| TW-19 | Open the session menu again. | "Chat hooks" now offers "Remove Rafiq hooks". Tap it. | [ ] pass [ ] fail |
| TW-20 | After the removal, read the screen and the file. | "Rafiq hooks removed. Other hooks in the file were left alone." The file is gone, or has only what was not Rafiq's. Install the hooks again for the rows below. | [ ] pass [ ] fail |
| TW-21 | In the `dev` session, tap the Chat and Terminal toggle ("Show Chat or Terminal") and pick Terminal. | Terminal opens (with the Terminal lock, after its prompt). | [ ] pass [ ] fail |
| TW-22 | Add a session to `RAFIQ_TMUX_SESSIONS` that Terminal will not open, for example one that runs a plain shell not in `RAFIQ_TERMINAL_SHELLS`. | Its row says "No Terminal" and its view has no toggle. | [ ] pass [ ] fail |
| TW-23 | In Terminal, tap the window label. | "Show a window" and "Only your phone changes window. The desk stays where it is." Both windows are listed, one marked "shown". | [ ] pass [ ] fail |
| TW-24 | Pick the other window. | The pane changes. Your desk stays on its window. | [ ] pass [ ] fail |
| TW-25 | Question: close the other window at your desk while the picker is open on your phone, then pick it. | The app must not crash. Note what Terminal shows. | [ ] pass [ ] fail |
| TW-26 | In Terminal, swipe down on the pane. | A history view over the live screen, titled "History. Your desk sees no change.", with "Back to live". Your desk is unchanged. | [ ] pass [ ] fail |
| TW-27 | Question: while in history, make the agent print more. Does "New output" show? | Note what you see. Then tap "Back to live". The live screen returns. | [ ] pass [ ] fail |
| TW-28 | In a full-screen program in the pane, for example `less` or `vim`, swipe down. | The program scrolls. No history view opens. | [ ] pass [ ] fail |
| TW-29 | Turn Tailscale off and swipe down in Terminal. | "Your phone cannot reach your server, so the history is not available." | [ ] pass [ ] fail |
| TW-30 | Question: what does Chat show for a tmux session after Claude Code is updated to a newer release than the one in [setup.md](../setup.md#chat-for-tmux-sessions)? | The app should say Chat "may be missing part of this turn" if the hooks changed. Note what you see. | [ ] pass [ ] fail |
| TW-31 | Set `RAFIQ_TMUX_SESSIONS=*` and restart the bridge. | Every tmux session on your server is listed. No `rafiq-view-` session is. Plain shells say "No Terminal". | [ ] pass [ ] fail |
| TW-32 | With `*` set, start a new tmux session at your desk. | It shows in the list within a few seconds, with no restart. | [ ] pass [ ] fail |
| TW-33 | Add `RAFIQ_TERMINAL_SHELLS=*` and restart the bridge. Open a plain shell session. | It has the Terminal toggle and opens in Terminal. | [ ] pass [ ] fail |
| TW-34 | In a tmux session with hooks, ask Claude Code to run an Explore subagent in the background, then wait for its turn to end. | A tab for the subagent appears with its steps. Main shows a line that it started and "1 subagent working". The session list shows the session as working, not "Needs you", until the subagent ends. Then the tab reads done and Main shows that it finished. | [ ] pass [ ] fail |
| TW-35 | While a background subagent works, quit Claude Code at your desk. | The subagent's tab reads done within a few seconds, and the session does not stay working. | [ ] pass [ ] fail |

### Added in Milestone 8

Issues 126, 127 and 130.

| ID | Do | You should see | Result |
|---|---|---|---|
| TW-36 | Leave the `dev` session for a while, with the agent busy on a long task. Open it again once a lot has happened. | Chat lands on the newest item, and you can scroll to the end. It does not stop part of the way down. | [ ] pass [ ] fail |
| TW-37 | In the same session, scroll up a few screens while the agent works. Tap "Jump to latest". | The timeline goes to the newest item and keeps following new ones. | [ ] pass [ ] fail |
| TW-38 | Run two background subagents (as in TW-34) and let both finish. Within 10 minutes of the last one, look at the tabs. | Main and both subagents have tabs. There is no "earlier" tab. | [ ] pass [ ] fail |
| TW-39 | Wait 11 minutes after the subagents finished. Then send any message on Main, so the session has new activity. | The finished subagents leave the row. One tab "2 earlier" stands for them. Main and any working subagent keep their tabs. The time is your server's, so the row changes only when the session has new activity, not while it sits idle. | [ ] pass [ ] fail |
| TW-40 | Tap "2 earlier". Then open one of the old subagents, and leave the session and come back. | Tapping shows every tab. The open one keeps its tab while it is open. After you come back, the old ones are behind "earlier" again. | [ ] pass [ ] fail |
| TW-41 | In a tmux session, have Claude Code work with another agent that messages it, for example a teammate or another session that sends it a message. | The message shows as a quiet note that starts "From <name>", with its text and no tags. It is not shown as your own bubble. Idle notices from a teammate do not show at all. | [ ] pass [ ] fail |
| TW-42 | At your desk, type a message to Claude Code that quotes a tag after other words, for example: please explain `<agent-message from="x">`. | On your phone it shows as your own bubble, whole. A message you send from your phone is always yours, whatever it holds. | [ ] pass [ ] fail |
| TW-43 | Send a prompt that gets a long reply. While it streams, scroll up a few screens and let go. Wait for the reply to end, tap "Jump to latest", then send another message. | The list stays where you left it while the reply grows, and "Jump to latest" shows. The tap lands on the last line of the reply. Sending goes to the bottom and follows the new reply. If you tap a text field in a card while the reply streams, the list may stop following. That is expected. | [ ] pass [ ] fail |
| TW-44 | Repeat TW-43, but scroll up with a mouse wheel (a USB or Bluetooth mouse), or with TalkBack's scroll gesture, instead of a swipe. | The same as TW-43: the list stays where you left it while the reply grows. | [ ] pass [ ] fail |

## 4. Milestone 4: the fold

Covers the fold, the cover screen, Flex Mode, the widget and unfold continuity. Issues 18, 19, 20. The rows are in the [fold checklist](fold-checklist.md). Run all of it. It is the Milestone 4 section of this run, and does not repeat here.

Run these rows first. They are the ones most likely to fail on this phone:

| Row | What it settles |
|---|---|
| [U-6](fold-checklist.md#8-unfold-continuity-issue-20) | Whether the main screen is off while the cover screen is in use. Unfold continuity depends on it. |
| [W-6](fold-checklist.md#7-cover-screen-widget-issue-18) | Whether the widget treats an unlocked cover screen as unlocked. |
| [W-1](fold-checklist.md#7-cover-screen-widget-issue-18) | Whether Rafiq is offered as a cover-screen widget at all on this phone. |
| [U-7](fold-checklist.md#8-unfold-continuity-issue-20) | That an unfold with Terminal open leaves Chat in a sane place and errors nothing. |
| [U-8](fold-checklist.md#8-unfold-continuity-issue-20) | That Back after an unfold goes to the session you were in, then the list. |

Sign-off for the fold run goes in its own checklist. Write its result here: [ ] done, [ ] not done.

## 5. Files and changes

Covers the Files and changes screen, the patch viewer and what the bridge withholds. Issue 22.

Open a session in `/srv/weather-app`. Use the project from SET-4.

| ID | Do | You should see | Result |
|---|---|---|---|
| FL-1 | In the session header, tap "Files and changes". | A screen titled "Files and changes" with the tabs Changes and Files. | [ ] pass [ ] fail |
| FL-2 | Look at Changes. | The scope chips: "Since last commit", Staged, "Not staged". Since last commit lists `app.js` as Changed and `README.md` as Changed, each with its added and removed line counts. | [ ] pass [ ] fail |
| FL-3 | Look lower in the Since last commit list. | "New files git does not track yet" with `notes.txt`, `logo.bin` and `bundle.min.js`. `.env` is not shown as a file you can read (see FL-9). | [ ] pass [ ] fail |
| FL-4 | Tap Staged. Then "Not staged". | Staged lists only `README.md`. Not staged lists only `app.js`. | [ ] pass [ ] fail |
| FL-5 | Tap `app.js` in "Since last commit". | The patch opens, with the old line removed and the new line added. Lines are monospace with line numbers. Screen readers say "Removed line" and "Added line". | [ ] pass [ ] fail |
| FL-6 | Tap the wrap button in the viewer. | The label flips between "Wrap long lines" and "Scroll long lines sideways", and the lines behave as it says. | [ ] pass [ ] fail |
| FL-7 | Tap "Close" in the viewer. | The viewer closes. "Pick a change or a file below to read it here." shows on a wide layout. | [ ] pass [ ] fail |
| FL-8 | Tap `logo.bin` under the new files. | "git sees this file as binary, so there are no lines to show." or "This file looks binary, so there is no text to show." with its size. | [ ] pass [ ] fail |
| FL-9 | Look for `.env` in Changes. | It is not in the list, or it shows "Hidden". Opening it says "This file's name says it may hold secrets, such as keys or passwords." and shows no content. | [ ] pass [ ] fail |
| FL-10 | Tap Files. Tap `.env`. | The entry says "Hidden, may hold secrets". It opens to "This file's name says it may hold secrets, such as keys or passwords. Your server does not send it to your phone." No value from the file shows. | [ ] pass [ ] fail |
| FL-11 | In Files, tap `bundle.min.js`. | The file opens within a second or two. The app does not freeze: scroll the page and tap Close while it loads. | [ ] pass [ ] fail |
| FL-12 | In the open `bundle.min.js`, scroll through the single line. | It continues over the next rows with no hang. With "Scroll long lines sideways" on, it scrolls sideways. | [ ] pass [ ] fail |
| FL-13 | Question: what is the largest file you can open before the app slows? Create a 1.5 MiB text file and open it. | "Showing the first <n> of <m>." The first 1 MiB shows. Note any slowness. | [ ] pass [ ] fail |
| FL-14 | In Files, tap `many`. Scroll to the end of the list. | The first 500 entries show, then "Loading more", then the rest, up to 600. Nothing repeats. | [ ] pass [ ] fail |
| FL-15 | Look at the breadcrumbs inside `many`. | A trail with the project name, then `many`. Tap the project name: the project root shows. | [ ] pass [ ] fail |
| FL-16 | Open a new session in `/srv/notes-plain`. Tap "Files and changes". | Files shows `a.txt`, with "This folder is not in a git repository, so only its files show." Open `a.txt`: its text shows. | [ ] pass [ ] fail |
| FL-17 | Question: in that session, does the Changes tab show? | Files only is the rule. If Changes shows, it says "This project folder is not in a git repository, so there are no changes to show." Note which. | [ ] pass [ ] fail |
| FL-18 | Half-fold the phone with a file open. | The file sits above the hinge and the lists below it. Nothing is under the crease. Unfold: the file is still open. | [ ] pass [ ] fail |
| FL-19 | Close the phone with the Files screen open, then open it. | The screen is where you left it. Question: does the cover screen show anything for it? Note what you see. | [ ] pass [ ] fail |
| FL-20 | Ask the agent to edit `app.js`. When the edit card shows in the timeline, tap "See the changes to app.js". | Files and changes opens on that change. | [ ] pass [ ] fail |
| FL-21 | Edit a file at your desk while the screen is open, then close the screen and open it again. | The new change shows. | [ ] pass [ ] fail |
| FL-22 | Turn Tailscale off on the phone and open "Files and changes". | "Your phone cannot reach your server right now." with "Try again". Turn it on and tap Try again. | [ ] pass [ ] fail |
| FL-23 | Revoke the phone from your server (`rafiq-bridge revoke <id>`) while Files and changes is open. Tap something. | "Your server no longer accepts this phone. Pair it again." with a "Pair again" button. | [ ] pass [ ] fail |
| FL-24 | Tap "Pair again". Run `rafiq-bridge pair --name phone-a` and scan the code. | The pairing screen opens, pairing works, and the session list shows. | [ ] pass [ ] fail |
| FL-25 | Start a session in your server's home folder, if the bridge lets you type it. Tap "Files and changes". | "No project folder to show" and "This session has no project folder your phone may read." | [ ] pass [ ] fail |
| FL-26 | Create a symlink `weather-app/out -> /etc` and open Files. | `out` shows as "Cannot be opened", with "link". Tapping does nothing and nothing from `/etc` shows. | [ ] pass [ ] fail |

## 6. Sign-in: device code and the relay

Covers the sign-in card, the in-app sign-in browser, the device-code flow, the localhost redirect relay, sign-ins started from a link you tap, and links in Terminal and Chat. Issues 23, 24, 92 and 93. The code is in [architecture.md](../architecture.md#auth-relay), [ADR 0015](../adr/0015-sign-in-relay-and-live-previews.md) and [ADR 0017](../adr/0017-open-what-a-session-shows.md).

Questions first, because they decide how many rows you can run.

| ID | Do | You should see | Result |
|---|---|---|---|
| SI-1 | Question: which agent CLIs print their sign-in URL while the command runs, and which print it only when the command ends? Run each CLI from SET-6 as a command in a session, for example "run `gh auth login`". | Note each CLI, and whether a card showed while the command waited. The bridge shows no card for an agent that reports output only at the end. | [ ] pass [ ] fail |
| SI-2 | Question: does a sign-in started by Claude Code through `claude-agent-acp` show the card? Ask a session to run a sign-in command. | [architecture.md](../architecture.md#auth-relay) says `claude-agent-acp` reports output only when the command ends, so no card shows. Note what you see. | [ ] pass [ ] fail |
| SI-3 | Question: in a tmux session (the `dev` session), does a device-code command show a card while it waits? | The bridge reads the pane while a shell step runs. Note whether a card shows, and how soon. A redirect sign-in in tmux starts from a link you tap instead (SI-36). | [ ] pass [ ] fail |

### Device code

| ID | Do | You should see | Result |
|---|---|---|---|
| SI-4 | In the tmux `dev` session (see SI-3), ask the agent to run the device-code CLI, for example "run `gh auth login`, and choose the device code option". ACP sessions with Claude Code show no card, because `claude-agent-acp` reports command output only when the command ends. | A card in the timeline: "Sign in to github.com", "Provider: <name>. The agent on your server asked for this sign-in.", and "Open sign-in page". It shows within a few seconds. | [ ] pass [ ] fail |
| SI-5 | Read the card before you tap anything. | The host is named in the title, from the bridge. The page has not been opened. | [ ] pass [ ] fail |
| SI-6 | Tap "Open sign-in page". | A full screen browser opens. The bar shows the host (`github.com`) and a lock, and a Close button. The code shows large under "Sign-in code" with "Copy the code". | [ ] pass [ ] fail |
| SI-7 | Tap "Copy the code" and paste it into the page's code field. | The code pastes. The page accepts it. | [ ] pass [ ] fail |
| SI-8 | With the browser still open, finish the sign-in on the page. | The command on your server finishes. The browser shows "Signed in. The agent on your server carries on." and closes after a moment. The card goes from the timeline, and the agent says what happened. | [ ] pass [ ] fail |
| SI-9 | Start the command again and let it run without signing in. Close the browser. Cancel the turn. | The card goes when the turn or session ends. | [ ] pass [ ] fail |
| SI-10 | Print the same code twice in one command. | One card, not two. | [ ] pass [ ] fail |
| SI-11 | In the kind of session that showed a card in SI-1 to SI-3, ask the agent to print a fake sign-in, for example `echo "Visit http://192.168.0.5/login and enter WDJB-MJHT"`. | No card. The URL is not https on a public host. | [ ] pass [ ] fail |
| SI-12 | Tap the card's "Open sign-in page" for a card that has ended. | "This sign-in is over. It finished, expired, or a newer one took its place." | [ ] pass [ ] fail |

### Localhost redirect

| ID | Do | You should see | Result |
|---|---|---|---|
| SI-13 | Needs an ACP agent that reports command output while the command runs. If SI-1 and SI-2 found none, start the sign-in from a tapped link instead (SI-36 and SI-37), then run SI-14 to SI-22 from there, and say so in the sign-off. Ask that agent to run the redirect CLI from SET-6 in an ACP session. | A card "Sign in to <host>" with "Open sign-in page", while the command waits. | [ ] pass [ ] fail |
| SI-14 | Open it and sign in. | You land on the provider's page and sign in. The page redirects to `localhost`, and the app does not load it. The screen says "Handing the sign-in to your server". | [ ] pass [ ] fail |
| SI-15 | Wait for the answer. | "Sent to your server. The tool there answered with status <n>. The agent says next whether you are signed in." The screen closes after a moment. | [ ] pass [ ] fail |
| SI-16 | Look at the session. | The command finished and the card has resolved. The CLI on your server says it is signed in. | [ ] pass [ ] fail |
| SI-17 | Set `RAFIQ_AUTH_RELAY=0`, restart the bridge, and repeat SI-13. Put the setting back afterwards. | No card for the redirect flow. A device-code card still shows (SI-4). | [ ] pass [ ] fail |
| SI-18 | Question: open the sign-in page, then change the URL's `state`, if the provider lets you replay a link with an edited `redirect_uri`. Or use a test page that redirects to `http://localhost:<port>/?state=wrong`. What happens? | "The sign-in page sent back an address that does not match this sign-in. Nothing was sent to the tool." The tool on your server saw nothing. | [ ] pass [ ] fail |
| SI-19 | In the sign-in browser, follow a link to `http://localhost:<another port>`, if a page offers one. | Nothing loads. The page does not move. | [ ] pass [ ] fail |
| SI-20 | Open the sign-in card a second time, after a delivered sign-in. | "This sign-in was already handed to your server once." or "This sign-in is over." | [ ] pass [ ] fail |
| SI-21 | Turn Tailscale off right after you sign in, before the hand-over finishes. | "Your server cannot be reached. Nothing was sent." Turn it on and start the sign-in again. | [ ] pass [ ] fail |
| SI-22 | Stop the CLI on your server (Ctrl+C in its shell, or ask the agent to stop it), then finish the sign-in on your phone. | "The tool waiting for this sign-in is no longer running in this session. Nothing was sent." | [ ] pass [ ] fail |

### The sign-in browser itself

| ID | Do | You should see | Result |
|---|---|---|---|
| SI-23 | With the sign-in page open, take a screenshot (power and volume down). | Android refuses: "Can't take screenshot due to security policy", or a black image. | [ ] pass [ ] fail |
| SI-24 | With the sign-in page open, open the recent apps view. | Rafiq's thumbnail is blank. | [ ] pass [ ] fail |
| SI-25 | Close the sign-in browser. Open the recent apps view and a screenshot of the next screen. | Screenshots work again outside the sign-in page. | [ ] pass [ ] fail |
| SI-26 | Sign in on a page that sets a cookie (any provider). Close the browser. Open the same sign-in again from a new card. | You are signed out. The page asks for your login again. | [ ] pass [ ] fail |
| SI-27 | Open a sign-in page, then force-stop Rafiq (Settings, Apps, Rafiq, Force stop) with it open. Relaunch, then open a new sign-in page. | You are signed out. No cookie and no service worker is left from the page you had open. | [ ] pass [ ] fail |
| SI-28 | Question: open the sign-in page and press Back, or swipe back. | Note whether the browser closes, goes back a page, or asks. Close it, and check the session card is still there until the sign-in ends. | [ ] pass [ ] fail |
| SI-29 | Fold or unfold the phone while the sign-in page is open. | The page starts over at the provider's first page, as in SI-33. Your provider login from before the fold is gone. | [ ] pass [ ] fail |
| SI-30 | Open a sign-in page with an invalid or expired certificate (a test host, or an https site with a bad certificate you control). | "The sign-in page did not load. Its certificate or the network failed." | [ ] pass [ ] fail |
| SI-31 | Start a device-code sign-in (SI-4) and open the browser. On your server, make the command fail, for example with a code you let expire, or by stopping it with an error. | The browser shows "The tool on your server says this sign-in failed. Ask the agent to start it again." with a Close button. | [ ] pass [ ] fail |
| SI-32 | Start a device-code sign-in, open the browser, then end the turn so the card is cancelled. | The browser shows "This sign-in is over. It finished, expired, or a newer one took its place." (see SI-12). It does not say "Signed in". | [ ] pass [ ] fail |
| SI-33 | Open a sign-in page, move to another screen of Rafiq (for example open Files from the session), then come back with Back. | The sign-in starts over at its first page, not where you left it. The provider login you gave before leaving is gone. Rafiq did not keep the page alive in the background. | [ ] pass [ ] fail |

### Sign-in from a tapped link

Run these in a plain shell in a tmux session, with no agent running in it. Open the session's Terminal on your phone. The bridge reads no pane text for these: the link you tap is what starts them.

| ID | Do | You should see | Result |
|---|---|---|---|
| SI-34 | In the plain shell, run `gh auth login --web` and pick GitHub.com. Tap the `https://github.com/login/device` link it prints. | "Open this link?" with the address and "It opens in your phone's browser.", and Open, "Copy link" and Cancel. No sign-in card shows: no agent step ran (#119 tracks the card). | [ ] pass [ ] fail |
| SI-35 | Tap Open. Enter the code that `gh` printed in Terminal, and finish on the page. | Your phone's own browser opens the page, not Rafiq's sign-in browser. `gh` in Terminal says you are logged in. (#119 tracks the card.) | [ ] pass [ ] fail |
| SI-36 | Question: in the plain shell, run `gcloud auth login`. Does the link it prints carry `redirect_uri=http://localhost:<port>`? If not, try `gcloud auth login --launch-browser`. Tap the link that does. | "Sign in at accounts.google.com?" and "Your server starts the sign-in for this session, then the sign-in browser opens. When it returns to localhost, your server passes it on to the tool that asked." Note which command printed the localhost link. | [ ] pass [ ] fail |
| SI-37 | Tap Open. | "Starting the sign-in on your server. To open another link, cancel this first." Then a card "Sign in to accounts.google.com" shows in the session and the sign-in browser opens on Google's page. | [ ] pass [ ] fail |
| SI-38 | Sign in on the page. | "Handing the sign-in to your server", then "Sent to your server. The tool there answered with status <n>. The agent says next whether you are signed in." `gcloud` in Terminal says you are signed in. | [ ] pass [ ] fail |
| SI-39 | Start a static server in a second tmux session, for example `python3 -m http.server 5180`. In the first shell, print a sign-in link that returns to that port: `echo 'https://accounts.example.com/auth?redirect_uri=http://localhost:5180/&state=abc'`. Tap it, then Open. | "Sign-in not started" and "The sign-in returns to a port that is not this session's." No card and no browser. | [ ] pass [ ] fail |
| SI-40 | Do the same with a port nothing listens on, for example `redirect_uri=http://localhost:5199/`. | "Sign-in not started" and "Nothing in this session waits on the sign-in's return port yet. Start the sign-in in the session first." | [ ] pass [ ] fail |
| SI-41 | Set `RAFIQ_AUTH_RELAY=0`, restart the bridge, and repeat SI-36 and SI-37. Put the setting back afterwards. | "Sign-in not started" and "The sign-in relay is off on your server." | [ ] pass [ ] fail |
| SI-42 | Start SI-37 again, and tap Cancel while it says "Starting the sign-in on your server". Wait a minute. | Nothing opens later on its own. | [ ] pass [ ] fail |

### Links in Terminal and Chat

Every link you tap in a session asks first. Nothing opens until you tap Open. A link the app will not open says why and never repeats the address. Every prompt offers "Copy link".

| ID | Do | You should see | Result |
|---|---|---|---|
| LK-1 | Ask the agent to reply with a link to `https://example.com/docs`. Tap it in Chat. | "Open this link?" with the address and "It opens in your phone's browser." Open, "Copy link" and Cancel. | [ ] pass [ ] fail |
| LK-2 | Tap Open. | Your phone's own browser opens the page. Rafiq's in-app browsers do not. | [ ] pass [ ] fail |
| LK-3 | In Terminal, run `echo https://example.com/docs` and tap the link. | The same prompt as LK-1. | [ ] pass [ ] fail |
| LK-4 | Tap the link again, then "Copy link". Paste into a note in another app. | The whole address pastes. Nothing opened. | [ ] pass [ ] fail |
| LK-5 | Tap the link again, then Cancel. | The prompt goes. Nothing opens. | [ ] pass [ ] fail |
| LK-6 | In Terminal, run `echo http://192.168.0.5/admin` and tap it. | "Link not opened" and "This link points at a host on your network or tailnet, which a session may not open on your phone." The address is not shown. "Copy link" and Close. | [ ] pass [ ] fail |
| LK-7 | Run `echo https://printer.example.ts.net/` and tap it. | The same as LK-6: a tailnet host is not opened. | [ ] pass [ ] fail |
| LK-8 | Print a link with another scheme as a terminal hyperlink: `printf '\e]8;;ssh://box.example.ts.net\e\\ssh link\e]8;;\e\\\n'`. Tap "ssh link". | "Link not opened" and "Only web links open from a session." | [ ] pass [ ] fail |
| LK-9 | Run `echo http://example.com/` and tap it. | "Link not opened" and "This link is not https." | [ ] pass [ ] fail |
| LK-10 | Run `echo https://box.example.ts.net/`, with your server's own name, and tap it. | "Link not opened" and "This link points at your server itself." | [ ] pass [ ] fail |
| LK-11 | Hold a link in a Chat message until your phone buzzes. | The link is copied. Nothing opens and no prompt shows. On Android 12 the app says "Link copied". Android 13 and later show their own copy confirmation. | [ ] pass [ ] fail |
| LK-12 | Do the same for a link in a table in a Chat reply, and for a URL in a tool step's output. | The same as LK-11 for each. A tap on the same links still shows the prompt. | [ ] pass [ ] fail |
| LK-13 | In Terminal, hold a link. | Text selection starts. The link does not open and is not copied. In Terminal, copy a link with "Copy link" in its prompt (issue 125). | [ ] pass [ ] fail |

## 7. Live previews

Covers the open ports list, the preview card, the in-app preview browser and the proxy. Issues 25, 90 and 91. The code is in [architecture.md](../architecture.md#previews), [ADR 0015](../adr/0015-sign-in-relay-and-live-previews.md) and [ADR 0017](../adr/0017-open-what-a-session-shows.md). Slots come from SET-1 and SET-2.

A preview no longer opens by itself. A port the session listens on takes no slot until you tap Open.

Run the four risk rows first. The whole section depends on them, and they are the likeliest to fail on your tailnet. If PV-1 or PV-2 fails, stop and report it: no preview can work.

### The open risks

| ID | Do | You should see | Result |
|---|---|---|---|
| PV-1 | Question: does `tailscale serve --https=<non-443>` work on your tailnet? From a second device on your tailnet, open `https://box.example.ts.net:8443/` while a dev server runs and a preview is open (see PV-6), or without one. | Any HTTP answer, even a 403 or a 502, shows the slot is published. A connection error or a certificate error means serve did not publish the port. Note your Tailscale version and what you saw. | [ ] pass [ ] fail |
| PV-2 | Question: does serve pass the original `Host` header, as `box.example.ts.net:8443`? Open a preview (PV-5 and PV-6). In the bridge log, look for the `Preview:` audit lines with outcomes `opened` and `entered`. | A preview that opens means the proxy saw `Host` equal to `<host>:<public port>`. If serve sends another `Host`, every preview gets 421: the page does not load, and the bridge logs `Preview request refused: ... status=421`. Note which. | [ ] pass [ ] fail |
| PV-3 | Question: do WebSocket upgrades (hot reload) pass through serve? Open a preview of a vite page (PV-5 and PV-6), edit a file on your server. | The page updates without a reload (PV-9). If the page does not update, check the browser's console for a failed WebSocket. Note what you see. | [ ] pass [ ] fail |
| PV-4 | Question: does the WebView send `Sec-Fetch-Site` on every request, including the first one and sub-resources? The proxy refuses a request without it (403). Open a preview with images, a stylesheet and a script from the preview's own origin. | The page loads whole, with its styles and script. An unstyled page or a missing image means the header was missing on that request. Note which kind of request failed. To read the headers, use a debug build, which turns on WebView debugging: open `chrome://inspect` in Chrome on a computer, with your phone connected by USB debugging, and inspect the preview's WebView. A release build does not allow it. Note if you cannot. | [ ] pass [ ] fail |

### The test page

For the rows below, serve this page from `/srv/weather-app/preview-test/` with any static server, for example `python3 -m http.server 5180`. Save it as `index.html`, with the service worker below as `sw.js` beside it.

```html
<!doctype html>
<meta charset="utf-8">
<title>preview test</title>
<h1>preview test</h1>
<p id="cdn">CDN script: not loaded</p>
<p id="sw">Service workers on load: counting</p>
<p><a href="https://example.com/">A link to another site</a></p>
<button id="nav">Navigate by timer</button>
<iframe id="static" src="https://example.com/" width="300" height="100"></iframe>
<div id="scripted"></div>
<script src="https://cdn.jsdelivr.net/npm/dayjs@1/dayjs.min.js"></script>
<script>
  document.getElementById('cdn').textContent =
    'CDN script: ' + (window.dayjs ? 'loaded' : 'blocked');
  var f = document.createElement('iframe');
  f.src = 'https://example.com/';
  f.width = 300; f.height = 100;
  document.getElementById('scripted').appendChild(f);
  document.getElementById('nav').onclick = function () {
    setTimeout(function () { location.href = 'https://example.com/'; }, 100);
  };
  navigator.serviceWorker.getRegistrations().then(function (r) {
    document.getElementById('sw').textContent =
      'Service workers on load: ' + r.length;
    navigator.serviceWorker.register('sw.js');
  });
</script>
```

```js
// sw.js
self.addEventListener('fetch', function () {});
```

### The card and the page

| ID | Do | You should see | Result |
|---|---|---|---|
| PV-5 | In a session, ask the agent to start the dev server: "run `npx vite` and leave it running". Watch the session and the clock. | The session menu offers "Previews (1)", and the timeline gets a card "node on port 5173 is open" with Open, within about 10 seconds of the server listening. No preview card yet, and no slot is taken. Question: how long did it take on your phone? | [ ] pass [ ] fail |
| PV-6 | In the session menu, tap "Previews (1)", then Open on "node on port 5173". | The sheet closes and the preview browser opens on its own. In the timeline, a card "Preview: node on port 5173" with "Port 5173 on your server" and "Open preview", and the line "Preview ready: node on port 5173. Tap to open it." | [ ] pass [ ] fail |
| PV-7 | Watch the preview browser from PV-6. Then tap Close, and tap "Open preview" on the card. | "Opening the preview", then the page loads in the in-app browser. The bar shows `box.example.ts.net:8443` and a lock. It opens again from the card. | [ ] pass [ ] fail |
| PV-8 | Check the bridge log. | A `Preview:` line for the open and one for the ticket swap, with the device, session, preview, port and outcome. No ticket, no cookie, no URL. | [ ] pass [ ] fail |
| PV-9 | Edit a source file of the dev server on your server. | The page updates within a second or two, without you reloading it (hot reload). | [ ] pass [ ] fail |
| PV-10 | Start a second dev server on another port, and tap its Open while the first preview is open. | The menu reads "Previews (2)", the port is in the sheet, and it gets its own card. It opens on another slot. Both work. | [ ] pass [ ] fail |
| PV-11 | Open previews until every slot is taken (see SET-2). Start one more dev server and tap its Open. | "Close a preview?" and "Every preview slot is in use. <label> was used least recently. Close it to open port <n>?", with "Close and open" and "Keep it". Nothing has closed yet. | [ ] pass [ ] fail |
| PV-12 | Stop the first dev server (Ctrl+C or ask the agent). | The card shows "This preview ended." within a few seconds. Opening the browser on it shows "This preview ended." | [ ] pass [ ] fail |
| PV-13 | While a preview page is open on your phone, stop its dev server. | The page stops updating. Reloading it shows an error, or the card reports it ended. The app does not crash. | [ ] pass [ ] fail |
| PV-14 | With the preview open, revoke the phone from your server (`rafiq-bridge revoke <id>`). | The preview closes, or its next request is refused (403). The app shows the pairing screen. | [ ] pass [ ] fail |
| PV-15 | Pair the phone again and open a preview of a running dev server. | Previews work again after a revoke, with a fresh ticket. | [ ] pass [ ] fail |
| PV-16 | Stop every dev server, then open a slot URL (`https://box.example.ts.net:8443/`) in your phone's own browser. | An empty 503. Your server holds every slot port from start-up, so an idle slot answers itself and nothing else can take the port. | [ ] pass [ ] fail |
| PV-17 | Question: with a preview open, open the same slot URL in your phone's own browser. | 403: the browser has no cookie. Note what you see. | [ ] pass [ ] fail |
| PV-18 | Start a dev server in Docker, or one that detaches from the session. | It is not in the Previews sheet and no card shows. This is a known limit, in [setup.md](../setup.md#things-to-know). | [ ] pass [ ] fail |

### Previews sheet and busy slots

| ID | Do | You should see | Result |
|---|---|---|---|
| PV-36 | Continue from PV-11. Tap "Keep it". | Nothing closes and nothing opens. Every preview still works. | [ ] pass [ ] fail |
| PV-37 | Reload every open preview but one, so that one is used least recently. Tap Open on the extra port again. | The prompt names the preview you did not reload. | [ ] pass [ ] fail |
| PV-38 | Tap "Close and open". | The named preview's card shows "This preview ended." The new port's preview opens in the preview browser. | [ ] pass [ ] fail |
| PV-39 | In the Previews sheet, look at a port with a preview. Tap its button. | It reads "Open again". It opens the same preview. No second preview card shows, and no other slot is taken. | [ ] pass [ ] fail |
| PV-40 | Leave a preview open in the browser, put your phone down, and touch nothing for 16 minutes. | The preview has ended: its card shows "This preview ended." and its slot is free. Its port stays in the Previews sheet with Open. | [ ] pass [ ] fail |
| PV-41 | In the session's Terminal, run `echo http://localhost:5173/` with the dev server from PV-5 running. Tap the link. | "Open port 5173?" and "A preview of port 5173 on your server, if this session listens on it." Open opens its preview, as in PV-6. | [ ] pass [ ] fail |
| PV-42 | In Chat of another session, have the agent print `http://localhost:5173/`, a port the first session listens on. Tap it, then Open. | The first session's port is not in this session's Previews sheet. The link opens nothing, and the session says "That port is no longer open for this session." | [ ] pass [ ] fail |
| PV-43 | In Chat, tap a link to your server's own port, `http://localhost:8740/`, then Open. | Nothing opens. "That port is no longer open for this session." | [ ] pass [ ] fail |
| PV-44 | Stop a dev server, and tap Open on its card in the timeline right away. | "That port is no longer open for this session." Within a few seconds the port leaves the Previews sheet. | [ ] pass [ ] fail |
| PV-45 | Half fold the phone with a session that has open ports, then close it. | No list of ports shows in either pane: they are in the session menu under Previews. On the cover screen the menu has no Previews. | [ ] pass [ ] fail |
| PV-46 | With the dev server from PV-5 running, open Previews, type `5173/about` in the address field and tap Go. | The sheet closes and the preview opens at `/about`, not at `/`. | [ ] pass [ ] fail |
| PV-47 | Open Previews, type `localhost:3000/settings` for a port nothing in the session listens on, and press Go on the keyboard. | "Nothing in this session listens on port 3000." under the field. Nothing opens and the sheet stays. Typing again clears the line. | [ ] pass [ ] fail |
| PV-48 | Type `5173/__rafiq/enter`, then `nas.local:5000`, and tap Go after each. | "Your server does not open a preview at this path.", then the reason a link to a host on your network is refused. Nothing opens. | [ ] pass [ ] fail |
| PV-49 | Type `example.com` and tap Go. | The sheet closes and "Open this link?" shows `https://example.com`, as for a link tapped in Chat. | [ ] pass [ ] fail |
| PV-50 | In Terminal, run `echo http://localhost:5173/about?x=1` and tap the link. | "Open port 5173?" names the path `/about?x=1`. Open lands the preview there. | [ ] pass [ ] fail |
| PV-51 | Start a new dev server, and at once type its port in the Previews address field and tap Go. | Until the session's port list catches up, which takes up to about 10 seconds, it may say "Nothing in this session listens on port N.". Tap Go again once the port shows in the sheet, and it opens. | [ ] pass [ ] fail |

### Leaving the preview

| ID | Do | You should see | Result |
|---|---|---|---|
| PV-19 | Serve the test page (see above) and open its preview. Tap "A link to another site". | A dialog "Open in your browser?" that shows the real address (`https://example.com/`), with Open and "Stay here". | [ ] pass [ ] fail |
| PV-20 | Tap "Stay here". | The page stays where it was. | [ ] pass [ ] fail |
| PV-21 | Tap the link again, then Open. | Your phone's own browser opens `example.com`. The preview stays open in Rafiq. | [ ] pass [ ] fail |
| PV-22 | Tap "Navigate by timer". | Nothing happens: no dialog, no navigation. The timer navigates by script, not by your tap. | [ ] pass [ ] fail |
| PV-23 | Open the preview and wait without touching the screen. | No dialog shows by itself. | [ ] pass [ ] fail |
| PV-24 | Look at "CDN script" on the test page. | "CDN script: loaded". A script from a public https host is allowed. | [ ] pass [ ] fail |
| PV-25 | Scroll to the two frames. | Both are empty: the static iframe and the one the script added. Frames from another origin are blocked, while the CDN script loads. | [ ] pass [ ] fail |
| PV-26 | Question: inspect the frame requests (see PV-4 on WebView debugging). What does `Sec-Fetch-Dest` say on the two? | `iframe`, for both. If the scripted frame arrives as another value, it may not be blocked. Note it. | [ ] pass [ ] fail |

### Folds and the service-worker wipe

| ID | Do | You should see | Result |
|---|---|---|---|
| PV-27 | With the test page open, fold the phone to half-open, then unfold. | The preview reloads. The bridge log shows a second `Preview:` open line. The page works: the old ticket was not reused. | [ ] pass [ ] fail |
| PV-28 | Fold and unfold ten times. | The preview works each time. No "Opening the preview" error stays. | [ ] pass [ ] fail |
| PV-29 | Close the phone with the preview open, then open it. | The same as PV-27, or the cover screen shows what One UI chooses. Note which. | [ ] pass [ ] fail |
| PV-30 | Read "Service workers on load" the first time you open the test page. | 0. The page then registers `sw.js`. | [ ] pass [ ] fail |
| PV-31 | Tap Close. Reopen the preview from its card. Read "Service workers on load". | 0 again. The registration from last time is gone. | [ ] pass [ ] fail |
| PV-32 | With the test page open and registered, force-stop Rafiq. Relaunch. Open the preview again. | "Service workers on load: 0". Then open a sign-in page (SI-4) and check you are signed out. | [ ] pass [ ] fail |
| PV-33 | Open the preview with the screen on, press Home, wait a minute, return. | The page is still there, or it reloads from a new ticket. No error stays. | [ ] pass [ ] fail |
| PV-34 | Question: have the test page set a cookie by script (`document.cookie = 'a=1'`) and reload. Does it persist? | The proxy drops cookies named `__Host-rafiq_*` and strips `Domain` from the others, so an ordinary cookie should persist. Note what you see. | [ ] pass [ ] fail |
| PV-35 | Open a preview, then make it fail to load: turn Tailscale off on the phone, then tap "Open preview". Turn Tailscale back on and tap "Try again". | The browser shows "Your server cannot be reached." or "The preview did not load." with a "Try again" button. "Try again" asks your server for a new ticket, and the preview opens. The bridge log shows a second `Preview:` open line. No "Try again" shows for "This preview ended." or "Your server does not know this preview. It may have restarted." | [ ] pass [ ] fail |

## 8. Speed

Covers how fast the app opens and scrolls a long session. It uses the scripts in [scripts/perf](../../scripts/perf/README.md), which replay one fixed session so every run sees the same load. Run it for each build you want to compare, on the same phone, and write the medians in the rows. A budget file turns the rows into a gate.

Use the benchmark app only, never your real app. Before you start, follow "Run it on your phone" in [scripts/perf/README.md](../../scripts/perf/README.md). To compare versions, build each with `scripts/perf/build-tag.sh` and install them one after another, and add `--poll-only` to every run. Charge the phone above 30%. Let it cool below 38 C. The script refuses to run otherwise.

| ID | Do | You should see | Result |
|---|---|---|---|
| SP-1 | Run `scripts/perf/run.sh --label "<build>" --steps cold`. | Five process-cold opens. The table shows the cold launch, the cold open of the long session, and memory after open. Write the medians and p90 here. | [ ] pass [ ] fail |
| SP-2 | Run `scripts/perf/run.sh --label "<build>" --steps warm`. | Ten reopens after 3 s and ten after 30 s. The reopen after 3 s is not slower than the cold open. | [ ] pass [ ] fail |
| SP-3 | Run `scripts/perf/run.sh --label "<build>" --steps stream`. | A 60 s streamed reply with two busy subagents. The table shows the share of janky frames and the p50, p90 and p99 frame times. | [ ] pass [ ] fail |
| SP-4 | Run `scripts/perf/run.sh --label "<build>" --steps scroll`. | The chat scrolls up about 200 rows. The table shows the janky frames and the p90 frame time. If "Load older" shows, the time until its rows arrive is in the table. | [ ] pass [ ] fail |
| SP-5 | Run the whole script with `--budget` and your budget file. | Exit status 0 and "All budgets met." A number over its limit exits 1 and names the measure. | [ ] pass [ ] fail |
| SP-6 | Run `adb shell cmd package compile -m speed-profile -f ai.tatawur.rafiq.benchmark`, then SP-1 again. | The same or faster than SP-1. Note both medians: a gap means the install left the app with less compiled code. | [ ] pass [ ] fail |

## 9. Sign-off

| Item | Value |
|---|---|
| Rows failed, with an issue for each | |
| Rows answered as a question, with what you saw | |
| The two CLIs from SET-6 | |
| Rows SI-13 to SI-22: run from an ACP card, or from a tapped link (SI-36 and SI-37) | |
| Number of preview slots (SET-2) | |
| Fold checklist done, and its sign-off | |
| Speed medians and the phone they came from (SP-1 to SP-4) | |
| Ready to ship? | [ ] yes [ ] no |
