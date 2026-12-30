# 0025. Show the cached chat after a deadline

## Status

Proposed, 2026-12-30. Amends [ADR 0022](0022-open-a-session-quickly.md): a chat is no longer always held back until your server confirms it. After a short deadline the cached chat shows, marked as catching up, with every action that could act on something stale turned off.

## Context

ADR 0022 has the app ask your server what is new each time you open a session, and draw the chat only once the answer confirms it is current. The maintainer had ruled out drawing a chat that may be behind, because it then jumps.

That rule has a cost when the confirm is slow. The app gives a request up to 10 s to connect and 20 s in all. When the phone wakes with a network that is "available" but a tailnet route that is not up yet, or your server answers slowly, the confirm hangs until those limits end it. The socket then needs its own connect timeout before the app gives up and shows the cache. Until then you see a spinner, even though the app has the whole chat in memory. `OpenCachedSessionTest` drives the screen's view model with the real repository on the test clock. There, a confirm that hangs until the 20 s call limit drew the cached chat at 21.5 s: the call limit, then 1.5 s of a quiet socket.

Showing a chat that is a few seconds behind costs less than showing nothing for twenty. What made a stale chat risky was acting on it: answering an approval that was already answered at the desk, opening a sign-in that already ended, or opening a port that closed. Those can wait until the chat is current.

The maintainer has ruled to reverse ADR 0022 on this point, within those limits.

## Decision

- **A deadline of 1.5 s.** When your server has not confirmed the chat 1.5 s after the open started, the app shows the cached chat. The request carries on.
  - On a quick link the confirm answers in about 70 ms (ADR 0022).
  - A cold mobile link, over a relayed tailnet path with a fresh TLS handshake, needs about three round trips of about 300 ms each. 1.5 s leaves room for that, so a normal slow link still shows the chat once, current.
  - A longer deadline only keeps you on a spinner. A shorter one would mark normal slow links as behind and turn actions off and on again.
- **Marked as catching up.** While it waits for the answer, the chat says it is catching up with your server and that approvals, sign-ins and previews wait until then.
- **No acting on a stale chat.** Until the chat has caught up, meaning your server confirmed it, or the socket reached the head of the log or went quiet, every way from the session screen to an action on your server is either off or deliberately left on. The buttons are off, and the view model refuses the action as well, so a path that skips a button still sends nothing.
  - Off: approval answers, and a question set's Send and Skip. Picking answers still works.
  - Off: Open on a port card and in the Previews sheet, and Close in the dialog that offers to close a preview for a new one.
  - Off: Go in the Previews sheet, its button and the keyboard's Go key, whatever the address names.
  - Off: opening a sign-in or a preview from its card. The card shows, but does not open its browser.
  - Refused with a note: a tapped sign-in link or `localhost` link. The link's prompt says the phone is still catching up and nothing was sent. Copy still works.
  - On: a tapped link to a public page. It opens in your phone's browser and asks nothing of your server.
  - On: the composer, its images and its quick replies. A prompt goes to the agent's current state on your server, whatever the chat shows, and waiting for the chat would only delay it.
  - On: Stop and Cancel. Stopping an agent is safe whatever state it is in, and it is the one action you need most when the chat may be behind.
  - On: the permission mode. It sets how the agent asks from here on, not an answer to anything on screen.
  - On: reads, such as the earlier conversation, the hook check and the terminal's history.
- **Out of scope.** Approvals answered from the session list, from a notification or from the cover screen do not go through this screen's chat, so this decision does not cover them. They show what your server sent with them.
- **Live once drawn.** After the early draw, what arrives shows as it comes, still marked as catching up: the answer, and the socket's events if the answer ends short. So a busy agent never freezes the chat. When your server confirms the chat, the mark clears and the actions come back. Nothing is shown twice or lost: the early draw is the cached fold, and everything after it continues from it by `seq`.
- **Caught up at the head, not after a time.** When the answer ends short, the socket brings the rest. The mark clears when an event arrives stamped within 2 s of now, which means it came live and the replay is over, or when the socket goes quiet for 1.5 s, as before. A long, old replay keeps the mark until it reaches the head. A busy agent's events are live, so its mark clears at its first one. Your phone's clock is compared with your server's stamps; both are usually set from the network, well within 2 s.
- **A cap for a clock that is off.** If your phone's clock is more than 2 s off from your server's, no event looks live. A busy agent would then keep the socket from ever going quiet, and the mark would never clear. So a hold on a socket that keeps talking also ends 30 s after its first frame. That is the only case it is for: a replay that runs longer than 30 s on a phone with a wrong clock unlocks before it ends.
- **Only a chat the phone had at open.** A session with nothing cached shows the loading state until the answer, as before. A first page of a slow, paged answer is not drawn as catching up, since it would look complete. A cache that background loads filled only in part is drawn as it is, marked, showing what it has.
- **Not after the background.** Back in the foreground, the app asks again for what is new, with the chat on screen, and holds what comes next for at most 1.5 s. Past that, the socket brings the rest as it comes, as a reconnect always has (ADR 0005). The chat is not marked as catching up then: it is the chat the app had kept current until it went to the background, and every event the socket brings moves it on. A chat still marked as catching up when you left gets the same 1.5 s on return, and its mark clears then.
- **Out of reach, as before.** When your server cannot be reached, or the bridge has no such route, the app does as ADR 0020 decides: the cached chat and the connection banner. That chat is not marked as catching up. Actions then fail as offline, as they always have.

## Consequences

- An open with a slow or hanging confirm draws the cached chat after 1.5 s instead of after the request and socket time out. In `OpenCachedSessionTest`, that is 1.5 s instead of 21.5 s.
- A chat that shows early moves again when the answer comes. If the agent wrote a lot meanwhile, that move can be large.
- For up to the length of the confirm, the chat on screen may be behind your server, and you cannot answer an approval from it. An approval that is still open shows, with its buttons off, so you can see it waits.
- The session's state carries one more flag, `catchingUp`, from the repository to the screen. The wire protocol does not change.

## Alternatives considered

**Keep waiting, with a shorter call timeout.** It would shorten the wait without showing a stale chat, but a timeout short enough to feel quick would fail real requests on a slow link, and those would then wait for the socket instead.

**Show the cached chat at once, marked as catching up.** It saves the 1.5 s, but almost every open on a working link would then show the chat twice and flicker its actions. The deadline shows one chat in the usual case.

**Trust a recent list poll.** ADR 0022 rejected this: events can arrive between the poll and the open.
