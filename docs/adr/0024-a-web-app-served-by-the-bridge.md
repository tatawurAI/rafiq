# 0024. A web app served by the bridge

## Status

Proposed, 2026-12-23. Amends:

- [ADR 0002](0002-one-gradle-build-for-protocol-bridge-and-app.md) and [ADR 0003](0003-kotlin-on-both-ends-with-a-shared-protocol-module.md): the build gains a TypeScript project and a JavaScript target.
- [ADR 0006](0006-tailscale-only-network-with-a-per-device-token.md): a browser is a paired device whose token lives in a cookie.
- [ADR 0010](0010-push-transport.md): browsers get Web Push through the browser's own push service.
- [ADR 0011](0011-a-pure-kotlin-client-module-for-app-logic.md): `:client` becomes multiplatform.
- [ADR 0015](0015-sign-in-relay-and-live-previews.md): the preview proxy strips the web cookie, and the relay takes a pasted callback address.

Tracked in issue #165, with this decision in #153.

## Context

Rafiq runs and steers sessions on your server from your phone. At a laptop on the same tailnet, you want the same thing in a browser: the session list, chat, the terminal, approvals and notifications. It should feel like a web page, not like a phone app in a window.

Three facts shape the decision:

1. **The chat logic is the hard part, and it already exists once.** `:protocol` and `:client` hold it, in plain Kotlin with no Android code: the reducer, catch-up by `seq`, the draw-once load (ADR 0020, ADR 0022), conversation folds (ADR 0021) and what the app keeps in memory (ADR 0023). A second copy in another language would drift, whatever tests sit between them.
2. **A browser is a softer place for a secret than the app.** Any script that runs on the page's origin can read what the page stores. Previews are code an agent wrote, and they are served from the same host name on other ports. Cookies are shared across the ports of one host.
3. **The two things you most often need to open are a local web page a session serves, and a sign-in that redirects to `localhost`.** Examples are a dev server, and `aws sso login`, `gh auth login --web` or `claude /login`. An iframe cannot show most real sites. A browser on your laptop reaches `localhost` on your laptop, not on your server.

## Decision

### Shape

- The repository gains a `web/` project: TypeScript, built with Vite, with React for the UI.
- The Gradle build runs the web build, with a pinned Node.js version, and packs its output into the bridge's resources. `rafiq-bridge` still ships as one archive, and the web app is part of it.
- The bridge serves the web app's static files at `/` without a token, as it serves `/dev` today. Every API route keeps its checks.
- The web app is laid out for a laptop:
  - The session list on the left.
  - The chat in the middle.
  - The terminal beside the chat, or swapped in with one toggle, a choice kept per session.

### One copy of the chat logic

- `:protocol` and `:client` become Kotlin Multiplatform modules with two targets: `jvm`, for the phone and the bridge, unchanged, and `js`, for the browser, built with the IR compiler as ES modules.
- The few JVM-only calls in common code get common replacements:
  - `java.net.URI`, `URLDecoder` and `IDN`.
  - The `java.util.concurrent` atomics and maps.
  - The `synchronized` lock in `SessionFolds`.
  - The `java.io` streams.
- The sync code already talks to ports, such as `EventStore` and the bridge API. The JS side supplies its own:
  - `fetch` and the browser `WebSocket`.
  - An `EventStore` that starts in memory and can move to IndexedDB.
- A small exported interface (`@JsExport`) is the only way the TypeScript code reaches the logic. Its calls are along the lines of `pair`, `sessions`, `openSession`, `send`, `answer` and `close`.
  - It hands the UI plain, read-only objects and callbacks. It never hands over coroutines or Kotlin collections.
  - Its generated `.d.ts` file types the web build.
- No chat rule is written in TypeScript. The UI renders state and sends intents.
- The existing `:client` tests run on both targets wherever the code is common. CI fails when the Kotlin/JS output grows past a size budget, 1 MB gzipped to start.

### A browser is a paired device

- **Pairing.** A browser pairs with a code from `rafiq-bridge pair`, as a phone does. `POST /pair` gains an additive `client` field, and the device list shows the browser as one. Revoking it ends its access on its next request, because the device store is checked on every request (ADR 0006).
- **The cookie.** The bridge sets the token as `__Host-rafiq_web` with `Secure; HttpOnly; SameSite=Strict; Path=/`. No page script can read it. The phone's `Authorization: Bearer` path is unchanged.
- **Every cookie request is checked:**
  - **Fetch metadata.** `Sec-Fetch-Site` must be `same-origin`, or `none` for a top-level navigation to a static page. `same-site` is refused. Cookies do not isolate ports, so this is what stops a preview on another port of the same host from using the cookie.
  - **Origin.** It must be the bridge's own origin, as today (`BridgeSecurity`), on every request that carries one, including the WebSocket upgrade.
  - **CSRF.** Every state-changing request and the WebSocket upgrade carry a CSRF token in the `X-Rafiq-CSRF` header, or as a `Sec-WebSocket-Protocol` value for the upgrade. The page gets the token from `GET /web/session` and keeps it in memory. The token is bound to the device, so a stolen one is no use without the cookie.
- **Content Security Policy.** The web app is served with a strict policy:
  - `default-src 'self'`, with no inline script and no third-party origins.
  - `connect-src` limited to its own origin.
  - `frame-ancestors 'none'`.
- **Tailscale login.** `RAFIQ_TAILSCALE_LOGIN` applies to browser requests as it does to phones (ADR 0012).
- **At the door.** The phone's biometric check, guarding Terminal and approvals (ADR 0013), has a web twin: WebAuthn user verification on the bridge's origin, with Touch ID, Windows Hello or a security key. It is the same setting with the same windows. A browser without an authenticator cannot turn the gate on.

### Previews in their own tab

- A port or preview opens in a new browser tab, never in an iframe. The web app calls `POST /previews/{id}/open`, as the app does, and opens the one-use ticket URL it returns. The preview keeps its own origin, `https://<host>:<slot port>`, and every rule of ADR 0015, ADR 0017 and ADR 0019.
- The browser sends `__Host-rafiq_web` to preview ports too, because cookies are shared across ports. So the preview proxy removes it before forwarding to the dev server, as it removes its own `__Host-rafiq_pv_*` cookie. A dev server never sees the web token. The fetch-metadata check above stops a preview's page from using the cookie against the bridge.

### Sign-ins, in order of preference

1. **A device code.** When a tool shows a code, the web app shows the sign-in card with the URL and the code, as the app does. Where a tool offers both flows, the card says how to get a code, for example `aws sso login --use-device-code`.
2. **Paste back the address.**
   - **The problem:** a redirect to `localhost` lands on a dead `http://127.0.0.1:<port>/...` page on your laptop.
   - **The fix:** the sign-in card offers a box to paste that address into. The bridge checks it before relaying it: the host must be a loopback name, and the port and path must match a sign-in that is waiting. It then delivers the address to the waiting tool, exactly as the phone's relay does (ADR 0015, ADR 0017).
   - **Handling:** the address is a credential. It is never logged or stored, and no class that holds it prints it.
3. **A Chrome extension**, later, in issue #163.
   - **What it does:** while a sign-in waits, it sends navigations to `127.0.0.1:<that port>` and `localhost:<that port>` to the bridge's relay, and only those, so nothing has to be copied.
   - **How it learns the port:** from the web app, by messaging limited to your bridge's origin.
   - **What it can reach:** it asks for no host access beyond loopback and your bridge.
   - **Review:** its details get a security review before it ships.

A browser on your server, streamed into the page, is not part of this decision. Issue #164 explores it for the pages these three cannot reach.

### Notifications

- The web app registers a service worker and subscribes with the browser's Push API, with a VAPID key pair that the bridge generates and keeps in its data folder.
- The bridge sends to the browser's push service exactly as it sends to a UnifiedPush endpoint. The message is encrypted with RFC 8291 and holds ids and a kind only.
- The push service sees neither. A click opens the session.
- This is the same transport as ADR 0010 with a different distributor: the browser's own. It needs no service run by the Rafiq project.

### What stays the same

- **The protocol and API routes.** They change only additively: the `client` field on `POST /pair`, `GET /web/session`, a route for the pasted callback, and the web push subscription.
- **The phone.** Its token storage and its checks are unchanged.
- **The tailnet.** It stays the network boundary. The bridge stays on `127.0.0.1` behind `tailscale serve`.

## Consequences

- Fixes to the chat logic reach your phone and the web app in the same change. Nobody writes a rule twice.
- `:client` and `:protocol` must stay inside what Kotlin Multiplatform's common code allows. Platform code goes behind `expect`/`actual` or a port. Room, OkHttp, the Keystore and Compose stay in `:android`.
- The build and CI need Node.js and a JavaScript toolchain. The release job builds the web app with no secrets in its environment, as it builds the APK now.
- The web app downloads the Kotlin runtime and the JSON library with the logic, about 0.5 to 1 MB gzipped, which the size budget tracks.
- The bridge serves a second kind of client, and the cookie path is new attack surface. The fetch-metadata, Origin and CSRF checks, and the cookie stripping in the preview proxy, are what hold it. Each one gets tests, listed in issue #156.
- A sign-in that redirects to `localhost` needs one paste until the extension ships.

## Alternatives considered

**A TypeScript reducer kept in step with shared fixtures.** A web-native UI over its own logic. Rejected: two copies of the chat rules, which fixture tests can only catch drifting after the fact.

**The bridge folds for each browser and sends screen state.** No logic in the browser at all. Rejected:

- It needs a new wire format for screen-state updates.
- It holds memory on the bridge for every open browser view.
- The phone and the web would get their state in two different ways.

**Compose for Web over the same modules.** The same UI as the phone. Rejected by the maintainer in favour of a web-native feel. It also downloads several megabytes before the first frame.

**The token in `localStorage`, sent as a bearer header.** Simpler, but any script on the page could read it, and a previewed app is one bad redirect from being such a script.

**Previews in an iframe.** Most real sites refuse to be framed, and a framed preview is harder to keep on its own origin. A new tab shows the page as it is, with your browser's own devtools.

**A streamed server browser as the main way to open pages.** It reaches everything your server can, but passkeys, security keys and your laptop's existing sign-ins cannot reach it, and it puts a whole browser behind a web page. It stays a spike, in issue #164.

## Open questions

- Whether the web app keeps a cached history in IndexedDB from the start, or starts in memory only. In memory is enough on a tailnet, and IndexedDB can follow without changing this decision.
- How the Chrome extension is distributed: the Chrome Web Store, or an unpacked build from the release page. This is decided in issue #163.
