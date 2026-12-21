# 0022. Open a current session at once

## Status

Proposed, 2026-12-21. Amends [ADR 0020](0020-load-a-session-in-one-request.md) for a session whose cache is already current.

## Context

ADR 0020 has every open of a session show a loading state, load the history after the cached `seq` in one request, and draw the chat once. That fixed the chat streaming in, but every open still waited, even for a session you left a minute ago. Before the request went out, the app also read the session's whole cached history and folded it again, and it did that on the screen's thread, so on a long session the loading state itself stalled.

The app already knows more than it used. The session list polls `GET /sessions/summaries` every few seconds while it is on screen, and each summary carries the session's `last_seq`. The maintainer has ruled out showing a chat known to be behind and letting it catch up on screen, because the chat then jumps.

## Decision

- **Fold once.** The app keeps the folded chat of each recently used session in memory, with the `seq` it reached. Opening a session starts from that fold and folds only the cached events after it. The folds live as long as the app's process, so a new build, with a reducer that may fold differently, always starts with a full fold of the cache. Pairing again forgets them with the cache.
- **Off the screen's thread.** Reading the cache, decoding answers and folding run on a background dispatcher, so the loading state stays responsive.
- **Open at once when current.** When the fold reaches the session's `last_seq` in a recent `GET /sessions/summaries` answer, from the list's poll or a pull to refresh, the view draws the chat in its first frame, with no loading state and no request, and opens `WS /events` after that `seq`. An answer counts as recent for three poll intervals. A list from an earlier run of the app, or an older answer, says nothing about what is current, and the session loads as ADR 0020 decides.
- **Load in the background.** After each list poll, the app takes the five most recently updated sessions. For each one whose `last_seq` is ahead of its fold, it loads the missing history with `GET /sessions/{id}/events`, caches it and folds it, one session at a time. It does this only while the app is on screen and paired, and never for a session whose view is open, which loads its own history. A failure changes nothing on screen, and the next poll tries again. A view that opens while its session loads in the background waits for that load and starts from what it brought.
- **Behind still means loading.** A session that is not current when you open it shows the loading state, now with a spinner, loads in one request and draws once, as ADR 0020 decides. The app never draws a chat it knows is behind.

## Consequences

- Opening a session you just looked at, or one of the five most recently updated, usually shows the chat at once.
- The app makes more requests while the list is on screen: one per changed session among the five, after a poll that saw the change. Each asks only for the events after the cached `seq`, so it is small after the first.
- The phone holds up to eight folded chats in memory. A long session's fold can take a few megabytes.
- After the app restarts, the first open of each session folds its whole cache once, as before.
- A session can move on between the poll and the open. Its newer events then arrive over the socket and apply one at a time, as live events do. With a recent poll, that is a few events at most.

## Alternatives considered

**Persist the folded chat.** It would make the first open after a restart fast too, but it needs a serialised form of the whole screen state, a version to throw it away when the reducer changes, and a file per session. Folding in memory, off the screen's thread, kept that first open short enough.

**Show the cached chat at once and let it catch up.** Rejected by the maintainer: a chat that is behind and then jumps reads as broken.
