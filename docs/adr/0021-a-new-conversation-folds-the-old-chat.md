# 0021. A new conversation folds the old chat

## Status

Proposed, 2026-12-21. Amends the note in [ADR 0013](0013-agents-in-tmux.md) that the bridge "keys chat history by session, never by pane alone": a tmux session's chat keeps every conversation its panes ran, and marks where each new one starts.

## Context

A tmux session's chat is one event log. In a pane, Claude Code can end one conversation and start another without the tmux session changing: `/clear`, a fresh `claude` after the last one exited, or `--resume`. The bridge saw the change of the agent's session id and settled the old subagents, but it wrote the new conversation into the same log with nothing in between. The phone kept showing the old conversation above the new one as if they were one, with tabs for subagents that had already ended.

## Decision

- The protocol gains one payload kind, `conversation_started`, with `thread_id` and `reason` (`clear`, `startup`, `resume`, `other`, and `unknown` for a value this build does not know). It is additive. An older app shows it as an event it cannot show.
- The bridge appends it on the pane's own thread (the main thread or `pane-N`) when the pane moves from one Claude Code session id to a different one. The old subagents settle first, and backfill from the new record comes after it.
- A pane first heard of mid-conversation gets no marker. After a bridge restart the bridge does not know a pane's last id, so there only a `SessionStart` hook with the source `startup`, `clear` or `resume` marks a new conversation, since one begins at that moment. A compaction continues the same conversation and never marks one.
- The app folds, it does not delete. Everything the thread shows from before its latest marker becomes one "Earlier conversation (N messages)" row at the top of its chat. The subagent threads of that thread, and theirs in turn, that existed before the marker get no tab. Tapping the row shows the earlier items under it and lets the old subagent tabs back into the tab row. That choice is view state and lasts for the visit. A later marker folds it again.
- A marker with nothing before it folds nothing and shows nothing.
- Folding happens when the view is built from the reduced state, so [ADR 0020](0020-load-a-session-in-one-request.md) still holds: the chat is drawn once, already folded.

## Consequences

- After `/clear` the phone shows a clear chat, as the desk does, and the earlier conversation is one tap away.
- Nothing is lost from the event log or the phone's cache.
- A fresh start in a brand new pane also sends a marker, with nothing before it. The app ignores it, and an older app shows one line for it.
- A pane that had no agent running when the bridge restarted, and whose new conversation the bridge first learns of from its scan rather than from a `SessionStart` hook, gets no marker. That race is narrow, because the hook fires as the agent starts.
- The bridge does not persist each pane's last agent session id. Doing so would close the case above at the cost of new state on disk.

## Alternatives considered

**Delete or hide the old conversation for good.** Simple on screen, but it throws away history you may need, such as a command the agent ran before you cleared.

**A new Rafiq session per conversation.** It matches the agent's own model, but the tmux session, its Terminal view, its previews and its place in your session list would split across rows, and the session id would stop being `tmux-<name>`.
