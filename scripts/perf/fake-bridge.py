#!/usr/bin/env python3
"""A fake Rafiq bridge that replays one fixed long session, so every performance run sees the same load.

It speaks only what the app uses to pair, list sessions, load a session and follow it live. It keeps the events in
memory, so a restart is a clean slate. Standard library only.

Two ports:

* The bridge port (default 8741) is what the app talks to. Put `tailscale serve` in front of it, or pass --cert and
  --key to serve HTTPS yourself.
* The control port (default 8742, loopback only) is for scripts/perf/run.sh: `POST /perf/stream?seconds=60` starts a
  60 s streamed reply with two busy subagents, `POST /perf/reset` drops everything streamed so far, and
  `POST /perf/fresh` gives the session a new id so the app has no cached copy of it.

With --extras, for a smoke test of a release-like build rather than for timing: the session has a Terminal served by
a fake pane, and `POST /perf/extras` adds one of each event the fixture otherwise lacks (an approval, a sign-in, a
preview, open ports, a changed file, an image and a note that Chat may be incomplete).

The events follow the shape of client/src/test/.../LongSession.kt. If the wire protocol changes, the app stops
decoding them: run the emulator smoke test in scripts/perf/README.md after a protocol change.
"""

import argparse
import base64
import gzip
import hashlib
import json
import random
import ssl
import struct
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

START_MS = 1_765_584_000_000
PAIR_CODE = "ABCD-EFGH"
TOKEN = "perf-token-" + "0" * 32
MAX_EVENTS_PER_ANSWER = 20_000
MAX_BYTES_PER_ANSWER = 8 * 1024 * 1024
WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
TERMINAL_WS_PROTOCOL = "rafiq.term.v1"
# Set by --extras: the session offers a Terminal, and the fake pane behind it answers.
TERMINAL = False
# A 1x1 PNG, for the image in the extras.
PIXEL_PNG = (
    "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg=="
)
WORDS = (
    "forecast parser units hourly wind speed cache window request response token session thread render list "
    "builder module config value result error retry timeout buffer stream frame index state"
).split()


class Log:
    """The session's events, with a condition so live sockets wake when one is appended."""

    def __init__(self, count, output_chars, conversations):
        self.cond = threading.Condition()
        self.session_id = "ses_long"
        self.generation = 0
        self.count = count
        self.output_chars = output_chars
        self.conversations = conversations
        self.base = []
        self.events = []
        self.reset()

    def reset(self):
        with self.cond:
            if not self.base:
                self.base = build_fixture(self.count, self.output_chars, self.conversations, self.session_id)
            self.events = list(self.base)
            self.cond.notify_all()

    def fresh(self):
        """A new session id, so the app has nothing cached for it."""
        with self.cond:
            self.generation += 1
            self.session_id = "ses_long_%d" % self.generation
            self.base = build_fixture(self.count, self.output_chars, self.conversations, self.session_id)
            self.events = list(self.base)
            self.cond.notify_all()

    def append(self, payload):
        with self.cond:
            seq = len(self.events) + 1
            self.events.append(event(self.session_id, seq, payload))
            self.cond.notify_all()

    def after(self, seq):
        with self.cond:
            return self.events[seq:]


def event(session_id, seq, payload):
    return {"session_id": session_id, "seq": seq, "ts_ms": START_MS + seq, "payload": payload}


def session_json(session_id, status="done", updated=1):
    return {
        "id": session_id,
        "agent": "claude-code",
        "project_path": "/work/weather-app",
        "title": "weather-app",
        "status": status,
        "created_at_ms": START_MS,
        "updated_at_ms": START_MS + updated,
        "terminal": TERMINAL,
    }


def message(mid, thread, role, text, streaming=False):
    return {
        "type": "message",
        "id": mid,
        "thread_id": thread,
        "role": role,
        "content": [{"type": "markdown", "markdown": text}],
        "streaming": streaming,
    }


def tool_call(tid, thread, status, output=None):
    payload = {
        "type": "tool_call",
        "id": tid,
        "thread_id": thread,
        "kind": "read",
        "input_summary": "Read " + tid,
        "status": status,
    }
    if output is not None:
        payload["output"] = output
    return payload


def progress(thread, phase, step=None):
    payload = {"type": "turn_progress", "thread_id": thread, "phase": phase}
    if step is not None:
        payload["current_step"] = step
    return payload


def status(thread, state):
    return {"type": "status_changed", "thread_id": thread, "state": state}


def thread_json(thread_id, session_id, state, parent="main"):
    return {
        "type": "thread_updated",
        "thread": {
            "id": thread_id,
            "session_id": session_id,
            "parent_thread_id": parent,
            "kind": "subagent",
            "title": thread_id,
            "status": state,
        },
    }


def outputs(chars):
    """Eight fixed tool outputs of `chars` characters each, made of the same word list every run."""
    rng = random.Random(7)
    pool = []
    for _ in range(8):
        text = []
        size = 0
        while size < chars:
            line = " ".join(rng.choice(WORDS) for _ in range(rng.randint(4, 12))) + "\n"
            text.append(line)
            size += len(line)
        pool.append("".join(text)[:chars])
    return pool


def build_fixture(count, output_chars, conversations, session_id):
    pool = outputs(output_chars)
    payloads = [
        {"type": "session_updated", "session": session_json(session_id)},
        {
            "type": "thread_updated",
            "thread": {"id": "main", "session_id": session_id, "kind": "main", "title": "main"},
        },
    ]
    per_conversation = max(1, count // conversations)
    conversation = 0
    turn = 0

    def tool(thread, tid):
        out = pool[(hash_int(tid)) % len(pool)]
        return [
            tool_call(tid, thread, "in_progress"),
            progress(thread, "running_step", "Read " + tid),
            tool_call(tid, thread, "completed", out),
        ]

    while len(payloads) < count:
        if len(payloads) >= (conversation + 1) * per_conversation and conversation < conversations - 1:
            conversation += 1
            payloads.append({"type": "conversation_started", "thread_id": "main", "reason": "clear"})
        payloads.append(message("user:%d" % turn, "main", "user", "Make step %d faster." % turn))
        payloads.append(status("main", "working"))
        payloads.append(progress("main", "working"))
        for i in range(4):
            payloads += tool("main", "tool:%d:%d" % (turn, i))
        if turn % 12 == 11:
            sub = "sub:%d" % turn
            payloads.append(thread_json(sub, session_id, "working"))
            for i in range(3):
                payloads += tool(sub, "tool:%s:%d" % (sub, i))
            payloads.append(message("agent:" + sub, sub, "agent", "Looked into step %d." % turn))
            payloads.append(thread_json(sub, session_id, "done"))
        payloads.append(message("agent:%d" % turn, "main", "agent", "Step %d is faster now." % turn))
        payloads.append(progress("main", "idle"))
        payloads.append(status("main", "done"))
        turn += 1
    return [event(session_id, i + 1, p) for i, p in enumerate(payloads)]


def extras(session_id):
    """One of each event kind the long fixture lacks, so a smoke test sees every card the app can draw."""
    return [
        {
            "type": "message",
            "id": "agent:extras",
            "thread_id": "main",
            "role": "agent",
            "content": [
                {"type": "text", "text": "Here is the chart you asked for."},
                {"type": "image", "uri": PIXEL_PNG, "mime_type": "image/png", "alt_text": "A chart"},
            ],
        },
        {"type": "file_changed", "path": "src/forecast.kt", "change_type": "modified", "git_status": " M"},
        {"type": "session_ports_changed", "ports": [{"port": 3000, "label": "node on port 3000", "preview_id": "p-1"}]},
        {
            "type": "preview_available",
            "id": "p-1",
            "url": "https://localhost:8741/preview/",
            "label": "weather-app",
            "port": 3000,
        },
        {
            "type": "auth_required",
            "id": "au-1",
            "provider": "example-provider",
            "kind": "device_code",
            "url": "https://login.example.com/device",
            "code": "ABCD-1234",
        },
        tool_call("tool:extras", "main", "pending"),
        {
            "type": "approval_request",
            "id": "a-1",
            "tool_call_id": "tool:extras",
            "description": "Run the test suite",
            "options": [
                {"id": "o-1", "kind": "allow_once", "label": "Allow once"},
                {"id": "o-2", "kind": "deny", "label": "Deny"},
            ],
            "detail": {"text": "./gradlew test", "line_count": 1},
        },
        {"type": "chat_incomplete", "thread_id": "main", "reason": "reply_mismatch"},
        status("main", "waiting_on_you"),
        {"type": "session_updated", "session": session_json(session_id, "waiting_on_you", 1)},
    ]


def pane_screen(rows):
    """The fake pane's screen: a prompt and a few coloured lines, one row per line."""
    lines = ["\x1b[1;32mweather-app\x1b[0m $ ./gradlew test", "> Task :test", "\x1b[32mBUILD SUCCESSFUL\x1b[0m in 4s"]
    return ("\r\n".join(lines + [""] * (rows - len(lines)))).encode()


def hash_int(text):
    return int(hashlib.md5(text.encode()).hexdigest()[:8], 16)


REPLY_BLOCKS = [
    "### Findings\nThe forecast API reports units in three places. The parser reads two of them directly, and the "
    "hourly view reads the third through an old helper.\n\n",
    "- `forecast/Units.kt` now holds the canonical values\n- `Parser.kt` duplicated them for wind speed\n"
    "- `hourly/Legacy.kt` still calls the old API\n\n",
    "```kotlin\nfun speed(raw: Double, unit: Unit): Double =\n    when (unit) {\n        Unit.MPH -> raw\n"
    "        Unit.KPH -> raw / 1.609\n    }\n```\n\n",
    "Point the parser at the new module, then decide what happens to the old helper. **Keep** the helper only if "
    "another module still calls it; `grep` shows two callers, both in tests.\n\n",
    "1. Move the constants\n2. Update the two callers\n3. Delete `Legacy.kt`\n\n",
    "| Unit | Factor |\n|---|---|\n| mph | 1.0 |\n| kph | 0.621 |\n\n",
]


def reply_text(chars):
    out = []
    size = 0
    i = 0
    while size < chars:
        block = REPLY_BLOCKS[i % len(REPLY_BLOCKS)]
        out.append(block)
        size += len(block)
        i += 1
    return "".join(out)[:chars]


class Streamer:
    """One 60 s style turn: a long markdown reply in small deltas, and two subagents that keep running tools."""

    def __init__(self, log, chars_per_second, chunk_chars=8):
        self.log = log
        self.rate = chars_per_second
        self.chunk = chunk_chars
        self.busy = threading.Lock()

    def start(self, seconds):
        if not self.busy.acquire(blocking=False):
            return False
        threading.Thread(target=self.run, args=(seconds,), daemon=True).start()
        return True

    def run(self, seconds):
        try:
            self.turn(seconds)
        finally:
            self.busy.release()

    def turn(self, seconds):
        log = self.log
        sid = log.session_id
        text = reply_text(int(self.rate * seconds))
        log.append({"type": "session_updated", "session": session_json(sid, "working", len(log.events))})
        log.append(message("user:stream", "main", "user", "Explain the unit changes."))
        log.append(status("main", "working"))
        log.append(progress("main", "writing"))
        for name in ("sub:stream-a", "sub:stream-b"):
            log.append(thread_json(name, sid, "working"))
        log.append(message("agent:stream", "main", "agent", "", streaming=True))
        pool = outputs(1500)
        deadline = time.monotonic() + seconds
        sent = 0
        tick = 0
        interval = self.chunk / self.rate
        while sent < len(text):
            piece = text[sent : sent + self.chunk]
            log.append(
                {"type": "message_delta", "message_id": "agent:stream", "thread_id": "main", "text": piece}
            )
            sent += len(piece)
            tick += 1
            # A subagent tool call about every 2 s each, so the tabs and cards change while the reply grows.
            if tick % max(1, int(2 / interval)) == 0:
                for name in ("sub:stream-a", "sub:stream-b"):
                    tid = "tool:%s:%d" % (name, tick)
                    log.append(tool_call(tid, name, "in_progress"))
                    log.append(tool_call(tid, name, "completed", pool[tick % len(pool)]))
            time.sleep(interval)
            if time.monotonic() > deadline + 5:
                break
        log.append(message("agent:stream", "main", "agent", text))
        for name in ("sub:stream-a", "sub:stream-b"):
            log.append(thread_json(name, sid, "done"))
        log.append(progress("main", "idle"))
        log.append(status("main", "done"))
        log.append({"type": "session_updated", "session": session_json(sid, "done", len(log.events))})


def make_handler(log, streamer, quiet):
    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, fmt, *args):
            if not quiet:
                sys.stderr.write("%s %s\n" % (self.command, self.path.split("?")[0]))

        def send_json(self, code, body, extra=None, gz=False):
            data = json.dumps(body, separators=(",", ":")).encode()
            headers = {"Content-Type": "application/json"}
            if gz and "gzip" in self.headers.get("Accept-Encoding", ""):
                data = gzip.compress(data, 1)
                headers["Content-Encoding"] = "gzip"
            self.send_response(code)
            for key, value in {**headers, **(extra or {})}.items():
                self.send_header(key, value)
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def authorised(self):
            if self.headers.get("Authorization") == "Bearer " + TOKEN:
                return True
            # A socket carries the token as one of its Sec-WebSocket-Protocol values, next to rafiq.v1.
            offered = [p.strip() for p in self.headers.get("Sec-WebSocket-Protocol", "").split(",")]
            return TOKEN in offered

        def error(self, code, name):
            self.send_json(code, {"error": {"code": name, "message": name}})

        def do_GET(self):
            url = urlparse(self.path)
            query = parse_qs(url.query)
            if url.path == "/health":
                return self.send_json(200, {"status": "ok", "version": "perf-fake"})
            if not self.authorised():
                return self.error(401, "device_revoked")
            if url.path == "/events":
                return self.websocket(query)
            if url.path == "/sessions/summaries":
                return self.send_json(200, [self.summary()])
            if url.path == "/sessions":
                return self.send_json(200, [session_json(log.session_id)])
            if url.path == "/agents":
                return self.send_json(200, [{"id": "claude-code"}])
            if url.path == "/projects":
                return self.send_json(200, {"recent": [], "roots": []})
            if TERMINAL and url.path == "/terminal":
                return self.terminal()
            if TERMINAL and url.path == "/terminal/history":
                text = "\n".join("history line %d" % i for i in range(200))
                return self.send_json(200, {"text": text, "line_count": 200, "cols": 80})
            if url.path.startswith("/sessions/") and url.path.endswith("/events"):
                return self.backlog(url.path.split("/")[2], int(query.get("after", ["0"])[0]))
            if url.path.startswith("/sessions/") and url.path.endswith("/threads"):
                return self.send_json(200, [])
            self.error(404, "not_found")

        def do_POST(self):
            length = int(self.headers.get("Content-Length", "0"))
            body = self.rfile.read(length) if length else b""
            if self.path == "/pair":
                code = json.loads(body or b"{}").get("code", "").replace("-", "").upper()
                if code != PAIR_CODE.replace("-", ""):
                    return self.error(401, "invalid_pairing_code")
                return self.send_json(201, {"device_id": "dev_perf", "name": "perf", "token": TOKEN})
            if TERMINAL and self.authorised() and self.path.startswith(("/sessions/", "/approvals/", "/auth/")):
                # Answers to approvals, sign-ins and prompts in the smoke test. Nothing is done with them.
                return self.send_json(202, {"status": "accepted"})
            self.error(404, "not_found")

        def do_PUT(self):
            length = int(self.headers.get("Content-Length", "0"))
            if length:
                self.rfile.read(length)
            self.send_response(204)
            self.send_header("Content-Length", "0")
            self.end_headers()

        do_DELETE = do_PUT

        def summary(self):
            events = log.after(0)
            last_line = "Step done."
            for e in reversed(events):
                if e["payload"].get("type") == "message" and e["payload"]["role"] == "agent":
                    block = e["payload"]["content"][0]
                    last_line = block.get("markdown", block.get("text", ""))[:140]
                    break
            return {
                "session": session_json(log.session_id, updated=len(events)),
                "last_seq": len(events),
                "last_line": last_line,
            }

        def backlog(self, session_id, after):
            if session_id != log.session_id:
                return self.error(404, "session_not_found")
            events = []
            size = 0
            more = False
            for e in log.after(after):
                encoded = len(json.dumps(e, separators=(",", ":")))
                if len(events) == MAX_EVENTS_PER_ANSWER or (events and size + encoded > MAX_BYTES_PER_ANSWER):
                    more = True
                    break
                events.append(e)
                size += encoded
            last = events[-1]["seq"] if events else after
            self.send_json(200, {"events": events, "last_seq": last, "more": more}, gz=True)

        def upgrade(self, protocol):
            key = self.headers.get("Sec-WebSocket-Key")
            accept = base64.b64encode(hashlib.sha1((key + WS_GUID).encode()).digest()).decode()
            self.send_response(101)
            self.send_header("Upgrade", "websocket")
            self.send_header("Connection", "Upgrade")
            self.send_header("Sec-WebSocket-Accept", accept)
            self.send_header("Sec-WebSocket-Protocol", protocol)
            self.end_headers()
            self.close_connection = True

        def terminal(self):
            """A fake pane: a snapshot, the window list, then a line of output each second until the app leaves."""
            if not self.headers.get("Sec-WebSocket-Key"):
                return self.error(400, "not_a_websocket")
            self.upgrade(TERMINAL_WS_PROTOCOL)
            sock = self.connection
            closed = threading.Event()
            threading.Thread(target=read_frames, args=(self.rfile, sock, closed), daemon=True).start()
            snapshot = {"type": "snapshot", "cols": 80, "rows": 24, "cursor_x": 0, "cursor_y": 3}
            snapshot["window"] = {"index": 0, "name": "agent"}
            send_text(sock, json.dumps(snapshot))
            send_frame(sock, 0x2, pane_screen(24))
            windows = [{"index": 0, "name": "agent"}, {"index": 1, "name": "shell"}]
            send_text(sock, json.dumps({"type": "windows", "windows": windows, "shown": 0}))
            line = 0
            try:
                while not closed.wait(1.0):
                    line += 1
                    send_frame(sock, 0x2, ("\x1b[36mtick %d\x1b[0m\r\n" % line).encode())
            except OSError:
                pass

        def websocket(self, query):
            session_id = query.get("session", [""])[0]
            key = self.headers.get("Sec-WebSocket-Key")
            if not key or session_id != log.session_id:
                return self.error(404, "session_not_found")
            accept = base64.b64encode(hashlib.sha1((key + WS_GUID).encode()).digest()).decode()
            self.send_response(101)
            self.send_header("Upgrade", "websocket")
            self.send_header("Connection", "Upgrade")
            self.send_header("Sec-WebSocket-Accept", accept)
            self.send_header("Sec-WebSocket-Protocol", "rafiq.v1")
            self.end_headers()
            self.close_connection = True
            sock = self.connection
            closed = threading.Event()
            threading.Thread(target=read_frames, args=(self.rfile, sock, closed), daemon=True).start()
            seq = int(query.get("after", ["0"])[0])
            while not closed.is_set():
                for e in log.after(seq):
                    send_text(sock, json.dumps(e, separators=(",", ":")))
                    seq = e["seq"]
                with log.cond:
                    if len(log.events) <= seq or log.session_id != session_id:
                        log.cond.wait(1.0)
                if log.session_id != session_id:
                    break

    return Handler


def send_text(sock, text):
    send_frame(sock, 0x1, text.encode())


def send_frame(sock, opcode, data):
    header = bytes([0x80 | opcode])
    if len(data) < 126:
        header += bytes([len(data)])
    elif len(data) < 65536:
        header += b"\x7e" + struct.pack(">H", len(data))
    else:
        header += b"\x7f" + struct.pack(">Q", len(data))
    sock.sendall(header + data)


def read_frames(rfile, sock, closed):
    """Answers pings and notes a close. The app sends nothing else that matters."""
    try:
        while True:
            head = rfile.read(2)
            if len(head) < 2:
                break
            opcode = head[0] & 0x0F
            length = head[1] & 0x7F
            if length == 126:
                length = struct.unpack(">H", rfile.read(2))[0]
            elif length == 127:
                length = struct.unpack(">Q", rfile.read(8))[0]
            mask = rfile.read(4) if head[1] & 0x80 else b"\0\0\0\0"
            payload = bytes(b ^ mask[i % 4] for i, b in enumerate(rfile.read(length)))
            if opcode == 0x8:
                break
            if opcode == 0x9:
                sock.sendall(b"\x8a" + bytes([len(payload)]) + payload)
    except OSError:
        pass
    closed.set()


def make_control(log, streamer):
    class Control(BaseHTTPRequestHandler):
        def log_message(self, fmt, *args):
            pass

        def do_POST(self):
            url = urlparse(self.path)
            query = parse_qs(url.query)
            code, body = 200, {"ok": True}
            if url.path == "/perf/stream":
                if not streamer.start(float(query.get("seconds", ["60"])[0])):
                    code, body = 409, {"ok": False, "error": "already streaming"}
            elif url.path == "/perf/status":
                pass
            elif url.path == "/perf/reset":
                log.reset()
            elif url.path == "/perf/fresh":
                log.fresh()
            elif url.path == "/perf/extras" and TERMINAL:
                for payload in extras(log.session_id):
                    log.append(payload)
            else:
                code, body = 404, {"ok": False}
            body["session_id"] = log.session_id
            body["events"] = len(log.events)
            data = json.dumps(body).encode()
            self.send_response(code)
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        do_GET = do_POST

    return Control


def main():
    parser = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    parser.add_argument("--events", type=int, default=5000, help="events in the fixed session (5000 or 50000)")
    parser.add_argument("--output-chars", type=int, default=4000, help="characters of each tool output")
    parser.add_argument("--conversations", type=int, default=21)
    parser.add_argument("--port", type=int, default=8741)
    parser.add_argument("--control-port", type=int, default=8742)
    parser.add_argument("--bind", default="127.0.0.1")
    parser.add_argument("--cert", help="PEM certificate chain, to serve HTTPS")
    parser.add_argument("--key", help="PEM private key for --cert")
    parser.add_argument("--chars-per-second", type=int, default=160, help="speed of the streamed reply")
    parser.add_argument("--quiet", action="store_true")
    parser.add_argument("--extras", action="store_true", help="serve a Terminal and POST /perf/extras, for smoke tests")
    args = parser.parse_args()
    global TERMINAL
    TERMINAL = args.extras

    log = Log(args.events, args.output_chars, args.conversations)
    streamer = Streamer(log, args.chars_per_second)
    server = ThreadingHTTPServer((args.bind, args.port), make_handler(log, streamer, args.quiet))
    server.daemon_threads = True
    if args.cert:
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        context.load_cert_chain(args.cert, args.key)
        server.socket = context.wrap_socket(server.socket, server_side=True)
    control = ThreadingHTTPServer(("127.0.0.1", args.control_port), make_control(log, streamer))
    control.daemon_threads = True
    threading.Thread(target=control.serve_forever, daemon=True).start()
    print(
        "fake bridge: %d events, session %s, pairing code %s, port %d, control port %d"
        % (len(log.events), log.session_id, PAIR_CODE, args.port, args.control_port),
        flush=True,
    )
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
