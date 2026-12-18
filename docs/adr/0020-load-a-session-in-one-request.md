# 0020. Load a session in one request

## Status

Proposed, 2026-12-18. Amends [ADR 0005](0005-reconnect-by-sequence-replay.md) for the first load of a session when you open it. Reconnects still replay over the socket, as ADR 0005 decides.

## Context

ADR 0005 has the app open `WS /events` with the last `seq` it has cached, and the bridge replays every later event and then streams live. That one path also served the first load when you open a session. The socket sends one event per frame, and the app folded and drew each one. A session you had not opened for a while arrived as a long run of messages, working lines and progress states streaming in, with the timeline scrolling after each. The chat looked busy while it was only catching up, and the working lines it showed on the way were history, not what the agent is doing now.

The app cannot tell the end of a socket replay from a pause in live events: the socket has no marker between the two.

## Decision

- The bridge serves `GET /sessions/{id}/events?after=<seq>`. It answers one `SessionBacklog` body: the session's stored events after `seq`, oldest first, the `last_seq` they reach, and `more`. It takes the device token and the same session checks as `WS /events`: an unknown session, or one you may not see, is 404.
- One answer holds at most 20,000 events or 8 MiB of event JSON, whichever comes first. A longer history says `more: true`, and the app asks again after `last_seq`. A session of a long day fits in one answer.
- The answer is gzip-compressed when the client accepts it. Event JSON repeats its field names on every event and shrinks several times over, and OkHttp asks for gzip and unpacks it without being told. Only this route is compressed. Events carry no secrets (see [STYLE.md](../../STYLE.md#wire-protocol)), so compressing them next to text an agent wrote leaks nothing worth guessing at.
- When you open a session, the app shows a loading state, loads the history after its cached `seq`, caches it, folds it, and draws the chat once. Only then does it open `WS /events` after the new `last_seq`. From there events apply as they arrive, and a reconnect replays over the socket as before, with no loading state.
- When the bridge cannot be reached, or the link is refused, the app shows the chat it has cached, with the connection banner.
- A bridge from before this route answers 404. The app then lets the socket replay as before, but still draws once: when the socket has been open and quiet for half a second, or when the link goes down.

## Consequences

- Opening a session costs one request in the usual case and draws the chat once, at its current state.
- The app caches a history in one write, not one per event.
- A new route and a new body type, both additive. An older app never calls the route, and a newer app works with an older bridge through the fallback.
- The bridge holds one answer in memory while it sends it, bounded by the caps above.
- The fallback's half second of quiet is a guess about how a replay looks. It goes once every bridge in use has the route.

## Alternatives considered

**Hold the socket replay until it reaches a target `seq`**, taken from the session list's summary. It keeps one path, but the app still decodes and folds every event one frame at a time, the target can be stale, and it needs a quiet-period fallback and a progress count for long replays anyway.

**A marker event at the end of a socket replay.** It would tell the app when the replay is over, but it is a new kind of frame on a stream that is otherwise only stored events, and the app would still receive the history one frame at a time.
