"""Verify Rust bridge startup, Go-compatible HTTP contracts, and the owner pipe."""

from contextlib import contextmanager
from http.client import HTTPConnection
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from threading import Event, Thread
from pathlib import Path
import base64
import hashlib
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
        if env and "AGCLIO_BRIDGE_READY_NONCE" in env:
            assert ready["nonce"] == env["AGCLIO_BRIDGE_READY_NONCE"]
        if "--legacy-go-port" in args:
            assert ready["upstreamPid"] > 1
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
    upstream_pid = [401]
    generation = ["a" * 32]
    hub_active = [False]

    class GoFixture(BaseHTTPRequestHandler):
        def log_message(self, *_):
            pass

        def do_GET(self):
            if self.path == "/api/server/info":
                self.send_identity()
                return
            self.reply()

        def send_identity(self):
            authenticated = self.headers.get("X-AgGo0000000001_9QX") == "1"
            self.send_response(200 if authenticated else 401)
            self.send_header("Content-Type", "application/json")
            self.end_headers()
            self.wfile.write(json.dumps({
                "pid": upstream_pid[0], "port": str(self.server.server_port),
                "generation": generation[0], "version": "go-fixture", "os": "linux",
                "arch": "arm64", "hostname": "guest", "home": "/root",
                "workspaceDir": "/workspace", "bind": "127.0.0.1", "hubPort": "",
                "uptime": 10.5
            }).encode())

        def do_POST(self):
            self.reply()

        def reply(self):
            if self.headers.get("X-Agclio-Bridge-Generation") != generation[0]:
                self.send_response(409)
                self.end_headers()
                self.wfile.write(b'{"code":"bridge_generation_changed"}')
                return
            if self.path == "/api/status":
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.end_headers()
                self.wfile.write(json.dumps({
                    "status": "ok", "version": "go-fixture", "uptime": 12.75,
                    "timestamp": "2000-01-01T00:00:00Z",
                    "hub": {"active": hub_active[0], "logs": ["fixture"]},
                    "pool": {"activeSessions": int(hub_active[0]), "instances": []},
                }).encode())
                return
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
            args = ["--token-file", str(token), "--legacy-go-port", str(upstream.server_port),
                    "--legacy-go-token-file", str(go_token)]
            bad_token = token.with_name("wrong-go-token")
            bad_token.write_text("bad000000001")
            bad = subprocess.run([binary, "--port", "0", *args[:-1], str(bad_token)],
                                 input=b"", capture_output=True, timeout=4)
            assert bad.returncode != 0 and not bad.stdout
            env = dict(os.environ, AGCLIO_BRIDGE_READY_NONCE="0123456789abcdef0123456789abcdef")
            with start(binary, *args, env=env) as (port, _):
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
                assert request(port, "/api/status")[0] == 401
                for value in (False, True):
                    hub_active[0] = value
                    status, _, payload = request(port, "/api/status", rust_header)
                    report = json.loads(payload)
                    assert status == 200 and report["hub"]["active"] is value
                    assert report["pool"]["activeSessions"] == int(value)
                    assert report["timestamp"] != "2000-01-01T00:00:00Z"
                assert request(port, "/api/bridge/upstream")[0] == 401
                status, _, payload = request(port, "/api/bridge/upstream", rust_header)
                assert status == 200 and json.loads(payload)["state"] == "ready"
                generation[0] = "b" * 32
                status, _, payload = request(port, "/api/status", rust_header)
                assert status == 503 and json.loads(payload)["status"] == "unavailable"
                status, _, payload = request(port, "/api/bridge/upstream", rust_header)
                assert status == 503 and json.loads(payload)["state"] == "changed"
                before = len(seen)
                status, _, payload = request(port, "/api/codex/rpc",
                    {**rust_header, "X-Agclio-Bridge-Generation": generation[0]}, "POST", b"once")
                assert status == 409 and json.loads(payload)["code"] == "bridge_generation_changed"
                assert len(seen) == before
                with start(binary, *args, env=env) as (replacement, _):
                    assert request(replacement, "/api/codex/rpc", rust_header, "POST", b"new")[0] == 200
                assert seen[-1] == ("POST", "/api/codex/rpc", b"new") and len(seen) == before + 1
                assert request(port, "/api/agy/accounts/%2e%2e%2fcli", rust_header)[0] == 400
                assert request(port, "/api/codex/cli/install", rust_header, "POST")[0] == 404
                assert request(port, "/api/claude/session?id=fixture", rust_header)[0] == 400
                upstream.shutdown()
                upstream.server_close()
                assert request(port, "/api/codex/status", rust_header)[0] == 502
                status, _, payload = request(port, "/api/status", rust_header)
                assert status == 503 and "hub" not in json.loads(payload)
                status, _, body = request(port, "/api/server/info", {
                    **rust_header, "Host": f"127.0.0.1:{upstream.server_port}"
                })
                snapshot = json.loads(body)
                assert status == 200 and snapshot["workspaceDir"] == "/workspace"
                assert snapshot["pid"] == upstream_pid[0] and snapshot["uptime"] >= 10.5
                assert snapshot["generation"] == "a" * 32
                assert snapshot["publicBase"] == f"http://127.0.0.1:{upstream.server_port}"
        finally:
            if worker.is_alive():
                upstream.shutdown()
            worker.join(timeout=3)


def legacy_websockets(binary, token):
    go_token = token.with_name("ws-go-token")
    go_token.write_text("go0000000001")
    observed = []
    key = base64.b64encode(b"agclio-ws-smoke!").decode()
    accept = base64.b64encode(hashlib.sha1(
        (key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encode()
    ).digest()).decode()
    masked_call = bytes([0x82, 0x83]) + b"mask" + bytes(byte ^ mask for byte, mask in zip(b"req", b"mas"))
    incoming = b"\x81\x0a{\"seq\":42}"
    returned = b"\x82\x03ack"

    class Upstream(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, *_):
            pass

        def do_GET(self):
            if self.path == "/api/server/info":
                reply = json.dumps({"pid": 410, "port": str(self.server.server_port)}).encode()
                self.send_response(200)
                self.send_header("Content-Length", str(len(reply)))
                self.end_headers()
                self.wfile.write(reply)
                return
            observed.append(self.path)
            if (self.headers.get("X-AgGo0000000001_9QX") != "1"
                    or self.headers.get("X-AgABCD01234567_9QX") is not None
                    or self.headers.get("Sec-WebSocket-Key") != key
                    or self.headers.get("Sec-WebSocket-Protocol") != "fixture"):
                self.send_error(401)
                return
            self.send_response(101)
            self.send_header("Upgrade", "websocket")
            self.send_header("Connection", "Upgrade")
            self.send_header("Sec-WebSocket-Accept", accept)
            self.send_header("Sec-WebSocket-Protocol", "fixture")
            self.end_headers()
            self.wfile.write(incoming)
            if self.rfile.read(len(masked_call)) == masked_call:
                self.wfile.write(returned)
            self.close_connection = True

    routes = [
        "/ws",
        "/api/codex/ws?since=41",
        "/api/claude/session?id=fixture&since=7",
        "/api/claude/voice?language=en",
    ]
    with ThreadingHTTPServer(("127.0.0.1", 0), Upstream) as upstream:
        thread = Thread(target=upstream.serve_forever)
        thread.start()
        try:
            with start(binary, "--token-file", str(token), "--legacy-go-port", str(upstream.server_port),
                       "--legacy-go-token-file", str(go_token)) as (port, _):
                headers = {
                    "Connection": "keep-alive, Upgrade", "Upgrade": "websocket",
                    "Sec-WebSocket-Key": key, "Sec-WebSocket-Version": "13",
                    "Sec-WebSocket-Protocol": "fixture",
                }
                for route in routes:
                    assert request(port, route, headers)[0] == 401
                    with socket.create_connection(("127.0.0.1", port), timeout=3) as connection:
                        opening = f"GET {route} HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\n"
                        authenticated = {**headers, "X-AgABCD01234567_9QX": "1"}
                        opening += "".join(f"{name}: {value}\r\n" for name, value in authenticated.items())
                        connection.sendall((opening + "\r\n").encode())
                        with connection.makefile("rb") as stream:
                            assert stream.readline().split()[1] == b"101"
                            response_headers = {}
                            while (line := stream.readline()) not in (b"\r\n", b""):
                                name, value = line.split(b":", 1)
                                response_headers[name.lower()] = value.strip()
                            assert response_headers[b"sec-websocket-accept"] == accept.encode()
                            assert response_headers[b"sec-websocket-protocol"] == b"fixture"
                            assert stream.read(len(incoming)) == incoming
                            connection.sendall(masked_call)
                            assert stream.read(len(returned)) == returned
                assert observed == routes
        finally:
            upstream.shutdown()
            thread.join(timeout=3)


def shutdown_during_stream(binary, token):
    event_started = Event()
    stop_stream = Event()

    class IdleStream(BaseHTTPRequestHandler):
        def log_message(self, *_):
            pass

        def do_GET(self):
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream")
            self.end_headers()
            self.wfile.write(b"data: connected\n\n")
            self.wfile.flush()
            event_started.set()
            stop_stream.wait(5)

    password = token.with_name("idle-stream-password")
    password.write_text("fixture-password")
    auth = {"X-AgABCD01234567_9QX": "1"}
    with ThreadingHTTPServer(("127.0.0.1", 0), IdleStream) as upstream:
        worker = Thread(target=upstream.serve_forever)
        worker.start()
        try:
            args = ["--token-file", str(token), "--opencode-port", str(upstream.server_port),
                    "--opencode-password-file", str(password)]
            with start(binary, *args) as (port, process):
                connection = HTTPConnection("127.0.0.1", port, timeout=3)
                try:
                    connection.request("GET", "/api/opencode/x/event", headers=auth)
                    stream = connection.getresponse()
                    assert stream.readline() == b"data: connected\n"
                    assert event_started.wait(1)
                    status, _, body = request(port, "/api/shutdown", auth, "POST")
                    assert status == 200 and json.loads(body)["success"]
                    assert process.wait(timeout=2) == 0
                    assert not stop_stream.is_set()
                finally:
                    connection.close()
        finally:
            stop_stream.set()
            upstream.shutdown()
            worker.join(timeout=3)

    with start(binary) as (_, process):
        process.terminate()
        assert process.wait(timeout=2) == 0


def codex_account(binary, token):
    go_token = token.with_name("account-go-token")
    go_token.write_text("go0000000001")
    auth = {"X-AgABCD01234567_9QX": "1"}
    seen = []
    pending = Event()
    release = Event()
    result = {}

    class CodexFixture(BaseHTTPRequestHandler):
        def log_message(self, *_):
            pass

        def respond(self, body, status=200):
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.end_headers()
            self.wfile.write(json.dumps(body).encode())

        def do_GET(self):
            assert self.path == "/api/server/info"
            self.respond({"pid": 413, "port": str(self.server.server_port)})

        def do_POST(self):
            assert self.path == "/api/codex/rpc"
            assert self.headers.get("X-AgGo0000000001_9QX") == "1"
            envelope = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
            seen.append(envelope)
            if len(seen) == 8:
                self.respond({"success": False, "error": "login failed", "code": -32602})
            elif envelope["method"] == "account/login/start":
                if envelope["params"]["type"] == "chatgpt":
                    pending.set()
                    release.wait(3)
                    data = {"type": "chatgpt", "loginId": "browser-id", "authUrl": "https://auth.example.invalid/signin"}
                else:
                    data = {"type": "chatgptDeviceCode", "loginId": "device-id", "verificationUrl": "https://auth.example.invalid/device",
                            "userCode": "FIXTURE"}
                if len(seen) == 5:
                    data["authUrl"] = "http://unsafe.example.invalid"
                if len(seen) == 6:
                    data.pop("userCode")
                if len(seen) == 7:
                    data["type"] = "chatgpt"
                self.respond({"success": True, "result": data})
            elif envelope["method"] == "account/login/cancel":
                self.respond({"success": True, "result": {"status": "canceled"}})
            else:
                self.respond({"success": True, "result": {}})

    def call(port, method, params, headers=auth):
        return request(port, "/api/codex/account/rpc", headers, "POST",
                       json.dumps({"method": method, "params": params}).encode())

    with ThreadingHTTPServer(("127.0.0.1", 0), CodexFixture) as upstream:
        worker = Thread(target=upstream.serve_forever)
        worker.start()
        try:
            with start(binary, "--token-file", str(token), "--legacy-go-port", str(upstream.server_port),
                       "--legacy-go-token-file", str(go_token)) as (port, _):
                assert call(port, "account/login/start", {"type": "chatgpt"}, {})[0] == 401
                assert call(port, "account/login/start", {"type": "apiKey"})[0] == 400
                assert call(port, "account/login/cancel", {"loginId": " "})[0] == 400
                assert not seen
                browser = Thread(target=lambda: result.update(answer=call(
                    port, "account/login/start", {"type": "chatgpt"}
                )))
                browser.start()
                try:
                    assert pending.wait(2)
                    assert call(port, "account/login/start", {"type": "chatgpt"})[0] == 409
                finally:
                    release.set()
                    browser.join(timeout=3)
                status, _, body = result["answer"]
                assert status == 200 and json.loads(body)["result"]["loginId"] == "browser-id"
                status, _, body = call(port, "account/login/start", {"type": "chatgptDeviceCode"})
                assert status == 200 and json.loads(body)["result"]["userCode"] == "FIXTURE"
                status, _, body = call(port, "account/login/cancel", {"loginId": "device-id"})
                assert status == 200 and json.loads(body)["result"]["status"] == "canceled"
                assert call(port, "account/logout", {})[0] == 200
                assert call(port, "account/login/start", {"type": "chatgpt"})[0] == 502
                assert call(port, "account/login/start", {"type": "chatgptDeviceCode"})[0] == 502
                assert call(port, "account/login/start", {"type": "chatgptDeviceCode"})[0] == 502
                status, _, body = call(port, "account/login/start", {"type": "chatgpt"})
                assert status == 200 and json.loads(body) == {
                    "success": False, "error": "login failed", "code": -32602,
                }
                assert len(seen) == 8 and seen[0]["params"]["type"] == "chatgpt"
        finally:
            upstream.shutdown()
            worker.join(timeout=3)

def direct_codex(binary, core, cli):
    """Exercise a real, signed-out Codex app-server without a Go upstream."""
    with tempfile.TemporaryDirectory() as work:
        token = Path(work) / "token"
        token.write_text("Abcd01234567\n")
        auth = {"X-AgABCD01234567_9QX": "1"}
        plan = Path(work) / "launch.json"
        plan.write_text(json.dumps({
            "argv": [cli, "app-server"], "cwd": work, "label": cli,
            "env": {**os.environ, "CODEX_HOME": work},
            "rollout": {"guest": work, "host": work},
        }))
        args = ("--token-file", str(token), "--codex-launch-plan", core, str(plan))
        with start(binary, *args) as (port, _):
            assert request(port, "/api/codex/status")[0] == 401
            assert json.loads(request(port, "/api/codex/status", auth)[2])["running"]

            def rpc(method, params=None):
                status, _, payload = request(
                    port, "/api/codex/rpc", {**auth, "Content-Type": "application/json"},
                    "POST", json.dumps({"method": method, "params": params}).encode(),
                )
                result = json.loads(payload)
                assert status == 200 and result["success"], (method, result.get("code"))
                return result["result"]

            attachment = "/api/codex/attachment?filename=sample.txt"
            data = b"Agclio attachment fixture"
            assert request(port, attachment, method="POST", body=data)[0] == 401
            status, _, payload = request(port, attachment, auth, "POST", data)
            assert status == 200
            saved = json.loads(payload)["path"]
            assert Path(saved).parent == Path(work) / "agclio-attachments"
            assert base64.b64decode(rpc("fs/readFile", {"path": saved})["dataBase64"]) == data
            assert request(port, attachment, auth, "POST", b"")[0] == 400
            assert rpc("account/read", {"refreshToken": False})["account"] is None
            assert isinstance(rpc("model/list", {"limit": 1})["data"], list)
            thread = rpc("thread/start", {"cwd": work, "approvalPolicy": "never", "sandbox": "read-only"})
            assert thread["thread"]["id"]
            with socket.create_connection(("127.0.0.1", port), timeout=5) as connection:
                headers = {
                    **auth, "Host": f"127.0.0.1:{port}", "Connection": "Upgrade",
                    "Upgrade": "websocket", "Sec-WebSocket-Version": "13",
                    "Sec-WebSocket-Key": base64.b64encode(os.urandom(16)).decode(),
                }
                opening = "GET /api/codex/ws HTTP/1.1\r\n"
                opening += "".join(f"{key}: {value}\r\n" for key, value in headers.items())
                connection.sendall((opening + "\r\n").encode())
                with connection.makefile("rb") as stream:
                    assert stream.readline().split()[1] == b"101"
                    for line in stream:
                        if line == b"\r\n":
                            break
                    else:
                        raise AssertionError("Incomplete WebSocket handshake")

                    def frame():
                        first, size = stream.read(2)
                        assert first == 0x81
                        if size in (126, 127):
                            size = int.from_bytes(stream.read(2 if size == 126 else 8), "big")
                        return json.loads(stream.read(size))

                    assert frame()["event"] == "attached"
                    login = rpc("account/login/start", {"type": "chatgpt"})
                    assert login["authUrl"].startswith("https://")
                    login_id = login["loginId"]
                    assert rpc("account/login/cancel", {"loginId": login_id})["status"] == "canceled"
                    while True:
                        data = frame().get("data", {})
                        if data.get("method") == "account/login/completed":
                            assert data["params"]["loginId"] == login_id
                            assert data["params"]["success"] is False
                            break
            assert rpc("account/logout") == {}
    print("Standalone bridge checks passed with real Codex and no Go upstream")


def direct_codex_exit(binary, core):
    cli = """
import json
import sys
for line in sys.stdin:
    request = json.loads(line)
    if request["method"] == "fixture/exit":
        sys.exit(1)
    if "id" in request:
        result = {}
        if request["method"] == "thread/read":
            name = request["params"]["threadId"]
            result = {"thread": {"path": "/root/.codex/sessions/" + name + ".jsonl"}}
        print(json.dumps({"id": request["id"], "result": result}), flush=True)
"""
    with tempfile.TemporaryDirectory() as work:
        token = Path(work) / "token"
        token.write_text("Abcd01234567\n")
        plan = Path(work) / "launch.json"
        plan.write_text(json.dumps({
            "argv": [sys.executable, "-u", "-c", cli], "cwd": work,
            "label": "exit fixture", "env": dict(os.environ),
            "rollout": {"guest": "/root/.codex", "host": work},
        }))
        sessions = Path(work) / "sessions"
        sessions.mkdir()
        (sessions / "fixture.jsonl").write_text(json.dumps({
            "type": "turn_context", "payload": {"turn_id": "t1", "model": "codex"},
        }))
        (Path(work) / "private.jsonl").write_text((sessions / "fixture.jsonl").read_text())
        (sessions / "link.jsonl").symlink_to(Path(work) / "private.jsonl")
        auth = {"X-AgABCD01234567_9QX": "1", "Content-Type": "application/json"}
        with start(binary, "--token-file", str(token), "--codex-launch-plan", core, str(plan)) as (port, process):
            def turns(name):
                status, _, body = request(port, "/api/codex/turns-meta?thread=" + name, auth)
                assert status == 200
                return json.loads(body)["turns"]

            assert turns("fixture") == {"t1": {"model": "codex"}}
            assert turns("link") == {}
            assert turns("..%2Fprivate") == {}
            path = "/api/codex/attachment?filename=..%2Ffixture.bin"
            status, _, body = request(port, path, auth, "POST", b"guest mapping")
            assert status == 200
            mapped = Path(json.loads(body)["path"])
            assert mapped.parent == Path("/root/.codex/agclio-attachments")
            assert (Path(work) / "agclio-attachments" / mapped.name).read_bytes() == b"guest mapping"
            status, _, body = request(port, "/api/codex/rpc", auth, "POST", b'{"method":"fixture/exit"}')
            assert status == 200 and json.loads(body)["codex_unavailable"]
            assert not process.stdin.closed
            assert process.wait(timeout=3) == 0
    print("Standalone bridge retires its generation after Codex exits")



def host_codex_lifecycle(binary, core):
    """The host stays available across missing CLI, child exits, and binding changes."""
    import time
    with tempfile.TemporaryDirectory() as work:
        token = Path(work) / "token"
        token.write_text("Abcd01234567\n")
        auth = {"X-AgABCD01234567_9QX": "1", "Content-Type": "application/json"}
        cli = """import sys, json
for line in sys.stdin:
    request = json.loads(line)
    if request["method"] == "fixture/exit":
        sys.exit(1)
    if "id" in request:
        print(json.dumps({"id": request["id"], "result": {}}), flush=True)
"""
        plan = {"argv": [sys.executable, "-u", "-c", cli], "cwd": work,
                "label": "fixture", "env": dict(os.environ)}
        with start(binary, "--token-file", str(token),
                   env=dict(os.environ, AGCLIO_RUNTIME_CORE=core, HOME=work)) as (port, process):
            def post(path, body):
                status, _, payload = request(port, path, auth, "POST", json.dumps(body))
                return status, json.loads(payload)
            def status():
                return json.loads(request(port, "/api/codex/status", auth)[2])
            def healthy():
                assert process.poll() is None
                assert request(port, "/api/health")[0] == 200

            assert request(port, "/api/local/codex/bind", method="POST")[0] == 401
            assert status()["bound"] is False
            assert request(port, "/api/components/inventory")[0] == 401
            def inventory():
                return next(item for item in json.loads(request(port, "/api/components/inventory", auth)[2])["components"] if item["tool"] == "node")
            assert inventory() == {"tool": "node", "active": None, "releases": [], "bytes": 0, "cacheBytes": 0}
            root = Path(work) / "components"
            target = root / "node" / "linux-arm64"
            for version in ("v1.0.0", "v2.0.0"):
                entry = target / version / "bin" / "node"
                entry.parent.mkdir(parents=True)
                entry.write_bytes(b"fixture")
                entry.chmod(0o700)
                (entry.parent.parent / ".agclio-source-sha256").write_text("a" * 64 + "\n")
            (target / "active").write_text("v1.0.0\n")
            assert inventory()["active"] == "v1.0.0"
            assert len(inventory()["releases"]) == 2
            # App-owned commands do not need a bridge endpoint or guest.
            def component_command(*args, check=True):
                return subprocess.run([binary, "component-tool", str(root), *args],
                                      capture_output=True, text=True, check=check, timeout=20)
            def cli_inventory():
                return next(item for item in json.loads(component_command("--inventory").stdout)["components"]
                            if item["tool"] == "node")
            assert cli_inventory() == inventory()
            assert component_command("node", "--select=../bad", check=False).returncode != 0
            assert cli_inventory()["active"] == "v1.0.0"
            component_command("node", "--select=v2.0.0")
            assert cli_inventory()["active"] == "v2.0.0"
            component_command("node", "--deactivate")
            assert cli_inventory()["active"] is None
            component_command("node", "--select=v1.0.0")
            select = "/api/components/select"
            assert post(select, {"tool": "node", "version": "../bad"})[0] == 400
            status_code, error = post(select, {"tool": "node"})
            assert status_code == 422 and error["success"] is False
            assert inventory()["active"] == "v1.0.0"
            assert post(select, {"tool": "node", "version": "v2.0.0"})[1]["success"]
            assert inventory()["active"] == "v2.0.0"
            assert post(select, {"tool": "node", "version": None})[1]["success"]
            assert inventory()["active"] is None
            assert len(inventory()["releases"]) == 2
            cache = root / ".tool-work" / "node" / "archive-test"
            cache.write_bytes(b"cache")
            assert inventory()["cacheBytes"] == 5
            component_command("node", "--clear-cache")
            assert cli_inventory()["cacheBytes"] == 0
            cache.write_bytes(b"cache")
            assert post("/api/components/clear-cache", {"tool": "node"})[1]["success"]
            assert inventory()["cacheBytes"] == 0
            assert len(inventory()["releases"]) == 2
            healthy()
            assert post("/api/codex/rpc", {"method": "account/read"})[0] == 503
            bad = dict(plan, argv=["/nonexistent-agclio-cli"])
            assert post("/api/local/codex/bind", bad)[0] == 503
            healthy()
            assert post("/api/local/codex/bind", plan)[1]["success"]
            assert status()["running"]
            assert post("/api/codex/rpc", {"method": "account/read"})[1]["success"]
            assert not post("/api/codex/rpc", {"method": "fixture/exit"})[1]["success"]
            for _ in range(30):
                if not status()["running"]:
                    break
                time.sleep(.1)
            assert not status()["running"]
            healthy()
            assert post("/api/local/codex/bind", plan)[1]["success"]
            assert status()["running"]
            assert post("/api/local/codex/stop", {})[1]["success"]
            assert status()["bound"] is False
            healthy()
            assert post("/api/local/codex/bind", plan)[1]["success"]
            assert status()["running"]
    print("Host Codex binding lifecycle passed without Go")


def main(binary):
    with start(binary) as (port, _):
        for path in ("/api/status", "/api/server/info", "/api/shutdown"):
            assert request(port, path)[0] == 404
        status, _, body = request(port, "/api/health")
        assert status == 200
        health = json.loads(body)
        assert set(health) == {"status", "timestamp", "version", "backend"}
        assert health["status"] == "ok" and health["backend"] == "rust"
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
                "bind", "port", "hubPort", "uptime", "viaProxy", "publicBase",
                "backend", "mode", "capabilities"
            }
            assert info["backend"] == "rust" and info["mode"] == "standalone"
            assert "components" in info["capabilities"]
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
                "success": True, "message": "Agclio Rust local bridge is shutting down..."
            }
            assert process.wait(timeout=3) == 0
        opencode_proxy(binary, token)
        legacy_go_transport(binary, token)
        legacy_websockets(binary, token)
        shutdown_during_stream(binary, token)
        codex_account(binary, token)
    print("Rust bridge smoke checks passed")


if __name__ == "__main__":
    main(sys.argv[1])
    if len(sys.argv) >= 3:
        host_codex_lifecycle(sys.argv[1], str(Path(sys.argv[2]).resolve()))
    if len(sys.argv) == 4:
        direct_codex(sys.argv[1], sys.argv[2], sys.argv[3])
        direct_codex_exit(sys.argv[1], sys.argv[2])
