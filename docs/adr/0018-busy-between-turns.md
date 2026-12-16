# 0018. Busy between turns

## Status

Accepted, 2026-12-16, by the maintainer. Amends guard 8 of [ADR 0013](0013-agents-in-tmux.md), the send guard, which said the agent's status must be `idle` before the bridge types. It also amends how ADR 0013 reads the status, and its statement that pane activity is not used for progress. It supersedes nothing else in ADR 0013.

## Context

ADR 0013 lets the bridge type a prompt from your phone only when `claude agents --json` reports the agent as `idle`, both before the paste and right before Enter. A prompt sent while the agent is `busy` waits in the bridge until the turn ends. An Esc at the desk sends no `Stop`, so the reader ends that turn when the status goes `idle`.

Claude Code reports `busy` for as long as a background command, a monitor or a background subagent runs. That holds after the turn has ended with `Stop` and the input box waits for you. The footer then shows the work, for example `1 shell`. So:

- A prompt from your phone waited in the bridge until the background work ended or the prompt expired after 10 minutes. When the work ended, its notification often started a new turn at once, so the prompt never went out.
- Chat showed "Working" between turns, because the reader took `busy` with no turn open as a turn that started without a hook.
- An Esc at the desk while background work ran left the turn open, because the status never went `idle`.

At the desk, you can type while background work runs, and Claude Code takes the prompt as usual.

The hooks mark every turn. Each starts with `UserPromptSubmit`, including the turns that background notifications start, and ends with `Stop`. They miss a turn that started while the bridge was down. Claude Code's screen shows a running turn in two ways: a spinner line above the input box, such as `· Ruminating… (7s · ↓ 715 tokens)`, and `esc to interrupt` in the footer below the box.

## Decision

While the status is `busy`, the reader looks at Claude Code's screen to tell a running turn from background work. It reads the screen as one of three answers:

- **Running**: a spinner line in the few lines above the input box (a glyph, a word ending in `…`, then ` (` and a duration), or `esc to interrupt` anywhere in the footer below the box.
- **Idle**: the input box is drawn with its prompt mark, a footer is drawn below it, and neither sign is there.
- **Unclear**: anything else, such as a half-drawn screen or a dialog. An unclear screen changes nothing.

Three rules use it:

1. **Typing.** `busy` with no turn open by the hooks and an idle screen counts as ready, at both checks: the one before the paste and the one right before Enter. A running or unclear screen holds the prompt in the bridge, as a running turn does. `busy` with a turn open by the hooks holds it until that turn ends. Every other check stays: no approval or dialog open, the input box empty before the paste, the agent still in the pane and the box holding the paste right before Enter. If a turn opens while the paste settles, Enter is not pressed.
2. **A turn the hooks missed.** `busy` with no turn open, no hook for 2 seconds and a running screen starts the turn. `busy` alone never starts one, so background work shows as your turn.
3. **An Esc during background work.** `busy` with a turn open, no hook for 2 seconds and no phone approval open ends the turn as stopped once two status polls in a row read an idle screen. One poll could catch a frame drawn halfway.

**The new use of pane text.** The reader reads the same capture the send guard takes, the visible pane, and looks only at the input box, the lines just above it and the footer below it. For rules 2 and 3 it reads a pane at most once per status poll, and only while one of them could apply: the status is `busy`, the last hook is older than 2 seconds, and either no turn is open or a turn is open with no phone approval. It reads only while the session is on the allow-list, like the device-code read of [ADR 0015](0015-sign-in-relay-and-live-previews.md), and both share one read when both apply. The text is matched in memory and dropped. Only the answer leaves the match. The text is never logged, stored or sent. Output that keeps changing is still not read as progress.

## Consequences

- A prompt from your phone goes out while background work runs, as it would from the desk. Chat shows your turn, not "Working", while only background work runs. An Esc at the desk during background work ends the turn in Chat.
- A turn the hooks missed shows as working and holds prompts back, as before.
- The screen signs are Claude Code's own drawing and can change in a release. The match is strict, so most changes make the screen unclear or running: prompts wait and turns stay open, as before this decision. A release that keeps the box and footer but drops both signs would read as idle. Then the hooks still hold prompts during a turn they opened, and the check before Enter still guards typing.
- A line of output in the spinner's shape just above the box reads as a running turn, which is the safe side.
