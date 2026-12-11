"""Record reminder operations and inject selected failures before a real loopback Test API."""

import http.client
import json
import socket
import subprocess
import sys
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlsplit


class Traffic:
    def __init__(self, output):
        self.output = output
        self.lock = threading.RLock()
        self.case = None
        self.fault = None
        self.events = []

    def reset(self, case):
        with self.lock:
            self.case = case
            self.events.clear()
            self.fault = None

    def control(self, mode):
        with self.lock:
            if mode in ("wan-off", "wan-on"):
                blocked = mode == "wan-off"
                return_code, output = set_wan_blocked(blocked)
                self.record({
                    "client": "fixture",
                    "method": "CONTROL",
                    "path": mode,
                    "http": 0,
                    "forwarded": False,
                    "rc": return_code,
                    "output": output,
                })
                return {
                    "case": self.case,
                    "wanBlocked": blocked,
                    "rc": return_code,
                    "output": output,
                }
            if mode in ("fail-write", "fail-read", "drop-write-response", "gateway-504", "offline", "online"):
                self.fault = None if mode == "online" else mode
            elif mode != "summary":
                raise ValueError("Unknown reminder fixture action")
            return {"case": self.case, "events": self.events.copy()}

    def take_fault(self, method, reader):
        with self.lock:
            if reader:
                return None
            if self.fault == "offline":
                return "offline"
            if self.fault == {"GET": "fail-read", "POST": "fail-write"}[method]:
                self.fault = None
                return "fail"
            if self.fault == "drop-write-response" and method == "POST":
                self.fault = None
                return "drop-write-response"
            if self.fault == "gateway-504" and method == "POST":
                self.fault = None
                return "gateway-504"
            return None

    def record(self, event):
        with self.lock:
            event["case"] = self.case
            self.events.append(event)
            self.output.write(json.dumps(event, ensure_ascii=False) + "\n")
            self.output.flush()


def adb_shell(arguments):
    try:
        result = subprocess.run(
            ["adb", "shell", *arguments],
            capture_output=True,
            text=True,
            timeout=30,
        )
    except (OSError, subprocess.TimeoutExpired) as exc:
        return 127, str(exc)
    return result.returncode, (result.stdout + result.stderr).strip()


def set_wan_blocked(blocked):
    """Cut only the emulator WAN path; loopback and the adb reverse stay up."""
    operation = "-I" if blocked else "-D"
    command = ["iptables", "-w", operation, "OUTPUT", "!", "-o", "lo", "-j", "DROP"]
    return_code, output = adb_shell(command)
    if return_code != 0:
        return_code, output = adb_shell(["su", "0", *command])
    # IPv6 is best-effort; validation and the local API use the IPv4 loopback.
    adb_shell(["ip6tables", "-w", operation, "OUTPUT", "!", "-o", "lo", "-j", "DROP"])
    return return_code, output


class ReminderHandler(BaseHTTPRequestHandler):
    # In particular, never log the login exchange or the request headers.
    def log_message(self, format, *args):
        pass

    def do_GET(self):
        self.forward()

    def do_POST(self):
        self.forward()

    def respond(self, status, body, media_type):
        self.send_response(status)
        self.send_header("Content-Type", media_type)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def forward(self):
        url = urlsplit(self.path)
        if url.scheme or url.netloc or not url.path.startswith("/"):
            self.send_error(400)
            return
        query = parse_qs(url.query)
        traffic = self.server.traffic
        if url.path == "/__qa/l06":
            try:
                result = traffic.control(query.get("action", ["summary"])[0])
            except ValueError:
                self.send_error(400)
                return
            self.respond(200, json.dumps(result).encode(), "application/json")
            return
        if url.path == "/__qa/window" and query.get("action") == ["reset"]:
            traffic.reset(query["case"][0])

        reader = self.headers.get("X-L06-Reader") == "1"
        reminders = "/api/v1/calendar/reminders"
        tracked = url.path == reminders or url.path.startswith(reminders + "/")
        if tracked:
            event = {"client": "reader" if reader else "app", "method": self.command,
                     "path": url.path, "target": query.get("scheduledAt", [None])[0],
                     "authenticated": bool(self.headers.get("Authorization"))}
            fault = traffic.take_fault(self.command, reader)
            if fault in ("offline", "fail"):
                traffic.record({**event, "http": 503, "forwarded": False})
                self.respond(503, b'{"code":50301,"message":"L06 fixture unavailable"}', "application/json")
                return
        else:
            fault = None

        if "Transfer-Encoding" in self.headers:
            self.send_error(411)
            return
        body = self.rfile.read(int(self.headers.get("Content-Length", "0")))
        headers = {k: v for k, v in self.headers.items()
                   if k.lower() not in ("host", "connection", "accept-encoding", "x-l06-reader")}
        upstream = http.client.HTTPConnection("127.0.0.1", self.server.upstream_port, timeout=30)
        try:
            upstream.request(self.command, self.path, body, headers)
            response = upstream.getresponse()
            data = response.read()
            if tracked:
                rows = []
                if response.status == 200:
                    result = json.loads(data).get("data")
                    for row in result if isinstance(result, list) else [result]:
                        if isinstance(row, dict):
                            rows.append({k: row.get(k) for k in ("id", "status", "scheduledAt")})
                traffic.record({**event, "http": 504 if fault == "gateway-504" else response.status,
                                "upstreamHttp": response.status, "forwarded": True,
                                "dropped": fault == "drop-write-response",
                                "gateway504": fault == "gateway-504", "rows": rows})
            if fault == "drop-write-response":
                # The upstream write is already durable. Close the client socket
                # without writing a response so the app sees an ambiguous outcome.
                self.close_connection = True
                self.connection.shutdown(socket.SHUT_RDWR)
                self.connection.close()
                return
            if fault == "gateway-504":
                # The upstream write is already durable. The gateway timed out
                # waiting for that upstream response, so the client sees 504.
                self.respond(504, b'{"code":50401,"message":"L06 gateway timeout"}', "application/json")
                return
            self.respond(response.status, data, response.getheader("Content-Type", "application/json"))
        finally:
            upstream.close()


if __name__ == "__main__":
    port = int(sys.argv[1])
    if not 1024 <= port <= 65535 or port == 5858:
        raise ValueError("Expected the ephemeral test host port")
    with Path(sys.argv[3]).open("w") as output, ThreadingHTTPServer(("127.0.0.1", 0), ReminderHandler) as server:
        server.traffic = Traffic(output)
        server.upstream_port = port
        Path(sys.argv[2]).write_text(str(server.server_port))
        server.serve_forever()
