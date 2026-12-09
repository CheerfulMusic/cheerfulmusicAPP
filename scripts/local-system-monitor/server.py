"""Local operator console. HTTP requests only read the last assembled snapshot."""
import argparse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import threading
import time
from urllib.parse import urlsplit

from edge import refresh_edge
from snapshot import Snapshot, read_json

PORT = 15177
LEGACY_LABEL = "com.cheerfulmusic.summit-watch-dec09"


def legacy_owns_collection():
    """Only take over from the transient summit job after launchd confirms it has exited."""
    try:
        state = subprocess.run(["/bin/launchctl", "print", f"gui/{os.getuid()}/{LEGACY_LABEL}"],
                               capture_output=True, text=True, timeout=3)
    except (OSError, subprocess.TimeoutExpired):
        return True
    if state.returncode == 0:
        return not re.search(r"(?m)^\s*state = (?:not running|exited)\s*$", state.stdout)
    return "could not find service" not in (state.stderr + state.stdout).lower()


def same_user(client, port):
    # Match the client end, not the server end of the same TCP connection.
    try:
        r = subprocess.run(["/usr/sbin/lsof", "-nP", "-a", "-u", str(os.getuid()),
                            "-iTCP:" + str(client[1]), "-sTCP:ESTABLISHED", "-Fn"],
                           capture_output=True, text=True, timeout=2)
        return f"n127.0.0.1:{client[1]}->127.0.0.1:{port}" in r.stdout.splitlines()
    except (OSError, subprocess.TimeoutExpired):
        return False


class Monitor:
    def __init__(self, runtime, config):
        self.collector = Path(config["collector"])
        receipts = {p.name: read_json(p) for p in (runtime / "receipts").glob("*.json")}
        self.view = Snapshot(self.collector, config["redisObserver"], receipts)
        self.snapshot = self.encode(self.view.read())
        self.alb_receipt = runtime / "receipts/alb-snapshot.json"
        self.child = None
        self.takeover_after = time.monotonic() + 20

    @staticmethod
    def encode(data):
        return json.dumps(data, ensure_ascii=False, allow_nan=False, separators=(",", ":")).encode()

    def update(self):
        # The summit process already calls this dispatcher once per interval for both nodes.
        # A login/reboot after the summit window may leave only this permanent LaunchAgent.
        if self.child is None or self.child.poll() is not None:
            if legacy_owns_collection():
                self.takeover_after = time.monotonic() + 20
            elif time.monotonic() >= self.takeover_after:
                self.child = subprocess.Popen([sys.executable, "-B", str(self.collector / "read.py"), "live.py"],
                                              cwd=self.collector, stdin=subprocess.DEVNULL,
                                              stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        self.snapshot = self.encode(self.view.read(refresh_edge(self.alb_receipt)))

    def run(self):
        while True:
            start = time.monotonic()
            try:
                self.update()
            except Exception as exc:
                # Retain the previous snapshot with its original source timestamps.
                print(f"monitor snapshot update failed: {type(exc).__name__}", file=sys.stderr, flush=True)
            time.sleep(max(0.1, 10 - (time.monotonic() - start)))


class Handler(BaseHTTPRequestHandler):
    server_version = "LocalMonitor"
    sys_version = ""

    def log_message(self, fmt, *args):
        pass

    def respond(self, status, content=b"", kind="text/plain; charset=utf-8"):
        self.send_response(status)
        self.send_header("Content-Type", kind)
        self.send_header("Content-Length", str(len(content)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("Referrer-Policy", "no-referrer")
        self.send_header("Content-Security-Policy",
                         "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self' data:; "
                         "connect-src 'self'; base-uri 'none'; frame-ancestors 'none'; form-action 'none'")
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(content)

    def read(self):
        port = self.server.server_port
        host = self.headers.get("Host", "")
        if host not in (f"127.0.0.1:{port}", f"localhost:{port}"):
            return self.respond(403)
        path = urlsplit(self.path).path
        if path == "/local-monitor/snapshot":
            origin = self.headers.get("Origin")
            if ((origin is not None and origin != "http://" + host)
                    or self.headers.get("Sec-Fetch-Site") == "cross-site"
                    or not same_user(self.client_address, port)):
                return self.respond(403)
            return self.respond(200, self.server.monitor.snapshot, "application/json; charset=utf-8")
        if path in ("/", "/system-monitor", "/system-monitor/"):
            name, mime = "system-monitor.html", "text/html; charset=utf-8"
        elif path == "/brand-icon.png":
            name, mime = "brand-icon.png", "image/png"
        elif re.fullmatch(r"/assets/[\w.-]+\.(?:js|css)", path):
            name = path.lstrip("/")
            mime = "text/javascript; charset=utf-8" if name.endswith(".js") else "text/css; charset=utf-8"
        else:
            return self.respond(404)
        try:
            content = (self.server.static / name).read_bytes()
        except OSError:
            return self.respond(404)
        return self.respond(200, content, mime)

    do_GET = do_HEAD = read

    def deny_write(self):
        return self.respond(405)

    do_POST = do_PATCH = do_PUT = do_DELETE = do_OPTIONS = deny_write


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--runtime", type=Path, default=Path(__file__).resolve().parent)
    args = parser.parse_args()
    config = read_json(args.runtime / "config.json")
    os.umask(0o077)
    monitor = Monitor(args.runtime, config)
    with ThreadingHTTPServer(("127.0.0.1", PORT), Handler) as server:
        server.static = args.runtime / "site"
        server.monitor = monitor
        threading.Thread(target=monitor.run, name="local-snapshot", daemon=True).start()
        server.serve_forever()


if __name__ == "__main__":
    main()
