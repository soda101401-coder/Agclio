"""Verify Rust bridge startup, Go-compatible HTTP contracts, and the owner pipe."""

from contextlib import contextmanager
from http.client import HTTPConnection
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from threading import Event, Thread
from pathlib import Path
import base64
import json
import os
import socket
import subprocess
import sys
import tempfile


@contextmanager
def start(binary, *args, env=None):
    process = subprocess.Popen(
        [binary, "--port", "0", *args], stdin=subprocess.PIPE, stdout=subprocess.PIPE, env=env
    )
    try:
        ready = json.loads(process.stdout.readline())
        assert ready["protocol"] == "agclio-bridge-v1"
        assert ready["pid"] == process.pid
        yield ready["port"], process
        process.stdin.close()
        assert process.wait(timeout=3) == 0
    finally:
        if process.poll() is None:
            process.kill()
            process.wait()
        process.stdin.close()
        process.stdout.close()


def request(port, path, headers=None, method="GET", body=None):
    connection = HTTPConnection("127.0.0.1", port, timeout=3)
    try:
        connection.request(method, path, body=body, headers=headers or {})
        response = connection.getresponse()
        return response.status, response.headers, response.read()
    finally:
        connection.close()



def opencode_proxy(binary, token):
    second_event = Event()
    upstream_calls = []

    class Upstream(BaseHTTPRequestHandler):
        def log_message(self, *_):
            pass

        def do_GET(self):
            upstream_calls.append(self.path)
            if self.path == "/api/event":
                self.send_response(200)
                self.send_header("Content-Type", "text/event-stream")
                self.end_headers()
                self.wfile.write(b"data: first\n\n")
                self.wfile.flush()
                if second_event.wait(3):
                    self.wfile.write(b"data: second\n\n")
                    self.wfile.flush()
                return
            self.send_response(302)
            self.send_header("Location", "/api/event")
            self.end_headers()

        def do_POST(self):
            upstream_calls.append(self.path)
            payload = self.rfile.read(int(self.headers["Content-Length"]))
            reply = json.dumps({
                "path": self.path,
                "auth": self.headers.get("Authorization"),
                "private": [self.headers.get(name) for name in (
                    "X-AgABCD01234567_9QX", "Cookie", "Origin", "Referer",
                    "X-Forwarded-For", "X-Hop"
                )],
                "payload": payload.decode(),
            }).encode()
            self.send_response(201)
            self.send_header("Content-Type", "application/json")
            self.send_header("Connection", "X-Volatile")
            self.send_header("X-Volatile", "private")
            self.end_headers()
            self.wfile.write(reply)

    args = ["--token-file", str(token)]
    password = token.with_name("opencode-password")
    password.write_text("fixture-password\n")
    headers = {"X-AgABCD01234567_9QX": "1"}
    with ThreadingHTTPServer(("127.0.0.1", 0), Upstream) as upstream:
        worker = Thread(target=upstream.serve_forever)
        worker.start()
        try:
            args += ["--opencode-port", str(upstream.server_port),
                     "--opencode-password-file", str(password)]
            with start(binary, *args) as (port, _):
                base = "/api/opencode/x"
                assert request(port, base + "/event")[0] == 401
                assert not upstream_calls
                status, response_headers, body = request(
                    port, base + "/session?directory=%2Fwork%2Ftwo%20words",
                    {**headers, "Authorization": "Bearer fixture",
                     "Cookie": "private=1", "Origin": "https://fixture.invalid",
                     "Referer": "https://fixture.invalid", "X-Forwarded-For": "fixture",
                     "Connection": "X-Hop", "X-Hop": "private"},
                    method="POST", body=b'{"text":"fixture"}'
                )
                assert status == 201 and "X-Volatile" not in response_headers
                assert json.loads(body) == {
                    "path": "/api/session?directory=%2Fwork%2Ftwo%20words",
                    "auth": "Basic " + base64.b64encode(b"opencode:fixture-password").decode(),
                    "private": [None] * 6,
                    "payload": '{"text":"fixture"}',
                }
                assert request(port, base + "/%2e%2e/outside", headers)[0] == 400
                assert request(port, base + "/redirect", headers)[0] == 302
                assert upstream_calls == ["/api/session?directory=%2Fwork%2Ftwo%20words", "/api/redirect"]
                connection = HTTPConnection("127.0.0.1", port, timeout=3)
                try:
                    connection.request("GET", base + "/event", headers=headers)
                    response = connection.getresponse()
                    assert response.getheader("Content-Type") == "text/event-stream"
                    assert response.readline() == b"data: first\n"
                    second_event.set()
                    assert response.read() == b"\ndata: second\n\n"
                finally:
                    connection.close()
            endpoint = token.with_name("opencode-endpoint.json")
            with start(binary, "--token-file", str(token), "--opencode-endpoint-file", str(endpoint)) as (port, _):
                path = "/api/opencode/x/session"
                assert request(port, path, headers)[0] == 503
                for password in ("first-generation", "second-generation"):
                    stage = endpoint.with_suffix(".new")
                    stage.write_text(json.dumps({"port": upstream.server_port, "password": password}))
                    stage.chmod(0o600)
                    stage.replace(endpoint)
                    status, _, body = request(port, path, headers, "POST", b"fixture")
                    expected = base64.b64encode(f"opencode:{password}".encode()).decode()
                    assert status == 201 and json.loads(body)["auth"] == f"Basic {expected}"
                endpoint.chmod(0o644)
                assert request(port, path, headers)[0] == 503
                endpoint.unlink()
                assert request(port, path, headers)[0] == 503
                upstream.shutdown()
                upstream.server_close()
                stage.write_text(json.dumps({"port": upstream.server_port, "password": "stale"}))
                stage.chmod(0o600)
                stage.replace(endpoint)
                status, _, body = request(port, path, headers)
                assert status == 502 and json.loads(body)["opencode_unavailable"]
        finally:
            second_event.set()
            if worker.is_alive():
                upstream.shutdown()
            worker.join(timeout=3)


def legacy_go_transport(binary, token):
    go_token = token.with_name("go-token")
    go_token.write_text("go0000000001")
    rust_header = {"X-AgABCD01234567_9QX": "1"}
    seen = []

    class GoFixture(BaseHTTPRequestHandler):
        def log_message(self, *_):
            pass

        def do_GET(self):
            self.reply()

        def do_POST(self):
            self.reply()

        def reply(self):
            body = self.rfile.read(int(self.headers.get("Content-Length", "0")))
            actual_token = self.headers.get("X-AgGo0000000001_9QX")
            leaked_token = self.headers.get("X-AgABCD01234567_9QX")
            seen.append((self.command, self.path, body))
            self.send_response(200 if actual_token == "1" and leaked_token is None else 401)
            self.send_header("Content-Type", "application/json")
            self.end_headers()
            self.wfile.write(b'{"success":true}')

    with ThreadingHTTPServer(("127.0.0.1", 0), GoFixture) as upstream:
        worker = Thread(target=upstream.serve_forever)
        worker.start()
        try:
            with start(binary, "--token-file", str(token), "--legacy-go-port", str(upstream.server_port),
                       "--legacy-go-token-file", str(go_token)) as (port, _):
                cases = [
                    ("GET", "/api/agy/accounts", None),
                    ("POST", "/api/auth/start-login", b'{}'),
                    ("POST", "/api/codex/rpc", b'{"method":"account/read"}'),
                    ("GET", "/api/codex/turns-meta?thread=fixture", None),
                    ("GET", "/api/claude/sessions", None),
                    ("POST", "/api/claude/auth/login", b'{"method":"claudeai"}'),
                ]
                for method, path, body in cases:
                    assert request(port, path, method=method, body=body)[0] == 401
                    assert request(port, path, rust_header, method=method, body=body)[0] == 200
                assert seen == [(method, path, body or b"") for method, path, body in cases]
                assert request(port, "/api/agy/accounts/%2e%2e%2fcli", rust_header)[0] == 400
                assert request(port, "/api/codex/cli/install", rust_header, "POST")[0] == 404
                assert request(port, "/api/claude/session?id=fixture", rust_header)[0] == 404
                upstream.shutdown()
                upstream.server_close()
                assert request(port, "/api/codex/status", rust_header)[0] == 502
        finally:
            if worker.is_alive():
                upstream.shutdown()
            worker.join(timeout=3)

def main(binary):
    with start(binary) as (port, _):
        for path in ("/api/status", "/api/server/info", "/api/shutdown"):
            assert request(port, path)[0] == 404
        status, _, body = request(port, "/api/health")
        assert status == 200
        assert set(json.loads(body)) == {"status", "timestamp", "version"}
        partial = socket.create_connection(("127.0.0.1", port), timeout=3)
        partial.sendall(b"GET /api/health HTTP/1.1\r\n")

    try:
        assert partial.recv(1) == b""
    except ConnectionResetError:
        pass
    finally:
        partial.close()

    with tempfile.TemporaryDirectory() as directory:
        token = Path(directory) / "token"
        token.write_text("Abcd01234567\n")
        config = dict(os.environ, HOME=directory, WORKSPACE_DIR=str(Path(directory) / "project"))
        with start(binary, "--token-file", str(token), env=config) as (port, process):
            auth = {"X-AgABCD01234567_9QX": "1"}
            for path in ("/api/server/info", "/api/shutdown"):
                assert request(port, path)[0] == 401
            assert process.poll() is None
            status, _, body = request(port, "/api/server/info", auth)
            assert status == 200
            info = json.loads(body)
            assert set(info) == {
                "version", "os", "arch", "hostname", "pid", "home", "workspaceDir",
                "bind", "port", "hubPort", "uptime", "viaProxy", "publicBase"
            }
            assert info["pid"] == process.pid and info["uptime"] >= 0
            assert info["home"] == directory and info["workspaceDir"] == config["WORKSPACE_DIR"]
            assert not info["viaProxy"] and info["bind"] == "127.0.0.1"
            assert info["port"] == str(port) and info["hubPort"] == ""
            assert info["publicBase"] == f"http://127.0.0.1:{port}"
            status, _, body = request(port, "/api/server/info", {
                **auth,
                "X-Forwarded-Proto": "HTTPS, http",
                "X-Forwarded-Host": "Bridge.EXAMPLE.invalid, proxy.example.invalid"
            })
            info = json.loads(body)
            assert status == 200 and info["viaProxy"]
            assert info["publicBase"] == "https://bridge.example.invalid"
            for attempt in range(28):
                status, _, body = request(
                    port, "/api/status?token=Abcd01234567", {"X-Forwarded-For": str(attempt)}
                )
                assert status == 401 and json.loads(body)["error"] == "unauthorized"
            status, headers, body = request(port, "/api/status")
            assert status == 429 and headers["Retry-After"] == "300"
            assert json.loads(body)["error"] == "too_many_attempts"
            status, _, body = request(
                port, "/api/status", auth
            )
            status_body = json.loads(body)
            assert status == 200 and status_body["hub"]["status"] == "stopped"
            assert status_body["pool"] == {"activeSessions": 0, "instances": []}
            assert request(port, "/api/health")[0] == 200
            status, _, body = request(port, "/api/shutdown", auth, method="POST")
            assert status == 200
            assert json.loads(body) == {
                "success": True, "message": "antiGem Go server is shutting down..."
            }
            assert process.wait(timeout=3) == 0
        opencode_proxy(binary, token)
        legacy_go_transport(binary, token)
    print("Rust bridge smoke checks passed")


if __name__ == "__main__":
    main(sys.argv[1])
