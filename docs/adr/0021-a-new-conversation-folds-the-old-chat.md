# 0021. A new conversation folds the old chat

## Status

Proposed, 2026-12-21. Amends the note in [ADR 0013](0013-agents-in-tmux.md) that the bridge "keys chat history by session, never by pane alone": a tmux session's chat keeps every conversation its panes ran, and marks where each new one starts. Amended by [ADR 0023](0023-keep-only-the-current-conversation.md): the app lets an earlier conversation's items go and reads them back from its cache when you open the row.

## Context

A tmux session's chat is one event log. In a pane, Claude Code can end one conversation and start another without the tmux session changing: `/clear`, a fresh `claude` after the last one exited, or `--resume`. The bridge saw the change of the agent's session id and settled the old subagents, but it wrote the new conversation into the same log with nothing in between. The phone kept showing the old conversation above the new one as if they were one, with tabs for subagents that had already ended.

## Decision

- The protocol gains one payload kind, `conversation_started`, with `thread_id` and `reason` (`clear`, `startup`, `resume`, `other`, and `unknown` for a value this build does not know). It is additive. An older app shows it as an event it cannot show.
- The bridge appends it on the pane's own thread (the main thread or `pane-N`) when the pane moves from one Claude Code session id to a different one. Before it, the old turn ends: held step cards and unfinished replies go out, and the old subagents settle. Backfill from the new record comes after it.
- The bridge sends a marker only when the thread already has chat: a message or a step, from this run or in the log. A first start in a new pane sends none, so an older app sees the line only when there is something to fold.
- A pane first heard of mid-conversation gets no marker. After a bridge restart the bridge does not know a pane's last id, so there only a `SessionStart` hook with the source `startup`, `clear` or `resume` marks a new conversation, since one begins at that moment. A compaction continues the same conversation and never marks one.
- Hooks run side by side, so the old session's `SessionEnd` can arrive after the new session's `SessionStart`. A `SessionEnd` never binds the pane, and an id the pane has left never takes it back, except through a `SessionStart`, which is a resume of it.
- When the main pane's Claude Code exits and another pane takes over the main thread, the main thread marks a new conversation too, since it now shows another pane's conversation.
- The reason is the hook's `source` when a start hook brings the change. When the scan sees a new process first, or another hook does, the bridge does not know how the conversation began, and the reason is `other`. The app's row does not depend on the reason.
- The app folds, it does not delete. Everything the thread shows from before its latest marker becomes one "Earlier conversation (N messages)" row at the top of its chat. A card you can still act on stays out of the fold, because it is about the session: a port that still listens, a preview still open, a sign-in still waiting, and a step whose approval still waits. The subagent threads of that thread, and theirs in turn, that existed before the marker get no tab. One of them that works again later gets its tab back. Tapping the row shows the earlier items under it and lets the old subagent tabs back into the tab row. That choice is view state and lasts for the visit. A later marker folds it again.
- Folding happens when the view is built from the reduced state, so [ADR 0020](0020-load-a-session-in-one-request.md) still holds: the chat is drawn once, already folded.

## Consequences

- After `/clear` the phone shows a clear chat, as the desk does, and the earlier conversation is one tap away.
- Nothing is lost from the event log or the phone's cache.
- An older app shows one "event this version cannot show" line where a new conversation starts on a thread that had chat.
- Checking the log for chat reads the session's stored events once per new conversation, and only when this run has not seen chat on the thread.
- After a resume, the bridge backfills the tail of the resumed record below the marker. When that record repeats what the thread showed before, the same messages can appear in the fold and below it. The copy below is the resumed conversation's own context, so this is accepted.
- The bridge does not persist each pane's last agent session id. After a restart, a new conversation that the scan sees before its start hook gets no marker. That race is narrow, because the hook fires as the agent starts.

## Alternatives considered

**Delete or hide the old conversation for good.** Simple on screen, but it throws away history you may need, such as a command the agent ran before you cleared.

**A new Rafiq session per conversation.** It matches the agent's own model, but the tmux session, its Terminal view, its previews and its place in your session list would split across rows, and the session id would stop being `tmux-<name>`.
