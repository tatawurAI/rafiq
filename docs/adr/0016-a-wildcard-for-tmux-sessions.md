# 0016. A wildcard for tmux sessions

## Status

Proposed, 2026-12-12. Amends guard 3 of [ADR 0013](0013-agents-in-tmux.md), "a session allow-list, by name only", which said there is no `*`. It supersedes nothing else in ADR 0013.

## Context

ADR 0013 lets your phone see a tmux session only when you name it exactly in `RAFIQ_TMUX_SESSIONS`. Plain shells need a second entry in `RAFIQ_TERMINAL_SHELLS`. The aim was to keep a lost phone or a leaked token away from sessions you never meant to share, including sessions you start later.

On a real phone test this was friction for the main use: one person, their own server, many tmux sessions that come and go. Every new session meant an edit to `bridge.conf` and a restart. SSH terminal apps on phones reach every shell on the server once you are in, and people accept that trade for their own machines.

Rafiq already grants a shell. ADR 0013 says so: Terminal is a remote shell, and a Chat message that starts with `!` runs a shell command. The real wall is the tailnet, the per-device token with revocation, and the optional biometric check at the door of Terminal. An exact list narrows which shells are reachable. It does not change what a holder of a valid token can do inside one.

## Decision

`RAFIQ_TMUX_SESSIONS=*` lists every tmux session whose name is made of letters, digits, `.`, `_` and `-`, including sessions started after the bridge. `RAFIQ_TERMINAL_SHELLS=*` lets every listed session open in Terminal, with or without an agent in it.

- The wildcard is the whole value, alone. `*` mixed with names, or inside a name, fails the start and names the variable.
- It is opt-in. Unset still lists nothing, and the switches `RAFIQ_TMUX` and `RAFIQ_TERMINAL` are unchanged.
- A session name outside the safe characters is never shown under the wildcard, so no such name reaches a tmux command.
- The bridge's own `rafiq-view-` sessions are never shown.
- Every other guard of ADR 0013 stays: loopback bind, the socket and rate limits, the send guard, fail-closed hooks and the biometric check.

## Consequences

- A phone with a valid token reaches every tmux session on the server when the wildcard is on. Revoking the device is the way to cut it off, as before.
- Sessions you start later appear without a restart, on the next poll.
- Exact names keep working, and remain the advice for a shared or sensitive server.

## Alternatives considered

**Keep exact names only.** Safest by default, but the friction pushed people toward listing everything by hand, which gives the same reach with more steps.

**Patterns such as `weather-*`.** More to validate and explain, for a gain few need. A later ADR can add them.
