# 0018. Busy between turns

## Status

Proposed, 2026-12-16. Amends guard 8 of [ADR 0013](0013-agents-in-tmux.md), the send guard, which said the agent's status must be `idle` before the bridge types. It also amends how ADR 0013 reads the status between turns. It supersedes nothing else in ADR 0013.

## Context

ADR 0013 lets the bridge type a prompt from your phone only when `claude agents --json` reports the agent as `idle`, both before the paste and right before Enter. A prompt sent while the agent is `busy` waits in the bridge until the turn ends.

Claude Code reports `busy` for as long as a background command, a monitor or a background subagent runs. That holds after the turn has ended with `Stop` and the input box waits for you. The footer then shows the work, for example `1 shell`. So a prompt from your phone waited in the bridge until the background work ended or the prompt expired after 10 minutes. When the work ended, its notification often started a new turn at once, so the status went back to `busy` and the prompt never went out. Chat also showed "Working" between turns, because the reader took `busy` with no turn open as a turn that started without a hook.

At the desk, you can type while background work runs, and Claude Code takes the prompt as usual.

The hooks mark every turn. Each starts with `UserPromptSubmit`, including the turns that background notifications start, and ends with `Stop`.

## Decision

- The send guard counts `busy` as ready when the hooks have no turn open in the pane. It does so at both checks: the one before the paste and the one right before Enter. Every other check stays: no approval or dialog open, the input box empty before the paste, the agent still in the pane and the box holding the paste right before Enter.
- `busy` while the hooks have a turn open still holds the prompt in the bridge until that turn ends.
- If a turn opens while the paste settles, Enter is not pressed. The text stays in the box and the prompt is not delivered.
- `busy` alone never starts a turn. A turn starts with its `UserPromptSubmit`, or with a step of the main agent.

## Consequences

- A prompt from your phone goes out while background work runs, as it would from the desk. Chat shows your turn, not "Working", while only background work runs.
- Known gap: an Esc at the desk ends a turn with no `Stop`, and the reader ends that turn when the status goes `idle`. While background work runs, the status stays `busy`, so the turn stays open until the work ends. Ending it sooner needs another sign, such as reading the screen for a running turn. That is a new use of pane text and needs its own decision.
- A turn that started while the bridge was down, or whose `UserPromptSubmit` the bridge missed, is not open in the reader. Its next step opens it. Until then Chat shows your turn, and a prompt sent then is typed into the running turn. Claude Code holds a prompt typed during a turn and submits it later. The bridge waits 5 seconds for its `UserPromptSubmit`, then shows it as not delivered, and marks it delivered if it lands within a minute.
