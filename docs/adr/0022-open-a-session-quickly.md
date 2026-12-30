# 0022. Open a session quickly

## Status

Proposed, 2026-12-21. Amends [ADR 0020](0020-load-a-session-in-one-request.md): the request at open starts from a kept fold, and the loading state shows no spinner at first. Amended by [ADR 0023](0023-keep-only-the-current-conversation.md): a fold reads the cache in pages and holds only the current conversation, so a long session fits the budget. Amended on 2026-12-30: a kept fold is also kept in the cache, so it outlives the app's process. See "Amendment: a fold that outlives the process" below.

## Context

ADR 0020 has every open of a session show a loading state, load the history after the cached `seq` in one request, and draw the chat once. That fixed the chat streaming in, but an open still felt slow. Before the request went out, the app read the session's whole cached history and folded it again, on the screen's thread. On a session of 6,402 events, the decode and fold took about 500 ms on the screen's thread and skipped 36 frames. The request then had to bring everything since you last opened the session.

The maintainer has ruled out drawing a chat that may be behind and letting it catch up on screen, because the chat then jumps. A recent list poll does not prove a chat is current: the agent can write events in the seconds between the poll and the open.

## Decision

- **Confirm at every open.** A chat is drawn only after a request made at open confirms it is current. On open the app always sends `GET /sessions/{id}/events?after=<seq>` for the events after its kept fold, folds the answer, and draws once. When the chat is current the answer is a single event, so the request is the only cost.
- **One event early.** Every load, the view's and the background's, asks from one `seq` before what the app has, and that event must match the cached one. If it does not, or your server has no events for the session at all, your server's log is not the one the app cached, as after its data was reset. The app then drops the session's cache and fold. The view loads the history again from the start; a background load stops there and leaves it to the view.
- **No spinner at first.** The loading state shows at once, before the app reads its cache, and names the session from the kept fold or the session list. It is blank for its first 150 ms and shows a spinner after that, even while the cache is still being read. A confirm that answers in time shows no spinner at all.
- **Fold once.** The app keeps the folded chat of recently used sessions in memory, with the `seq` it reached, and folds only the cached events after it at the next open. If the cache holds less than the fold, the fold is thrown away and the cache folded again from the start. The fold is kept when a load ends and when the view closes, not after every event: keeping a fold estimates its size, which walks the whole chat. The folds live as long as the app's process, so a new build, with a reducer that may fold differently, starts with a full fold. Folds belong to one server: pairing with another server, or unpairing, forgets them, and a load that finishes after that cannot bring one back. A new token for the same server keeps them.
- **A size budget.** The kept folds are capped at eight sessions and about 32 MiB, by an estimate of their text and items, and the least recently used fold goes first. A fold bigger than the whole budget is not kept: its next open folds the cache again. On the emulator, the fold of the 6,402-event session (2,000 timeline items, 3.7 MB of event JSON) held 6.6 MiB of heap.
- **Off the screen's thread.** Reading the cache, decoding answers and folding run on a background dispatcher.
- **Top up in the background.** While the session list is on screen and no session's view is open, after each list answer no older than one poll interval, the app takes the five most recently updated sessions. Each one the app has cached before, whose `last_seq` is ahead of the app's history, loads the events after it, one session at a time, on one thread. A session the app has never cached is not loaded in the background: its first load is the view's, when you open it. A session with a kept fold is compared with it in memory, so one with nothing new costs no query, and its fold takes the new events. A session with no kept fold is only cached, not folded: folding a whole history you may never open would hold it in memory. A failure, including an error from the cache such as a full disk, changes nothing on screen and goes to the app's log. A session that failed waits before it is tried again, twice as long after each failure, up to ten minutes. A 404 `session_not_found` is such a failure, since it can mean only that the session is out of sight for now, and it never stops the other sessions. Only a 404 that says the route itself is missing counts against the route: when two sessions answer that and none has loaded, the bridge predates the route, and nothing is tried again until the pairing changes. A view that opens stops the background round in progress, so its own request has the link and the cache to itself. A view that opens during a background load of its own session stops that load and makes its own request.
- **A cache that fails.** When the cache cannot be read or written while a session opens, the app drops that session's cached history and fold, logs it, and carries on as after a load that ended short: the chat it has in memory, then the socket. The next open loads the history again. An event that keeps failing to apply on the socket, three times in a row, is logged once and then tried less often instead of being replayed at once: at the longest backoff when the cache cannot store it, since a full disk or a busy database can pass, and once a minute when anything else fails, such as the reducer. Until the next try the banner shows the link as offline, with the chat as far as it got.
- **Out of reach.** When your server cannot be reached, or the bridge has no such route, the app does as ADR 0020 decides: the cached chat and the banner, or the socket's replay.

## Amendment: a fold that outlives the process

Android ends the app's process when it is in the background for a while, and the first open of each session after that folded its whole cache again. With ADR 0023 a kept fold holds one conversation, so it is small enough to write and read back quickly. This replaces "the folds live as long as the app's process" in the decision above, and the alternative "Persist the folded chat" below.

- **What is kept.** Each fold that is kept in memory is also written to the cache, with the `seq` it reached and the cached event at that `seq`. It holds what the kept fold holds: the current conversation and what the session needs to resume (ADR 0023). A fold too big to keep in memory is not written either.
- **When.** A write runs off the screen's thread, 3 seconds after a fold is kept, and at most once every 30 seconds for one session. It is never made per event. The fold is kept when a load ends and when the view closes, as above.
- **Atomic, and never ahead.** A snapshot is written in one transaction, only once the event it reached is cached. It is stored in parts of 512 KiB, since Android cannot read a bigger row.
- **Bounded.** The cache keeps the snapshots of eight sessions, about 32 MiB in all, compressed. The ones written longest ago go first.
- **Used only when it matches.** The first open with no kept fold reads the session's snapshot. It is used only when its format is this build's, it decodes, and the event at its `seq` is still cached as it was. Otherwise it is dropped and the cache folded from the start, as before. So a snapshot from another build, with a reducer that may fold differently, is never used. Neither is one ahead of a cache that was dropped, nor one from a log your server has since reset.
- **Dropped with the cache.** Dropping a session's cache, and unpairing or pairing with another server, drop its snapshot in the same transaction. A write on its way when the cache is dropped does not land.

On the JVM, for a 50,000-event session of 21 conversations, the first open after a restart took 6 to 28 ms from the snapshot, against 210 to 390 ms to fold the whole cache. Its snapshot came to 1.3 MiB with tool output of random letters, which compresses worse than real output.

## Consequences

- Every open makes one request. With a current cache, on the emulator over a loopback link, the open took 67 to 75 ms from the tap's handling to the first frame of the chat, with no spinner. Over a slow link the open waits one round trip, and the spinner shows only after 150 ms.
- After the app restarts, the first open of each session folds only the events after its snapshot. A session with no snapshot that can be used folds its whole cache once, off the screen's thread: about 460 ms for the 6,402-event session, with no skipped frames.
- The app makes more requests while the list is on screen: one per changed session among the five that it has cached, after an answer that saw the change. Each asks only for the events after what the app has, so it is small.
- The first open of a session the app has never cached loads its whole history then, as ADR 0020 decides.
- The phone holds up to about 32 MiB of folded chats.

## Alternatives considered

**Draw the kept chat at once when a recent list poll says it is current.** It saved the one request, but events that arrive after the poll would make the first frame behind, and then the chat jumps. Rejected by the maintainer.

**Persist the folded chat.** It would make the first open after a restart fast too, but it needs a serialised form of the whole screen state, a version to throw it away when the reducer changes, and a file per session. Folding in memory, off the screen's thread, kept that first open short enough.

**Fold in the background every session it loads.** The next open would skip the fold, but the app would hold the whole history of sessions you may never open. It caches them instead, and the first open folds them off the screen's thread.

**Download in the background the whole history of sessions never opened.** The first open of a new session would be quick, but the app would spend the link, the cache and the battery on long histories you may never open, and a download in progress competed with the session you did open.
