# 0017. Open what a session shows

## Status

Accepted, 2026-12-13. Proposed 2026-12-12. Builds on [ADR 0015](0015-sign-in-relay-and-live-previews.md) and [ADR 0016](0016-a-wildcard-for-tmux-sessions.md). It amends three parts of ADR 0015: previews take a slot when you open them, not when a port appears; the redirect relay is offered for tmux sessions; and a sign-in can start from a link you tap. Every rule of ADR 0015 that is not named here stays as written.

## Context

The aim is simple to say. When something in a session on your server needs you, you can open it on your phone and finish it there. That covers two cases:

- **Something is running.** A dev server, a dashboard, a docs site, any web page a session serves on a local port.
- **Something wants you to act in a browser.** A sign-in to AWS, Google Cloud, GitHub or Claude itself, where a tool prints a URL and waits for the browser to come back to `localhost`.

What ADR 0015 built gets part of the way:

| A session... | Today |
|---|---|
| Serves a web page on a port | It becomes a preview, but slots are given out as ports appear. Any listener can take one, whether or not it is a web page. With `RAFIQ_TMUX_SESSIONS=*`, every tmux session competes for two slots, and the page you want may find none free. |
| Runs a device-code sign-in | A card shows, but in a tmux session only while Claude Code runs the command and only with the hooks installed. |
| Runs a sign-in that redirects to `localhost` | Relayed for sessions the bridge started. Not offered for tmux sessions. Many current tools use this flow by default: the AWS CLI since 2.22, `gcloud auth login`, `gh auth login --web`, and `claude /login`. |
| Prints a URL in a plain shell, or in output you ran yourself | Nothing. The bridge reads pane text only during an agent's tool step. |

The phone test of rc.3 showed the first row in practice. Claude Code's own listener and two unrelated ports took both slots across several sessions, and the dev server that was wanted had none.

Two facts shape the decision:

1. A paired phone can already type into these sessions. Chat and Terminal are shells (ADR 0013). So letting the phone open a page or finish a sign-in for a session gives it no new power over that session. What must not happen is a page or a link reaching beyond the session: another session's port, the bridge, the phone's own network, or a host on your tailnet.
2. The person is present and chooses. A tap on a link or an "Open" button is a stronger signal than the bridge guessing from a listener or from pane text, and it removes most of the guessing.

## Decision

Three changes, all behind the same device token, allow-list and slot rules as before.

### 1. Previews open on demand

The bridge keeps detecting eligible ports per session exactly as ADR 0015 says, with the agent's own listener excluded. A detected port no longer takes a slot. Instead:

- The session gets a list of its open ports, each with the port, the label and whether it has a preview open. The list changes as ports come and go, with the same two-poll rule.
- The app shows the list in the session view, and a compact card in the timeline when a new port appears ("node on port 5173 is open"). Neither takes a slot.
- Tapping "Open" asks the bridge for a preview of that port. The bridge checks the port is still eligible for that session, claims a free slot, and answers with the preview, after which `/previews/{id}/open` works as today.
- When no slot is free, the bridge answers with the previews that hold them. The app offers to close the one used least recently, and opens the new one only if you agree. It never closes a preview without asking.
- A preview ends as before: its port goes away, its session ends, the bridge stops, or you close it. Closing the preview browser does not end it right away. It ends after 15 minutes with no request through it, which frees the slot. "Used least recently" means the same thing: the preview whose last request through it is oldest.

On-demand is the only mode, for ACP and tmux sessions alike. An ACP session's ports take slots that a tmux session may need, and one behaviour needs no setting. The new-port card keeps it to one tap.

Only a session's own processes count, as in ADR 0015. A web page served by a process outside the session's tree is not offered. That includes a container started from the session, which the container runtime serves, and a process that detaches itself from the session.

### 2. Links in Terminal and Chat can be tapped

The app finds URLs in what it already shows: the Terminal screen and history, and Chat text. Nothing new is read from your server for this. A tapped link is handled by kind:

- `https` to a public host: your phone's own browser. Nothing is relayed, so the page gets no more than any link you open on your phone. If the URL is a sign-in whose `redirect_uri` points at `localhost`, see part 3. A device-code URL opens the device-code card (part 3).
- `http://localhost:PORT`, `http://127.0.0.1:PORT` or `http://[::1]:PORT`: the bridge is asked for a preview of that port for this session (part 1). If the port is not eligible for the session, the app says so and opens nothing.
- Anything else (other schemes, private hosts, `*.ts.net`, IP literals other than loopback): not opened. The app may offer to copy it.

### 3. Sign-ins that redirect to localhost work in tmux sessions

When the URL from part 2 has a `redirect_uri` that is loopback with a port, the app first asks the bridge to open a redirect flow for the session with that URL. `AuthFlows.openRedirect` applies rules 1 to 7 of ADR 0015 unchanged. In particular the callback port must be eligible for this session and listening now. The browser then opens and the callback is caught and relayed exactly as for ACP sessions.

The phone supplies the URL here, where in ADR 0015 an adapter did. That changes nothing the rules depend on: the bridge still validates the URL, still requires the callback port to belong to the session's own processes, and still sends at most one GET to that port. A device that could call this route can already type the same command into the session.

The bridge never reads pane text for this. Device-code detection in tmux keeps its bounded use from ADR 0015, and gains one more source: a device-code URL you tap in Terminal opens with its code shown, through the same card.

## Contract for implementers

### `:protocol` (additive only, every type has `@SerialName`)

- `SessionPortsChanged`: the session's open ports, each with `port`, `label` and `preview_id` (null when none). Sent on change, and replayed like other events.
- `PreviewAvailable` is unchanged. It is sent when a preview opens, by either path.

### `:bridge`

- `POST /sessions/{id}/ports/{port}/preview`: claims a slot for an eligible port. Answers the preview, or 409 with the previews that hold the slots.
- `POST /previews/{id}/close`: ends a preview now.
- `POST /sessions/{id}/sign-in` with `{"url": ...}`: `AuthFlows.openRedirect` for that session. Rate limited with the callback route.
- `rafiq-bridge setup` proposes four slots, not two, when four ports are free. An existing install keeps its slots until you rerun setup. The upgrade notes say so. Nothing migrates on its own.

### `:client`

- One pure function classifies a tapped URL into public page, sign-in with a loopback redirect, loopback port, or refused. It reuses `SignInNavigationPolicy`'s host rules and is unit tested over sample URLs. Every place the app opens a link from session content goes through it.

### `:android`

- The ports list in the session view and the new-port card.
- Link detection in Terminal and Chat, with a long-press to copy.
- The "close a preview to free a slot" prompt.

## Attacks the implementation must withstand

1. A page in a preview links to `http://localhost:<another session's port>`. The bridge refuses: the port is not eligible for that session.
2. Pane output prints a link to `http://localhost:8740` (the bridge) or to a slot's local port. Refused: Rafiq's own ports are never eligible.
3. A link to a host on your tailnet or LAN. Not opened, by the host rules of `SignInNavigationPolicy`.
4. A sign-in URL whose `redirect_uri` port belongs to another session, or to nothing. `AuthFlows` refuses it, and no card or browser opens.
5. A flood of "Open" taps or sign-in posts from one device. The existing per-device rate limits apply to the new routes.
6. A preview left open in a pocket. It ends after 15 minutes idle and frees its slot.

## Alternatives considered

**Keep automatic previews and add slots.** More slots only delay the race, and each slot is one more `tailscale serve` port to set up.

**Probe ports for HTTP before offering them.** ADR 0015 rejected sending any byte to a detected port, because a probe can spoil a one-shot sign-in listener. That still holds.

**Read pane text for every URL a session prints.** It would find links without a tap, but it widens the bounded use of pane text that ADR 0015 allowed, for every allowed session, all the time. The tap gives the same result with nothing read.

## Consequences

- With the `*` wildcard, previews stop competing: nothing takes a slot until you ask for it.
- Sign-ins that need a browser work from any tmux session, including plain shells, with no agent and no hooks.
- ACP sessions lose the preview that opened by itself. You tap Open on the card instead.
- A web page served from a container or a detached process is not offered. Run it in the session's shell to open it.
- Links in Terminal become useful on a phone, where selecting text to copy it is slow.
- The bridge gains three routes and one event, and the app a ports list, link handling and one prompt.
