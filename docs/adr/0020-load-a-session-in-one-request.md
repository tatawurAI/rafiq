# 0020. Load a session in one request

## Status

Accepted, 2026-12-18, by the maintainer. Amends [ADR 0005](0005-reconnect-by-sequence-replay.md) for the first load of a session when you open it. Reconnects still replay over the socket, as ADR 0005 decides. Amended by [ADR 0022](0022-open-a-session-quickly.md), which keeps the folded chat between opens and shows the spinner only after a moment, and by [ADR 0023](0023-keep-only-the-current-conversation.md), which reads the cache in pages and keeps only the current conversation in the fold.

## Context

ADR 0005 has the app open `WS /events` with the last `seq` it has cached, and the bridge replays every later event and then streams live. That one path also served the first load when you open a session. The socket sends one event per frame, and the app folded and drew each one. A session you had not opened for a while arrived as a long run of messages, working lines and progress states streaming in, with the timeline scrolling after each. The chat looked busy while it was only catching up, and the working lines it showed on the way were history, not what the agent is doing now.

The app cannot tell the end of a socket replay from a pause in live events: the socket has no marker between the two.

## Decision

- The bridge serves `GET /sessions/{id}/events?after=<seq>`. It answers one `SessionBacklog` body: the session's stored events after `seq`, oldest first, the `last_seq` they reach, and `more`. It takes the device token and the same session checks as `WS /events`: an unknown session, or one you may not see, is 404.
- One answer holds at most 20,000 events or 8 MiB of event JSON in UTF-8, whichever comes first. A longer history says `more: true`, and the app asks again after `last_seq`. A session of a long day fits in one answer.
- The answer is gzip-compressed when the client accepts it. Event JSON repeats its field names on every event and shrinks several times over, and OkHttp asks for gzip and unpacks it without being told. Only this route is compressed. Events carry tool output, so compressing them next to text an agent wrote is open in principle to a BREACH-style attack, which guesses at a secret from how well a body compresses. Here the route needs a device token and is reached only over your tailnet, so an attacker would have to watch compressed sizes inside WireGuard and also be able to put text into the session. We judge that risk low and accept it.
- When you open a session, the app shows a loading state, loads the history after its cached `seq`, caches and folds each answer, keeping only the state after it, and draws the chat once. Only then does it open `WS /events` after the new `last_seq`. From there events apply as they arrive, and a reconnect replays over the socket as before, with no loading state.
- When the bridge cannot be reached, or the link is refused, the app shows the chat it has cached, with the connection banner.
- The view keeps the chat it drew for as long as it lives. Coming back from the background loads the session again, but the chat stays on screen and does not go back to the loading state.
- A bridge from before this route answers 404. The app then lets the socket replay as before, and draws once when the socket has been open and quiet for a second and a half, or when the link goes down. This fallback is best effort: a slow link can pause longer than that mid-replay, and the rest of the history then arrives live, one event at a time.

## Consequences

- Opening a session costs one request in the usual case and draws the chat once, at its current state.
- The app caches a history in one write, not one per event.
- A new route and a new body type, both additive. An older app never calls the route, and a newer app works with an older bridge through the fallback.
- The bridge holds one answer in memory while it sends it, bounded by the caps above.
- The fallback's quiet period is a guess about how a replay looks. It goes once every bridge in use has the route.

## Alternatives considered

**Hold the socket replay until it reaches a target `seq`**, taken from the session list's summary. It keeps one path, but the app still decodes and folds every event one frame at a time, the target can be stale, and it needs a quiet-period fallback and a progress count for long replays anyway.

**A marker event at the end of a socket replay.** It would tell the app when the replay is over, but it is a new kind of frame on a stream that is otherwise only stored events, and the app would still receive the history one frame at a time.
