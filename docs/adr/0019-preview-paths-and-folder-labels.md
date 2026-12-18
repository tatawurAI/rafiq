# 0019. Preview paths and folder labels

## Status

Accepted, 2026-12-18, by the maintainer. Proposed 2026-12-17. Amends two parts of [ADR 0015](0015-sign-in-relay-and-live-previews.md): the label of a port, and the redirect after the ticket swap at `/__rafiq/enter`. Builds on [ADR 0017](0017-open-what-a-session-shows.md). Every other rule of ADR 0015 and ADR 0017 stays as written.

## Context

A preview always lands on `/`. Many dev servers are APIs with nothing at `/`, so opening one on your phone shows the dev server's own "404 Not Found". To see `/api/health` or `/docs` you had no way in short of a link on the root page.

A port's label is `<command name> on port <n>`. Two dev servers of one project, or one in each of two projects, read `node on port 5173` and `node on port 3000`. The label does not say which project each one serves.

## Decision

### 1. A preview opens at a path

`POST /previews/{id}/open` takes an optional body, `{"path": "/api/health?full=1"}`. An empty body, `{}` or a null `path` means `/`, so an app that sends no path keeps working. The app's preview sheet has an address bar for it.

The bridge accepts the path only when all of these hold:

- it starts with `/`, and not with `//` or `/\`;
- it has no backslash anywhere;
- every character is printable ASCII other than space. The app percent-encodes any other character as UTF-8 before it sends the path, so a link to `/café` still opens. The bridge refuses a raw one;
- it has no `#` fragment;
- it has no `.` or `..` segment, also when percent-encoded;
- it does not start with `/__rafiq/`, the proxy's own paths;
- it is at most 2048 characters.

Anything else answers 400 `invalid_preview_path`, and the answer does not repeat the path. A body over 16 KiB answers 413 `payload_too_large`.

The ticket remembers the path, alongside its preview and device. It is still single use and valid for 60 seconds. `/__rafiq/enter` then answers `303` with `Location: <path>` in place of `/`.

**Why no open redirect.** A path that starts with one `/`, is not `//` or `/\`, and has no backslash holds no scheme and no host. A browser resolves it against the preview's own origin. So the redirect can only land on the page the ticket already opens. Control characters and spaces are refused, so the `Location` header cannot be split. Dot segments are refused, so a path cannot resolve to `/__rafiq/` after the browser normalises it.

The path is never logged or audited, because a query can carry a token. The audit line of the open route is unchanged: device, session, preview id, port and outcome.

### 2. A label names the folder

The label is `<command> - <folder> - <port>`, for example `node - weather-app - 5173`. The folder is the last part of the listening process's working folder. It is left out, as `<command> - <port>`, when the folder cannot be read, or is `/` or your home folder, which a server started from a new shell would show.

ADR 0015's rule for the label holds: untrusted text, printable ASCII only, at most 60 characters. Other characters are dropped. So the parts are joined by ` - `, not a middle dot. When a folder name does not fit, it is cut and ends in `..`. The command name is cut to 24 characters when a folder follows it. The port is never cut.

How the bridge reads the folder:

- On macOS, one `lsof -a -p <pid,...> -d cwd -Fn` for every new port of a poll. It runs like the other listing tools: by absolute path, with a clean environment, within 3 seconds and 1 MiB of output.
- On Linux, the `/proc/<pid>/cwd` link.

A port is looked up once, by its pid and port, and the answer is kept, so the two-second poll runs no tool for ports it has seen. Nothing reads a file inside the folder, and nothing sends a byte to the port.

### Unchanged

The address bar opens a path on a preview the session already has. Which ports a session may open stays as ADR 0015 and ADR 0017 say: only the session's own eligible ports.

## Consequences

- You can open an API's health route or a docs page directly, from the preview sheet.
- Two servers of one command are told apart by their project folder.
- The label shows the name of a folder on your server. It already showed the process name, and both stay inside the session's own events.
- The open route reads a small body, and the ticket store holds one more short string per ticket.
- On macOS, the bridge runs `lsof` once more for each poll that finds a new port.
