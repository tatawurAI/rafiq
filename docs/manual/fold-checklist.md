# Fold states checklist

A maintainer runs this on a Samsung Galaxy Z Flip before every release. No automated test reaches the fold, the cover screen or a lock screen, so this is the only check of them. Layout is also covered by the previews in the code, but previews are not a phone.

It takes two to three hours for the 107 rows, longer if you have to build the test sessions first. Run it on the release build, not a debug build, when you have one.

## How to use it

Copy this file, or print it, and fill in the boxes. Each row has an ID, what to do, what you should see, and a result. Tick `pass` or `fail` for every row. A `fail` blocks the release until there is an issue for it. Write the issue number next to the row.

A row that starts with "Question:" is not settled by the code or the docs. Do not guess. Note what you saw, and report it, so the expected behaviour can be written down once it is decided.

Record these first.

| Item | Value |
|---|---|
| Date | |
| Release or commit | |
| Phone model and One UI version | |
| Bridge version (`/health` shows it, see [setup.md](../setup.md#check-from-another-device)) | |
| Who ran it | |

## Words used here

| Word | Meaning |
|---|---|
| Cover screen | The small outer screen, while the phone is closed. |
| Open | The phone unfolded flat, on the main screen. |
| Half-open | The phone folded part way, standing on its bottom edge, with the hinge across the screen. This is Flex Mode. |
| Hinge band | The dark band, at least 16dp tall, drawn over the crease when half-open. Nothing in it is tappable. |
| Top pane, bottom pane | The part of the screen above and below the hinge band. |
| Helper thread | A thread a session starts for a helper agent. It shows as an extra tab next to Main. |

What the app does with the fold, in short (see [architecture.md](../architecture.md#fold-modes)):

- The app handles folding as a configuration change, so it does not restart. Lists and timelines keep their place.
- The app splits at the hinge only when the fold is half-open, horizontal and runs the full width of the window. Closed, open and half-open with the hinge the other way (the phone on its side) keep one column.
- A screen is "compact" when it is shorter than 560dp. The cover screen is about 353dp tall.

## 1. Setup

Do this once per run. The commands are from [setup.md](../setup.md) and the [README](../../README.md). Do not use others.

| ID | Do | You should see | Result |
|---|---|---|---|
| S-1 | Install the bridge ([install.md](../install.md)) and run `rafiq-bridge setup` on your server ([setup.md](../setup.md#2-run-rafiq-bridge-setup)). Accept the permission mode question, so the default mode is `RAFIQ_DEFAULT_MODES=claude-code=default`. | Setup ends with a pairing code and QR code. A session started from your phone asks before commands and edits. | [ ] pass [ ] fail |
| S-2 | Pair your phone: `rafiq-bridge pair --name <a name for your phone>` ([setup.md](../setup.md#3-pair-your-phone)). In the app, tap Scan the QR code, check the server name, tap Connect. | The session list opens. | [ ] pass [ ] fail |
| S-3 | Turn on tmux sessions and Terminal on your server ([setup.md](../setup.md#terminal)): set `RAFIQ_TERMINAL=1` and `RAFIQ_TMUX_SESSIONS` to the name of one tmux session, then restart the bridge. Start Claude Code in that tmux session, with at least two tmux windows. | The tmux session shows in the list, with Chat and Terminal toggles in its view. | [ ] pass [ ] fail |
| S-4 | In the app, open the tmux session, follow the prompt to set up Chat, and review and write the hooks ([setup.md](../setup.md#chat-for-tmux-sessions-the-hooks)). | The offer to set up hooks goes away. Chat shows new replies. | [ ] pass [ ] fail |
| S-5 | In the app, start a New session in a project folder on your server. Ask the agent to run a helper agent for part of a task, with work that takes a minute or more. Any helper agent works. | The session view shows a tab strip with Main and at least one helper thread. | [ ] pass [ ] fail |
| S-6 | In Settings, turn on "Ask for your fingerprint or face before you answer an approval", and "Ask for your fingerprint or face before Terminal opens". Pass the check each time it asks. | Both switches stay on. A fingerprint is enrolled on the phone, or the switches cannot be turned on. | [ ] pass [ ] fail |
| S-7 | In Settings, under Notifications, set up push with ntfy ([ADR 0010](../adr/0010-push-transport.md) describes it). Allow notifications for Rafiq. | The status says "On, through" and the name of your push app. | [ ] pass [ ] fail |
| S-8 | Make a way to get an approval whenever you need one: ask an agent session for something that runs a command, for example a command that lists a folder. | The session shows "Waiting on you" with an approval. You can answer it to let the session carry on. | [ ] pass [ ] fail |

From here on, "an approval" means you did S-8 to get one, and "a session with a helper" is the one from S-5.

## 2. Closed: the cover screen

Close the phone with the app open, or open the app on the cover screen. The app can only run on the cover screen if One UI lets it.

| ID | Do | You should see | Result |
|---|---|---|---|
| C-1 | Close the phone with the session list showing. | Question: does the app stay on the cover screen, or does the cover screen show its own launcher? The code expects the app to cope with the cover screen's size and density, and the README says you answer from the cover screen. Note which setting on the phone lets Rafiq run there. | [ ] pass [ ] fail |
| C-2 | Look at the session list on the cover screen. | One list. The heading and the filter chips scroll with the rows. "New session" is an icon without a label. Nothing is cut off at the camera hole or the rounded corners. | [ ] pass [ ] fail |
| C-3 | Scroll the list down and up. | Rows scroll. The last row scrolls clear of the "New session" icon. | [ ] pass [ ] fail |
| C-4 | With an approval waiting, look at its row in the list. | The row has a needs-you border, the approval's description, and Deny and Approve buttons. Every button is at least 44dp, about a fingertip, and easy to hit. | [ ] pass [ ] fail |
| C-5 | With the approval lock on, tap Approve on the row. | A fingerprint prompt appears. Passing it sends the answer. Cancelling it sends nothing and the approval stays. | [ ] pass [ ] fail |
| C-6 | Open the session with the helper thread. | The header, the thread tabs, the timeline, and below them the composer. Padding is tighter than on the open screen. The timeline starts at its latest item. | [ ] pass [ ] fail |
| C-7 | With an approval pending in this session, look above the composer. | A short pinned card with up to two lines of the request and an Answer button. Tap Answer. The options show in place, or the view jumps to the approval's tool card. | [ ] pass [ ] fail |
| C-8 | Switch between Main and the helper tab. | The timeline changes. The tab strip scrolls sideways if the tabs do not fit. Each tab has a status dot, and a count if approvals wait on it. | [ ] pass [ ] fail |
| C-9 | Tap the composer and type a few words. | The keyboard opens. The timeline stays visible above it. The pinned approval and the quick replies step aside while you type. | [ ] pass [ ] fail |
| C-10 | Open the tmux session. | Chat shows. There is no Chat and Terminal toggle, because the cover screen always shows Chat. | [ ] pass [ ] fail |
| C-11 | Open Settings from the list. | The switches, Notifications and Unpair are all reachable by scrolling. Nothing is cut off. | [ ] pass [ ] fail |
| C-12 | Question: open the pairing screen on the cover screen, by unpairing first on the main screen in D-1, then closing the phone. | Question: can you reach every field and the Connect button, and can the camera scan a QR code from the cover screen? The code gives no cover-screen rule for pairing. Pair again on the main screen afterwards. | [ ] pass [ ] fail |

## 3. Open: the main screen

Unfold the phone flat, in portrait.

| ID | Do | You should see | Result |
|---|---|---|---|
| O-1 | Open the session list. | One list with the heading, the filter chips (All, Needs you, Working, Done, each with a count), and a "New session" button at the bottom right with its label. Scroll down: the label folds to an icon. | [ ] pass [ ] fail |
| O-2 | Tap the Needs you chip. | Only sessions waiting on you show. | [ ] pass [ ] fail |
| O-3 | Open the session with the helper thread. | The header, the tab strip, the timeline, a divider, then the pinned approval if one is pending, or else the quick replies, and the composer. Quick replies never show while an approval waits. | [ ] pass [ ] fail |
| O-4 | Scroll the timeline up a screen, while the agent is working. | The timeline stays where you put it. A "New messages" or "Jump to latest" button shows. Tap it: the timeline goes to the latest item. | [ ] pass [ ] fail |
| O-5 | Open the session with only one thread (start a New session and send nothing). | No tab strip. | [ ] pass [ ] fail |
| O-6 | With an approval pending, tap one of its options in the tool card in the timeline. | With the approval lock on, a fingerprint prompt appears first. After you pass it the card shows "Sending" and then the answer. The pinned card never shows the same request twice: it hides while its tool card is on screen. | [ ] pass [ ] fail |
| O-7 | Tap the Chat and Terminal toggle on the tmux session, and pick Terminal. | With the Terminal lock on, a fingerprint prompt titled "Open Terminal" appears. After you pass it, the pane of the tmux session shows, with the key row below. | [ ] pass [ ] fail |
| O-8 | In Terminal, tap the window label in the header. | A list titled "Show a window" with the tmux windows, one marked as shown. Pick another. The pane changes. Your desk's window does not change. | [ ] pass [ ] fail |
| O-9 | In Terminal, scroll up in the pane. | A history view with "History. Your desk sees no change." and Back to live. Tap Back to live. The live screen returns. | [ ] pass [ ] fail |
| O-10 | In Terminal, tap Keyboard on the key row and type. | The keyboard opens. The pane keeps its place and your keys reach the pane. | [ ] pass [ ] fail |
| O-11 | Switch back to Chat in the tmux session. Send a message. | The message shows in Chat, and in the pane at your desk. | [ ] pass [ ] fail |
| O-12 | Open Settings. | The Terminal lock, the approval lock, Notifications and Unpair. | [ ] pass [ ] fail |
| O-13 | Open the pairing screen: unpair in Settings (it asks to confirm), then look at the screen. Pair again from S-2. | Connect to your server, with Scan the QR code, the address field and the pairing code field. Pairing works again. | [ ] pass [ ] fail |

## 4. Half-open: Flex Mode

Fold the phone part way, stand it on its bottom edge, so the hinge runs across the middle of the main screen. Hold the phone as you would to use it: the top half is for reading, the bottom half for your thumbs.

In every row below, the hinge band is a dark band over the crease. Check each time that nothing sits under the crease and nothing in the band reacts to a tap.

| ID | Do | You should see | Result |
|---|---|---|---|
| H-1 | Open the session list. | Two panes. Above the hinge: the list of sessions, without the filter chips. Below: the filter chips, the session that has waited on you longest (if any) with full-size Deny and Approve, and a full-width "New session". | [ ] pass [ ] fail |
| H-2 | Scroll the list in the top pane. | The list scrolls. The bottom pane does not move. | [ ] pass [ ] fail |
| H-3 | Tap a filter chip in the bottom pane. | The list in the top pane filters. | [ ] pass [ ] fail |
| H-4 | With an approval waiting, tap Approve in the bottom pane. | With the approval lock on, a fingerprint prompt appears. After you pass it, the card shows that it is sending, and the answer shows on the session. | [ ] pass [ ] fail |
| H-5 | Open the session with the helper thread. | Above the hinge: the header, a divider and the timeline. Below: the thread tabs, then the pinned approval if one is pending, or else the quick replies, and the composer on the bottom edge. Quick replies never show while an approval waits. The tabs are not above the hinge. | [ ] pass [ ] fail |
| H-6 | Tap a helper's tab in the bottom pane. | The timeline above the hinge switches to that thread. | [ ] pass [ ] fail |
| H-7 | With an approval pending, look at the bottom pane. | The pinned approval at full size, with every option on a button at least 56dp tall. A request too long for the card shows up to three lines and "See full command". You must open the full command before you can answer it. Tap the request: the timeline above jumps to its tool card. | [ ] pass [ ] fail |
| H-8 | Tap the composer. | The keyboard opens. Only the bottom pane moves up. The bottom pane shrinks to the feedback line and the composer, and the top pane takes the rest. The thread tabs and the pinned approval hide while you type. The composer keeps focus and the keyboard stays up. | [ ] pass [ ] fail |
| H-9 | Close the keyboard. | The tabs, the pinned approval and the quick replies come back. | [ ] pass [ ] fail |
| H-10 | Tap a quick reply: Yes, go ahead, Explain first, Run the tests or Stop. | It goes to the agent as your message, and shows in the timeline. | [ ] pass [ ] fail |
| H-11 | Open the tmux session in Chat. | The same two panes as H-5. Chat above, controls below. | [ ] pass [ ] fail |
| H-12 | Switch to Terminal and pass the check. | The pane is above the hinge, at a fixed height. The key row is below the hinge. | [ ] pass [ ] fail |
| H-13 | In Terminal, open the keyboard. | The pane does not change its rows or columns. Only the area below the hinge moves. | [ ] pass [ ] fail |
| H-14 | In Terminal, open the window picker and scroll back through history. | Both work as in O-8 and O-9, and the dialog or overlay is not cut by the hinge band. | [ ] pass [ ] fail |
| H-15 | Open Settings. | Question: Settings has no fold layout in the code. Is every switch and button reachable, and is anything under the crease? Note what you see. | [ ] pass [ ] fail |
| H-16 | Question: open the pairing screen, by unpairing in Settings, with the phone half-open. Pair again afterwards. | Question: the code gives the pairing screen no fold layout. Can you scan, type and tap Connect without a field or button under the crease? | [ ] pass [ ] fail |
| H-17 | Turn the phone so the hinge is vertical (the phone on its side, half-open), and open the session list and a session. | One column, as when it is open. No hinge band. | [ ] pass [ ] fail |
| H-18 | Open the approval screen from a notification (see N-5) with the phone half-open. | Question: the Approve screen has no fold layout in the code. Is every option and the Close button usable, and is the full request readable without scrolling under the crease? | [ ] pass [ ] fail |

## 5. Transitions

For each row, start in the state named, do the move, and check the state after. Do each row once with the move done slowly and once quickly. The app must never restart or show its first screen again: it handles folding in place, and a session or the list you were in is still there after the move.

| ID | Do | You should see | Result |
|---|---|---|---|
| T-1 | In the session list, scrolled down so the first visible row is not the first row. Half-fold. | Two panes. The first row you could see is still first in the top pane. | [ ] pass [ ] fail |
| T-2 | Then unfold flat. | One list. The same row is still first. | [ ] pass [ ] fail |
| T-3 | In a session, scroll the timeline up a screen. Half-fold. | The timeline is in the top pane, at the same place. | [ ] pass [ ] fail |
| T-4 | Then unfold flat. | The same place. The tab strip is back above the timeline. | [ ] pass [ ] fail |
| T-5 | In a session on the open screen, select the helper's tab. Half-fold. | The helper's thread shows in the top pane, and its tab is selected in the bottom pane. | [ ] pass [ ] fail |
| T-6 | Half-fold with the keyboard up in the composer, then unfold. | Nothing you typed is lost, in both moves. Question: does the keyboard stay up and the composer keep focus? The code keeps the panes in place in the composition so a focused field keeps its focus, but nothing says the keyboard survives a fold. Note what you see. | [ ] pass [ ] fail |
| T-7 | Type in the composer while open, then half-fold. | The draft is still there, in the bottom pane. | [ ] pass [ ] fail |
| T-8 | While the agent is streaming a reply, fold from open to half-open, then close the phone, then open it. | The reply carries on. After you open the phone, the timeline has everything that arrived, once, in order. There is no repeated text. | [ ] pass [ ] fail |
| T-9 | With an approval pending, half-fold, then unfold. | The approval is shown once in each state, never twice. It is the same request. | [ ] pass [ ] fail |
| T-10 | Start answering an approval: tap Approve with the approval lock on and leave the fingerprint prompt open. Fold or unfold the phone. | The prompt does not break the app. Pass or cancel it. Question: does the prompt stay up through the fold, or does it close? Note what happens. Either way no answer is sent unless you pass it. | [ ] pass [ ] fail |
| T-11 | In Terminal with the lock off, half-fold and unfold. | Terminal stays on screen. The pane reconnects if it dropped, and shows the pane's real screen. | [ ] pass [ ] fail |
| T-12 | In Terminal with the lock on, close the phone, then open it. | Chat shows, not Terminal, because closing leaves Terminal and ends the unlock. Tapping Terminal asks for your fingerprint again. | [ ] pass [ ] fail |
| T-13 | In Terminal, scroll back in history, then half-fold. | Question: does the history view stay up, and does it fit above the hinge? Back to live must still work. Note what you see. | [ ] pass [ ] fail |
| T-14 | In Terminal, send the app to the background (Home) and come back. | With the lock on: Chat, and the fingerprint is asked again for Terminal. With the lock off: Terminal returns. | [ ] pass [ ] fail |
| T-15 | In Terminal, half-fold, open the keyboard, then unfold. | The pane keeps showing the pane's real screen. Text typed is in the pane. No garbled lines. | [ ] pass [ ] fail |
| T-16 | Open from the cover screen (closed), with a session open on the main screen. Close the phone. | The session shows on the cover screen in its compact layout, or the cover screen shows what One UI chooses (see C-1). Opening the phone again returns to the same session. The app is not stacked twice: pressing Back once goes back one screen in the app, not to a second copy of the app. | [ ] pass [ ] fail |
| T-17 | Fold and unfold ten times quickly, in a session and then in Terminal. | The app does not crash and does not show its first screen. The hinge band never shows when the phone is flat. In Terminal, your server ends a terminal after more than 60 size changes in 10 seconds (see [setup.md](../setup.md#terminal)). If Terminal shows that it ended after a burst of folds, tap Reconnect: that is expected, and the pane returns. | [ ] pass [ ] fail |
| T-18 | Turn the phone from portrait to landscape while open, in the list and in a session. | The layout fills the new shape and keeps its place. Question: the code does not say whether landscape has its own layout. Note what you see. | [ ] pass [ ] fail |
| T-19 | In Settings, with the approval lock on, add a new fingerprint to the phone in Android settings (or skip this row on a phone you cannot change). Return and try an approval. | Nothing is sent. The notice "The approval lock turned off because your phone's fingerprints or face changed" shows over the list until you dismiss it, in every fold state. | [ ] pass [ ] fail |

## 6. Notifications and their actions

Use S-7, then make the agent need you while the phone is in each state. Pushes arrive through ntfy and then Rafiq, so allow a few seconds.

On the lock screen, a Rafiq notification shows only "An agent needs you", never a session name or command text. Approve and Reply need the phone unlocked first. Deny answers at once.

| ID | Do | You should see | Result |
|---|---|---|---|
| N-1 | With the phone open and locked, get an approval request. | A notification on the lock screen that says only "An agent needs you". No session name, no command text. | [ ] pass [ ] fail |
| N-2 | Tap Deny on that notification, still locked. | The notification becomes the outcome "Sent", then goes away. The session shows the approval answered. Question: does One UI ask you to unlock for Deny? The code does not require it. Note what happens. | [ ] pass [ ] fail |
| N-3 | Get another approval. Tap Approve on the lock screen. | The phone asks you to unlock first. Nothing is approved until you do. | [ ] pass [ ] fail |
| N-4 | Unlock when asked. | The Approve screen opens, titled with the session ("In ..."), with "The full request", never shortened to its first line, and the options. It does not show over the lock screen. | [ ] pass [ ] fail |
| N-5 | Tap an option. With the approval lock on, pass the fingerprint prompt "Answer the approval". | The screen closes and the notification goes away. The session shows the answer. | [ ] pass [ ] fail |
| N-6 | Get an approval, answer it in the app, then look at the notification. | It is gone. If it is still there, tapping Deny turns it into "Already answered", and tapping Approve shows "Already answered. Nothing was sent." | [ ] pass [ ] fail |
| N-7 | Let a turn finish while the phone is locked. | A notification titled "<session> finished" in private form on the lock screen, with a Reply action. | [ ] pass [ ] fail |
| N-8 | Tap Reply, unlock when asked, type a message, send. | The message reaches the agent. The notification shows "Sent" and goes away. | [ ] pass [ ] fail |
| N-9 | Tap the body of a notification. | Rafiq opens on that session. The finished-turn and error notifications for it clear. Approvals stay until answered. | [ ] pass [ ] fail |
| N-10 | Close the phone and get an approval and a finished turn. Look at the cover screen. | Question: does the cover screen show the notifications, and can you tap Deny, Approve or Reply there? The code posts ordinary notifications and sets no cover-screen behaviour. Note what you see and what each action does. | [ ] pass [ ] fail |
| N-11 | From the cover screen, tap a notification's body. | Question: does Rafiq open on the cover screen on that session? Note what you see. | [ ] pass [ ] fail |
| N-12 | With the phone half-open and unlocked, get an approval. | A heads-up or shade notification with the same actions. Tapping Approve opens the Approve screen (see H-18). | [ ] pass [ ] fail |
| N-13 | Answer a notification's Deny while the server is out of reach (turn off Tailscale on the phone first). | The notification says "Your server could not be reached. Open Rafiq to try again." Turn Tailscale on again. | [ ] pass [ ] fail |

## 7. Cover-screen widget (issue 18)

The widget shows one card per session, those that need you first, with up to 6 cards and a "more sessions in Rafiq" line for the rest. A card has the session's name, its status, its last line, and either the oldest approval waiting on you, with Deny and Approve, or two quick replies and a mic. The mic and quick replies show only when no approval waits and the agent is not working.

While the phone is locked, or its screen is off, the widget shows only "An agent needs you", when a session waits on you, or "Unlock to see your sessions". Deny is the only button that works without unlocking. Every other button asks you to unlock first.

Before you start, have three sessions on your server: one working, one done, and one waiting on you with an approval that has a deny option. A multi-line command, such as two `echo` lines, makes the best approval.

| ID | Do | You should see | Result |
|---|---|---|---|
| W-1 | With the phone closed, open Settings, then Cover screen, then Widgets, and turn on Rafiq. Swipe on the cover screen to reach it. | Rafiq is in the list, and the widget fills the cover screen. Question: is Rafiq listed at all on this phone and One UI version, and does the widget fill the screen or sit in a smaller frame? Note the model and One UI version. | [ ] pass [ ] fail |
| W-2 | Unlock the cover screen and look at the cards. | The session waiting on you comes first, then the working one, then the done one. Each card shows the session's name, its status word, such as Working or Done, and its last line. The waiting card shows the command's first line and, for a multi-line command, "2 lines. Approve shows all of them." The done card shows "Yes, go ahead", "Run the tests" and a mic. The working card shows neither replies nor a mic. | [ ] pass [ ] fail |
| W-3 | On the waiting card, tap Approve. | The phone asks you to unlock if it is locked, then the Approve screen opens with the whole command. Nothing is answered yet. Tap an option: with the approval lock on in Settings, a fingerprint check comes first. The answer reaches your server, and the card loses its approval within a few seconds of the Approve screen closing. Question: does the Approve screen open on the cover screen, or does the phone ask you to unfold? | [ ] pass [ ] fail |
| W-4 | On the done card, tap "Yes, go ahead". When the agent has finished that turn, tap "Run the tests" on the same card. | Each time the message reaches the agent, and the card shows "Sent" for about a minute. No screen opens. While the agent works, the card offers no quick replies. If the phone locked before your tap, it asks you to unlock first. | [ ] pass [ ] fail |
| W-5 | With the widget showing cards, unfold the phone within a minute, then close it again. | Unfolding opens the top card's session, when the conditions in section 8 hold. After you close the phone again, the widget shows the cards with any change made while it was open, within a few seconds. | [ ] pass [ ] fail |
| W-6 | Fold the phone so only the cover screen is on, unlock it from the cover screen, and look at the widget. | The cards show. If the widget still says "Unlock to see your sessions" or "An agent needs you", the phone reports its screen as off while only the cover screen is on, and the widget will never show cards there. | [ ] pass [ ] fail |
| W-7 | Raise a new approval. On its card, tap Deny. | Nothing asks you to unlock and no screen opens. The card shows "Sent", and the approval goes from the card within a few seconds. Your server logs a deny. Answer another approval at the desk first, then tap Deny on its card before the widget catches up: the card says "Already answered". | [ ] pass [ ] fail |
| W-8 | On the done card, tap the mic. Tap the mic on the screen that opens, say a short sentence, and tap Send. Repeat, but tap Cancel. | A screen "Reply to" and the session's name opens, after an unlock if the phone was locked. The first time, Android asks for the microphone. Your words appear, and nothing is sent until you tap Send. After Send the screen closes, the card shows "Sent", and the message reaches the agent. Cancel sends nothing. A phone without on-device speech says so and shows no mic. Question: does this screen open on the cover screen, and does dictation work there? | [ ] pass [ ] fail |
| W-9 | Unfold the phone. Long-press the home screen, open Widgets, and add Rafiq. | The widget is offered and shows the same cards as on the cover screen. Question: does One UI offer it on the home screen as well as the cover screen? | [ ] pass [ ] fail |
| W-10 | With an approval waiting, lock the phone and wake the cover screen without unlocking. Then unlock, let the cards show, and press the side key to turn the screen off and on again. | The locked widget shows only "An agent needs you". With nothing waiting, it shows "Unlock to see your sessions". No session name, line or command shows in either case, not even for a moment after the screen comes back on. Question: does the cover screen show third-party widgets while locked at all? | [ ] pass [ ] fail |
| W-11 | On the locked widget, tap the text. | The phone asks you to unlock. After you unlock, the widget shows the cards and stays on the cover screen. No app opens. Question: does the unlock prompt show on the cover screen? | [ ] pass [ ] fail |
| W-12 | Tap a card's name or last line. | After an unlock if needed, Rafiq opens on that session. Question: does it open on the cover screen or ask you to unfold? | [ ] pass [ ] fail |
| W-13 | In Rafiq's Settings, unpair. Go to the home screen, look at the widget, then tap it. | The widget says "Open Rafiq to pair with your server", with no cards. Tapping it opens Rafiq on the pairing screen, after an unlock if needed. Pair again afterwards. | [ ] pass [ ] fail |
| W-14 | With the widget showing cards, make your server stop listing one of the sessions. Then open Rafiq and go back to the home screen, so the widget fetches again. | The removed session's card goes from the widget after that fetch, even though the app still had it cached. Question: note how you made your server stop listing it. | [ ] pass [ ] fail |
| W-15 | With no sessions on your server, unlock and look at the widget. | "No sessions yet. Start one in Rafiq." | [ ] pass [ ] fail |
| W-16 | With the cards showing and Rafiq in the background, run `adb shell am kill ai.tatawur.rafiq`, then lock the phone and wake the cover screen at once. Wake it again a minute later. | The first time, stale cards may still show. This is the known limit in SECURITY.md. A minute later the widget shows only the locked text. | [ ] pass [ ] fail |

## 8. Unfold continuity (issue 20)

Unfolding opens the session the cover screen showed you, at its latest event. It needs all of these:

- Rafiq was the app on the main screen when you closed the phone, so it is the app you come back to.
- The cover screen showed the card while the phone was closed, unlocked, at most 2.5 minutes before you unfold. While the phone is closed and the cover screen shows cards, Rafiq notes the time at most once a minute, so an unfold up to about a minute after you last looked always counts.
- You were on the session list, or on that same session. Settings, a new session, hook setup and any session with unsent text stay as they were. Another session stays too, unless you acted on the card (Deny, Approve, a reply or voice) in the last 2.5 minutes, since you closed the phone. Then Back returns to it.

Nothing is ever answered for you. An approval on the card shows in the session, and waits for your tap.

| ID | Do | You should see | Result |
|---|---|---|---|
| U-1 | Open Rafiq on the session list. Close the phone, unlock the cover screen, and look at the widget's top card. Within a minute, unfold and unlock. Repeat with the same top card as last time you closed the phone, and once more after looking at the cover screen for 3 minutes before you unfold. | Rafiq opens on the top card's session, at its latest event. Back returns to the session list. | [ ] pass [ ] fail |
| U-2 | Open a session and scroll up. Close the phone. Send a prompt to that session from your server, so new events arrive while it is closed. Look at its card on the cover screen, then unfold within a minute. | The same session, scrolled to the latest event, after the new ones. "Jump to latest" is gone. | [ ] pass [ ] fail |
| U-3 | Open another session and type a few words without sending. Close the phone, tap Deny or a quick reply on a card, then unfold. | The session with your draft, unchanged. No session opens over it. Repeat with Settings open: Settings stays. | [ ] pass [ ] fail |
| U-4 | Start from the session list. Close the phone with an approval waiting, and look at its card without answering. Unfold within a minute. | Rafiq opens on that session with the approval visible, once: pinned above the composer, or on its card in the timeline. Nothing is answered until you tap an option. | [ ] pass [ ] fail |
| U-5 | Look at a card on the cover screen, then leave the phone closed for 4 minutes with the screen off. Unfold and unlock. | Rafiq stays where you left it. No session opens. | [ ] pass [ ] fail |
| U-6 | Question: on this phone, is the main screen off while the cover screen is in use? Rafiq records the cover screen only then (`adb shell dumpsys display`, look for the default display's state while closed). If U-1 fails, note what you see here. | Note what you see. | [ ] pass [ ] fail |
| U-7 | Open a session in Terminal (Terminal lock off). Close the phone, look at that session's card, and unfold within a minute. If Terminal shows, switch to Chat, scroll up, then switch to Terminal and back to Chat. | No error. Chat keeps the place you scrolled to each time. It never jumps to the latest event by itself later. | [ ] pass [ ] fail |
| U-8 | Open session A and leave it with no draft. Close the phone, tap Deny or a quick reply on session B's card, and unfold within a minute. Tap Back. | Session B opens. Back returns to session A, then to the session list. | [ ] pass [ ] fail |

## Sign-off

| Item | Value |
|---|---|
| Rows failed, with an issue for each | |
| Rows answered as a question, with what you saw | |
| Ready to release? | [ ] yes [ ] no |
