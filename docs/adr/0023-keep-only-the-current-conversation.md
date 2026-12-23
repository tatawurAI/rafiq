# 0023. Keep only the current conversation

## Status

Proposed, 2026-12-23. Amends [ADR 0020](0020-load-a-session-in-one-request.md), [ADR 0021](0021-a-new-conversation-folds-the-old-chat.md) and [ADR 0022](0022-open-a-session-quickly.md) where they have the app's fold hold, or read, a session's whole history.

## Context

A tmux session can run for a week, with many Claude Code conversations in one pane. On the emulator, with the usual 192 MB app heap, rc.4 opened a seeded session of 21 conversations like this: 20,000 events in 2.9 s, 40,000 in 13 s, 70,000 in 66 s, and 80,000 or more not at all. The app ran out of memory while it read the cached history. The heap once a chat was open was only 22 to 57 MB, so the crash came from what the open held on the way.

Four things added up:

1. Opening a session with no kept fold read the session's whole cache in one query. The rows, the decoded events and the fold were all in memory at once.
2. The fold kept every conversation's items, though ADR 0021 shows only the current one and folds the rest behind one row.
3. Each event copied its thread's timeline, and a step or message update searched it from the start. A fold of 100,000 events allocated 8.5 GB on the JVM, and the garbage collector ran flat out.
4. A fold over the 32 MiB budget of ADR 0022 was not kept, so a long session folded its whole cache again at every open.

## Decision

- **Memory follows the current conversation.** The reducer still sees every event, so the session's live state carries across a new conversation: threads, open approvals, ports, previews, sign-ins and the session itself. When a thread's `conversation_started` arrives, the items of that thread and of its earlier subagents are let go of. The cards you can still act on stay, as ADR 0021 already keeps them out of the fold: a listening port, an open preview, a waiting sign-in and a step whose approval waits. In their place the state keeps a small record per thread: how many items and messages went, the oldest `seq`, and the `seq` of each conversation start.
- **The row reads the cache.** "Earlier conversation (N messages)" counts from that record. Tapping it reads the earlier items back from the cache, newest first, until they hold 16 MiB by the estimate of ADR 0022. Each conversation is folded on its own, from the threads the session knows now, a page at a time, and its oldest items are let go of as soon as they pass the budget, so even one earlier conversation that ran for days is read within it. The estimate counts text and a measured cost per item, not the lists around them, so the read holds a little more than the budget. When older items do not fit, a line under the row says how many of the oldest messages are not shown. The read starts from a `seq`, so a later "load older" page can start where one stops. The view holds what it read while the row is open, and lets it go when the row folds or when a newer conversation starts, which also stops a read still on its way. A card that was live when its conversation ended, and is still in the state, shows as it is now. A sign-in that has ended since is left out. An item that two conversations hold, or that the state holds too, shows once, as its newest copy has it. The subagent tabs of the earlier conversation show again, with their items from the same read.
- **The cache is read in pages.** The app reads cached events 1,000 at a time and folds each page before it reads the next, when it opens a session and when it reads an earlier conversation. Checking the one cached event that a load starts from reads one row. The store keeps its unbounded reads for tests.
- **An event costs the same however long the chat is.** A timeline is a persistent list with an index from each item's type and key to its place, from `kotlinx.collections.immutable`, the version the bridge already has through the ACP SDK. Adding or replacing an item shares the rest of the list. An event that changes nothing leaves the state as it was, so the activity check compares timelines by reference. A new conversation is no thread's activity, though it lets their items go, and an approval or a closed preview copies only the timelines it changes. On the JVM a fold of the 100,000 events now takes about 0.5 s and allocates about 650 MB, whether the session holds one conversation or 21.
- **The budget stays.** A fold now holds one conversation, so the 32 MiB budget of ADR 0022 keeps a long session's fold, and a reopen folds only what is new. The estimate is unchanged.
- **The bridge is unchanged.** A first load still brings the whole history page by page into the cache (ADR 0020), and the app folds each page as it comes. Starting a first load at the latest conversation start, on your server, would make it shorter, and is left for later.

## Consequences

- On the emulator, with the cache in place, the seeded sessions of 20,000 to 100,000 events all open without a crash. The 100,000-event session draws in about 5 s after a cold start and at once on a reopen, with 13 MB of live heap. The heap stayed under 27 MB during that cold open.
- Opening the earlier conversation of the 100,000-event session took about 2 s, showed its newest 884 of 8,458 messages, and took the live heap to 28 MB while open.
- A long session costs about one conversation of memory. A single conversation that runs for days still grows with its length, though each event costs the same.
- Opening an earlier conversation costs one read of the cache each time, and a very long run of earlier conversations is shown only in part on your phone. Terminal and your server still have all of it.
- An event that updates an item of an earlier conversation after the new one started, which the bridge avoids by settling the old turn first, adds that item to the current conversation.
- A subagent of an earlier conversation that works again gets its tab back with only its new items, until you open the earlier conversation.
- The app gains one dependency, `kotlinx-collections-immutable`, Apache-2.0.

## Alternatives considered

**Keep every item and only read in pages.** It removes the peak of reading the cache, but the fold of a week-long session still grows without bound, stays over the budget, and refolds at every open.

**Window the current conversation too, keeping only its latest items.** It would bound a single endless conversation as well, but the chat would need to page while you scroll, and the screen's state, tests and fold rules all assume one whole conversation. A conversation that long is rare with `/clear`, so it is left for when it shows up.

**Persist the fold.** ADR 0022 rejected it for its cost, and it would still need the fold to be small to be quick to read.
