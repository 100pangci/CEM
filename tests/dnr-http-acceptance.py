#!/usr/bin/env python3
"""Local HTTP origin for DNR acceptance; it does not install rules or control Chrome."""

import argparse
import json
import secrets
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer


PHASES = ("baseline", "enabled", "disabled")
EVENTS = ("page", "candidate", "control", "done")


class Run:
    def __init__(self):
        self._lock = threading.Lock()
        self._tokens = {phase: secrets.token_hex(16) for phase in PHASES}
        self._hits = {phase: dict.fromkeys(EVENTS, 0) for phase in PHASES}
        self._position = 0

    def path(self, phase, event="page"):
        return f"/cem-dnr/{event}/{phase}/{self._tokens[phase]}"

    def record(self, method, path):
        parts = path.split("/")
        if len(parts) != 5 or parts[:2] != ["", "cem-dnr"]:
            return 404, None
        _, _, event, phase, token = parts
        if phase not in self._tokens or self._tokens[phase] != token or event not in EVENTS:
            return 404, None
        if method != ("POST" if event == "done" else "GET"):
            return 405, None
        with self._lock:
            order = PHASES.index(phase)
            if order > self._position or event != "page" and not self._hits[phase]["page"]:
                return 409, None
            self._hits[phase][event] += 1
            # Record late candidate requests even after done: a page result cannot erase a hit.
            if event == "done" and order == self._position:
                self._position += 1
        return (200 if event == "page" else 204), phase

    def report(self):
        with self._lock:
            hits = {phase: counts.copy() for phase, counts in self._hits.items()}
        complete = all(all(counts[k] > 0 for k in ("page", "control", "done")) for counts in hits.values())
        controls = hits["baseline"]["candidate"] > 0 and hits["disabled"]["candidate"] > 0
        expected = complete and controls and hits["enabled"]["candidate"] == 0
        return {"verdict": "expected-arrivals" if expected else "mismatch" if complete else "incomplete",
                "arrivals": hits}


def make_server(run, port=0):
    class Handler(BaseHTTPRequestHandler):
        timeout = 5

        def log_message(self, *_):
            pass  # Only bounded, aggregate fixture evidence is emitted.

        def do_GET(self):
            self.handle_event()

        def do_POST(self):
            self.handle_event()

        def handle_event(self):
            status, phase = run.record(self.command, self.path)
            page = b""
            if status == 200:
                candidate = json.dumps(run.path(phase, "candidate"))
                control = json.dumps(run.path(phase, "control"))
                done = json.dumps(run.path(phase, "done"))
                expected_block = "true" if phase == "enabled" else "false"
                page = ("<!doctype html><meta charset=utf-8><title>CEM DNR HTTP fixture</title>"
                        "<p id=status>Requests pending</p><script>"
                        "const say = text => document.querySelector('#status').textContent = text;"
                        f"const expectedBlock = {expected_block};"
                        "const reached = r => r.status === 'fulfilled' && r.value.ok;"
                        f"Promise.allSettled([{candidate},{control}].map(path => "
                        "fetch(path, {cache:'no-store',signal:AbortSignal.timeout(8000)})))"
                        ".then(([candidate, control]) => {"
                        "const netError = candidate.status === 'rejected' && candidate.reason instanceof TypeError;"
                        "if (!reached(control) || !(expectedBlock ? netError : reached(candidate))) {"
                        "say('Unexpected or timed-out response; round not recorded'); return; }"
                        f"return fetch({done},{{method:'POST',cache:'no-store'}})"
                        ".then(r => say(r.ok ? 'Round finished; see server record' : 'Round not recorded'));"
                        "}).catch(() => say('Round not recorded'));</script>").encode("utf-8")
            self.send_response(status)
            self.send_header("Cache-Control", "no-store")
            self.send_header("Referrer-Policy", "no-referrer")
            if page:
                self.send_header("Content-Type", "text/html; charset=utf-8")
            if status != 204:
                self.send_header("Content-Length", str(len(page)))
            self.end_headers()
            if page:
                self.wfile.write(page)

    class Server(ThreadingHTTPServer):
        daemon_threads = False  # Close waits for in-flight requests before emitting the final counts.

    return Server(("127.0.0.1", port), Handler)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int, default=0, help="loopback port, or 0 for an ephemeral port")
    args = parser.parse_args()
    run = Run()
    with make_server(run, args.port) as server:
        origin = f"http://127.0.0.1:{server.server_port}"
        print(json.dumps({"urls": {phase: origin + run.path(phase) for phase in PHASES},
                          "candidatePathPrefix": "/cem-dnr/candidate/",
                          "note": "Use the same verified browser session for all three phases. Ctrl+C finalizes the origin report."}),
              flush=True)
        try:
            server.serve_forever()
        except KeyboardInterrupt:
            pass
    result = run.report()
    print(json.dumps(result), flush=True)
    return {"expected-arrivals": 0, "mismatch": 1, "incomplete": 2}[result["verdict"]]


if __name__ == "__main__":
    raise SystemExit(main())
