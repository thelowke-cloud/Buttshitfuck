#!/usr/bin/env python3
"""
Stand-in for the stream widget's Band Probe endpoints (docs/stream-link.md), and a live
heart-rate overlay for Streamlabs until the widget has its own. Run on the PC:

    python tools/mock_widget.py --token <token from Band Probe> [--port 7778]

In Band Probe: Stream PC link -> this PC's IP and the port (e.g. 10.0.0.5:7778).
In Streamlabs: add a Browser Source with http://localhost:7778/overlay (width 360, height 90).

Commands:  stream on | stream off | buzz 2 | buzz 3 long | start Haven | end | quit
"stream on" makes the band measure live for the whole stream ("start"/"end" only for a match).
Heart rate and sleep sent by the phone are printed. Allow Python through the Windows firewall
on private networks when asked.
"""
import argparse, json, os, threading, time
from http.server import ThreadingHTTPServer, BaseHTTPRequestHandler
from urllib.parse import urlparse, parse_qs

events, cond, next_id = [], threading.Condition(), [0]
heart = {"bpm": None, "at": 0.0, "series": []}
OVERLAY = os.path.join(os.path.dirname(os.path.abspath(__file__)), "heart_overlay.html")


def push(ev):
    with cond:
        next_id[0] += 1
        ev["id"] = next_id[0]
        events.append(ev)
        cond.notify_all()


class H(BaseHTTPRequestHandler):
    def _auth(self):
        if self.headers.get("X-Band-Token") != ARGS.token:
            self._send(401, {"error": "bad token"})
            return False
        return True

    def _send(self, code, obj):
        body = json.dumps(obj).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _local(self):
        return self.client_address[0] in ("127.0.0.1", "::1", "::ffff:127.0.0.1")

    def do_GET(self):
        u = urlparse(self.path)
        # The overlay is only served to this PC (Streamlabs), not to the network.
        if u.path == "/overlay" and self._local():
            body = open(OVERLAY, "rb").read()
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            return self.wfile.write(body)
        if u.path == "/overlay/bpm" and self._local():
            return self._send(200, {"bpm": heart["bpm"], "age_ms": int((time.time() - heart["at"]) * 1000), "series": heart["series"][-60:]})
        if u.path != "/api/band/events":
            return self._send(404, {})
        if not self._auth():
            return
        q = parse_qs(u.query)
        if "since" not in q:
            return self._send(200, {"events": [], "next": next_id[0]})
        since, wait = int(q["since"][0]), min(int(q.get("wait", ["25"])[0]), 30)
        end = time.time() + wait
        with cond:
            while not [e for e in events if e["id"] > since] and time.time() < end:
                cond.wait(end - time.time())
            out = [e for e in events if e["id"] > since]
        self._send(200, {"events": out, "next": out[-1]["id"] if out else since})

    def do_POST(self):
        if not self._auth():
            return
        n = int(self.headers.get("Content-Length", 0))
        data = json.loads(self.rfile.read(n) or b"{}")
        p = urlparse(self.path).path
        if p == "/api/band/hr":
            samples = data.get("samples", [])
            if samples:
                heart["bpm"], heart["at"] = samples[-1]["bpm"], time.time()
                heart["series"] = (heart["series"] + [s["bpm"] for s in samples])[-120:]
            if not ARGS.quiet:
                print("  ❤️", " ".join(str(s["bpm"]) for s in data.get("samples", [])), f"(battery {data.get('battery')}, worn {data.get('worn')})")
        elif p == "/api/band/sleep":
            print("  🌙 sleep", json.dumps(data))
        elif p == "/api/band/hello":
            print("  👋 hello", json.dumps(data))
        else:
            return self._send(404, {})
        self._send(200, {"ok": True})

    def log_message(self, *a):
        pass


def main():
    srv = ThreadingHTTPServer(("0.0.0.0", ARGS.port), H)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    print(f"Listening on port {ARGS.port}. Overlay: http://localhost:{ARGS.port}/overlay")
    print("Commands: stream on | stream off | buzz N [long] | start [map] | end | quit")
    while True:
        try:
            cmd = input("> ").split()
        except EOFError:
            break
        if not cmd:
            continue
        if cmd[0] == "buzz":
            push({"type": "buzz", "count": int(cmd[1]) if len(cmd) > 1 else 1, "long": "long" in cmd, "reason": "test"})
        elif cmd[0] == "start":
            push({"type": "match", "state": "start", "map": cmd[1] if len(cmd) > 1 else None})
        elif cmd[0] == "stream":
            push({"type": "stream", "state": "start" if len(cmd) < 2 or cmd[1] == "on" else "end"})
        elif cmd[0] == "end":
            push({"type": "match", "state": "end"})
        elif cmd[0] == "quit":
            break
    srv.shutdown()


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--token", required=True)
    ap.add_argument("--port", type=int, default=7778)
    ap.add_argument("--quiet", action="store_true", help="don't print every heart-rate batch")
    ARGS = ap.parse_args()
    main()
