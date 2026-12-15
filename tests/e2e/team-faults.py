# Copyright 2024-2026 the original author or authors. Apache-2.0.
"""Isolated test relay. Never mounted by the product deployment."""
from http.client import HTTPConnection
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from threading import Lock

writes = []
lock = Lock()


class Relay(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def relay(self):
        body = self.rfile.read(int(self.headers.get("Content-Length", 0)))
        drop = False
        if self.path.endswith("/team-issue"):
            msg = json.loads(body)
            if msg.get("action") == "start":
                with lock:
                    writes.append(msg["executionId"])
                    sequence = len(writes)
                print("attempt", sequence, msg["executionId"], flush=True)
                # Lose the first acknowledgement. The second request never arrives.
                if sequence == 2:
                    self.send_error(503)
                    return
                drop = sequence == 1
        dest = HTTPConnection("control-plane", 8081, timeout=20)
        try:
            headers = {k: v for k, v in self.headers.items()
                       if k.lower() not in ("host", "connection", "upgrade", "http2-settings")}
            dest.request(self.command, self.path, body, headers)
            response = dest.getresponse()
            data = response.read()
            if drop:
                print("dropped", response.status, flush=True)
                self.close_connection = True
                return
            self.send_response(response.status)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)
        finally:
            dest.close()

    do_GET = do_POST = do_PATCH = do_PUT = do_DELETE = relay


ThreadingHTTPServer(("0.0.0.0", 8079), Relay).serve_forever()
