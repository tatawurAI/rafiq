# 0015. Sign-in relay and live previews

## Status

Proposed, 2026-12-06. Builds on [ADR 0012](0012-https-through-tailscale-serve.md) and [ADR 0013](0013-agents-in-tmux.md). It supersedes nothing. It settles the two features that ADR 0013 left to this milestone: the sign-in relay and live previews, for ACP sessions and for tmux sessions. It amends one statement of ADR 0013, that pane text is read only to check the input box (see "Device-code detection in tmux sessions").

Amended by [ADR 0019](0019-preview-paths-and-folder-labels.md): a port's label names its folder, and `/__rafiq/enter` redirects to the path the open request asked for.

## Context

Two features in milestone 5 let your phone reach into your server in a new way.

**Sign-in relay.** An agent or a command-line tool on your server sometimes needs you to sign in to a provider. Many tools do it the OAuth way: they start a small web server on `http://localhost:PORT/callback`, print a sign-in URL, and wait. You sign in on a web page, and the provider redirects your browser to `http://localhost:PORT/callback?code=...`. On your phone, `localhost` is the phone, so the redirect goes nowhere. The app must catch that last redirect and hand it to the bridge, and the bridge must deliver it to the waiting tool.

**Live previews.** The agent starts a dev server on your server. You want to see it on your phone.

Both features make the bridge or the phone connect to something that a prompt-injected agent or a hostile web page can influence. So the decision has to say exactly what is allowed, and everything else is refused.

What the code looked like when this ADR was written. The first build has since landed:

- `AuthRequired` and `PreviewAvailable` existed in `:protocol`, and `SessionReducer` turned them into notice lines. Nothing in the bridge produced either one yet.
- Every bridge route except `GET /health`, `GET /dev` and `POST /pair` needed a device token, checked against the device store on every request. The `Host` and `Origin` checks applied to all of them.
- The app had no cleartext exception (ADR 0012). The bridge listened on `127.0.0.1` only, behind `tailscale serve` on port 443.
- The bridge already read the process table (`ps -axo pid=,ppid=,comm=`) and ran tmux commands with a timeout and a clean environment.

Facts about the threat that shape the decision:

- **The agent is not trusted.** It runs as the same user as the bridge and may be prompt-injected. Any sign-in URL or port it produces is untrusted input. It can already run commands on your server, so the relay must give it nothing beyond that, and must never let a third party reach more than the agent could.
- **A web page you open to sign in is not trusted.** It runs in a browser on your phone that also holds the means to call the bridge. The device token must never be reachable from it.
- **A previewed app is not trusted either.** It is code the agent just wrote, running in a browser on your phone.
- **The redirect carries a credential.** The authorization code in the callback URL is single use and useless without the PKCE verifier that stays on your server. It is still a credential, so it is never logged or stored.

## Decision

### Shared parts

Both features need to know "which processes belong to this session" and "which ports do they listen on". One component answers it, so the two features cannot disagree.

**The session process tree.** A session's roots are:

- ACP session: the pid of the agent adapter process the bridge started.
- tmux session: the pane pids of every pane in the tmux session (`tmux list-panes -s -t =<name> -F '#{pane_pid}'`). The session must be on the allow-list of ADR 0013. A tmux session that is not allowed has no previews and no relay.

The tree is every descendant of the roots, from one `ps -axo pid=,ppid=` snapshot, capped at depth 64 and 4096 processes. A process that detaches itself and is re-parented to pid 1 (`setsid`, `nohup` with a double fork, a daemon) leaves the tree and is not seen. Containers are not seen either, because Docker's port forwarder is not a descendant. Both are accepted limits. Every session and every open sign-in share one snapshot of the process table and the listeners, at most about a second old. A check at connect or callback time takes a snapshot of its own that starts after the check began.

**Listening ports.** The bridge lists TCP listeners with the owning pid:

- macOS: `lsof -nP -iTCP -sTCP:LISTEN -F pn`.
- Linux: `ss -H -ltnp`, and if `ss` is missing, `/proc/net/tcp`, `/proc/net/tcp6` and `/proc/<pid>/fd`.

Each listener has a bound address. The bridge keeps only those on `127.0.0.1`, `::1`, `0.0.0.0` or `::`. It reaches a listener at the loopback address that matches (`127.0.0.1` for `127.0.0.1` and `0.0.0.0`, `::1` for `::1` and `::`). A listener bound to another address only is ignored. Commands run with a 3 second timeout, output is read up to 1 MiB, and they get the clean environment of `ProcessRun`. If no tool works, both features turn themselves off with one log line that names the missing tool.

A port is **eligible** when it is at least 1024 and an owning pid is in the session's tree, and it is not one of Rafiq's own: the bridge port, a preview slot port, or any port of the hook channel.

Polling runs every 2 seconds while a session has a live process, and not at all otherwise. Events (kqueue, netlink) are not used, because they do not exist the same way on both systems and 2 seconds is fast enough for a human.

All of this lives in one bridge class, `SessionPorts`, with a fake in tests.

### Sign-in relay

**What the bridge opens.** An `AuthRequired` event of kind `redirect` is emitted only by `AuthFlows`. In this ADR, `AuthFlows.open` stands for its three entry points in the code: `openDeviceCode`, `openRedirect` and `offerRedirect`. Adapters call them with what they detected. It validates and refuses anything that fails these rules, so an adapter cannot skip them:

1. The sign-in `url` is `https`, has a DNS host name (not an IP literal, not `localhost`), no user info, no port other than 443, and is at most 4096 characters.
2. For `redirect`, the URL has a `redirect_uri` query value that is `http`, whose host is exactly `localhost`, `127.0.0.1` or `[::1]`, with an explicit port, no user info and no fragment. Its port becomes the flow's **callback port** and its path becomes the **callback path**.
3. The callback port is eligible for this session (see above) and has a listener right now. If not, no event is emitted and the bridge logs why. The card never offers a sign-in that cannot finish.
4. If the sign-in URL has a `state` query value, the bridge keeps it.
5. The flow gets a random id of at least 128 bits, so ids are unique across the bridge and `POST /auth/{id}/callback` needs no session in the path. The flow records the session. The phone never names the session.
6. Expiry is 10 minutes from now. An adapter may ask for less, never more.
7. One flow, of either kind, is open per session. A new one for the same session closes the old one with outcome `superseded`. At most 4 are open on the bridge, and more are refused. Amended during review: the limit covers device-code and redirect flows together. A flow already being sent is never superseded, so its real outcome is kept, and it does not count toward the limits. A session opens at most 6 flows a minute. A restart closes every flow the log still shows open, with outcome `cancelled`.

The flow is closed, with an `AuthResolved` event, when it completes, expires, is superseded, its session ends, or its callback port stops listening for two polls.

**What the bridge requests.** `POST /auth/{id}/callback` takes `{"url": "<the final redirect>"}` and then does at most one request. All of the following must hold, or the route answers with an error and sends nothing:

1. The flow exists, is open and has not expired.
2. The URL is at most 4096 characters and parses with a strict parser. The scheme is `http`, exactly. The host, compared as a string without case, is `localhost`, `127.0.0.1` or `[::1]`. There is no user info, no fragment, no backslash, no control character, no `%` in the host, no trailing dot. Octal, hex and short forms of IPv4 (`2130706433`, `0x7f.1`, `127.1`) are not hosts, so they fail the string comparison.
3. The port is explicit and equals the flow's callback port.
4. The path equals the flow's callback path, byte for byte.
5. If the flow has a `state`, the query has exactly one `state` and it is equal.
6. The callback port is still eligible and listening, checked now, not only when the flow opened.
7. The flow moves from `open` to `used` in one atomic step before anything is sent. A second or concurrent call finds `used` and gets 409. A failure to connect puts the flow back to `open`, at most 3 times per flow. Once a request has been sent, the flow is spent whatever came back.

Then the request is:

- Method `GET`. A browser redirect is a GET, and nothing else is needed.
- It connects to the loopback address found by `SessionPorts`, as a literal. The bridge never resolves the host name the phone sent. It uses a plain socket or an HTTP client built with no proxy (`ProxySelector.NO_PROXY`), whatever the JVM proxy settings say.
- Headers: `Host` as in the URL, `User-Agent: rafiq-bridge`, `Accept: */*`, `Connection: close`. No `Authorization`, no cookies, no `X-Forwarded-*`, and nothing from the phone's request.
- Redirects are not followed. A `302` from the local tool is a result, not an instruction.
- Connect timeout 3 seconds, whole exchange 10 seconds. The response body is not read beyond the status line and headers, and the connection is closed.

**What goes back to the phone.** `{"delivered": true, "upstream_status": 200}`. The status line only. Never the body, never headers, never the URL. Reason: if the listener is not the tool you think it is, the phone should not become a window into it. The bridge then writes `AuthResolved` with outcome `completed` for a 2xx or 3xx status and `failed` for anything else. The sign-in succeeded for the user only if the agent's own status says so, and the app shows the agent's next message for that.

**Who may call.** Any active device, with its device token, like every other route. There is no biometric prompt and no per-device binding of the flow. Reasons: the call only finishes a flow that exists because a person started a sign-in, a device that holds a token can already prompt the agent and approve its tools, and a biometric check in the middle of an OAuth redirect would sit between two web pages that the phone shows. The audit log records the device, the flow id, the provider, the session, the callback port and the outcome. It never records the URL or any part of its query, and neither does any other log line, exception message or event.

**Rate limit.** 10 calls per device per minute to the callback route. Counted before any other work.

**How the in-app browser works.** It is an Android `WebView` in its own screen, with these settings. They are in the contract because a sloppy WebView is where this feature would leak.

- It loads the `AuthRequired.url` with `loadUrl(url)`, and no extra headers. The device token is held only by the app's own HTTP client. It is never given to the WebView, never set as a cookie or header, and never appended to a URL. The bridge's own origin is blocked inside the WebView (`shouldInterceptRequest` returns an empty 403 for it).
- No `addJavascriptInterface`. No file, content or intent access. `setAllowFileAccess(false)`, `setAllowContentAccess(false)`, no multiple windows, no downloads, no geolocation, camera or microphone grants.
- Navigation is decided by one pure function in `:client`, `SignInNavigationPolicy`, so tests can drive it. It allows `https` to any public host, since sign-in often chains through an identity provider. Amended during review: both browsers block `https` to private network hosts on the phone's network: IP literals, single-label names, and names under `.local`, `.internal`, `.lan`, `.corp`, `.home`, `.intranet`, `.localdomain`, `.private`, `.box`, `.arpa`, `.test`, `.example`, `.invalid`, `.onion` and `.ts.net`, except the preview's own origin in the preview browser. A hostile page could otherwise send blind requests to other services on your tailnet or LAN from your phone. It blocks `http` to any host except the callback, every other scheme (`intent:`, `file:`, `content:`, `market:`, `javascript:` as a navigation), and TLS errors (the page is cancelled, never "proceed").
- **Interception.** A top-level navigation, including a redirect, to a loopback host (`localhost`, `127.0.0.1`, `[::1]`) with the flow's `callback_port` is not loaded. The app takes its URL, posts it to the callback route and shows the result. A navigation to a loopback host on any other port is blocked and does nothing. Sub-resource requests to any loopback address are blocked too, so a sign-in page cannot probe services on your phone.
- **Isolation.** The sign-in page and the preview page share the app's one WebView store, and the app deletes the whole store when a browser opens, when it closes, and at the next start after a kill: cookies, web storage, service workers, cache, form data and saved HTTP logins. Your provider's login session is a credential, and it does not stay on your phone.
- The screen shows the host of the current page, read only, with a lock for `https`. The card says "Sign in to <host>" before the browser opens, and the app shows the provider and host from the bridge, which are not decided by the page.

**Honest limit.** When this ADR was written, SECURITY.md said the relay works "without exposing credentials to the phone or a third party". That is stronger than what is true. In this flow the phone's web view sees your provider login, and the authorization code. The code is single use and is useless without the PKCE verifier that stays on your server, and the login session is deleted on close. The wording has changed since: SECURITY.md now says what the phone holds.

### Live previews

**Decision.** The bridge runs one small reverse proxy per preview, on a loopback port, and `tailscale serve` publishes a fixed pool of HTTPS ports to those proxies. Each proxy is gated by a token the app gets from the bridge. In short, option (d) from the alternatives, with the publishing done once at setup and not on demand.

**Slots.** `RAFIQ_PREVIEW_SLOTS` is a list of `public:local` pairs, for example `8443:18443,10000:18444`. Previews are off unless it is set. `rafiq-bridge setup` offers to set it and prints the matching serve commands, for example `tailscale serve --bg --https=8443 http://127.0.0.1:18443`. The bridge never runs `tailscale` while it is running. That keeps it from needing more rights than it has and from changing a serve setup you wrote yourself. `RAFIQ_PREVIEW_HOST` is the `*.ts.net` name used in preview URLs. It defaults to the only `.ts.net` name in `RAFIQ_ALLOWED_HOSTS`, and the bridge refuses to start with previews on when there is none or there are several and this is unset. `rafiq-bridge setup` writes `RAFIQ_PREVIEW_HOST` along with the slots it proposes, and writes nothing when the bridge would not start with the result. The number of slots is the number of previews that can be open at once.

**Detection.** For each session that has a live process, every poll lists the eligible ports. A port becomes a preview when it has been seen in two polls in a row and a slot is free. The bridge:

1. Takes the first free slot. Every slot's local port is bound on `127.0.0.1` when the bridge starts and held until it stops, so no other program can take it while the slot is idle. An idle slot answers 503 with no body. If a slot cannot be bound, it is skipped and logged, and the bridge still starts. With no slot bound, previews are off and the bridge still starts. The proxy then points the slot at the dev server.
2. Appends `PreviewAvailable` with `id` (random, 128 bits), `url` (`https://<host>:<public port>/`, with no ticket), `label` and `port` (the dev server's port).

The `label` is `<command name> on port <n>`, taken from the process name, printable ASCII only, at most 60. It is untrusted text and the app shows it as plain text. A port that is also the callback port of a sign-in flow that is open or whose redirect is being sent is never a preview, because a login tool's one-shot listener is not a web page. The bridge sends no probe request to a detected port. A probe could hit the one-shot listener of a sign-in tool and spoil the login. A port that does not speak HTTP shows an error page when you open it.

A port claimed by one session is not offered by another.

**Opening.** `POST /previews/{id}/open` (device token) returns `{"url": "https://host:8443/__rafiq/enter?ticket=...", "expires_at_ms": ...}`. The ticket is 128 random bits, valid 60 seconds, usable once, and bound to the preview and the calling device. The bridge keeps only its SHA-256. The app loads that URL in the preview browser. The proxy handles `/__rafiq/enter` itself: it checks the ticket, sets the cookie `__Host-rafiq_pv_<public port>=<256 random bits>` with `Secure; HttpOnly; SameSite=Strict; Path=/`, and answers `303` to `/`. The cookie is a session cookie, and the bridge also expires it after 12 hours, keyed by (preview, device) and stored as a digest. The port is in the cookie name because cookies are shared across ports of one host, and two previews must not overwrite each other.

**What the proxy does with every other request.**

- **Gate.** No valid cookie, or a cookie of a revoked device (checked against the device store on every request, nothing cached): 403 and the request is not forwarded.
- **Host and Origin.** `Host` must be the preview's own `<host>:<public port>` (or `<host>` when the port is 443, which previews never use). Anything else is 421. This stops DNS rebinding. A request with an `Origin` that is not the preview's own origin is 403.
- **Fetch metadata.** `Sec-Fetch-Site` must be present and be `same-origin` or `none`. `same-site` and `cross-site` get 403. Cookies do not isolate ports, so this is what stops preview A's page from using the cookie against preview B, or against the bridge, from the same phone.
- **Tailscale login.** When `RAFIQ_TAILSCALE_LOGIN` is set, the proxy also requires the `Tailscale-User-Login` header to match, under the same loopback-only rule as the bridge.
- **To the dev server.** The proxy connects to the loopback address and the port found by `SessionPorts`, as a literal, with no DNS and no proxy. It sets `Host` to `localhost:<dev port>`, because dev servers refuse unknown hosts, and rewrites an `Origin` that equals the preview's own to `http://localhost:<dev port>`. It removes the `__Host-rafiq_pv_*` cookie, every `Tailscale-*` and `X-Forwarded-*` header, `Forwarded`, and hop-by-hop headers. It forwards upgrades, so hot reload over WebSocket works.
- **Back.** It rewrites a `Location` that points at `localhost` or `127.0.0.1` on the dev port to the preview's public origin, and leaves every other `Location` alone. It drops `Set-Cookie` headers whose name starts with `__Host-rafiq_` and removes a `Domain` attribute from the others. It never follows redirects itself.
- **Re-check.** Before opening a new upstream connection, the proxy checks (at most once a second) that the port is still listening under the session's tree. If not, 502 and the preview ends.
- **Limits.** At most 32 upstream connections per preview, request headers up to 16 KiB, 60 seconds without a response, 5 minutes idle on a WebSocket. Bodies are streamed, not held.

**Lifecycle.** A preview ends, with a `PreviewEnded` event, when its port is not seen in two polls in a row, its session ends, or the bridge stops. The proxy closes its sockets, forgets its tickets and cookies and frees its slot. At start, the bridge appends `PreviewEnded` for every preview the log shows as open, the same way a restart cancels open approvals. After a restart, live ports are found again as new previews with new ids.

**The in-app browser for previews.** Same rules as the sign-in browser, except:

- The only page it may load is the preview's own origin. Any other navigation is blocked. A link to another site opens only after a confirmation that shows the real target, and only for `https`, in the system browser.
- JavaScript is on, because that is what previews are. Third-party cookies are off. Autofill and password saving are off.
- It never receives the device token. The ticket is not the device token and is spent after one use. The bridge's own origin is blocked inside the WebView.

**Previews of previews.** A previewed page that links to another preview slot is a different origin, gets a 403 from the proxy (it has no cookie for it) and is blocked by the browser's own navigation rule. That is intended.

### What is not decided here

- How an ACP adapter detects a sign-in. That is the adapter's business and ends in `AuthFlows.open`. `AuthFlows.open` is the only door, so adding a source does not weaken the rules above. Tmux sessions are decided in the next section.
- `device_code` flows need no relay. The bridge emits `AuthRequired` with a code and a URL that follows rules 1 and 5 to 7 above, and the app opens the URL in the same sign-in browser with no interception.

### Device-code detection in tmux sessions

This section amends [ADR 0013](0013-agents-in-tmux.md), which says the only use of pane text in the reader is the check that the input box is empty. Sign-in detection becomes a second, bounded use.

**Why.** Claude Code's hooks deliver a command's output only after the command finishes, and `claude-agent-acp` also reports output only at completion. A sign-in command that prints a URL and a code and then waits never finishes, so neither source shows the card while you still need it. Only the live pane has the text.

**What is read.** Device-code flows only. The redirect relay is not offered for tmux sessions in this milestone.

- Only for a session on the ADR 0013 allow-list. A session that is not allowed is never captured.
- Only while a shell tool step is open in that session (a `PreToolUse` for a shell tool with no matching `PostToolUse` yet). Output of other steps, and text outside a step, is never read.
- Only the lines below that step's header in the pane, not the whole pane and not the scrollback above the step.
- At most one `capture-pane` per pane per status poll, and the status poll is 1.5 seconds.
- The text is matched in memory. Only the URL and the code leave the matcher. The captured text is never logged, stored, put in an event or sent anywhere else, and no exception message carries it.
- The URL must pass the rules for any `device_code` URL (rules 1 and 5 to 7 of "What the bridge opens"), through `AuthFlows.open`. A code is at most 16 characters and has at least 6 letters or digits. It may contain hyphens. A match without a plausible code is dropped: a known placeholder such as `ABCD-1234`, a code of one repeated symbol such as `XXXX-XXXX`, or one that is too short.
- One card per step. The same URL and code seen again does not emit again.

**Rejected.** No sign-in cards for tmux sessions: you would have to find the code in Terminal, which is the case this feature exists to remove. Reading the agent's session record: it lags every hook by 40 to 350 ms, it has no live output for a step that is still running, and it shows the same text only at the end.

**Limit.** The text is produced by a command the agent ran, so it is untrusted. A prompt-injected agent can print a fake sign-in URL. The URL rules, the host shown on the card before the browser opens, and your own reading are the defence. The card cannot tell a real provider from a convincing fake.

## Contract for implementers

### `:protocol` (additive only, every type has `@SerialName`)

Events:

- `AuthRequired` gains `callback_port: Int? = null`. It is set only for `redirect`. The app intercepts exactly this port on a loopback host, so it never parses the sign-in URL.
- New `auth_resolved`: `id: String`, `outcome: AuthOutcome = UNKNOWN`. `AuthOutcome` values: `completed`, `failed`, `expired`, `superseded`, `cancelled`, `unknown`.
- New `preview_ended`: `id: String`.
- `PreviewAvailable` is unchanged. KDoc gains: `url` has no ticket and must not be opened directly. The app calls the open route.

API bodies, in `protocol/api`:

- `AuthCallbackRequest(url: String)`.
- `AuthCallbackResponse(delivered: Boolean, upstream_status: Int? = null)`. The status line only.
- `PreviewOpenResponse(url: String, expires_at_ms: Long)`.

Routes, all behind the device token and the existing `Host` and `Origin` checks:

| Route | Success | Errors |
|---|---|---|
| `POST /auth/{id}/callback` | 200 `AuthCallbackResponse` | 400 `invalid_body`, 400 `invalid_callback_url`, 403 `callback_target_refused`, 404 `unknown_auth`, 409 `auth_already_used`, 410 `auth_expired`, 413 `payload_too_large` for a body over 8 KiB, 429 `too_many_attempts`, 502 `callback_unreachable` |
| `POST /previews/{id}/open` | 200 `PreviewOpenResponse` | 404 `unknown_preview`, 410 `preview_ended`, 429 `too_many_attempts` |

Error messages never echo the submitted URL. Error codes are constants next to `AuthErrorCodes`.

### `:bridge`

- `net/SessionPorts`: process tree, listening ports, eligibility, polling. A fake for tests.
- `auth/AuthFlows` (the registry and its state machine `open`, `used`, `closed`), `auth/CallbackUrlPolicy` (pure, strict parsing, no I/O), `auth/LoopbackRelay` (the one request), `auth/AuthRoutes`.
- `preview/PreviewWatcher`, `preview/PreviewRegistry`, `preview/PreviewProxy`, `preview/PreviewTickets`, `preview/PreviewRoutes`.
- Settings, read once, a bad value fails the start naming the variable: `RAFIQ_AUTH_RELAY` (default on, `0` leaves out the route), `RAFIQ_PREVIEW_SLOTS`, `RAFIQ_PREVIEW_HOST`.
- Both write audit lines through the existing audit log: device, session, id, port, outcome, never a URL, query, ticket or cookie. A refused ticket swap is audited too, with its reason as the outcome, at most 30 a minute.
- No class that holds a ticket, cookie or callback URL has a `toString` that prints it.

### `:client`

- `SignInNavigationPolicy` and `PreviewNavigationPolicy`, pure functions of (url, flow or preview) that return allow, intercept or block.
- The reducer shows `AuthResolved` and `PreviewEnded` by removing the open state of the card.
- Repository methods `postAuthCallback(id, url)` and `openPreview(id)`.

### `:android`

- `SignInBrowser` and `PreviewBrowser`, sharing one locked-down WebView factory with the settings listed above. No `addJavascriptInterface` anywhere in the app. No change to `usesCleartextTraffic`.
- The sign-in card names the host before the browser opens.

### Tests

Test at the layer where a break shows (STYLE.md). Each attack below has a test.

- `CallbackUrlPolicy`: a table of inputs and results, unit tests.
- Tmux device-code matcher: pure unit tests over sample pane text, with placeholders only.
- `AuthFlows`: the state machine, with concurrent calls on one id.
- `LoopbackRelay`: against a real `ServerSocket` on loopback, including a second socket that must stay untouched.
- `PreviewProxy`: against a fake dev server, with a WebSocket upgrade and a redirect.
- Navigation policies: pure unit tests in `:client`.
- A negative control for each gate: remove the check and see the matching test fail.

## Attacks the implementation must withstand

Each line is an input and the expected outcome. All of them must have a test.

1. Callback URL `http://169.254.169.254/latest/meta-data/` for a flow. 400 `invalid_callback_url`. Nothing is sent.
2. Callback URL `http://localhost:PORT/cb` where `PORT` is a different port from the flow's callback port. 400. Nothing is sent.
3. Callback URL whose host is a DNS name that resolves to loopback (`127.0.0.1.nip.io`, `localtest.me`, `localhost.evil.test`). 400. The bridge never resolves names.
4. Callback URL `http://localhost@evil.test:PORT/cb`, and `http://evil.test@localhost:PORT/cb`. 400, because of user info.
5. IPv4 obfuscations: `http://2130706433:PORT/cb`, `http://0x7f.0.0.1:PORT/cb`, `http://127.1:PORT/cb`, `http://017700000001:PORT/cb`. 400.
6. `https://localhost:PORT/cb`, `ftp://...`, `file:///etc/passwd`, `gopher://...`. 400.
7. Backslash, control characters, a newline or `%0d%0a` in the path or query (header injection into the request line), a host with `%`, a trailing dot (`localhost.`). 400.
8. A fragment (`#...`) or a URL longer than 4096 characters, or a body over 8 KiB. 400 and 413.
9. Path differs from the callback path: `/cb/../admin`, `/CB`, `/cb/`, `//cb`. 400.
10. The query lacks `state`, has two `state` values, or a different one, when the sign-in URL had one. 400.
11. The flow's callback port is the bridge's own port, a slot port or the hook channel port. The flow is refused at `AuthFlows.open`, and a callback to it is 403 even if a flow somehow named it.
12. The callback port is listened on by a process that is not in the session's tree (a database on 5432, another user's service). `open` refuses. A callback after the owner changed is 403 `callback_target_refused`.
13. A callback for a flow of session A sent with a device that is paired but is viewing session B. It is accepted (any device may finish a flow) and delivers to session A's port only, since the session comes from the flow, never from the request.
14. Replay: the same callback sent twice, in sequence and at the same time (20 parallel requests). Exactly one request reaches the listener. The others get 409.
15. A callback after `expires_at_ms`, after the flow was superseded, or after the session ended. 410. Nothing is sent.
16. The local tool answers `302 Location: http://localhost:OTHERPORT/...`, or `Location: http://169.254.169.254/`. The bridge does not follow it. The flow is `used`. The phone gets only the status.
17. The local tool answers with a huge body or never answers. The bridge reads no body, and gives up at 10 seconds with 502.
18. The local tool's body or headers contain secrets. None of it reaches the phone, the event log or any log line.
19. The JVM is started with `http.proxyHost` or `HTTP_PROXY` set. The callback still goes straight to loopback.
20. No device token, a revoked token, a wrong `Host`, a foreign `Origin`. 401 `unauthorized`, 401 `device_revoked`, 421, 403, as for every route.
21. 11 calls from one device in a minute. The 11th gets 429.
22. A sign-in URL from the agent that is `http://...`, an IP literal, `https://localhost/...`, has user info, or has a `redirect_uri` that points at `https://...` or at a non-loopback host. `AuthFlows.open` emits no event.
23. A second flow in the same session. The first closes with `superseded` and then its callback is 410.
24. The WebView is sent to `http://localhost:OTHERPORT` or to `http://127.0.0.1:CALLBACKPORT` as a sub-resource or an `<img>`. Blocked, and nothing is posted. Only a top-level navigation on the callback port is intercepted.
25. The sign-in page navigates to `intent://...`, `market://...`, `file://...` or a page with a bad certificate. Blocked. The TLS error is not offered a "continue".
26. A page tries to reach the bridge's origin from inside either WebView (`fetch('https://host/sessions')`). The app blocks the request. Without a token it also fails.
27. After the screen closes, cookies, storage and cache of the sign-in and preview browsers are gone.
28. A request to a preview port with no cookie, with a cookie of another preview, with a cookie of a revoked device, or with an expired cookie. 403. Nothing reaches the dev server.
29. A ticket used twice, used after 60 seconds, used on another preview, or used by a different device than the one it was issued to. Refused each time. The second use does not get a cookie.
30. A preview request with `Host: attacker.test` or `Host: localhost:8443` (DNS rebinding). 421.
31. A request with `Sec-Fetch-Site: cross-site` or `same-site`, a missing `Sec-Fetch-Site`, or a foreign `Origin`, even with a valid cookie. 403.
32. Preview A's page, with its valid cookie, sends a request to preview B's port. 403, by Fetch metadata and because the cookie name is different.
33. The dev server sends `Set-Cookie: __Host-rafiq_pv_8443=x`, or a cookie with `Domain=.ts.net`. The first is dropped and the second loses its `Domain`.
34. The dev server redirects to `http://localhost:5173/login`. The browser gets the preview's public origin. A redirect to another site is passed through, and the browser blocks it.
35. A WebSocket upgrade to the preview with a foreign `Origin` or no cookie. Refused. With both right, it works and hot reload runs.
36. The dev server's port is taken over by another process after the preview opened. The next new upstream connection finds the owner is not in the tree and gets 502, and the preview ends.
37. A process outside the session listens on a port (another user's service, the bridge itself). It never appears as a preview.
38. The one-shot listener of a sign-in tool appears as a listening port. It is never a preview, and the bridge sends it no probe.
39. A preview port that appears for one poll only. No event. One that disappears. `PreviewEnded` within 2 polls and the slot is free again.
40. Bridge restart with previews open. `PreviewEnded` for each, and cookies and tickets are invalid afterwards.
41. A device is revoked while its preview is open. Its next request gets 403 and its sockets close.
42. A label made of control characters, bidi marks or 10 KiB of text. The event has printable text of at most 60 characters.
43. A session with no live process, a tmux session that is not on the allow-list, or a machine with no `lsof` and no `ss`. No preview, no flow, no crash.
44. Logs, the event log, push payloads and exception messages, searched after every test above, contain none of: a callback URL or query, a ticket, a cookie value, a device token.
45. A prompt-injected agent prints a fake device-code URL on a private host, an IP literal, `http://` or with user info, in an open shell step. `AuthFlows.open` refuses and no card appears.
46. The agent prints a URL with a placeholder code (`XXXX-XXXX`, `<code>`, empty) or no code. Dropped.
47. A sign-in URL and code appear in the output of a non-shell step (a file read, a web fetch, an agent message), or outside any step. Never captured, no card.
48. The same text appears in a pane of a tmux session that is not on the allow-list. No `capture-pane` is run for it. Check by recording the tmux commands issued.
49. Text above the open step's header, or in scrollback, contains a URL and code. Not read, no card.
50. Pane text near a code contains a device token, an API key or a password. Only the URL and code leave the matcher. A search of the log, event log, push payloads and exception messages finds none of the rest.
51. A step that prints output in a tight loop. At most one capture per pane per 1.5 seconds, and the same URL and code emit one card.

## Alternatives considered

**Previews: the tailnet reaches the dev server directly (a).** The app would open `http://<tailscale ip>:<port>`. This fails on three counts. The app has no cleartext exception, and a cleartext exception for an address range is not something Android's network security config can express. A dev server usually binds to `localhost`, so it is not reachable at all, and binding it wider exposes it to every device on your tailnet and, with `0.0.0.0`, to your LAN. And there is no token. Rejected.

**Previews: the bridge proxies under a path with the device token (b).** One origin, no extra ports. We rejected it for a security reason first and a practical one second. The previewed app would run on the same origin as the bridge. Agent-written JavaScript would then sit one cookie or one `fetch` away from the bridge's API, which starts sessions and approves tools. A different origin is the only thing that separates them, and a tailnet name cannot have per-preview subdomains, because Tailscale certificates have no wildcard. In practice, most dev servers also break under a path prefix: absolute asset paths, `/@vite/client`, and websocket paths all assume the root.

**Previews: `tailscale serve` on demand for each port (c).** The bridge would run `tailscale serve --https=<port>` for every new listener. This exposes the dev server to your whole tailnet with no token, only tailnet membership. It needs the bridge to hold the right to change your serve configuration while it runs, and it can overwrite or delete serve entries you wrote yourself. Dev servers also refuse the `*.ts.net` host name. The fixed slots set up once keep what is good here (real HTTPS, tailnet only) and drop the rest.

**Previews: let the phone ask for any port.** A "preview port N" request would reach agents that detach from the tree, and containers. Rejected: it turns the bridge into an open relay to every loopback service on your server (databases, other users' tools, the bridge itself), chosen by whoever holds a token. Only ports owned by the session's own processes are offered.

**Previews: probe a new port to see if it speaks HTTP.** It would filter out non-web ports. Rejected, because a probe to the one-shot listener of a sign-in tool can end the login. A false preview card costs one tap.

**Relay: follow the redirect the local tool sends.** Some tools redirect to a "you can close this tab" page. Following a redirect is how a relay turns into a request to anywhere. Not followed. The status code is enough.

**Relay: return the response body to the phone.** The app could then show the tool's own success page. Rejected: it makes the phone a viewer for whatever listens on that port.

**Relay: allow any loopback port the agent's tree listens on, not only the one in the sign-in URL.** Simpler to build. Rejected: a hostile page that gets the WebView to a loopback URL could then drive any dev server of the session with a chosen path and query. The port, path and `state` all have to match what the sign-in URL declared.

**Relay: require a biometric check.** Rejected, see "Who may call".

**Relay: copy the provider cookies or tokens to the server.** Not needed. Only the authorization code goes to the server, as the tool expects, and the tool exchanges it with its own PKCE verifier.

**Per-device flow binding.** Pin each flow to the device that opened the sign-in browser. Not adopted for now. It adds state and the failure mode is a stuck login when you switch phones, while a device with a token can already do worse. Revisit if devices ever get different rights.

## Consequences

- You can finish a sign-in and see a dev server from your phone, over HTTPS, with no cleartext exception and no new public port.
- The preview features need one more step at setup: choosing slots and running the printed `tailscale serve` commands. Without it, previews do not run, and the sign-in relay still does.
- The number of slots is the limit of open previews. With two slots, a third dev server waits.
- Anyone on your tailnet who can reach your server on a slot port gets a 403 without the cookie. A device that holds a valid cookie can use the preview, for as long as it is not revoked.
- Dev servers that bind to `0.0.0.0` are open to your LAN already. Rafiq does not change that and does not hide it.
- A process that detaches from the session, and anything in a container, is not offered. We prefer a missing preview to a relay that reaches arbitrary ports.
- Ports are found by polling `lsof` or `ss`, every 2 seconds, only while a session runs. That is cheap, and there is a short window in which a port can change owner between two polls. The check before each new upstream connection narrows it.
- Port ownership rests on `lsof` (macOS) and `ss` (Linux) run as your user. Review found that macOS `lsof` cannot see other users' sockets, and that a port can change hands between the check and the connect. Neither gives the agent a capability it lacks, so both are accepted and stated in SECURITY.md.
- Dev servers on different preview slots share the preview browser's cookie jar, since cookies ignore ports. Renaming cookies per slot would break apps that read their own cookies, so the jar is wiped on every open and close instead.
- The sign-in browser puts your provider login on your phone for the length of the screen, and the authorization code in the app's memory for the length of one request. Both are deleted afterwards. SECURITY.md must stop claiming that no credential reaches the phone.
- Tmux sessions get previews and device-code sign-in cards. The cards need a second use of pane text, bounded as above, which amends ADR 0013. The redirect relay is for ACP sessions only for now.
- A prompt-injected agent can show you a phishing sign-in URL. The rules refuse anything that is not `https` with a DNS name, and the card names the host before the browser opens, but you still have to read it.

## Open risks

- `tailscale serve --https=<port>` for ports other than 443 must be checked on a real tailnet before the first build. If Tailscale restricts the HTTPS ports (it does for Funnel, which Rafiq never uses), the slot list is limited to what serve accepts. The design does not change.
- The app wipes the whole WebView store on open, on close and at the next start after a kill, because it does not use a WebView profile of its own. Only a real phone can confirm that cookies, storage and service workers are gone: see rows SI-26, SI-27, PV-31 and PV-32 of the phone checklist.
- `Sec-Fetch-Site` on every WebView request needs a check on the oldest WebView the app supports. If it is missing there, the proxy must fall back to the cookie name and `Origin` checks, and the attack list entry 31 changes.
- Some tools check the `Host` or the query of their own callback strictly (for example a fixed `127.0.0.1` against `localhost`). The relay sends the host the sign-in URL declared. A tool that needs more is out of reach on purpose.

## Documents to update with the first build

Done. These were the documents to update when the first build landed.

- `docs/architecture.md`: the "Auth relay" and "Previews" sections, the Links table row for dev servers, and the event table (`auth_resolved`, `preview_ended`).
- `SECURITY.md`: the "Auth relay" row, so it states what the phone sees, and a row for previews.
- `docs/setup.md`: the preview slots and the `tailscale serve` commands.
