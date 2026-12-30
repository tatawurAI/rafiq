# 0025. Show the cached chat after a deadline

## Status

Proposed, 2026-12-30. Amends [ADR 0022](0022-open-a-session-quickly.md): a chat is no longer always held back until your server confirms it. After a short deadline the cached chat shows, marked as catching up, with every action that could act on something stale turned off.

## Context

ADR 0022 has the app ask your server what is new each time you open a session, and draw the chat only once the answer confirms it is current. The maintainer had ruled out drawing a chat that may be behind, because it then jumps.

That rule has a cost when the confirm is slow. The app gives a request up to 10 s to connect and 20 s in all. When the phone wakes with a network that is "available" but a tailnet route that is not up yet, or your server answers slowly, the confirm hangs until those limits end it. The socket then needs its own connect timeout before the app gives up and shows the cache. Until then you see a spinner, even though the app has the whole chat in memory. In a test of the screen with the real repository and a confirm that never answers, the cached chat drew after 21.5 s.

Showing a chat that is a few seconds behind costs less than showing nothing for twenty. What made a stale chat risky was acting on it: answering an approval that was already answered at the desk, opening a sign-in that already ended, or opening a port that closed. Those can wait until the chat is current.

The maintainer has ruled to reverse ADR 0022 on this point, within those limits.

## Decision

- **A deadline of 1.5 s.** When your server has not confirmed the chat 1.5 s after the open started, the app shows the cached chat. The request carries on.
  - On a quick link the confirm answers in about 70 ms (ADR 0022).
  - A cold mobile link, over a relayed tailnet path with a fresh TLS handshake, needs about three round trips of about 300 ms each. 1.5 s leaves room for that, so a normal slow link still shows the chat once, current.
  - A longer deadline only keeps you on a spinner. A shorter one would mark normal slow links as behind and turn actions off and on again.
- **Marked as catching up.** While it waits for the answer, the chat says it is catching up with your server and that approvals, sign-ins and previews wait until then.
- **No acting on a stale chat.** Until the chat has caught up:
  - Approval buttons are off.
  - A sign-in card does not open its browser.
  - Open on a port card, the Previews sheet and a preview card do nothing.
  - A tapped `localhost` link opens no preview, since it goes through the same path as a port card.
  - The composer still works. A prompt goes to the agent's current state on your server, whatever the chat shows.
- **One move when the answer comes.** The answer is folded as before. The chat then moves once, in place, to where your server is, and the actions come back. Events that arrive between the early draw and the answer are folded too, not shown one by one, so the chat never streams in. Nothing is shown twice or lost: the early draw is the cached fold, and the answer continues from it by `seq`.
- **Only a chat the phone has.** A session with nothing cached shows the loading state until the answer, as before.
- **Not after the background.** Back in the foreground, the app asks again for what is new, with the chat on screen, and holds what comes next for at most 1.5 s. Past that, the socket brings the rest as it comes, as a reconnect always has (ADR 0005). The chat is not marked as catching up then: it is the chat the app had kept current until it went to the background, and every event the socket brings moves it on.
- **Out of reach, as before.** When your server cannot be reached, or the bridge has no such route, the app does as ADR 0020 decides: the cached chat and the connection banner. That chat is not marked as catching up. Actions then fail as offline, as they always have.

## Consequences

- An open with a slow or hanging confirm draws the cached chat after 1.5 s instead of after the request and socket time out. In the test of the screen with the real repository, that is 1.5 s instead of 21.5 s.
- A chat that shows early moves once more when the answer comes. If the agent wrote a lot meanwhile, that move can be large. It happens once, not per event.
- For up to the length of the confirm, the chat on screen may be behind your server, and you cannot answer an approval from it. An approval that is still open shows, with its buttons off, so you can see it waits.
- The session's state carries one more flag, `catchingUp`, from the repository to the screen. The wire protocol does not change.

## Alternatives considered

**Keep waiting, with a shorter call timeout.** It would shorten the wait without showing a stale chat, but a timeout short enough to feel quick would fail real requests on a slow link, and those would then wait for the socket instead.

**Show the cached chat at once, marked as catching up.** It saves the 1.5 s, but almost every open on a working link would then show the chat twice and flicker its actions. The deadline shows one chat in the usual case.

**Trust a recent list poll.** ADR 0022 rejected this: events can arrive between the poll and the open.
