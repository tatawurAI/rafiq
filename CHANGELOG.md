# Changelog

All notable changes to Rafiq are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

## [0.1.0] - 2026-12-13

### Added

- Your server can now send your phone a push when an agent needs you, through UnifiedPush, with only ids and a kind in each encrypted message. Set `RAFIQ_PUSH=0` to turn it off.
- Your phone now gets a notification when an agent needs you, finishes, or stops with an error, through a UnifiedPush app such as ntfy. You can deny an approval from the notification, approve it after unlocking your phone, and reply to a finished agent.
- A cover-screen widget shows one card per session with its status and last line, so you can deny, approve after unlocking, and reply with a quick reply or your voice with your phone closed. A locked phone shows only "An agent needs you".
- Half folded in Flex Mode, a session's thread tabs sit below the hinge with the composer and quick replies, so every control is in the half you touch.
- Unfolding the phone opens the session the cover screen just showed you, at its latest event, unless you have a draft or chose another screen.
- Your phone can now show a session's project: what changed since the last commit, staged or not, with each file's patch, and its folders and files, read only. Edit cards link to the change they made.
- You can now browse a session's project files and see its git changes on your phone, read only.
- A device-code sign-in, such as `gh auth login`, now shows its code and page on your phone while the command waits. This works in tmux sessions today.
- Sign-in cards open the sign-in page in a locked-down browser inside the app, which hands the final redirect to the tool waiting on your server and deletes the sign-in's cookies and storage when it closes.
- You can now finish a browser sign-in that a command on your server started, even though its redirect goes to localhost.
- When the agent starts a dev server, a preview card lets you open it on your phone in a browser inside the app that stays on that preview and never sees your device token.
- Your phone now shows a card for a dev server that a session starts on your server, and opens it in the app over HTTPS.
- You can pick the permission mode a session starts in, see the current mode in the session header and change it while the session runs. Your server can set a default per agent with `RAFIQ_DEFAULT_MODES`, so sessions from your phone ask before edits and commands. An older session whose configured default mode the agent no longer offers now stops on resume with "mode not restored", on purpose, rather than run in a mode you did not choose.
- New session offers your recent project folders and lets you browse folders under the roots your server allows with `RAFIQ_PROJECT_ROOTS`, one level at a time. A typed path is checked as you type, and the reason shows next to the field before you tap Start.
- In Terminal, swiping down shows the pane's history over the live screen without changing anything at the desk, and in a full-screen program the swipe scrolls the program instead.
- You can review and install the Chat hooks for a project from your phone, seeing the exact file your server would write before you agree, and remove them with one tap.
- Tapping the window label in Terminal lists the session's windows, and picking one changes only what your phone shows.
- You can now paste an image into Chat or pick one from your photos and send it with your message. Your phone strips its location data before sending, and your server deletes it after 24 hours.
- The bridge can run any agent that speaks the Agent Client Protocol, such as Claude Code, and shows its helper agents as their own threads.
- The app has its own icon: a sitting cat in the accent green, with a themed version for Android 13 and up.
- The app keeps each session's events on your phone, so it shows the last known state with no connection and catches up without losing or repeating anything when the connection comes back.
- You can pair the app with your server by entering its `tailscale serve` address and pasting the device token, which the app stores encrypted with a key held in the Android Keystore.
- A pure Kotlin `:client` module holds the app's screen state and the repository contract its screens use.
- You can reply to a session by typing, with quick replies such as "Yes, go ahead" and "Stop", or by on-device dictation that never sends your voice off the phone. Quick replies hide while an approval waits, so they are never mistaken for an answer.
- Setting `RAFIQ_DEV_PAGE=1` serves a plain test page at `/dev` for starting and steering sessions from a browser.
- The bridge now keeps every session's events in a SQLite log, so your phone can reconnect and replay exactly what it missed over `WS /events`, and it can create, list, prompt, cancel and approve sessions over HTTP.
- Half folded in Flex Mode, the app splits at the hinge: the conversation or session list sits above it, and the approval buttons, quick replies, composer and "New session" sit below it, clear of the crease.
- You can install and remove Chat's hooks for one project from the app, after seeing exactly what will be written, and remove takes out only what Rafiq added.
- When your server refuses the phone's token, the connection banner offers "Pair again", which takes you back to pairing.
- `rafiq-bridge pair` prints a QR code, and the app can scan it. The code holds your server's address and the one-time pairing code, never a device token. A scan, or opening a `rafiq://pair` link, fills in the pairing form and shows the server's name for you to check before you tap Connect. Typing the address and code still works.
- Each release now has a signed Android app and bridge downloads for macOS and Linux that need no JDK, with checksums, and `docs/install.md` shows how to install the bridge from one.
- The app lists your sessions with status badges and one row of filter chips, lets you approve or deny a waiting request right from its row, and starts new sessions from a form that picks the first agent for you and says why Start is not ready yet.
- The bridge serves `GET /sessions/summaries`, with each session's newest event number, a one-line preview of its latest message and its open approvals, and `GET /agents`, which lists the agents you can start a session with.
- Opening a session shows its main thread and helper threads as tabs, with replies in markdown as they stream in, collapsible tool cards and the newest approval pinned above the composer as one short line with an Answer button. The pin steps aside while its own card is on screen or while you type, and the screen stays above the keyboard.
- Settings has an Unpair button. It asks first, then your server forgets this phone and the app clears what it saved.
- The README and setup guide now say how to install the Claude Code ACP adapter, `claude-agent-acp`, or run it through `npx`.
- `rafiq-bridge setup` sets up your server in one command. It finds your `*.ts.net` name, checks that Claude Code and `claude-agent-acp` are installed, writes the settings it found, including the `default` permission mode for Claude Code so phone sessions ask before edits and commands, to `~/.config/rafiq/bridge.conf` after asking about each one, offers to run `tailscale serve` and to install the bridge as a service, prints where every setting came from, and ends with a pairing QR code. The bridge now reads `bridge.conf`, and environment variables still win over it. `rafiq-bridge service install` runs the bridge as a launchd agent on macOS or a systemd user unit on Linux.
- Your server can show a tmux session's real terminal on your phone, after you turn Terminal on and name the sessions it may open. The session view has a Chat and Terminal toggle. Terminal shows the real pane, with Esc, Tab, Ctrl, Alt, the arrows and Paste on a key row, and half folded it sits above the hinge with the keys below.
- When the tmux window you are watching in Terminal closes, your phone moves to the session's current window instead of closing Terminal.
- The Terminal header shows which tmux window your phone mirrors, for example "Window 1: build".
- Chat for a session in tmux shows the agent's replies, tool steps and a progress line, and a message you send shows as sent, queued or not delivered, with the reason in plain words when your server will not type it.
- A tmux session running Claude Code has a real Chat: replies, tool steps, progress and approvals from its hooks, and messages from your phone typed into the pane through a send guard.
- The session list shows the tmux sessions you allowed, with the agent running in them, and a session that tmux no longer has leaves the list instead of waiting on you.
- In Chat for a tmux session, each Claude Code subagent has its own tab with its steps and its reply, and the session reads as working, not waiting on you, while a subagent is still busy.
- `RAFIQ_TMUX_SESSIONS=*` lists every tmux session on your server, including ones you start later, and `RAFIQ_TERMINAL_SHELLS=*` opens plain shells in Terminal too. Both are off unless you set them.

### Changed

- A session your server lists but will not open in Terminal says so in the session list and shows no Terminal toggle.
- When your server accepts only its own Tailscale login and your phone is signed in as someone else, the app says so plainly and keeps its pairing.
- Chat stays at the bottom when the keyboard opens or the screen changes size, and a button to jump to the latest message shows whenever you are above it.
- The composer gives the text more room: the image button sits inside the field, the mic and send share one button, and the field stops growing at 5 lines and scrolls.
- The session header now holds only the back button, the session name, the Chat and Terminal toggle and a menu. Stop and Files and changes moved into the menu.
- A question or an approval now waits up to a day for your phone, instead of 10 minutes. Install the hooks again from the app to get the longer wait.
- The pairing screen asks for your server address and a pairing code instead of a pasted token, and a revoked phone clears its token and says why.
- Questions from Claude show on your phone as one card, like a short form. Move back and forth between them with Back, Next and the step dots, change any answer, and send them all from the review. Questions where you pick several options are answered on your phone too.
- Steps that run one after another fold into one card in Chat, so a run of commands no longer pushes the conversation off the screen.

### Fixed

- A terminal view of a busy tmux pane no longer fails to open or freezes when tmux pauses the pane at an unlucky moment.
- An approval that was already answered elsewhere, or is no longer open, stays disabled with a note saying so, instead of offering its buttons again.
- `rafiq-bridge --help` and `--version` now print and exit, and an unknown argument is an error, where before each one started the bridge.
- Images sent from your phone upload again on the release bridge. Its bundled Java runtime lacked the module that makes thumbnails, so every upload failed.
- Chat keeps its link through a short drop instead of saying it is lost, and opening a busy session no longer cuts it off while it catches up.
- Chat scrolls to your newest message after you send. New messages while you read higher up no longer move the list: a "New messages" pill takes you down instead.
- Wide markdown tables in Chat now scroll sideways as one piece and show every cell in full, instead of running off the edge of your phone.
- Long lines in code blocks in chat scroll sideways, with a fade at the edge that has more code, instead of looking cut off.
- A paired app no longer opens on the pairing screen when it starts.
- The composer keeps its rounded corners as your message grows, and scrolls inside after six lines instead of spilling past its border.
- Closing the phone keeps the app on the screen you were reading, instead of opening a second copy of the app on the cover screen.
- After Android restarts the app, unfolding the phone continues from the cover screen again instead of jumping back to the session an old notification opened.
- The dev page no longer keeps showing a session error after the session recovers.
- Folding the phone into Flex Mode or opening it flat keeps your place in a conversation and in the session list, instead of jumping to the newest item.
- A reply the agent sends on its own after its helpers finish no longer shows as still typing once it is complete.
- Half folded, an approval shows its buttons only below the hinge, and typing gives the composer its full height above the keyboard.
- Installing hooks after an upgrade replaces the hooks an earlier version installed, instead of adding a second set beside them.
- Inline code in replies reads as accent-coloured mono text, with no box running into the next line.
- "Jump to latest" and sending a message reach the bottom of Chat even when an image or a long message above the last one finishes loading just after.
- The app no longer stays offline after your phone switches from Wi-Fi to mobile data.
- The app shows Offline within seconds when the link to your server drops.
- Chat shows every question Claude asks you. A question with several parts is asked on your phone one part at a time. One your phone cannot answer, such as one where you pick several options, shows the session as waiting on you, with a note that the question is in Terminal.
- Claude Code's own local port no longer shows as a preview and takes a slot, so the dev servers your sessions start get the slots.
- A preview slot whose local port another program holds is now skipped with a warning, instead of stopping the bridge from starting.
- A new session reads "Ready" until its first turn, the main thread's tab is labelled "Main", and the session list previews the last message as plain text without markdown symbols.
- A session now shows whether the agent is working or waiting on you, instead of staying at Done.
- rafiq-bridge setup now writes RAFIQ_PREVIEW_HOST with the preview slots, and writes nothing when the bridge would refuse to start with the new settings.
- Setup now finds a running Tailscale when the `tailscale` command prints a version warning, as Homebrew's does beside the Tailscale app.
- A subagent that finished no longer shows as working in Chat when Claude Code is slow to drop it from its list of running tasks.
- A subagent that started before the bridge, or kept running across a bridge restart, now shows as working, so the session no longer reads as waiting on you while it runs.
- Switching to Terminal with the keyboard up no longer makes the keyboard flicker open and shut.
- A long paste into Terminal goes to your server in paced pieces instead of closing the connection, and a paste over 256 KB is refused with a notice.
- When you leave Terminal and nothing is attached at your desk, the tmux window goes back to the size it had before, instead of keeping your phone's size.
- Terminal and tmux sessions now work when the bridge runs as a service with no UTF-8 locale, and sessions with names outside ASCII are found.
- Password managers no longer offer to save the device token when you pair.
- The app asks you to pair again instead of crashing when your phone cannot read or store the device token.

### Security

- With the approval lock on, approvals now need a key that only works within 30 seconds of a fingerprint or face check. Adding a fingerprint or face turns the lock off and Settings tells you to turn it on again.
- An approval card shows the whole command with its line count, says when lines are hidden or were cut by your server, shows the rule that "allow for this session" adds, and an optional setting asks for your fingerprint or face before you answer an approval.
- A busy database no longer stops `rafiq-bridge pair`, `devices` and `revoke` from working, and running `rafiq-bridge pair` again clears a pairing lockout.
- The bridge logs each Chat prompt and approval answer with the device it came from, keeping only a hash of the prompt's text.
- The bridge now requires a device token on every route except the health check, and rejects requests with an unknown host or a foreign origin.
- Agent hooks reach the bridge only over a private Unix socket with a credential that is new at every start, and a hook that fails for any reason leaves the decision to your desk.
- Each phone now pairs with its own token from a code that `rafiq-bridge pair` prints, and `rafiq-bridge revoke` cuts one phone off at once, open connections included.
- An approval from a tmux session shows the whole command with its line count and the rule "allow for this session" adds, and goes back to the desk after 10 minutes, when the hook goes away, or when a paired device is revoked.
- A message from your phone to a tmux session is no longer typed when a dialog or an approval opened at the desk while it was being typed, waits behind earlier waiting messages, and is dropped after 10 minutes or when its phone is revoked.
- Rafiq types into a tmux pane only when Claude is idle, no dialog is open and the input box is empty, and says why when it will not. A message sent while Claude is busy waits and is typed when the turn ends.
- An approval from a tmux session offers "allow for this session" only for the exact command, says when the option allows every call of a tool, and shows settings such as running outside the sandbox.
- Your server can now also check the Tailscale login of every request. Set `RAFIQ_TAILSCALE_LOGIN` to your login, and a request from any other login, or with no login header from `tailscale serve`, is refused with `403 identity_mismatch` even when its device token is valid.
- An open Terminal now closes within a second or so when your server stops allowing its session, for example when the agent in it exits.
- A new setting asks for your fingerprint or face before Terminal opens, with no fallback to your PIN.
- A program in a tmux pane can no longer cut your phone's Terminal screen short or end the view by printing text that looks like tmux's own replies.
- Terminal is off by default, opens only tmux sessions you name exactly, needs a loopback bind address, and limits sockets per device, resize range, input rate and idle time.
- Terminal ignores clipboard writes, window titles and inline images from the pane, opens a link only after you confirm its real https address, and sends only your own keys to your server.
- Your server limits how often a phone can read Terminal scrollback, and writes each read to its audit log.
- Listing tmux sessions and opening them in Terminal are now separate switches. `RAFIQ_TMUX=1` lists your tmux sessions without Terminal, and `RAFIQ_TERMINAL=1` lists and opens them. A plain shell, a session with no agent in it, no longer opens in Terminal with `RAFIQ_TERMINAL=1` alone: name it in `RAFIQ_TERMINAL_SHELLS`. A session that cannot open shows no Terminal toggle.
