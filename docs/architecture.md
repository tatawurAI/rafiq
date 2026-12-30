# Architecture

This page describes the target design of Rafiq for contributors: the layers, the event model that connects them, the bridge server and the Android app. Decisions and their reasons are in [docs/adr/](adr/README.md).

## What exists today

Rafiq is pre-alpha. Part of what follows is design, not code.

| Part | Built |
|---|---|
| `:protocol` | The event types, with their serialisation and the unknown-type fallback, the request and response bodies of the bridge's routes, and the messages of the terminal socket |
| `:client` | The repository interfaces and screen-state types the app's screens use, the reducer that folds events into screen state, and the sync loop that resumes each session's socket from the last cached `seq` |
| Bridge | The SQLite event log, the session manager, the ACP adapter, `WS /events` with replay, the session, summary and agent routes, a flag-gated dev page, and per-device tokens with revocation, and host and origin checks. It serves a session's files and git diff read only, relays a localhost sign-in callback to the tool waiting on your server, and proxies live previews of a session's dev servers through fixed `tailscale serve` slots. It binds to `127.0.0.1` by default. Behind a gate that is off by default, it also lists allowed tmux sessions and mirrors one to the phone over `WS /terminal`. |
| Android app | Pairing with your server address and a one-time code (the device token it receives is encrypted with a Keystore key), an offline event cache in Room, the session list, the session view with thread tabs, tool cards and approvals, and a composer with quick replies and on-device voice input. On a half-folded phone, the session list, the session view and Terminal split at the hinge (Flex Mode). A Glance widget on the cover screen shows your sessions as cards, and unfolding the phone can open the session it showed. Files and changes shows a session's project and git diff read only, and the sign-in and preview browsers open sign-in pages and live previews in a locked-down WebView. |

Push through UnifiedPush and per-device tokens are built too. Anything else on this page that is not in the table is planned. Milestones are tracked on the [GitHub milestones page](https://github.com/tatawurAI/rafiq/milestones).

## Principles

- **Agent-agnostic.** The app knows only generic sessions, threads and events. Agent-specific logic lives in adapters on the bridge.
- **Chat first, terminal when you need it.** The app shows messages, tool-call cards, diffs and approvals for every session. For a session in tmux that you have allowed, it also offers a terminal view of the real pane, as the ground truth and the fallback. It is off until you turn it on (see [Terminal](#terminal)). It is not a general terminal client. See [ADR 0013](adr/0013-agents-in-tmux.md).
- **Fold-native.** The cover screen, the open screen and Flex Mode (half-folded) each have their own design, with continuity between them.
- **Private by default.** All traffic goes over Tailscale. Credentials stay on your server. The phone only approves.

Non-goals for v1: a general terminal client (SSH stays the out-of-band admin path), mosh or any terminal-state protocol beyond tmux's own control mode, iOS, the Play Store, multiple users, and running agents on the phone.

## Overview

Rafiq has three layers. The phone talks to a bridge server over a WebSocket. The bridge talks to each agent over the Agent Client Protocol (ACP), a JSON-RPC protocol over stdio, using the official [`agentclientprotocol/kotlin-sdk`](https://github.com/agentclientprotocol/kotlin-sdk). Everything rides on [Tailscale](https://tailscale.com).

```
  Phone app  <-- WebSocket (JSON events) -->  Bridge  <-- ACP over stdio -->  Agent adapter
       \________________ Tailscale (WireGuard) ________________/
```

The code is Kotlin on both ends, built by one Gradle build. A shared `:protocol` module holds the event model, so the bridge and the app cannot drift apart. A pure Kotlin `:client` module holds the app's logic that needs no Android: the screen state, the reducer from events to that state, and the replay cursor. See [ADR 0011](adr/0011-a-pure-kotlin-client-module-for-app-logic.md) and [ADR 0003](adr/0003-kotlin-on-both-ends-with-a-shared-protocol-module.md).

| Module | Kind | Depends on |
|---|---|---|
| `:protocol` | Kotlin/JVM library | nothing in the build |
| `:client` | Kotlin/JVM library | `:protocol` |
| `:bridge` | JVM application | `:protocol` |
| `:android` | Android application | `:client` |

### Links

| Link | Protocol | Purpose |
|---|---|---|
| Phone to server network | Tailscale (WireGuard) | Private, stable address from anywhere. No public ports. |
| Phone to bridge | WebSocket, JSON events | Streams tokens and events down. Prompts and approvals go up. |
| Bridge to agents | ACP over stdio | The bridge launches each agent's ACP adapter (for example `claude-agent-acp` or `codex-acp`) as a local process. |
| Bridge to phone, app closed | UnifiedPush, through a distributor such as ntfy, encrypted with RFC 8291 (see [ADR 0010](adr/0010-push-transport.md)) | "Agent needs you" pings. Tapping one reopens the socket. |
| Phone to dev servers | HTTPS through fixed `tailscale serve` slots, then the bridge's gated proxy on loopback | Live previews of what the agent builds. See [Previews](#previews). |
| Admin fallback | SSH | Out-of-band repair when the bridge is down. |

### Reconnecting

The bridge keeps an append-only event log per session. Each event has a sequence number (`seq`). On reconnect, the phone sends the last `seq` it saw, and the bridge replays everything after it. This covers dropped signal, folding the phone and app restarts. See [ADR 0005](adr/0005-reconnect-by-sequence-replay.md).

### Opening a session

Opening a session shows a loading state, asks your server for the history after what the app has in one request, and draws the chat once ([ADR 0020](adr/0020-load-a-session-in-one-request.md)). The app keeps the folded chat of recently used sessions in memory, and while the session list is on screen and no session is open it tops up the cached history of the five most recently updated sessions in the background. So the request at open is usually small, and the chat shows with no spinner: the loading state shows one only after 150 ms ([ADR 0022](adr/0022-open-a-session-quickly.md)). When your server takes longer than 1.5 s to confirm the chat, the cached chat shows, marked as catching up, and moves on as what is new arrives. Until your server confirms it, approvals, sign-ins and previews wait, so you never act on a chat that may be behind. The composer, Stop and the permission mode still work ([ADR 0025](adr/0025-show-the-cached-chat-after-a-deadline.md)). The app reads its cache in pages and keeps only each thread's current conversation in memory, so a session that ran for a week opens as quickly as a short one ([ADR 0023](adr/0023-keep-only-the-current-conversation.md)).

Everything on your phone that follows one session shares one flow of it: the session's view, the preview and sign-in browsers, and the wait for a card after you open a port or tap a link. So a session has one socket and one load however many of them are open. The flow lives as long as the session's screen does, also while Files or a preview is on top, and a few seconds more. In the background its socket closes. Back in the foreground the app asks for what is new in one request and shows it in one step, with the chat on screen the whole time. If that request takes longer than 1.5 s, the socket takes over and what it brings shows as it comes, so a card you wait for never waits behind a slow request. A new pairing, or none, ends every session's flow at once. A new token for the same server keeps the chat on screen while the new flow confirms it.

## Event model

The event model is the contract between the bridge and the app. It lives in the shared `:protocol` Kotlin module.

| Object | Key fields | Rendered as |
|---|---|---|
| Session | id, agent, project path, title, status, created and updated times, and whether it runs in tmux (`terminal`) | Session list row, cover-screen card |
| Thread | id, session id, parent thread id, kind (main, subagent, worker), title, status | Tab or drawer entry in a session |
| Message | id, thread id, role, content blocks (text, markdown, image), streaming flag | Chat bubble |
| Tool call | id, thread id, kind (edit, command, search, read, fetch, other), input summary, output, status | Collapsible card, with a diff viewer for edits |
| Approval request | id, tool call id, description, options (allow once, allow always, deny), expiry | Inline buttons, notification actions, cover-screen card |
| Approval resolved | approval id, outcome (selected, cancelled, withdrawn), chosen option | Removes the buttons. Sent once for every approval that goes away. A bridge restart or shutdown cancels the ones still open. |
| Status | session or thread id, state (working, waiting on you, done, error), detail | Badge and colour. Drives notifications. |
| Auth required | id, provider, kind (device code or redirect), URL, code, expiry, and for a redirect the callback port | "Sign in" card, in-app browser. The browser hands a redirect to a loopback host on the callback port to the bridge instead of loading it. |
| Auth resolved | auth id, outcome (completed, failed, expired, superseded, cancelled) | Removes the sign-in card. Sent once for every Auth required. |
| Preview | id, URL, label, port | "Open preview" card, in-app browser. The URL opens only through the open route, never directly. |
| Preview ended | preview id | The card stays as a line and no longer opens. Sent when the port stops listening, the session ends or the bridge restarts. |
| File change | path, change type, diff reference, git status | File chip that opens the file viewer |
| Conversation started | thread id, reason (clear, startup, resume, other) | Folds what the thread showed before it into one "Earlier conversation" row, and hides that conversation's subagent tabs. Tapping the row reads them back from the app's cache and shows both again, a window at a time, with "Load older" and "Load newer". See [ADR 0021](adr/0021-a-new-conversation-folds-the-old-chat.md) and [ADR 0023](adr/0023-keep-only-the-current-conversation.md). |

Every event carries an envelope:

- `session_id`: the session it belongs to.
- `seq`: a number that increases monotonically within the session.
- `ts_ms`: when the bridge recorded the event, in milliseconds since the Unix epoch (UTC).

Output the app does not recognise falls back to a plain Message, so a new agent feature degrades to readable text. Evolution rules are in [STYLE.md](../STYLE.md#wire-protocol). See [ADR 0004](adr/0004-the-app-knows-only-generic-sessions-threads-and-events.md).

## Bridge server

The bridge is one long-running JVM process built on Ktor. systemd manages it. It listens on `127.0.0.1`, and `tailscale serve` puts it behind HTTPS at your server's `*.ts.net` name. See [ADR 0012](adr/0012-https-through-tailscale-serve.md).

### Adapters

A generic ACP adapter spawns any ACP agent and maps ACP updates to events. The adapter interface is:

| Member | Purpose |
|---|---|
| `start` | Begin a new agent session in a project folder |
| `resume` | Reattach to an existing agent session |
| `prompt` | Send the user's message to the agent |
| `cancel` | Stop the current turn |
| `respondToApproval` | Deliver the user's answer to an approval request |
| event stream | Emits protocol events as the agent works |

### API

The health, session, summary, agent, thread, prompt, cancel, approval, event, file, diff and sign-in callback routes are implemented. Every route except `GET /health`, `GET /dev` and `POST /pair` needs a device token as `Authorization: Bearer <token>`. `WS /events` and `WS /terminal` also accept the token as a `Sec-WebSocket-Protocol` value next to `rafiq.v1` or `rafiq.term.v1`, because a browser cannot set headers on a WebSocket. A token in the query string is never accepted. The token of a revoked device gets `401` with the code `device_revoked`, so the app can tell "pair again" from "wrong token". Errors always have the shape `{"error":{"code":"...","message":"..."}}`.

| Method and path | Purpose |
|---|---|
| `GET /health` | Liveness and version. Needs no device token. |
| `GET /dev` | A plain test page. Exists only when `RAFIQ_DEV_PAGE=1`. Needs no token, because the page asks for it. |
| `GET /dev/agents` | The configured agent ids, for the test page. Exists only when `RAFIQ_DEV_PAGE=1`. |
| `WS /events?session=&after=` | Stream a session's events, replaying from sequence `after` |
| `GET /sessions/{id}/events?after=` | A session's stored events after sequence `after`, in one gzip-compressed body, for the app to load a session before it opens the socket. At most 20,000 events or 8 MiB of UTF-8 a body, with `more: true` when there is more. See [ADR 0020](adr/0020-load-a-session-in-one-request.md). |
| `WS /terminal?session=` | Mirror a tmux session's pane and take your keys. Exists only when Terminal is on. See [Terminal](#terminal). |
| `GET /terminal/history?session=&window=&lines=` | Read-only scrollback of a pane of an allowed tmux session. Exists only when Terminal is on. See [Terminal](#terminal). |
| `POST /sessions` | Start a session (agent, project, and optionally `mode_id`, one of the permission modes the agent advertises). Without `mode_id` the session starts in the agent's entry of `RAFIQ_DEFAULT_MODES`. A mode the agent does not offer is 400 `unknown_mode`. A configured default it does not offer is 409 `default_mode_unavailable`, and the session is not started. |
| `POST /sessions/{id}/mode` | Switch a session's permission mode. Logged as `session_updated`, which carries `permission_mode` and `available_modes`. An unknown mode is 400 `unknown_mode`. A tmux session is 409 `mode_not_supported`. A resumed session gets its mode back before the next prompt. If the agent refuses it, the session is errored and stopped, and the prompt gets 409 `mode_not_restored`. |
| `GET /projects` | Recent project folders, newest first and only those that still exist, and the roots from `RAFIQ_PROJECT_ROOTS` |
| `GET /projects/folders?path=` | The folders directly inside a folder under a root, sorted, without hidden ones, capped at 500. A path outside every root, by `..` or a symlink too, is 403 `outside_project_roots`. A missing folder or a file is 404 `not_a_folder`. Names only, never file contents. |
| `GET /sessions` | List sessions. With Terminal on, this includes the allowed tmux sessions. |
| `GET /sessions/summaries` | List sessions with what the session list shows: the newest event `seq`, a one-line preview of the newest agent or user message on the main thread, and the approvals still open, oldest first. Read from small summary tables kept with the log, so polling it is cheap. |
| `GET /agents` | The agents you can start a session with, as `{"id": ...}` objects |
| `POST /pair` | Trade a pairing code for this phone's device token. Needs no token, because it is where a phone gets one. Host and origin checks still apply. A wrong, expired or used code is 401 `invalid_pairing_code`. After 100 wrong codes in five minutes, every attempt is 429 `too_many_attempts` with `Retry-After`. |
| `DELETE /devices/me` | Revoke the calling device and close its open sockets. Answers 204. Used when you unpair in the app. It cannot affect another device. |
| `PUT /devices/me/push` | Register where the calling device's pushes go: its UnifiedPush endpoint and Web Push keys (`endpoint`, `p256dh`, `auth`). Replaces an earlier one. Answers 204. A bad endpoint or key is 400 `invalid_push_registration`. Exists unless `RAFIQ_PUSH=0`. See [Push](#push). |
| `DELETE /devices/me/push` | Stop pushes to the calling device. Answers 204. Exists unless `RAFIQ_PUSH=0`. |
| `GET /sessions/{id}/threads` | List a session's threads |
| `POST /sessions/{id}/prompt` | Send a prompt. Prompts go to the main thread, and a helper thread is refused. For a tmux session the send guard decides first: a refusal is `409` with a `SendRefusal` code, and what happens next comes as `prompt_delivery` events matched by `client_id`. See [Chat for tmux sessions](#chat-for-tmux-sessions). An optional `image_ids` lists up to 4 images uploaded to this session. An ACP agent gets each as an image block before the text, and one that does not take images gets 409 `images_not_supported`. In tmux each image's file path is pasted on its own, so Claude Code attaches it, then the text. The user message shows a small JPEG thumbnail of each image, never its path. An id that is unknown, expired or from another session is 404 `unknown_image`. |
| `POST /sessions/{id}/images` | Upload one image as the raw request body, at most 10 MiB. Only PNG, JPEG, GIF and WebP are accepted, told apart by their first bytes, not by the `Content-Type` header. Returns 201 with `image_id`, `mime_type`, `size_bytes` and `expires_at_ms`. Refusals: 413 `image_too_large`, 415 `unsupported_image`, 429 with `Retry-After` past 10 uploads a minute per device, 507 `uploads_full` past 512 MiB stored. The file goes to the uploads folder described in [setup](setup.md#images-from-your-phone) and is deleted after 24 hours. |
| `POST /sessions/{id}/threads/{threadId}/cancel` | Stop the current turn on a thread |
| `POST /approvals/{id}` | Answer an approval request |
| `GET /files?session=&path=&after=` | One page of the entries in a folder of the session's project, sorted by name, at most 500. Pass `next_cursor` back as `after` for the next page. See [Files and diffs](#files-and-diffs). |
| `GET /files/content?session=&path=` | A file of the session's project as UTF-8 text, at most 1 MiB. See [Files and diffs](#files-and-diffs). |
| `GET /git/diff?session=&scope=&path=` | What changed in the session's project folder, by git: the changed files, the patch, and the untracked files. See [Files and diffs](#files-and-diffs). |
| `POST /auth/{id}/callback` | Hand over the localhost redirect the sign-in browser caught, as `{"url": "..."}`. The bridge sends it once to the tool on your server and answers `{"delivered": true, "upstream_status": 200}`, the status only. Errors: 400 `invalid_body` for a missing or malformed body, 400 `invalid_callback_url`, 403 `callback_target_refused`, 404 `unknown_auth`, 409 `auth_already_used`, 410 `auth_expired`, 413 `payload_too_large` over 8 KiB, 429 `too_many_attempts` after 10 calls a minute from one device, 502 `callback_unreachable`. No message repeats the URL. Exists unless `RAFIQ_AUTH_RELAY=0`. See [Auth relay](#auth-relay). |
| `POST /previews/{id}/open` | A single-use ticket into a live preview, as `{"url", "expires_at_ms"}`. The URL works once, for 60 seconds, for the calling device only. An optional body `{"path": "/api/health"}` names where the preview opens. With no body, `{}` or a null path it opens at `/`. A path that is not a same-origin path is 400 `invalid_preview_path` (ADR 0019). An unknown id is 404 `unknown_preview`, an ended one 410 `preview_ended`, and more than 10 calls a minute from one device 429 `too_many_attempts` with `Retry-After`. Exists only with `RAFIQ_PREVIEW_SLOTS`. See [Previews](#previews). |
| `POST /sessions/{id}/sign-in` | Start a sign-in from a link tapped in the session, as `{"url": "..."}`, when its `redirect_uri` is on loopback. The bridge opens the flow by the same rules as one an agent reports, appends `auth_required`, and answers `{"auth_id"}`. Errors: 422 `sign_in_refused` with a `refusal` of `relay_off`, `ports_unknown`, `not_a_redirect_sign_in`, `port_reserved`, `port_not_listening` or `port_not_in_session`, 404 `session_not_found`, and 429 `too_many_attempts` with `Retry-After`, counted together with `POST /auth/{id}/callback`, or when the session or the bridge has too many sign-ins open. No answer repeats the URL. See [Auth relay](#auth-relay). |
| `POST /sessions/{id}/ports/{port}/preview` | Claim a preview slot for a port of the session. Answers `{"id", "url", "label", "port"}`, the fields of `preview_available`, which is appended too. A port with a preview already answers that one. 404 `port_not_eligible` when no process of the session listens on the port now, or it is never offered. 409 `slots_busy` with `previews`, each with `id`, `session_id`, `port`, `label` and `last_used_at_ms`, when every slot is in use. No preview is closed to make room. More than 10 calls a minute from one device is 429 `too_many_attempts`. Exists only with `RAFIQ_PREVIEW_SLOTS`. |
| `POST /previews/{id}/close` | End a preview now and free its slot. Answers 204, also for a preview that already ended. An id the bridge never had is 404 `unknown_preview`. More than 10 calls a minute from one device is 429 `too_many_attempts`. Exists only with `RAFIQ_PREVIEW_SLOTS`. |

#### Files and diffs

`GET /files`, `GET /files/content` and `GET /git/diff` let you read a session's project on your phone. They never write. Each names the session with `session`, so the folder comes from the session and never from the request. Only sessions you can see are reachable: any other id is 404 `session_not_found`.

**Paths.** `path` is relative to the project folder and uses `/`. Empty means the folder itself. The bridge checks a path twice, with the same code as the project picker. First its plain form, with `..` folded away, must stay inside the folder, before the disk is read. Then its real path, with every symlink followed, must stay inside the folder's real path.

- A request without `session` is 400 `missing_session`.
- An absolute or malformed path is 400 `invalid_path`.
- A path with nothing at it is 404 `file_not_found`. `GET /files` on something that is not a folder is 400 `not_a_folder`.
- A path that leaves the folder, by `..`, `%2e%2e` or a symlink, is 403 `outside_project`.
- `.git` is never listed, and a path in it, also through a symlink, is 403 `git_internals`. It holds config with remote URLs, and hooks, and is noise in a file browser.
- A symlink that leads out of the folder, or nowhere, is listed with the kind `other` and `link` true, and cannot be opened.
- A tmux session's folder is its pane's working folder, so it can be anything. The bridge refuses, with 409 `no_project_folder`, a folder that is gone, the file system root, your home folder or any folder above it, a folder inside `~/.ssh`, `.aws`, `.azure`, `.gnupg`, `.password-store`, `.config`, `.kube`, `.docker`, `.local/share`, `.claude`, `.npm`, `.terraform.d`, `.gh` or `~/Library`, and a folder inside or holding the bridge's data folder or the folder of `bridge.conf`. With `RAFIQ_PROJECT_ROOTS` set, the folder must also be inside one of the roots. Without it, the folder must stay out of `/etc`, `/usr`, `/bin`, `/sbin`, `/var`, `/private`, `/System`, `/Library`, `/opt`, `/proc`, `/sys`, `/dev`, `/boot`, `/root`, `/run`, `/lib`, `/lib64`, `/cores` and `/Applications`, unless it is inside your own home, and out of the home folders of other users, the folders next to yours. A home folder that is `/`, a system folder or a folder above one is no home for this rule: without `RAFIQ_PROJECT_ROOTS`, every folder is then refused, and the bridge logs once at start-up that file access needs the setting. The message names no path. Error messages never carry a path on your server: details go to the bridge's log.

**Files named like secrets.** `.env`, `.env.*`, `.netrc`, `.npmrc`, `.pgpass`, `.pypirc`, `.git-credentials`, `.htpasswd`, `credentials`, `credentials.json`, private SSH keys such as `id_ed25519`, `keystore.properties`, `local.properties`, and names ending in `.pem`, `.key`, `.p12`, `.pfx`, `.jks`, `.keystore` or `.kdbx` are listed with `withheld` true. Their contents are never sent: reading one, or a symlink to one, is 403 `file_withheld`, and the patch leaves them out. Names are matched without case. This keeps a secret off your phone by accident. It is not a boundary, because the agent can read these files anyway.

**Limits.** A listing page holds at most 500 entries, and a folder is read up to its first 20,000 entries, after which the listing says `truncated`. A file sends at most 1 MiB, cut at the end of a line, with `truncated` and the whole `size_bytes`. A file with a zero byte in its first 8,000 bytes is `binary` and sends no text. Only regular files are read, so a pipe or a device is 400 `not_a_file`. Once the file is open, the bridge checks again that it is the same file it checked, at the same real path inside the project, so a file or folder swapped for another after the checks is 404. A read runs on one of eight threads of its own and gets 5 seconds, so a pipe swapped in after the checks gets 409 `read_timed_out` instead of holding the request. When all eight are taken, a new read gets `read_timed_out` at once, and the bridge logs a warning at most once a minute.

**Diffs.** `scope` is `head` (the default: everything since the last commit, staged or not), `staged` (`git diff --cached`) or `unstaged` (the working tree against the index). A repository with no commit yet is compared with the empty tree. The answer lists every changed file with how it changed and its line counts, at most 1,000, and holds the patch, at most 1 MiB, cut at the end of a line and marked `truncated`. With `path`, the patch is for that one file. Untracked files that git does not ignore are listed by name, except for `staged`. Paths are relative to the project folder, and a project folder inside a larger repository sees only its own changes. Any other `scope` is 400 `invalid_scope`. A folder outside git is 409 `not_a_git_repo`. A git call that takes over 10 seconds is killed, and the answer is 409 `git_failed`. At most three diffs run at once, and one more gets 409 `read_timed_out` at once. When your phone drops the request, the bridge kills git and every process it started.

**git reads only this repository.** Before any diff, the bridge asks git which repository it found, with `git rev-parse --show-toplevel --git-dir --git-common-dir`, and refuses it with 409 `git_failed` unless:

- its working tree is the project folder or a folder above it, so a project folder inside a larger repository still works,
- its git folder is the `.git` folder at the top of that tree, and that `.git` is not a symlink,
- or, for a linked worktree from `git worktree add`, the `.git` file points into the main repository's `worktrees` folder, that entry points back at this `.git` file, as git writes it, and both the main repository's folder and its git folder, which is the whole repository when it is bare, pass the same rules as a session's folder above. The link back alone proves nothing, because whoever can write in the project may be able to write it too. So a forged link can still lead git into another repository, but only one the folder rules would let your phone open as a session anyway,
- and the repository borrows no objects through `objects/info/alternates`.

The bridge does not set `GIT_CEILING_DIRECTORIES`, because a folder inside a larger repository has to find it. These checks take the place of a ceiling. It also refuses config that sets `core.worktree`, and an `include` or `includeIf` in the repository's own config. One in your global config is yours and is allowed.

**git never runs a command from the repository.** git runs as a plain process with fixed arguments and no shell, as `git -C <folder>`, from the absolute path of the first `git` in `PATH` when the bridge starts. Empty and relative `PATH` entries are skipped. At start-up the bridge also checks that git is 2.31 or newer, and that with its overrides set, `git config --get core.fsmonitor` prints `false`. An older git would ignore the overrides without a word. If either check fails, the bridge logs why, and every diff gets 409 `not_a_git_repo`. Files still list and open. The bridge lists every config key with `git config --list --name-only` and gives git overrides through `GIT_CONFIG_COUNT`, `GIT_CONFIG_KEY_<n>` and `GIT_CONFIG_VALUE_<n>`, which win over every config file and keep a key whole, so a driver named `a=b` is still matched. They empty the clean, smudge and process command of every filter driver, and the command and textconv of every diff driver, and set `core.fsmonitor=false`, `core.hooksPath=/dev/null`, an empty `core.sshCommand` and an empty `diff.external`. Every diff also passes `--no-ext-diff --no-textconv`. One consequence: a Git LFS file you changed shows as a binary change. Submodules are ignored, because git would read their own config. Colour and pagers are off. git gets no `GIT_` or `RAFIQ_` variable from the bridge, and takes no optional locks, so looking never writes the index. Files named like secrets are left out of every patch, also when `path` names a folder that holds one.

#### GET /health

Returns `200` with a JSON body:

```json
{"status":"ok","version":"0.1.0"}
```

`version` is the bridge's build version. The route is unauthenticated on purpose: it reveals only that the bridge is up and which version it is, and it is the first thing to check when your phone cannot connect.

```sh
curl http://127.0.0.1:8740/health
```

### Configuration

The bridge reads environment variables at start-up. Nothing reads a `.env` file. Export the variables in your shell, or put them in a systemd unit's `EnvironmentFile=`.

| Variable | Meaning | Default |
|---|---|---|
| `RAFIQ_BIND_ADDRESS` | Address to listen on. Keep the default and use `tailscale serve`. | `127.0.0.1` |
| `RAFIQ_PORT` | Port to listen on | `8740` |
| `RAFIQ_DATA_DIR` | Folder for the database and logs. Unset keeps events in memory only. Required for pairing. | unset |
| `RAFIQ_AGENTS` | Agents as `id=command` pairs separated by commas | unset |
| `RAFIQ_DEV_PAGE` | `1` serves a plain test page at `/dev` | unset |
| `RAFIQ_DEVICE_TOKEN` | Optional. Creates the device `legacy`, so a phone paired before per-device tokens keeps working. At least 32 characters when set. Treat as sensitive. New phones pair with a code. | unset |
| `RAFIQ_ALLOWED_HOSTS` | Extra `Host` values to accept, for example your Tailscale name | unset |
| `RAFIQ_TMUX` | `1` lists tmux sessions, without Terminal. See [Terminal](#terminal). | unset (off) |
| `RAFIQ_TERMINAL` | `1` lists tmux sessions and lets the phone open them in Terminal. | unset (off) |
| `RAFIQ_TMUX_SESSIONS` | The exact names of the tmux sessions the phone may see, separated by commas. No wildcard. | unset |
| `RAFIQ_TERMINAL_SHELLS` | Listed sessions that open in Terminal even with no agent detected, separated by commas. No wildcard. | unset |
| `RAFIQ_TMUX_SOCKET` | The tmux socket name (`tmux -L`), to use another tmux server than the default | unset (default server) |
| `RAFIQ_TERMINAL_ALLOW_NON_LOOPBACK` | `1` lets the bridge bind to a non-loopback address while tmux sessions are on | unset |
| `RAFIQ_AUTH_RELAY` | `0` turns off the sign-in relay: the callback route is left out and no redirect sign-in card opens. Device-code cards still show. See [Auth relay](#auth-relay). | `1` (on) |
| `RAFIQ_PREVIEW_SLOTS` | Live preview slots as `public:local` port pairs separated by commas, for example `8443:18443,10000:18444,8444:18445,8445:18446`. Without it there are no previews. See [Previews](#previews). | unset (off) |
| `RAFIQ_PREVIEW_HOST` | The `*.ts.net` name in preview URLs, with no scheme or port. Read only when slots are set. | the only `*.ts.net` name in `RAFIQ_ALLOWED_HOSTS`. The bridge does not start with slots set when there is none or more than one. |
| `RAFIQ_TAILSCALE_LOGIN` | Optional. The Tailscale login every request must come from, checked against the header `tailscale serve` adds. Needs a loopback bind address. See [setup.md](setup.md#check-your-tailscale-login-too-optional). | unset |

### Terminal

Terminal shows the real screen of a tmux session on your server in the app, and sends your keys to it. It is a remote shell, so it is off until you turn it on, and it reaches only the sessions you name. [setup.md](setup.md#terminal) shows how to turn it on.

**The gate.** With both `RAFIQ_TMUX` and `RAFIQ_TERMINAL` unset, the bridge lists no tmux session, `WS /terminal` closes with "no such session" and no tmux command runs. `RAFIQ_TMUX=1` lists the named sessions for Chat. `RAFIQ_TERMINAL=1` lists them too and lets the phone open them in Terminal. A session opens in Terminal only when `RAFIQ_TERMINAL` is on and an agent was detected in it, or its name is in `RAFIQ_TERMINAL_SHELLS`. Otherwise `WS /terminal` closes with "no such session" before any tmux command, and the session carries `terminal_allowed` false so the app hides its Terminal toggle. With either switch on:

- `RAFIQ_TMUX_SESSIONS` must name the sessions. Names are matched exactly and may use only letters, digits, `.`, `_` and `-`. There is no `*`. A bad entry fails the start and names the variable. The same holds for `RAFIQ_TERMINAL_SHELLS`, and each of its names must also be in `RAFIQ_TMUX_SESSIONS`.
- A grant covers every window and pane of the session. The app mirrors the active pane of one window, and you can pick another window of the same session. `GET /terminal/history` reaches only a session Terminal may open, by the same rule as `WS /terminal`, and answers `404 session_not_found` for anything else.
- The bridge refuses to start bound to a non-loopback address, unless `RAFIQ_TERMINAL_ALLOW_NON_LOOPBACK=1`. Publish it with `tailscale serve`, never `tailscale funnel`.
- At most 2 terminal sockets per device and 4 in all. Columns are clamped to 20 to 500 and rows to 5 to 200 on every resize, the first one included. A frame of keys may be at most 16 KiB, and a socket may send at most 64 KiB of keys per second. A socket is closed and detached after 10 minutes in which the phone sent no frame and the pane sent no output. Size changes are limited to 5 a second with a burst of 10, and a repeat of the current size is free. Text frames count toward the same 64 KiB per second input budget as keys. A terminal socket is closed after 8 hours whatever it is doing, so a forgotten phone does not stay attached. The app reconnects only if Terminal is on screen. A device may open at most 5 terminals a minute. Past that, the bridge answers "too many terminal opens, wait a moment". Fast size changes, such as a keyboard or fold animation, are merged into the newest size. More than 60 size changes in 10 seconds end the terminal.
- Every `/events` and `/terminal` socket is registered under the device that opened it, so revoking a device closes its sockets at once. A closed terminal detaches its view like any other close.
- The bridge logs one line when a terminal socket opens and one when it closes, with the device, session, address, duration, bytes each way and resize count. It never logs keystrokes.

**tmux.** Terminal needs tmux 3.2 or newer, for `pause-after`. It also needs `window-size latest`, which is tmux's default: the window follows whichever client acted last.

**Tmux sessions in the list.** Each allowed session shows in `GET /sessions` as `tmux-<name>`, with `terminal` true and the agent `claude-code` when a `claude` process runs under one of its panes, otherwise `terminal`. The bridge looks at the pane's process tree, and asks `claude agents --json` when that works. No hook is needed. The list is refreshed every 3 seconds. A session tmux no longer has leaves the list, and one the bridge had marked as working or waiting becomes done, so it never keeps showing "Waiting on you". The bridge waits up to 5 seconds for the first refresh before it starts to serve, so after a restart the list is complete from the first request. A refresh that fails keeps the last list once, and a second failure in a row empties it until a refresh works. Whether Terminal may open a session is announced only when it differs from the one stored, so a restart with the same settings writes nothing and moves no session in the list. The log keeps which tmux session each id was last seen as, by tmux's own session id, the pid of its tmux server and the second tmux created it. A name that turns up as a different tmux session was killed and started again, while the bridge watched or while it was down. It keeps its id and its history, moves to the top of the list, and starts out done with its threads settled, Claude or not. A new conversation writes no status when it starts, so the reader takes over from the next hook. A hook that came before the reset is not lost: after the reset the reader writes the state of each pane that runs Claude again. Its old chat folds away when a new conversation starts in it (ADR 0021, pull request #148). Only a missing socket counts as tmux having no sessions, so a socket that is busy for a moment does not settle every session. Sessions named `rafiq-view-...` are the bridge's own and are never listed.

**How the view attaches.** The bridge runs `tmux -C new-session -t <session> -s rafiq-view-<nonce>-<id>` as a plain child process, with no pseudo-terminal. That makes a grouped view session of its own, so picking a window in Terminal never moves the desk's window. The view session is `destroy-unattached`, so it goes away when the bridge or the socket does. When the bridge starts it kills only the `rafiq-view-` sessions that have no client attached, on its own tmux server, so two bridges do not kill each other's live views.

**Size.** The first `resize` from the phone sets the size the view attaches with, so the desk is never resized to a guess. Each size is `refresh-client -C <cols>x<rows>` followed by `switch-client`, which is what makes the phone the client tmux follows. The bridge repeats `switch-client` when the phone sends keys, at most once a second. It never does it on a layout change, or it would fight the desk on every keystroke. It never uses `ignore-size`, `-g` or `resize-window`. Leaving Terminal detaches the view, and the window goes back to the desk's size. If the bridge's last view of the session is leaving and no other client of the group is attached, nothing would take the size back. So the view first sets the size the window had before the first view took it, then detaches.

**Wire.** Open `WS /terminal?session=<id>` with the subprotocol `rafiq.term.v1` next to the token. Down, a binary frame is raw pane output and a text frame is a JSON message from `:protocol`: `snapshot` (size, cursor and terminal modes), `size` and `ended`. A `snapshot` is always followed at once by one binary frame holding the screen. Up, a text `resize` and binary frames of keys. The bridge sends a fresh `snapshot` after every resize, and after any time it had to drop output because the phone was slow. The snapshot and the live stream join with no gap and no repeat, because tmux runs the size query and the screen capture in one command line. The capture is the one reply whose lines a pane controls, so the bridge reads it by the row count from the size query: a line the pane printed is text, even when it looks like the end of a tmux reply or a notification. A reply without one line for each row is never sent as a short screen. The bridge asks for a fresh one instead.

**Windows.** Up, `list_windows` gets `windows`: the session's windows and the index shown. `select_window` switches only the phone's own view session, so the desk's current window never changes, and answers with a fresh `snapshot`, or `notice` with the code `no_such_window`. The shown window takes the phone's size. In tmux every window of a session group follows the client that acted last, so the desk's window gets the desk's size back at its next keystroke, as it does with one window. When the shown window closes, the view moves to the session's current window and sends `notice` with the code `window_closed`, then a `snapshot`. A pane that closes in a split window gives way to that window's active pane.

**Scrollback.** `GET /terminal/history?session=<id>&window=<index>&lines=<n>` answers with `capture-pane -p -e -S -<n>` for the active pane of that window: up to `n` lines of history, capped at 5000, then the screen. Without `window` it reads the session's current window. `alternate_screen` is true when a full-screen program has the alternate screen, which has no tmux history, so the app sends it scroll keys instead. Only `display-message` and `capture-pane` run, so the window, its size and the desk's view never change. tmux copy mode is never used.

**Keys.** The bridge passes on only what a person typing could send: printable text, Enter, Tab, Backspace, Ctrl keys, Escape, Alt plus a key, arrows, Home, End, Insert, Delete, page keys, function keys with their modifiers, the bracketed paste markers, and the mouse wheel in the SGR encoding, which the app uses to scroll a full-screen program in mouse mode. Everything else is dropped, including the replies a terminal emulator makes to the program's questions. tmux already answers those, so a reply that reached the pane would be read as typing.

### Hook channel

Chat for tmux sessions gets its events from the agent's hooks ([ADR 0013](adr/0013-agents-in-tmux.md)). The hook program, `hooks/rafiq-hook.py` in the installed bridge, sends each call to a Unix socket at `$RAFIQ_DATA_DIR/hook/hook.sock`. It never uses the network port, and the main listener has no hook route and no exemption for one.

- **Who can connect.** The `hook` folder is created with mode 0700 and checked like the admin folder. The socket is 0600. Where the JDK reports the peer's user (Linux and macOS), any other user is refused. Each request carries the credential from `hook/credential` (0600), 256 random bits written fresh at every start and compared in constant time. It is never logged.
- **Wire.** One JSON line in, of at most 1 MiB, then for a permission request at most one JSON line back, of at most 64 KiB. A call that fails any check is closed with no reply. The wire types are in `bridge/.../hook/HookContract.kt`.
- **Permission requests.** The connection stays open while the reader waits for your phone. If the hook program hangs up, because the desk answered first, the wait is cancelled at once.
- **Fail closed.** On any error, timeout, missing bridge, malformed or oversized reply, or unknown decision, the hook program prints nothing and exits 0, so Claude Code asks at the desk. It builds Claude Code's decision itself from a checked reply, and a session rule may only cover the tool that asked.
- **The channel runs** only with Terminal on and `RAFIQ_DATA_DIR` set. tmux commands the bridge runs get no `RAFIQ_` variable, so panes do not inherit the device token.

`GET`, `POST` and `DELETE /sessions/{id}/hooks` preview, install and remove the hooks in the session project's `.claude/settings.local.json`. Install and remove need the hash of a preview, which covers the proposed text and the file as it is, so a stale preview gets 409 `hooks_file_changed`. Handlers are tagged by the hook program's path. Observers are async and the `PermissionRequest` handler has a 900 second timeout. The install adds `Read` and `Edit` deny rules for the data folder. Remove takes out only entries that are exactly what install wrote, and is refused otherwise. The bridge refuses a project at the root or in your home folder, and a `.claude` folder or settings file that is a link, so it can never write the user-level settings. Consent is recorded in `rafiq.db` with the file path and a hash of the text written.

**Audit log.** Each Chat prompt and each approval answer from a phone writes one line to the bridge's log, with the device and session, next to the Terminal open and close lines. A prompt is logged as the SHA-256 of its text, never the text.

### Devices and tokens

Each phone is a device with its own token. The bridge keeps devices and one-time pairing codes in `rafiq.db`, as SHA-256 digests. It never stores a token or a code. Tokens and codes are random, so a plain digest is enough, and the fetched digest is compared in constant time.

- **Pairing.** `rafiq-bridge pair --name <device>` makes a code of 8 characters, valid for 10 minutes and spent by the first `POST /pair` that uses it. The device and the spend happen in one transaction, so two requests with one code make one device. Wrong codes are counted across all callers, because behind `tailscale serve` every caller is `127.0.0.1`. This lockout is a trade-off: a stranger who can reach `/pair` can keep every code refused. Running `rafiq-bridge pair` clears the count, because the owner at the CLI has just shown they are present.
- **Checking.** The security plugin looks the token up in the device store on every request and every socket handshake. Nothing is cached, so a revocation applies to the next call. It sets `DevicePrincipal` on the call, and routes read the device id from it. A token of a revoked device gets 401 `device_revoked`. A wrong one gets 401 `unauthorized`.
- **Revoking.** `rafiq-bridge revoke <id>` (or `DELETE /devices/me`) marks the device revoked, then closes its sockets through the `ConnectionRegistry`. Every `/events` and `/terminal` socket registers there. A socket that registers just after a revoke is closed at once, so a handshake racing the revoke cannot stay open. A revoked device stays in the table, so the app can tell "removed" from "wrong token".
- **The CLI.** `rafiq-bridge pair --name <device>`, `rafiq-bridge devices` and `rafiq-bridge revoke <id>` talk to the running bridge over a Unix socket at `$RAFIQ_DATA_DIR/admin/ctl.sock`, never over the network port. The folder is created with mode 0700 and the bridge refuses to start if it is a symbolic link, belongs to another user or has any other mode. The socket file is 0600. Java has no portable peer-credential check, so that folder is the access control, as it is for the database beside it.
- **The legacy token.** `RAFIQ_DEVICE_TOKEN` becomes the device `legacy` at start, so a phone paired before per-device tokens keeps working. Revoking `legacy` is permanent, even if the variable is still set.

This does not cover anyone with a shell as the bridge's user. See [SECURITY.md](../SECURITY.md) and ADR 0012.

### Push

When an agent needs you and the app is closed, the bridge sends a push through UnifiedPush. See [ADR 0010](adr/0010-push-transport.md).

- **Registration.** The app sends its distributor's endpoint and a Web Push key pair with `PUT /devices/me/push`. The bridge accepts only an `https` endpoint with a host and no user name or password, up to 1024 characters, a P-256 public key that lies on the curve, and a 16-byte auth secret. It keeps one registration per device in `rafiq.db`. Revoking the device deletes it in the same transaction.
- **What pushes.** The notifier reads every session's live events. An approval opening pushes `approval`, and its answer pushes `approval_cleared`. The main thread stopping after a turn it was seen working on pushes `turn_done`, once it has stayed stopped for 3 seconds. A session or thread that fails pushes `error` when the notifier saw it in some other state first, once per turn. Only changes the notifier saw happen count, so the events a restart writes about the past never push. One result: an approval opened before a bridge restart and answered after it gets no `approval_cleared`, so its notification stays on your phone until you open it.
- **Who gets it.** Every active device with a registration, for a session the bridge lists.
- **The payload.** A `PushPayload` with ids and a kind only, encrypted for the phone with RFC 8291 (`aes128gcm`), so the push service sees neither. The app fetches what it shows from the bridge.
- **Sending.** `https` only, no redirects, 5 second timeouts, a bound on the whole exchange, and the response body is never read. Every payload is padded to a multiple of 256 bytes before encryption, so its length does not give away its kind. A longer payload takes the next multiple and is never dropped. `TTL` is one hour, and approvals go with `Urgency: high`. A 404 or 410 deletes the registration. Other failures are tried up to three times with backoff. Each device gets at most 30 turn and error pushes a minute, and separately at most 120 approvals and clearings a minute. The endpoint is never logged.
- **Registering without a device.** A caller that is not an active paired device, such as the shared `RAFIQ_DEVICE_TOKEN` on its own, gets 409 `device_not_registered`, and nothing is stored.
- **Off switch.** `RAFIQ_PUSH=0` leaves out the routes and the notifier.

### Auth relay

Agents sometimes need you to sign in to a provider. The bridge handles two kinds of flow:

- **Device code.** While a shell command runs, the bridge looks in its output for a sign-in page and a code: GitHub, Microsoft, Google, AWS, or any page the output tells you to visit. For an ACP agent it reads the command's output as the agent reports it. For Claude Code in tmux the hooks carry the output only once the command ends, so the reader reads the pane while a shell step runs, within the limits of [ADR 0015](adr/0015-sign-in-relay-and-live-previews.md): only for a session on the allow-list, only while a shell step is open, only the lines below that step, at most once per pane per status poll. The text is matched in memory and only the URL and code leave the reader. A failed read does nothing. A session has at most one device-code card at a time, and the same code printed again is the same card. It emits `auth_resolved` with an outcome when the card goes: `completed` or `failed` when the command ends, `superseded` when a different code takes its place, and `cancelled` when the turn or the session ends first. The app removes the card. Only https pages on public host names count, never `localhost`, an IP address or a private name. A URL without a code nearby, a code without a URL, a line in a diff and a placeholder code are not a sign-in. Two limits: an agent that reports a command's output only when it ends shows no card, and neither does a command sent to the background.
- **Localhost redirect.** A tool on your server prints a sign-in URL whose `redirect_uri` is `http://localhost:PORT/...` and waits on that port. The app opens the page in its sign-in browser, catches the final redirect to the loopback port, and posts it to `POST /auth/{id}/callback`. The bridge sends it to the tool. See [ADR 0015](adr/0015-sign-in-relay-and-live-previews.md). The URL comes from the agent's adapter, or from a link you tap in Terminal or Chat, which the app posts to `POST /sessions/{id}/sign-in`. That works for any session, a plain tmux shell included, and follows the same rules: the callback port must be one the session's own processes listen on now ([ADR 0017](adr/0017-open-what-a-session-shows.md)).
  - **Where it is found.** For an ACP agent, in the output of a shell command while it runs, as the agent reports it. The first https URL on a public host name with one loopback `http` `redirect_uri` on an explicit port counts, and each URL opens one card. An agent that reports output only when the command ends, as `claude-agent-acp` does today, shows no card. A URL a terminal wrapped onto two lines is not joined. Tmux sessions get no redirect relay.
  - **What opens a card.** Every sign-in, device code or redirect, opens through one registry, `AuthFlows`. It refuses a URL that is not https to a public host name on port 443, that is longer than 4096 characters, or that has user info. A redirect flow also needs one loopback `http` `redirect_uri` with a port, and that port must belong to a process of the session right now. The bridge's own ports never count. A refusal is logged without the URL. Each flow gets a random 128-bit id and expires after 10 minutes. A session has one open flow, and a new one closes the old with `superseded`. The bridge has at most 4 open.
  - **What the bridge sends.** The posted URL must be `http` to `localhost`, `127.0.0.1` or `[::1]` as written, on the flow's port and path exactly, with the flow's `state` once when it had one, and with no user info, fragment, backslash, control character or encoded line break. The port is checked again. The flow moves to used in one step, so of two calls only one sends. Then one `GET` goes to the loopback address the port check found, with no DNS and no proxy, and only `Host`, `User-Agent`, `Accept` and `Connection: close`. The bridge reads the status line and nothing more, so a redirect from the tool is never followed. Connecting may take 3 seconds and the whole exchange 10. A refused connection leaves the flow open, up to three times.
  - **How it ends.** `auth_resolved` is `completed` for a 2xx or 3xx answer and `failed` otherwise, `expired` after 10 minutes, `superseded`, or `cancelled` when the session ends or the tool's port has been gone for two polls.
  - **What is kept.** The URL, its code and its query are never logged, stored or put in an error. Each call writes one audit line with the device, session, flow id, provider, port and outcome.
  - **Switch.** `RAFIQ_AUTH_RELAY=0` leaves out the route and opens no redirect flow.

### Previews

A preview lets your phone open a web page that a session serves on your server, such as a dev server. The decisions and their attack lists are in [ADR 0015](adr/0015-sign-in-relay-and-live-previews.md) and [ADR 0017](adr/0017-open-what-a-session-shows.md), which made previews open on demand.

- **Slots.** `RAFIQ_PREVIEW_SLOTS` lists `public:local` port pairs, for example `8443:18443,10000:18444,8444:18445,8445:18446`. Setup proposes those four when their local ports are free. You publish each one once with `tailscale serve --bg --https=8443 http://127.0.0.1:18443`. The bridge never runs `tailscale`. `RAFIQ_PREVIEW_HOST` is the `*.ts.net` name in preview URLs, and defaults to the only `*.ts.net` name in `RAFIQ_ALLOWED_HOSTS`. Without slots there are no previews, no preview events and no open route. The number of slots is the number of previews open at once. The bridge binds every slot's local port when it starts and holds it until it stops, so no other process can take a slot's port while the slot is idle. A slot whose port it cannot bind is skipped, with a warning that names `RAFIQ_PREVIEW_SLOTS` and the port. With no slot bound, previews are off, and the bridge still starts. An idle slot answers 503 with no body.
- **Detection.** For each session with a live process the bridge lists the ports its process tree listens on, every 2 seconds. Every session and every open sign-in share one look at the process table and the listeners, at most about a second old, so `ps` and `lsof` or `ss` run about once a second however many sessions are watched. A check before a connection or a sign-in callback always takes a fresh look. A session's watch that ends while the session lives starts again after 10 seconds, unless your server cannot list listeners at all. A port joins the session's list once seen in two polls in a row, and leaves once missing from two. Each change of the list your phone may open is sent as `session_ports_changed`, with each port's label and the id of the preview open on it, if any. It is sent again when a preview opens or ends on one of the ports. Changes the port watch sees go out at most once every 10 seconds per session: a change inside that time waits, and the list as it is when the time is up goes out, so a port that comes and goes cannot flood the log. A preview opening or ending goes out at once, so your phone shows it straight away. A restart clears the last list of every session, since the ports may be gone. A detected port takes no slot. Nothing is ever sent to a detected port to see what it is. The agent's own listener, Rafiq's own ports, and the callback port of a sign-in that is open, or whose redirect is being sent, are never offered.
- **Claiming a slot.** A slot is claimed only when your phone asks for a preview of a port. The bridge checks again at that moment that the port is eligible for that session, from a fresh look. Then the slot's proxy points at it, and the bridge emits `preview_available` with the URL (no ticket), the port and the label `<command> - <folder> - <port>`, such as `node - weather-app - 5173`: printable ASCII only, at most 60 characters. The folder is the last part of the process's working folder, read once per new port, and left out when it cannot be read or is `/` or your home folder (ADR 0019). A port with a preview already answers that preview. A port opened before the watch listed it keeps its preview for three polls. If the watch has not listed it by then, the bridge checks the port again: a port that is gone ends the preview, and one still listening waits another three polls. A port of another session is not eligible. When every slot is taken, the answer lists the previews that hold them, with when each was last used, and no preview is closed to make room.
- **Opening.** The app calls `POST /previews/{id}/open` and loads the URL it gets in the preview browser. The proxy checks the ticket at `/__rafiq/enter`, sets the cookie `__Host-rafiq_pv_<public port>` (`Secure; HttpOnly; SameSite=Strict; Path=/`), and redirects to the path the open request named, or to `/`. The path is checked when the ticket is issued: it starts with one `/`, has no backslash, no `#`, no dot segment and no control, space or non-ASCII character, does not start with `/__rafiq/`, and is at most 2048 characters. It is never logged. A ticket is 128 random bits, a cookie 256. The bridge keeps only their SHA-256, accepts a cookie for 12 hours, and never logs either. The app asks for a preview ticket only while the preview browser is on screen, and asks again when the ticket lapsed before it was loaded.
- **The proxy.** Every request must have `Host` equal to the preview's `<host>:<public port>` (421 otherwise), `Sec-Fetch-Site` of `same-origin` or `none`, no `Origin` but the preview's own, and the preview's cookie from a device that is active right now (403 otherwise). With `RAFIQ_TAILSCALE_LOGIN` set, the `Tailscale-User-Login` header must name it too. Then the proxy checks that the port still belongs to the session, at most once a second, and connects to it on loopback with no DNS and no proxy. It sends `Host: localhost:<port>`, rewrites the preview's own `Origin` to `http://localhost:<port>`, and drops the preview cookies, every `Tailscale-*`, `X-Forwarded-*` and `Forwarded` header, and hop-by-hop headers. A header name with `_` gets 400. A chunked body goes up with bare chunk sizes and no trailers. Each connection carries one request. Only `websocket` upgrades pass, for hot reload. On the way back it rewrites a `Location` on the dev port of `localhost`, absolute or protocol-relative, to the preview's origin, drops a `Set-Cookie` named `__Host-rafiq_*`, removes `Domain` from other cookies, and never follows a redirect. Limits: 64 client connections across every slot, 10 seconds from connecting to send the whole request head (408 after that), 10 minutes to send a request body, 32 upstream connections per preview, 16 KiB of request headers, 60 seconds to an answer, 5 minutes idle on a WebSocket or a streamed answer. A port check that cannot tell who owns the port, because a tool failed or timed out, gets 502 and the preview stays open.
- **Cookies of dev servers.** Browsers do not separate cookies by port. While the preview browser is open, the dev servers on every slot share one cookie jar: a cookie one dev server sets is sent to the others too. Rafiq's own cookie is per slot and checked on every request, so this does not let one preview into another. It does mean a dev server can read the cookies of another one you had open. The jar is wiped when the preview browser closes.
- **Ending.** A preview ends, with `preview_ended`, when its port is gone for two polls, its session has no live process, the proxy finds the port owned by another process (that request gets 502), you close it, it has had no request for 15 minutes, or the bridge stops. Only a request forwarded with a valid cookie, or a ticket swapped for a cookie, counts as use. A refused request does not, a refused ticket included, and neither do frames on a WebSocket already open, so a page left open in a pocket still ends. Its sockets, tickets and cookies go with it. The slot's port stays bound and answers 503 until the next preview. At start the bridge ends every preview its log still shows open.
- **Revoking.** Each proxied connection is registered under its device, so revoking the device closes its preview sockets, and its next request gets 403.
- **Audit.** Each open, each ticket swapped for a cookie and each ticket refused is a `Preview:` audit line with the device, session, preview, port and outcome. A refused ticket's outcome is its reason, such as `ticket_unknown` or `ticket_expired`, and at most 30 such lines are written a minute. Never a ticket, a cookie or a URL.

### Storage and security

- SQLite holds sessions, threads and the event log, plus two small summary tables (the newest message preview and the open approvals per session) written in the same transaction as each event.
- Tailscale ACLs restrict the bridge's port to your devices. Each phone has a device token of its own, checked against the device store on every request and every socket handshake. The `Host` header must be the bind address, `localhost` or a listed name (421 otherwise), and a request with a foreign `Origin` is refused, so a web page cannot reach the bridge through DNS rebinding. See [Devices and tokens](#devices-and-tokens) for pairing and revoking. See [ADR 0012](adr/0012-https-through-tailscale-serve.md), and [setup.md](setup.md) for the `tailscale serve` steps.
- The file API refuses paths outside the session's project root.
- With the approval lock on, answering an approval needs a Keystore key that works only within 30 seconds of a strong biometric check, including the fingerprint that unlocked your phone. Adding a fingerprint or face destroys the key and turns the lock off until you turn it on again.
- Push payloads carry ids and short status only.

For the vulnerability policy, see [SECURITY.md](../SECURITY.md).

## Android app

The app is native Kotlin and Jetpack Compose, installed directly (no Play Store). It is native because the cover screen, the fold posture and notification actions need platform APIs. See [ADR 0007](adr/0007-native-compose-for-fold-and-cover-screen-apis.md).

### Stack

| Concern | Choice |
|---|---|
| UI | Jetpack Compose |
| Socket | OkHttp WebSocket |
| Concurrency | Kotlin coroutines and Flow |
| Offline history | Room cache |
| Device token | Android Keystore |
| Approval check | BiometricPrompt and a Keystore key with a 30 s window |
| Fold posture | Jetpack WindowManager |
| Push | UnifiedPush through ntfy, see [ADR 0010](adr/0010-push-transport.md) |
| Content | Markdown and syntax highlighting, diff view, in-app browser |
| Release build | R8 shrinks and renames the code, and a baseline profile ships with it |

The release build runs through R8. `android/proguard-rules.pro` says what it keeps and why. Each GitHub release carries R8's mapping as `rafiq-<version>-mapping.txt`, so a crash report from any release can be mapped back to source. `android/src/main/baseline-prof.txt` lists the code that runs when you start the app, open a long session, scroll and watch a reply stream in. Android compiles that code ahead of time, so those paths do not start out interpreted. `scripts/perf/README.md` says how to record the profile again and how to check the minified wire format on an emulator.

### Screens

- **Session list:** status badges, inline approve and deny, filter chips and New session. While it is on screen the app asks `GET /sessions/summaries` every 5 seconds. Pulling the list down asks at once, and a line under the heading says how long ago the list it shows was asked for. A pull while the poll's request is on its way waits for that answer, so the line can read a moment older than the pull. The poll and a pull take turns, so an older answer never replaces a newer one, and a pairing change drops the list kept in memory.
- **Session view:** thread tabs, chat with tool-call cards, a pinned approval, and a composer with voice input and quick replies. The view model builds the chat list, steps grouped, off the main thread, and only when what the open thread's chat shows changed: its timeline, its conversation start and earlier conversations, a read of them, or the ports that keep cards out of the fold. The screen draws the rows it is given. Building it still costs time in proportion to the conversation ([issue 169](https://github.com/tatawurAI/rafiq/issues/169)).
- **Terminal:** the pane of a tmux session and a key row (see [Terminal](#terminal)).
- **Files and changes:** a session's project, read only. Changes lists what git sees since the last commit, staged or not staged, with each file's patch. Files browses the project's folders a page at a time, with a trail back up. One file opens at a time, in monospace with line numbers. Long lines wrap, or scroll sideways if you prefer, and a very long line continues on the next rows. Half folded, the file sits above the hinge and the lists below it. Files named like secrets, binary files and files over 1 MiB say so in plain words. A folder outside git shows Files only. If your server no longer accepts this phone, the screen offers Pair again. Open it from the session header, or from an edit card's "See the changes" link. The app only opens paths inside the session's project folder.
- **Sign-in and preview browsers:** sign-in and preview pages open in a browser inside the app, never in your phone's own browser. Both use one locked-down WebView. It has no JavaScript interface, no file or content access, no pop-ups, downloads or permission grants, and it cancels any page with a certificate error. Every navigation and request, service workers' included, is decided by a pure policy in `:client`. Both browsers block your server's own host, loopback addresses and private network hosts: IP literals, single-label names, and names under `.local`, `.internal`, `.lan`, `.corp`, `.home`, `.intranet`, `.localdomain`, `.private`, `.box`, `.arpa`, `.test`, `.example`, `.invalid`, `.onion` and `.ts.net`. The preview browser makes one exception, the preview's own origin.
  - The sign-in browser loads `https` on public hosts. It posts only a callback whose path and state match the sign-in URL's `redirect_uri` and state, to `POST /auth/{id}/callback`, instead of loading it. Any other navigation to the callback port is blocked. A sign-in that returns by form POST (`response_mode=form_post`) is not relayed, because your server relays only the GET a browser redirect makes. Screenshots and the recent-apps thumbnail are blocked while it shows.
  - The preview browser opens only the one-time ticketed URL from `POST /previews/{id}/open` and stays on the preview's origin. Scripts, styles and fonts may come from public `https` hosts. Frames from another origin are blocked. A link to another site is offered in your phone's browser after you tap it and confirm the address.
  - Leaving an in-app browser ends its page: the WebView is released and its store wiped, so coming back starts a sign-in over from its first page and asks your server for a new preview ticket.
  - The WebView's cookies, storage and cache are deleted when a browser opens and when it closes, after the WebView is destroyed. A browser the app could not close is wiped at the next start.
- **Links in a session:** a link you tap in Terminal, in a message, in a tool's output or in a notice goes through one pure function in `:client`, `classifyLink`, and the app asks before it opens anything. A public `https` page opens in your phone's own browser. `http://localhost:PORT`, `127.0.0.1`, `[::1]` or `0.0.0.0` with a port asks your server for a preview of that port, as Open on a port card does. A public `https` sign-in whose one `redirect_uri` is `http` to a loopback host with a port asks your server to start the sign-in (`POST /sessions/{id}/sign-in`), then opens the sign-in browser. Anything else is not opened, and the app says why without repeating the URL: other schemes, user info, your server's own host, other loopback spellings, and the private network hosts listed above. Every prompt offers Copy. A long-press on a link in a message or in a tool's output copies it the same way and opens nothing. In Terminal, the emulator keeps a long-press for selecting text, so a link is copied from its prompt. See [ADR 0017](adr/0017-open-what-a-session-shows.md).
- **Settings:** servers, agents, quick-reply macros and notification rules.

### Fold modes

| Fold mode | Job | Design |
|---|---|---|
| Closed (cover screen) | Triage without opening | A widget on the cover screen: one card per session, with status, last line, Deny, Approve and quick replies and voice for a session that is not waiting on you. |
| Open | Full work | The usual single-column screens. |
| Half-folded (Flex Mode) | Read on top, act below | The screen splits at the hinge, with an inert band over the crease. In a session, the conversation sits on top. The thread tabs, the pinned approval or the quick replies, and the composer sit below. Quick replies show only while no approval waits, and on a short bottom half the tabs give way before the approval shrinks. In the session list, the list sits on top, and the filter chips, the session that has waited longest and New session sit below. Terminal shows the pane on top and the key row and keyboard below. |
| Unfold transition | Continuity | Unfolding opens the session the cover screen last showed, at its latest event, when the rules below allow it. |

The app reads posture with Jetpack WindowManager. Only a fold that is half opened, horizontal and as wide as the window counts as Flex Mode (`flexHinge`). A flat, closed or vertical fold, or one that crosses only part of the window, keeps one column. The app handles the fold as a configuration change, so lists and timelines keep their place.

In a split, the keyboard only pushes the bottom pane up. While it is up, the session's bottom pane drops the tabs, the quick replies and the pinned approval, and the conversation shrinks to fit.

#### Cover-screen widget

The widget is a Glance app widget. A Samsung `meta-data` entry offers it on the Galaxy Z Flip's Flex Window. Other phones ignore that entry.

- **Cards.** One card per session, with the ones that need you first, then errors, then working sessions. It shows up to 6 cards and counts the rest.
- **Locked.** While the phone is locked or its screen is off, the widget shows only what a lock-screen notification shows: "An agent needs you" or a plain prompt to unlock. No session name, line or command.
- **Buttons.** Deny answers in place from the live approval and needs no unlock, as Deny from a notification does. Every other button asks Android to unlock first. Approve opens the same Approve screen as a notification, and nothing is answered until you choose there.
- **Replies.** Quick replies are a fixed set, "Yes, go ahead" and "Run the tests", plus a voice reply that you confirm with Send. A card shows them only when no approval waits and the agent is not working.
- **Rechecking the lock.** After the cards change, the widget checks the lock again 20 seconds later, then once a minute while the same cards show.

[SECURITY.md](../SECURITY.md) describes the known limit of this check.

#### Unfold continuity

While the main screen is off, the widget records the session it shows. It stores a session id and a time, never text. It refreshes the time at most once a minute while the same card stays on top, and writes at once when the top card changes or you tap a card.

When you unfold, Rafiq opens that session at its latest event if all of these hold:

- The record is less than two and a half minutes old, and newer than when the app last left the main screen. The app keeps that time on disk, because Android often stops the process while the phone is closed.
- No notification or card Open asked for a session. An explicit open wins.
- You are on the session list or on that same session. It never opens over a draft, Settings, a new session or hook setup.
- Over another session it opens the target only for a card you tapped within the same window, and Back returns to the session you were in.

An approval on the card waits for your tap in the session. The unfold never answers it. Rafiq is the app you come back to only if it was on the main screen when you closed the phone.

### Visual design

The app is dark first. Touch targets are at least 44dp. Colours come from theme tokens, never from literals in a composable.

| Token | Value |
|---|---|
| Ground | `#15191B` |
| Surface | `#1E2426` |
| Border | `#2A3234`, `#3F4A4C` |
| Text | `#F7F6F3` |
| Muted text | `#A8B0AD`, `#D8DCDA` |
| Accent | `#3FD9BC` |
| Needs you | `#F2B84B` |
| Deletion | `#F2777A` |

Type: Archivo for headings (600 and 700), IBM Plex Sans for body text, IBM Plex Mono for labels and code. Font licences are in [THIRD_PARTY_NOTICES.md](../THIRD_PARTY_NOTICES.md).

## Chat for tmux sessions

The Claude reader (`bridge/.../tmux/reader/`) gives a tmux session running Claude Code a real Chat, as [ADR 0013](adr/0013-agents-in-tmux.md) decides. It observes the agent and writes the same events an ACP session writes, so the app cannot tell the two apart.

**Input.** Each hook call arrives on the hook channel with the pane id, the agent's process id and the tmux socket from `$TMUX`. The reader routes it to the allowed tmux session that owns the pane. It drops a call from another tmux server, from a pane not in an allowed session, and from an agent process that does not run inside the pane, since pane ids repeat across servers and are reused once a pane closes. A record path from a hook is read only when it resolves inside Claude Code's folder of records and is a regular file, never through a link. Every Claude pane in a session is followed: the first one found is the main thread, and each other one gets a thread of its own. The tmux source's scan finds Claude panes that sent no hook yet, and rebuilds the mapping after a restart from `tmux list-panes`, the process tree and `claude agents --json`.

**Mapping.** `UserPromptSubmit` starts a turn, `PreToolUse` and `PostToolUse` or `PostToolUseFailure` give tool cards, `PostToolBatch` gives the steps that were refused, and `Stop` ends the turn. Replies come from `MessageDisplay` batches, as Markdown. Hooks run side by side, so a step's card waits up to 250 ms and text written before the step shows first. Each subagent gets a thread of kind `subagent`, opened by `SubagentStart` and keyed by `agent_id`. Tool events that carry an `agent_id` go to that thread, and its reply comes from `SubagentStop`. While a subagent works after the turn ends, the main thread stays `working`. A `Stop` shows as working every subagent its `background_tasks` lists as running, including one the bridge never saw start, and settles any it no longer lists. An exit or a closed pane settles the rest. A bridge restart keeps a working subagent working. Progress goes out as `turn_progress`. An Esc at the desk sends no `Stop`, so the agent's own status (`busy`, `waiting`, `idle`) ends that turn, and also shows a dialog at the desk that no phone approval covers. Claude Code also reports `busy` while background work runs after a turn, such as a background command or monitor. So while the status is `busy`, the reader reads the screen to tell the two apart ([ADR 0018](adr/0018-busy-between-turns.md)): a spinner line above the input box or `esc to interrupt` in its footer means a turn runs. With no turn open, a running screen starts one, for a turn the hooks missed, and `busy` alone starts none. With a turn open, two polls in a row with no sign of a turn and a footer that counts background work, such as `1 shell`, end it, for an Esc during background work. An unclear screen changes nothing. The screen is read at most once per status poll, only while one of these rules could apply, and the text is matched in memory and dropped. Every session's status poll shares one run of `claude agents --json` that is at most a second old, so several busy sessions cost one run a second, not one each. The send guard always asks afresh. Output that keeps changing on the screen is still not read as progress, since it gives false alarms while the agent waits for you. Only these signs count.

**A new conversation in the pane.** When a pane moves from one Claude Code session id to another (`/clear`, a fresh `claude` after the last one exited, `--resume`), the reader ends the old turn, flushes held cards, settles the old subagents and appends `conversation_started` on the pane's thread, before any backfill from the new record. It does so only when the thread already has chat. A pane first heard of mid-conversation gets none. After a bridge restart the pane's last id is not known, so only a `SessionStart` hook with the source `startup`, `clear` or `resume` marks one, and the log says whether the thread has chat. A compaction never does. A `SessionEnd` never binds the pane, and a late hook from a session the pane has left never takes it back. A pane promoted to the main thread marks one on it too ([ADR 0021](adr/0021-a-new-conversation-folds-the-old-chat.md)).

**The record and the drift check.** One second after `Stop`, the reader checks that the reply it showed is the agent's own final text. If batches were missed, it fills them from the agent's session record, and failing that from the `Stop` event, with a `chat_incomplete` note. The record is read only from a saved byte offset: after a bridge restart it fills exactly the gap, and on first attach it starts near the end. The offsets are kept in `reader/record-offsets.json` in the data directory, each with the newest event `seq` at the time, so a restart skips only the replies the earlier run showed after its last read. Two known limits: a reply shown live while the record had not caught up yet can show twice after a restart, and the restart looks back over at most the newest 500 events. A recorded session (`bridge/src/test/resources/claude-reader/`, placeholders only) is replayed through the reader by a test, which breaks when a Claude Code release changes the shapes the reader relies on.

**Approvals.** A `PermissionRequest` is held while a phone may answer it, and matched to its step by tool name and input. It settles exactly once: a phone answer, the desk answering first (the step ran, or the turn moved on, so it is withdrawn), the deadline of a day less a minute (the installed hook waits a day, 86400 s), the hook disconnecting, or the revocation of any paired device (the last three go back to the desk). At most 3 per session and 10 in all wait for a phone. A question from `AskUserQuestion` carries its questions in `approval_request.questions`, so no screen answers it with one tap. One question with a single choice offers its labels as options. Any other set offers the option `answers`, and `POST /approvals/{id}` sends every answer with it, each question's text mapped to a label, or to labels joined by ", " for a multiple choice. The bridge refuses answers that miss a question or name a label the question does not have. The card carries the full command, its line count, the settings that change what it does (`dangerouslyDisableSandbox`, `run_in_background`, `timeout`) and the rule "allow for this session" adds. For a command that rule is the exact command, `Bash(<command>)`. Claude Code's own suggestion is not used, since it can be a prefix rule that allows more than you saw, and a command with `*`, several lines or a `)` gets no rule. Any other tool gets a rule for every call of that tool, and the option's label says so. The plain description an older app shows ends with the line count or "(cut)".

**The send guard.** The bridge types only when the agent takes input, no dialog is open, and the input box is empty. The agent takes input when it is `idle`, or `busy` with no turn open by the hooks and a screen that shows no turn running, which means background work ([ADR 0018](adr/0018-busy-between-turns.md)). The input box, read with `capture-pane`, is the pane text the send guard reads, with the lines around it while the status is `busy`. Control characters other than tab and newline are removed. The text goes in through a uniquely named paste buffer as a bracketed paste, and Enter is a separate key. Right before Enter the bridge checks again that the agent takes input and still runs in the pane, that no phone approval for the pane is open, and that the input box holds the pasted text, so a dialog that opened meanwhile never takes the Enter. A waiting prompt belongs to the phone that sent it: revoking the phone drops it, and after 10 minutes it is given up. A refused prompt is in the audit log with its code and the hash of its text. Delivery is confirmed by `UserPromptSubmit`, or for a `!` line or a slash command by the input box clearing. A prompt sent while a turn runs waits in the bridge, as `queued`, and is typed when the turn ends. Every prompt that reaches the agent, from the phone or the desk, becomes a `message` from you with the id `user:<agent session id>:<prompt id>`. The hook and the record carry the same prompt id, so a backfill never shows a prompt twice. A `!` line or a local command has no prompt id, and its message has the id `user:<client id>`. The message is in the log before the `delivered` event. Revoking any device, including one paired after an approval was raised, sends waiting approvals back to the desk.
