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
import struct
import subprocess
import sys
import tempfile
from uuid import UUID


def write_cli_elf_fixture(path, target, interpreter):
    """A parser fixture for --active-path, which validates but never executes it."""
    machine = {"linux-x64": 62, "linux-arm64": 183}[target]
    ident = b"\x7fELF\x02\x01\x01".ljust(16, b"\0")
    loader = interpreter.encode("ascii") + b"\0"
    header = struct.pack("<16sHHIQQQIHHHHHH", ident, 3, machine, 1,
                         0, 64, 0, 0, 64, 56, 1, 0, 0, 0)
    segment = struct.pack("<IIQQQQQQ", 3, 4, 120, 0, 0, len(loader), len(loader), 1)
    path.write_bytes(header + segment + loader)
    path.chmod(0o700)


@contextmanager
def start(binary, *args, env=None, shutdown_timeout=3):
    process = subprocess.Popen(
        [binary, "--port", "0", *args], stdin=subprocess.PIPE, stdout=subprocess.PIPE, env=env
    )
    try:
        ready = json.loads(process.stdout.readline())
        assert ready["protocol"] == "agclio-bridge-v1"
        assert ready["pid"] == process.pid
        if env and "AGCLIO_BRIDGE_READY_NONCE" in env:
            assert ready["nonce"] == env["AGCLIO_BRIDGE_READY_NONCE"]
        assert ready["mode"] == "standalone"
        yield ready["port"], process
        process.stdin.close()
        assert process.wait(timeout=shutdown_timeout) == 0
    finally:
        if process.poll() is None:
            process.kill()
            process.wait()
        process.stdin.close()
        process.stdout.close()


def request(port, path, headers=None, method="GET", body=None, timeout=3):
    connection = HTTPConnection("127.0.0.1", port, timeout=timeout)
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
    password.chmod(0o600)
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
    password.chmod(0o600)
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



def component_lifecycle(binary):
    """Remote/standalone component HTTP and APP one-shot tools share the store."""
    with tempfile.TemporaryDirectory() as work:
        token = Path(work) / "token"
        token.write_text("Abcd01234567\n")
        auth = {"X-AgABCD01234567_9QX": "1", "Content-Type": "application/json"}
        env = dict(os.environ, HOME=work)
        env.pop("AGCLIO_RUNTIME_CORE", None)
        with start(binary, "--token-file", str(token), env=env) as (port, _):
            def post(path, body):
                status, _, payload = request(port, path, auth, "POST", json.dumps(body))
                return status, json.loads(payload)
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
            # Native server one-shot installation uses the same architecture as HTTP.
            import platform
            server_inventory = subprocess.run(
                [binary, "component-tool", "--server-managed", str(root), "--inventory"],
                capture_output=True, text=True, check=True, timeout=20)
            native_target = "linux-x64" if platform.machine() == "x86_64" else "linux-arm64"
            assert json.loads(server_inventory.stdout)["cliTarget"] == native_target
            native_command = [binary, "component-tool", "--server-managed", str(root), "codex", "--active-path"]
            assert subprocess.run(native_command, capture_output=True, timeout=20).returncode == 3
            # A corrupt active selection is not mistaken for an uninstalled CLI.
            cli_target = root / "codex" / native_target
            cli_target.mkdir(parents=True)
            (cli_target / "active").write_text("../invalid\n")
            assert subprocess.run(native_command, capture_output=True, timeout=20).returncode == 1
            fixture_cli = cli_target / "fixture" / "bin" / "codex"
            fixture_cli.parent.mkdir(parents=True)
            (fixture_cli.parent.parent / ".agclio-source-sha256").write_text("a" * 64 + "\n")
            (cli_target / "active").write_text("fixture\n")
            write_cli_elf_fixture(fixture_cli, native_target, "/system/bin/linker64")
            # An executable alone is not a complete standalone Codex package.
            result = subprocess.run(native_command, capture_output=True, text=True, timeout=20)
            assert result.returncode == 1 and "Incomplete CLI release" in result.stderr, result
            # Supply the same metadata and resources required of real Codex packages
            # so the next assertion reaches ELF/loader validation.
            package = fixture_cli.parent.parent
            package_target = {"linux-x64": "x86_64-unknown-linux-musl",
                              "linux-arm64": "aarch64-unknown-linux-musl"}[native_target]
            (package / "codex-package.json").write_text(json.dumps({
                "version": "fixture", "target": package_target, "entrypoint": "bin/codex",
            }))
            for resource in ("codex-path/rg", "codex-resources/bwrap"):
                entry = package / resource
                entry.parent.mkdir(parents=True)
                entry.write_bytes(b"fixture")
                entry.chmod(0o700)
            result = subprocess.run(native_command, capture_output=True, text=True, timeout=20)
            assert result.returncode == 1 and "not compatible with glibc Linux" in result.stderr, result
            loader = {"linux-x64": "/lib64/ld-linux-x86-64.so.2",
                      "linux-arm64": "/lib/ld-linux-aarch64.so.1"}[native_target]
            write_cli_elf_fixture(fixture_cli, native_target, loader)
            result = subprocess.run(native_command, capture_output=True, text=True, check=True, timeout=20)
            assert Path(result.stdout.strip()) == fixture_cli
            assert post("/api/components/install", {"tool": "codex", "action": "invalid"})[0] == 400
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
    print("Component worker and standalone HTTP compatibility passed")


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
            assert request(port, "/api/components/install", auth, "POST", "{}")[0] == 404
            assert request(port, "/api/components/jobs", auth)[0] == 404
            healthy()
            assert post("/api/codex/rpc", {"method": "account/read"})[0] == 503
            bad = dict(plan, argv=["/nonexistent-agclio-cli"])
            code, error = post("/api/local/codex/bind", bad)
            assert code == 503 and "process exited before protocol initialization" in error["error"], error
            invalid = dict(plan, argv=[sys.executable, "-u", "-c", "print('invalid protocol')"])
            code, error = post("/api/local/codex/bind", invalid)
            assert code == 503 and "protocol initialization failed" in error["error"], error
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
            generation = status()["generation"]
            assert post("/api/local/codex/stop", {"generation": generation - 1})[0] == 409
            assert status()["running"]
            assert post("/api/local/codex/stop", {"generation": generation})[1]["success"]
            assert status()["bound"] is False
            healthy()
            assert post("/api/local/codex/bind", plan)[1]["success"]
            assert status()["running"]
    print("Host Codex binding lifecycle passed without Go")


def host_codex_instances(binary, core):
    with tempfile.TemporaryDirectory() as work:
        token = Path(work) / "token"
        token.write_text("Abcd01234567\n")
        auth = {"X-AgABCD01234567_9QX": "1", "Content-Type": "application/json"}
        cli = """import json, sys
for line in sys.stdin:
    call = json.loads(line)
    if "id" in call:
        print(json.dumps({"id": call["id"], "result": {"fixture": sys.argv[1]}}), flush=True)
"""
        def plan(instance):
            return {"argv": [sys.executable, "-u", "-c", cli, instance],
                    "cwd": work, "env": dict(os.environ), "label": instance, "instance_id": instance}

        app = Path(work).resolve()
        records = app / "files/runtime-stdio"
        records.mkdir(parents=True)
        lease_root = app / "no_backup/linux-environment-leases-v1"
        lease = lease_root / "test/use.lock"
        lease.parent.mkdir(parents=True)
        lease.touch(mode=0o600)
        def execution_record(char):
            record = records / (char * 32)
            record.mkdir(mode=0o700)
            (record / "environment-use").write_text(str(lease))
            return record

        with start(binary, "--token-file", str(token), shutdown_timeout=15,
                   env=dict(os.environ, AGCLIO_RUNTIME_CORE=core, HOME=work,
                            AGCLIO_PERSISTENCE_LEASE_ROOT=str(lease_root))) as (port, _):
            def post(path, payload, generation=None):
                headers = dict(auth)
                if generation is not None:
                    headers["x-agclio-codex-generation"] = str(generation)
                status, _, body = request(port, path, headers, "POST", json.dumps(payload))
                return status, json.loads(body)

            bind = "/api/local/codex/bind"
            stop = "/api/local/codex/stop"
            rpc = "/api/codex/rpc"
            a = post(bind, plan("environment-a"))[1]["generation"]
            b = post(bind, plan("environment-b"))[1]["generation"]
            assert a != b
            # Repeating an unchanged binding must not interrupt its native process.
            code, result = post(bind, plan("environment-a"))
            assert code == 200 and result["generation"] == a, (code, result)
            changed = dict(plan("environment-a"), argv=["/nonexistent-agclio-cli"])
            # Reconnect to the existing process unless an explicit restart is requested.
            code, result = post(bind, changed)
            assert code == 200 and result["generation"] == a, (code, result)
            for name, generation in [("environment-a", a), ("environment-b", b)]:
                status, value = post(rpc, {"method": "account/read"}, generation)
                assert status == 200 and value["result"]["fixture"] == name, (status, value)
            assert post(rpc, {"method": "account/read"})[0] == 503
            inventory = "/api/local/codex/inventory"
            status, _, body = request(port, inventory, auth)
            assert status == 200 and {row["instanceId"]: row["generation"]
                                      for row in json.loads(body)["instances"]} == {"environment-a": a, "environment-b": b}
            first_record = execution_record("a")
            unused_record = execution_record("b")
            recorded_plan = dict(plan("recorded"), execution_id=first_record.name)
            code, result = post(bind, recorded_plan)
            assert code == 200 and result["execution_id"] == first_record.name, (code, result)
            recorded_generation = result["generation"]
            retry = dict(recorded_plan, execution_id=unused_record.name)
            for _ in range(2):
                code, result = post(bind, retry)
                assert code == 200 and result["generation"] == recorded_generation, (code, result)
                assert result["execution_id"] == first_record.name
            receipt = json.loads(subprocess.check_output([core, "session-status-v1", str(unused_record)]))
            assert receipt["phase"] == "cancelled" and receipt["cleanup_confirmed"] and receipt["lease_inactive"], receipt
            restart_record = execution_record("c")
            explicit = dict(recorded_plan, execution_id=restart_record.name, restart=True)
            code, result = post(bind, explicit)
            assert code == 200 and result["generation"] != recorded_generation, (code, result)
            assert result["execution_id"] == restart_record.name
            replacement = result["generation"]
            assert post(bind, explicit)[1]["generation"] == replacement
            assert post(rpc, {"method": "account/read"}, recorded_generation)[0] == 409
            assert post(stop, {"generation": replacement})[0] == 200

            # Rejection before supervisor registration must still produce an
            # exact cancellation receipt, without disturbing a running instance.
            rejected = execution_record("d")
            invalid = dict(plan("rejected"), execution_id=rejected.name, argv=["relative-cli"])
            assert post(bind, invalid)[0] == 503
            receipt = json.loads(subprocess.check_output([core, "session-status-v1", str(rejected)]))
            assert receipt["phase"] == "cancelled" and receipt["exit_code"] == 143, receipt
            assert receipt["cleanup_confirmed"] and receipt["lease_inactive"], receipt
            assert receipt["registered_at_ms"] is None, receipt
            missing = execution_record("e")
            code, failure = post(bind, dict(plan("missing"), execution_id=missing.name,
                                            argv=["/nonexistent-agclio-cli"]))
            assert code == 503 and "process exited before protocol initialization" in failure["error"], failure
            receipt = json.loads(subprocess.check_output([core, "session-status-v1", str(missing)]))
            assert receipt["phase"] == "exited" and receipt["exit_code"] == 127, receipt
            assert receipt["cleanup_confirmed"] and receipt["lease_inactive"], receipt
            assert post(rpc, {"method": "account/read"}, b)[1]["result"]["fixture"] == "environment-b"

            assert post(stop, {"generation": a})[0] == 200
            assert post(rpc, {"method": "account/read"}, a)[0] == 409
            assert post(rpc, {"method": "account/read"}, b)[1]["result"]["fixture"] == "environment-b"
            broken = dict(plan("environment-a"), argv=["/nonexistent-agclio-cli"])
            assert post(bind, broken)[0] == 503
            assert post(rpc, {"method": "account/read"}, b)[1]["result"]["fixture"] == "environment-b"
            # Hold a real child at protocol initialization while other instances
            # start and serve requests, then release it into a startup failure.
            from concurrent.futures import ThreadPoolExecutor
            import time
            started = Path(work) / "slow-initialize"
            release = Path(work) / "slow-release"
            slow_cli = """import sys, json, time
from pathlib import Path
call = json.loads(sys.stdin.readline())
assert call["method"] == "initialize"
Path(sys.argv[1]).touch()
deadline = time.monotonic() + 30
while not Path(sys.argv[2]).exists() and time.monotonic() < deadline:
    time.sleep(.02)
sys.exit(1)
"""
            slow = dict(plan("environment-c"), argv=[
                sys.executable, "-u", "-c", slow_cli, str(started), str(release)
            ])
            def bind_slow():
                code, _, payload = request(port, bind, auth, "POST", json.dumps(slow), timeout=40)
                return code, json.loads(payload)

            with ThreadPoolExecutor(max_workers=1) as pool:
                pending = pool.submit(bind_slow)
                try:
                    deadline = time.monotonic() + 10
                    while not started.exists() and time.monotonic() < deadline and not pending.done():
                        time.sleep(.02)
                    assert started.exists(), "slow CLI did not receive initialize"
                    assert not pending.done(), "slow CLI completed before isolation check"
                    code, result = post(bind, plan("environment-a"))
                    assert code == 200 and result["generation"] != a, (code, result)
                    new_a = result["generation"]
                    assert post(rpc, {"method": "account/read"}, new_a)[1]["result"]["fixture"] == "environment-a"
                    assert post(rpc, {"method": "account/read"}, b)[1]["result"]["fixture"] == "environment-b"
                    assert request(port, "/api/health")[0] == 200
                    assert not pending.done(), "other operations did not finish before slow initialization"
                finally:
                    release.touch()
                code, result = pending.result(timeout=10)
                assert code == 503 and not result["success"], (code, result)
            assert post(rpc, {"method": "account/read"}, new_a)[1]["result"]["fixture"] == "environment-a"
            assert post(rpc, {"method": "account/read"}, b)[1]["result"]["fixture"] == "environment-b"
            assert request(port, "/api/local/codex/stop-all", method="POST")[0] == 401
            assert post("/api/local/codex/stop-all", {})[0] == 200
            assert json.loads(request(port, inventory, auth)[2])["instances"] == []
            assert post(rpc, {"method": "account/read"}, new_a)[0] == 409
            assert post(rpc, {"method": "account/read"}, b)[0] == 409
            assert request(port, "/api/health")[0] == 200
    print("Independent Codex instances, concurrent startup failure isolation and generation routing passed")


def opencode_plan(runtime_id, record, home, cli, *args):
    return {
        "runtime_id": runtime_id, "execution_id": record.name,
        "executable": sys.executable, "cwd": str(home), "env": dict(os.environ),
        "config_directory": str(home / ".antigem_bridge/opencode"),
        "argv": [sys.executable, "-u", "-c", cli, "__AGCLIO_OPENCODE_PORT__",
                 "__AGCLIO_OPENCODE_PASSWORD__", *map(str, args)],
    }


def host_opencode_instances(binary, core):
    """Exercise the owned native processes rather than injecting endpoint files."""
    import time
    cli = """import sys, json, base64
from pathlib import Path
from http.server import BaseHTTPRequestHandler, HTTPServer
port, password, version, reloads = sys.argv[1:]
authorization = "Basic " + base64.b64encode(f"opencode:{password}".encode()).decode()
class Upstream(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass
    def do_GET(self):
        if self.headers.get("Authorization") != authorization:
            self.send_error(401)
            return
        self.send_response(200)
        self.end_headers()
        body = (json.dumps({"version": Path(version).read_text(), "pid": 1, "urls": [], "paths": {}})
                if self.path == "/api/info" else port)
        self.wfile.write(body.encode())
    def do_POST(self):
        if self.headers.get("Authorization") != authorization:
            self.send_error(401)
            return
        if self.path != "/api/location/reload":
            self.send_error(404)
            return
        with open(reloads, "a") as log:
            log.write("reload\\n")
        self.send_response(204)
        self.end_headers()
with HTTPServer(("127.0.0.1", int(port)), Upstream) as server:
    Path("fixture-started").touch()
    server.serve_forever()
"""
    with tempfile.TemporaryDirectory() as work:
        app = Path(work).resolve()
        files = app / "files"
        records = files / "runtime-stdio"
        records.mkdir(parents=True)
        lease_root = app / "no_backup/linux-environment-leases-v1"
        endpoints = files / "endpoints"
        endpoints.mkdir(mode=0o700)
        token = files / "token"
        token.write_text("Abcd01234567")
        auth = {"X-AgABCD01234567_9QX": "1", "Content-Type": "application/json"}
        plans = {}
        fixtures = {}
        for index in range(2):
            distro = f"test-{index}"
            home = files / "linux-runtimes" / distro / "rootfs/root"
            home.mkdir(parents=True)
            lease = lease_root / distro / "use.lock"
            lease.parent.mkdir(parents=True)
            lease.touch(mode=0o600)
            record = records / (str(index + 1) * 32)
            record.mkdir(mode=0o700)
            (record / "environment-use").write_text(str(lease))
            generation = str(UUID(hex=record.name))
            version = home / "fixture-version"
            version.write_text(f"2.4.{index}")
            reloads = home / "fixture-reloads"
            reloads.touch()
            plans[generation] = opencode_plan(f"app:linux:{distro}", record, home, cli, version, reloads)
            fixtures[generation] = (version, reloads, record)

        env = dict(os.environ, AGCLIO_RUNTIME_CORE=core, AGCLIO_PERSISTENCE_LEASE_ROOT=str(lease_root))
        with start(binary, "--token-file", str(token), "--opencode-endpoint-file", str(endpoints),
                   "--home-dir", str(files), env=env, shutdown_timeout=15) as (port, _):
            route = "/api/opencode/x/session"
            health = "/api/opencode/status"
            inventory = "/api/local/opencode/inventory"
            bind = "/api/local/opencode/bind"
            stop = "/api/local/opencode/stop"
            def headers(generation):
                return {**auth, "x-agclio-opencode-generation": generation}
            def post(path, plan):
                return request(port, path, auth, "POST", json.dumps(plan), timeout=65)

            assert request(port, inventory)[0] == 401
            assert request(port, health)[0] == 401
            assert request(port, health, auth)[0] == 503
            # Disconnect the initial client after the native process starts
            # but before consuming its bind response. Replay its exact request.
            first_generation = next(iter(plans))
            first_plan = plans[first_generation]
            connection = HTTPConnection("127.0.0.1", port, timeout=5)
            try:
                connection.request("POST", bind, body=json.dumps(first_plan), headers=auth)
                started = Path(first_plan["cwd"]) / "fixture-started"
                deadline = time.monotonic() + 10
                while not started.exists() and time.monotonic() < deadline:
                    time.sleep(.02)
                if not started.exists():
                    response = connection.getresponse()
                    raise AssertionError(f"OpenCode did not start: HTTP {response.status} {response.read()!r}")
            finally:
                connection.close()
            bindings = {}
            for generation, plan in plans.items():
                code, _, body = post(bind, plan)
                assert code == 200, body
                native = json.loads(body)
                assert native["version"] == fixtures[generation][0].read_text()
                assert native["generation"] == generation
                assert native["port"] > 0 and native["password"]
                bindings[generation] = native
            binding = "/api/local/opencode/binding"
            assert request(port, binding, method="POST")[0] == 401
            for generation, plan in plans.items():
                code, _, body = post(binding, {"runtime_id": plan["runtime_id"]})
                recovered = json.loads(body)
                assert code == 200 and recovered["bound"], recovered
                for key in ("generation", "execution_id", "executable", "port", "password"):
                    assert recovered[key] == bindings[generation][key], key
            code, _, body = post(binding, {"runtime_id": "app:linux:missing"})
            assert code == 200 and not json.loads(body)["bound"]
            first_receipt = json.loads(subprocess.check_output(
                [core, "session-status-v1", str(fixtures[first_generation][2])]))
            assert first_receipt["phase"] == "running" and not first_receipt["lease_inactive"], first_receipt
            status, _, body = request(port, inventory, auth)
            assert status == 200 and {row["generation"] for row in json.loads(body)["instances"] if row["running"]} == set(plans)
            assert request(port, route, auth)[0] == 503
            for generation, plan in plans.items():
                status, _, body = request(port, route, headers(generation))
                assert status == 200 and int(body) == bindings[generation]["port"]
                status, _, body = request(port, health, headers(generation))
                assert status == 200 and json.loads(body)["version"] == fixtures[generation][0].read_text()
            retired, remaining = plans
            config = "/api/local/opencode/config"
            directory = plans[retired]["config_directory"]
            command = {"directory": directory, "action": "mcp.put", "id": "fixture",
                       "value": {"type": "local", "command": ["fixture"]}}
            assert request(port, config, headers(retired), "POST", json.dumps(command))[0] == 200
            assert fixtures[retired][1].read_text() == "reload\n"
            assert fixtures[remaining][1].read_text() == ""
            assert request(port, config, headers(retired), "POST",
                           json.dumps({"directory": directory, "action": "mcp.list"}))[0] == 200
            assert fixtures[retired][1].read_text() == "reload\n"

            retired_plan = plans[retired]
            assert post(stop, {"runtime_id": retired_plan["runtime_id"], "generation": retired})[0] == 200
            receipt = json.loads(subprocess.check_output([core, "session-status-v1", str(fixtures[retired][2])]))
            assert receipt["cleanup_confirmed"] and receipt["lease_inactive"], receipt
            assert request(port, route, headers(retired))[0] == 409
            assert request(port, health, headers(retired))[0] == 409
            code, _, body = post(binding, {"runtime_id": retired_plan["runtime_id"]})
            assert code == 200 and not json.loads(body)["bound"]
            code, _, body = post(binding, {"runtime_id": plans[remaining]["runtime_id"]})
            assert code == 200 and json.loads(body)["generation"] == remaining
            assert request(port, route, headers(remaining))[0] == 200
            assert [row["generation"] for row in json.loads(request(port, inventory, auth)[2])["instances"]] == [remaining]

            # Native health is shared for a short TTL; verify invalid and recovered
            # upstream results without replacing the still-running instance.
            def await_health(expected):
                deadline = time.monotonic() + 10
                while time.monotonic() < deadline:
                    code, _, response = request(port, health, headers(remaining))
                    if code == expected:
                        return response
                    time.sleep(.1)
                raise AssertionError(f"OpenCode health did not reach {expected}")
            fixtures[remaining][0].write_text("  ")
            await_health(503)
            owner_rows = json.loads(request(port, inventory, auth)[2])["instances"]
            assert len(owner_rows) == 1 and owner_rows[0]["phase"] == "live", owner_rows
            aggregate = json.loads(request(port, "/api/local/services/inventory", auth)[2])
            assert aggregate["opencode"]["instances"] == owner_rows, aggregate
            fixtures[remaining][0].write_text("2.4.9")
            assert json.loads(await_health(200))["version"] == "2.4.9"
            # Start Codex beside the remaining OpenCode instance. Leave both
            # children running, then close the bridge's existing owner pipe.
            # Successful host exit must include both native cleanup receipts.
            remaining_plan = plans[remaining]
            codex_record = records / ("c" * 32)
            codex_record.mkdir(mode=0o700)
            (codex_record / "environment-use").write_text(
                (fixtures[remaining][2] / "environment-use").read_text())
            codex_cli = """import json, sys
for line in sys.stdin:
    call = json.loads(line)
    if "id" in call:
        print(json.dumps({"id": call["id"], "result": {"fixture": "shutdown-codex"}}), flush=True)
"""
            code, _, body = post("/api/local/codex/bind", {
                "instance_id": "shutdown-codex", "execution_id": codex_record.name,
                "argv": [sys.executable, "-u", "-c", codex_cli],
                "cwd": remaining_plan["cwd"], "env": remaining_plan["env"],
                "label": "shutdown-codex",
            })
            assert code == 200, body
            codex_headers = {**auth, "x-agclio-codex-generation": str(json.loads(body)["generation"])}
            code, _, body = request(port, "/api/codex/rpc", codex_headers, "POST",
                                    json.dumps({"method": "account/read"}))
            assert code == 200 and json.loads(body)["result"]["fixture"] == "shutdown-codex", body
            assert request(port, health, headers(remaining))[0] == 200
            shutdown_records = (fixtures[remaining][2], codex_record)
            for record in shutdown_records:
                receipt = json.loads(subprocess.check_output([core, "session-status-v1", str(record)]))
                assert receipt["phase"] == "running" and not receipt["lease_inactive"], receipt
        for record in shutdown_records:
            receipt = json.loads(subprocess.check_output([core, "session-status-v1", str(record)]))
            assert receipt["cleanup_confirmed"] and receipt["lease_inactive"], receipt
    print("Independent owned OpenCode environments, routing, health and shared host shutdown passed")


def host_opencode_lifecycle(binary, core):
    cli = """import base64, json, sys
from http.server import BaseHTTPRequestHandler, HTTPServer
authorization = "Basic " + base64.b64encode(f"opencode:{sys.argv[2]}".encode()).decode()
class OpenCode(BaseHTTPRequestHandler):
    def do_GET(self):
        if self.path != "/api/info" or self.headers.get("Authorization") != authorization:
            self.send_error(401)
            return
        self.send_response(200)
        self.end_headers()
        self.wfile.write(json.dumps({"version": "2.4.3"}).encode())
HTTPServer(("127.0.0.1", int(sys.argv[1])), OpenCode).serve_forever()
"""
    with tempfile.TemporaryDirectory() as work:
        app = Path(work).resolve()
        files = app / "files"
        (files / "linux-runtimes/test/rootfs/root").mkdir(parents=True)
        records = files / "runtime-stdio"
        records.mkdir()
        record = records / ("a" * 32)
        record.mkdir(mode=0o700)
        lease_root = app / "no_backup/linux-environment-leases-v1"
        lease = lease_root / "test/use.lock"
        lease.parent.mkdir(parents=True)
        lease.touch(mode=0o600)
        (record / "environment-use").write_text(str(lease))
        endpoints = files / "endpoints"
        endpoints.mkdir(mode=0o700)
        token = files / "token"
        token.write_text("Abcd01234567")
        generation = str(UUID(hex=record.name))
        body = opencode_plan("app:linux:test", record, files / "linux-runtimes/test/rootfs/root", cli)
        env = dict(os.environ, AGCLIO_RUNTIME_CORE=core, AGCLIO_PERSISTENCE_LEASE_ROOT=str(lease_root))
        with start(binary, "--token-file", str(token), "--home-dir", str(files),
                   "--opencode-endpoint-file", str(endpoints), env=env) as (port, _):
            headers = {"X-AgABCD01234567_9QX": "1", "Content-Type": "application/json",
                       "x-agclio-opencode-generation": generation}
            bind = "/api/local/opencode/bind"
            health = "/api/opencode/status"
            for _ in range(2):
                code, _, response = request(port, bind, headers, "POST", json.dumps(body))
                assert code == 200 and json.loads(response)["version"] == "2.4.3", response
            assert request(port, health, headers)[0] == 200
            stop = json.dumps({"runtime_id": body["runtime_id"], "generation": generation})
            assert request(port, "/api/local/opencode/stop", headers, "POST", stop)[0] == 200
            assert request(port, health, headers)[0] == 409
            receipt = json.loads(subprocess.check_output([core, "session-status-v1", str(record)]))
            assert receipt["cleanup_confirmed"] and receipt["lease_inactive"], receipt

            # A disabled Agent must stop every native instance even when the
            # Android client has lost its cached binding. Use two environments.
            stop_all = "/api/local/opencode/stop-all"
            assert request(port, stop_all, method="POST")[0] == 401
            active = []
            for index, distro in enumerate(("test", "second")):
                (files / "linux-runtimes" / distro / "rootfs/root").mkdir(parents=True, exist_ok=True)
                next_lease = lease_root / distro / "use.lock"
                next_lease.parent.mkdir(parents=True, exist_ok=True)
                next_lease.touch(mode=0o600)
                next_record = records / (str(index + 2) * 32)
                next_record.mkdir(mode=0o700)
                (next_record / "environment-use").write_text(str(next_lease))
                home = files / "linux-runtimes" / distro / "rootfs/root"
                next_plan = opencode_plan(f"app:linux:{distro}", next_record, home, cli)
                code, _, response = request(port, bind, headers, "POST", json.dumps(next_plan), timeout=65)
                assert code == 200, response
                active.append((next_plan, next_record))
            code, _, response = request(port, stop_all, headers, "POST", "{}", timeout=15)
            assert code == 200 and json.loads(response)["success"], response
            for next_plan, next_record in active:
                receipt = json.loads(subprocess.check_output([core, "session-status-v1", str(next_record)]))
                assert receipt["cleanup_confirmed"] and receipt["lease_inactive"], receipt
                code, _, response = request(port, "/api/local/opencode/binding", headers, "POST",
                                            json.dumps({"runtime_id": next_plan["runtime_id"]}))
                assert code == 200 and not json.loads(response)["bound"], response
                stale = dict(headers, **{"x-agclio-opencode-generation": str(UUID(hex=next_record.name))})
                assert request(port, health, stale)[0] == 409
            code, _, response = request(port, stop_all, headers, "POST", "{}", timeout=15)
            assert code == 200 and json.loads(response)["success"], response
    print("Host OpenCode owned lifecycle and multi-environment stop-all passed")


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
        shutdown_during_stream(binary, token)
    print("Rust bridge smoke checks passed")


def server_managed_lifecycle(binary):
    """Linux service ownership is independent of Android's stdin parent pipe."""
    with tempfile.TemporaryDirectory() as directory:
        token = Path(directory) / "token"
        token.write_text("Abcd01234567")
        token.chmod(0o600)
        auth = {"X-AgABCD01234567_9QX": "1"}
        with start(binary, "--server-managed", "--token-file", str(token),
                   "--home-dir", directory) as (port, process):
            process.stdin.close()
            assert request(port, "/api/status")[0] == 401
            status, _, body = request(port, "/api/status", auth)
            info = json.loads(body)
            assert status == 200 and info["backend"] == "rust"
            assert info["pid"] == process.pid and "server-managed-v1" in info["capabilities"]
            status, _, body = request(port, "/api/components/inventory", auth)
            assert status == 200 and json.loads(body)["success"]
            assert request(port, "/api/shutdown", method="POST")[0] == 401
            assert process.poll() is None
            status, _, body = request(port, "/api/shutdown", auth, method="POST")
            assert status == 200 and json.loads(body)["success"]
            assert process.wait(timeout=3) == 0
    print("Native server-managed lifecycle passed")


def remote_claude_lifecycle(binary, core):
    """Exercise the fixed server deployment and native login/stop routes."""
    with tempfile.TemporaryDirectory() as directory:
        root = Path(directory)
        token = root / "token"
        token.write_text("Abcd01234567")
        token.chmod(0o600)
        cli = root / "claude"
        cli.write_text("#!" + sys.executable + "\n" + '''import json, sys
args = sys.argv[1:]
if args == ["--version"]:
    print("fixture Claude")
elif args == ["auth", "status"]:
    print(json.dumps({"loggedIn": False}))
elif args == ["auth", "logout"]:
    sys.exit(0)
elif args[:2] == ["mcp", "add-json"]:
    assert args[3] == "-"
    assert json.load(sys.stdin)["type"] == "stdio"
elif args[:2] == ["mcp", "remove"]:
    pass
elif args == ["plugin", "list", "--json", "--available"]:
    print(json.dumps({"installed":[],"available":[]}))
elif args == ["plugin", "marketplace", "list", "--json"]:
    print("[]")
else:
    for line in sys.stdin:
        frame = json.loads(line)
        if frame.get("type") == "control_request":
            print(json.dumps({"type": "control_response", "response": {
                "subtype": "success", "request_id": frame["request_id"], "response": {}}}), flush=True)
''')
        cli.chmod(0o700)
        auth = {"X-AgABCD01234567_9QX": "1", "Content-Type": "application/json"}
        session = "/api/claude/sessions/12345678-1234-1234-1234-123456789abc"
        with start(binary, "--server-managed", "--token-file", str(token),
                   "--home-dir", directory, "--claude-stdio", core, str(cli),
                   env=dict(os.environ, HOME=directory)) as (port, process):
            def post(path, body):
                status, _, raw = request(port, path, auth, "POST", json.dumps(body))
                return status, json.loads(raw)
            def get(path):
                status, _, raw = request(port, path, auth)
                return status, json.loads(raw)
            assert request(port, "/api/claude/status")[0] == 401
            assert "claude-remote-v1" in get("/api/status")[1]["capabilities"]
            status, info = get("/api/claude/status")
            assert status == 200 and info["installed"] and info["version"] == "fixture Claude"
            assert post("/api/claude/auth/login", {"method": "invalid"})[0] == 409
            assert post("/api/claude/auth/logout", {})[1]["success"]
            config = "/api/claude/manage/config/"
            storage = "/api/claude/manage/storage/"
            def manage(path, args=None, cwd=None):
                return post(path, {"cwd":cwd,"args":args or {}})
            status, settings = manage(config + "settings")
            assert status == 200 and settings["revision"] == "missing"
            assert manage(config + "save-settings", {"expected_revision":settings["revision"],
                "patch":{"model":"sonnet","permissions":{"defaultMode":"default"}}})[1]["success"]
            assert manage(config + "save-settings", {"expected_revision":"missing","patch":{"model":"opus"}})[0] == 409
            assert manage(config + "settings")[1]["settings"]["model"] == "sonnet"
            assert request(port, config + "settings", auth, "POST", json.dumps({"args":{},"config_dir":"/etc"}))[0] == 422
            assert manage(config + "mcp-add", {"name":"fixture","scope":"user","command":"/bin/true"})[1]["success"]
            assert manage(config + "mcp-remove", {"name":"fixture","scope":"user"})[1]["success"]
            assert manage(config + "plugins")[1]["marketplaces"] == []
            catalog = manage(storage + "providers")[1]
            provider = {"id":"fixture","name":"Fixture","base_url":"https://example.invalid","api_key":"private-fixture","models":[]}
            status, saved = manage(storage + "save-provider", {"id":"fixture","provider":provider,
                "expected_revision":catalog["revision"]})
            assert status == 200 and saved["success"] and "private-fixture" not in json.dumps(saved)
            assert manage(storage + "delete-provider", {"id":"fixture","expected_revision":catalog["revision"]})[0] == 409
            current = manage(storage + "providers")[1]
            assert current["providers"][0]["id"] == "fixture" and "private-fixture" not in json.dumps(current)
            assert manage(storage + "delete-provider", {"id":"fixture","expected_revision":current["revision"]})[1]["success"]
            memory = manage(storage + "memory", {"scope":"user"})[1]
            assert manage(storage + "save-memory", {"scope":"user","content":"native fixture",
                "expected_revision":memory["revision"]})[1]["success"]
            assert manage(storage + "memory", {"scope":"user"})[1]["content"] == "native fixture"
            assert manage(storage + "save-memory", {"scope":"user","content":"stale","expected_revision":memory["revision"]})[0] == 409
            from urllib.parse import quote
            for upload_path, expected in (
                ("~/.antigem/uploads/0123456789abcdef/note.txt",
                 root / "projects/.antigem/uploads/0123456789abcdef/note.txt"),
                ("~/.agclio/uploads/1123456789abcdef/recording.mp4",
                 root / "projects/.agclio/uploads/1123456789abcdef/recording.mp4"),
                (str(root / "projects/.agclio/uploads/2123456789abcdef/recording.mp4"),
                 root / "projects/.agclio/uploads/2123456789abcdef/recording.mp4"),
            ):
                status, _, payload = request(port, "/api/fs/upload?path=" + quote(upload_path) + "&conflict=fail",
                    {"X-AgABCD01234567_9QX":"1","Content-Type":"application/octet-stream"}, "POST", b"attachment fixture")
                assert status == 200, payload
                uploaded = Path(json.loads(payload)["path"])
                assert uploaded == expected
                assert uploaded.read_bytes() == b"attachment fixture"
                assert request(port, "/api/fs/raw?path=" + quote(str(uploaded)), auth)[2] == b"attachment fixture"
            old_attachment = root / ".antigem/claude-attachments/12345678-1234-1234-1234-123456789abc/old.txt"
            old_attachment.parent.mkdir(parents=True, exist_ok=True)
            old_attachment.write_text("legacy fixture")
            assert request(port, "/api/claude/attachments/raw?path=" + quote(str(old_attachment)), auth)[2] == b"legacy fixture"
            assert request(port, "/api/fs/raw?path=" + quote(str(old_attachment)), auth)[2] == b"legacy fixture"
            (old_attachment.parent / "bad.txt").symlink_to(token)
            assert request(port, "/api/claude/attachments/raw?path=" + quote(str(old_attachment.parent / "bad.txt")), auth)[0] == 404
            assert request(port, "/api/claude/attachments/raw?path=" + quote(str(token)), auth)[0] == 403
            project_key = "".join(ch if ch.isascii() and ch.isalnum() else "-" for ch in directory)
            auto_dir = root / ".claude/projects" / project_key / "memory"
            auto_dir.mkdir(parents=True)
            note = auto_dir / "test.md"
            note.write_text("native memory")
            auto = manage(storage + "auto-memory")[1]
            assert auto["files"][0]["content"] == "native memory"
            assert manage(storage + "delete-auto-memory", {"name":"test.md","expected_revision":"stale"})[0] == 409
            assert manage(storage + "delete-auto-memory", {"name":"test.md","expected_revision":auto["files"][0]["revision"]})[1]["success"]
            assert not note.exists()
            assert not get(session + "/binding")[1]["exists"]
            status, bound = post(session + "/prepare", {"model": "default"})
            assert status == 200 and bound["success"] and bound["newGeneration"]
            generation = bound["generation"]
            status, bound = post(session + "/prepare", {"model": "default"})
            assert status == 200 and not bound["newGeneration"] and bound["generation"] == generation
            assert post(session + "/stop", {"generation": generation + 1})[0] == 409
            assert post(session + "/stop", {"generation": generation})[1]["reaped"]
            assert get(session + "/binding")[1]["reaped"]
            project = next((root / ".claude/projects").iterdir())
            session_id = session.rsplit("/", 1)[1]
            transcript = project / (session_id + ".jsonl")
            transcript.write_text(json.dumps({"type":"user","uuid":"22222222-2222-2222-2222-222222222222",
                "sessionId":session_id,"cwd":directory,"message":{"role":"user","content":"fixture"}}) + "\n")
            assert post(session + "/mutate/rename", {"title":"Native title"})[1]["success"]
            assert "Native title" in transcript.read_text()
            assert post(session + "/mutate/archive", {"archived":True})[1]["success"]
            assert session_id in json.loads((root / ".claude/agy_archived.json").read_text())["sessions"]
            fork = "33333333-3333-3333-3333-333333333333"
            assert post(session + "/mutate/fork", {"new_id":fork,"title":"Fork title"})[1]["success"]
            assert (project / (fork + ".jsonl")).is_file()
            assert post("/api/claude/sessions/" + fork + "/mutate/delete", {})[1]["success"]
            assert not (project / (fork + ".jsonl")).exists()
            assert post(session + "/mutate/rewind", {"before":"22222222-2222-2222-2222-222222222222"})[1]["success"]
            assert post(session + "/mutate/delete", {})[1]["success"]
            assert not transcript.exists()
            assert post("/api/shutdown", {})[1]["success"]
            assert process.wait(timeout=3) == 0
    print("Native remote Claude lifecycle passed")


def remote_opencode_lifecycle(binary, core):
    """Real Runtime-owned native server transport with a deterministic CLI fixture."""
    import time
    with tempfile.TemporaryDirectory() as directory:
        root = Path(directory)
        token = root / "token"
        token.write_text("Abcd01234567")
        token.chmod(0o600)
        cli = root / "opencode"
        cli.write_text("#!" + sys.executable + "\n" + '''import base64, json, os, sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
assert sys.argv[1:4] == ["serve", "--hostname", "127.0.0.1"]
port = int(sys.argv[5])
secret = os.environ["OPENCODE_PASSWORD"]
assert secret == os.environ["OPENCODE_SERVER_PASSWORD"]
assert os.environ["OPENCODE_DISABLE_AUTOUPDATE"] == "1"
from pathlib import Path
assert Path(os.environ["OPENCODE_CONFIG"]) == Path.home() / ".antigem_bridge/opencode/opencode.json"
assert Path(os.environ["OPENCODE_CONFIG"]).is_file()
expected = "Basic " + base64.b64encode(("opencode:" + secret).encode()).decode()
class API(BaseHTTPRequestHandler):
    def log_message(self, *_): pass
    def do_GET(self):
        if self.headers.get("Authorization") != expected:
            self.send_response(401)
            self.end_headers()
            return
        if self.path == "/api/fixture/exit":
            os._exit(0)
        if self.path == "/api/credential":
            result = json.dumps({"data":[{"id":"fixture","integrationID":"test","label":"Test","active":True,
                "value":{"type":"oauth","accessToken":"private-fixture"}}]}).encode()
        else:
            result = json.dumps({"version":"2.1.3","pid":os.getpid(),"urls":[],"paths":{}}).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(result)))
        self.end_headers()
        self.wfile.write(result)
ThreadingHTTPServer(("127.0.0.1", port), API).serve_forever()
''')
        cli.chmod(0o700)
        auth = {"X-AgABCD01234567_9QX": "1"}
        for unexpected_exit in (False, True):
            with start(binary, "--server-managed", "--token-file", str(token),
                       "--home-dir", directory, "--opencode-stdio", core, str(cli),
                       env=dict(os.environ, HOME=directory)) as (port, process):
                assert request(port, "/api/opencode/status")[0] == 401
                caps = json.loads(request(port, "/api/status", auth)[2])["capabilities"]
                assert "opencode-owned-v1" in caps and "opencode-remote-config-v1" in caps
                from fcntl import flock, LOCK_EX, LOCK_NB
                with (root / ".antigem_bridge/.opencode-owner.lock").open("r+") as owner:
                    try:
                        flock(owner, LOCK_EX | LOCK_NB)
                    except BlockingIOError:
                        pass
                    else:
                        raise AssertionError("OpenCode config ownership not held")
                def config(action, id="", value=None, **scope):
                    code, _, raw = request(port, "/api/opencode/config", {**auth,"Content-Type":"application/json"},
                        "POST", json.dumps({"action":action,"id":id,"value":value,**scope}))
                    return code, json.loads(raw)
                assert config("providers.list")[0] == 200
                assert config("providers.list", distro="ubuntu")[0] == 400
                assert config("owner.release")[0] == 400
                code, saved = config("providers.add", value={"id":"fixture","name":"Fixture","base_url":"https://example.invalid/v1",
                    "kind":"openai","api_key":"private-fixture","models":[{"id":"demo"}]})
                assert code == 200 and "private-fixture" not in json.dumps(saved)
                provider_id = saved["provider"]["id"]
                overlay = root / ".antigem_bridge/opencode/opencode.json"
                assert json.loads(overlay.read_text())["providers"][provider_id]["settings"]["apiKey"] == "private-fixture"
                assert config("mcp.put", "fixture", {"type":"local","command":["/bin/true"]})[0] == 200
                assert "fixture" in config("mcp.list")[1]["servers"]
                assert config("mcp.delete", "fixture")[0] == 200
                assert config("providers.delete", provider_id)[0] == 200
                code, _, raw = request(port, "/api/opencode/credentials", auth)
                assert code == 200 and "private-fixture" not in raw.decode() and json.loads(raw)["credentials"][0]["type"] == "oauth"
                code, _, raw = request(port, "/api/opencode/oauth-callback", {**auth,"Content-Type":"application/json"},
                    "POST", json.dumps({"url":f"http://127.0.0.1:{port}/callback?code=fixture"}))
                assert code == 409
                code, _, raw = request(port, "/api/opencode/status", auth)
                assert code == 200 and json.loads(raw)["running"]
                code, _, raw = request(port, "/api/opencode/x/info", auth)
                assert code == 200
                pid = json.loads(raw)["pid"]
                if unexpected_exit:
                    assert request(port, "/api/opencode/x/fixture/exit", auth)[0] == 502
                    for _ in range(40):
                        if request(port, "/api/opencode/status", auth)[0] == 503:
                            break
                        time.sleep(0.1)
                    else:
                        raise AssertionError("OpenCode proxy did not retire")
                    assert process.poll() is None
                assert request(port, "/api/shutdown", auth, "POST")[0] == 200
                assert process.wait(timeout=5) == 0
                try:
                    os.kill(pid, 0)
                except ProcessLookupError:
                    pass
                else:
                    raise AssertionError("OpenCode child was not reaped")
    print("Native remote OpenCode lifecycle passed")


def remote_agy_rejects_invalid_deployment(binary, core):
    """The remote launch adapter must never run arbitrary non-ELF launchers."""
    with tempfile.TemporaryDirectory() as directory:
        root = Path(directory)
        token = root / "token"
        token.write_text("abcd01234567")
        token.chmod(0o600)
        cli = root / "agy"
        marker = root / "launched"
        source = "#!/bin/sh\ntouch " + str(marker) + "\n"
        cli.write_text(source)
        cli.chmod(0o700)
        with socket.socket() as sock:
            sock.bind(("127.0.0.1", 0))
            hub_port = str(sock.getsockname()[1])
        args = [binary, "--port", "0", "--home-dir", directory,
                "--agy-hub", core, str(cli), hub_port]
        for flags in ([], ["--server-managed", "--token-file", str(token)]):
            result = subprocess.run(args + flags, input=b"", capture_output=True, timeout=10)
            assert result.returncode != 0
            assert not marker.exists()
            assert cli.read_text() == source
            assert not (root / ".antigem/rust-hub/agy-hub").exists()
    print("Native remote Hub invalid deployment rejected")


def remote_agy_accounts(binary, core):
    """Native ELF fixture tests the actual Hub supervisor and account store.
    The fixture implements discovery, not Google's real account RPC."""
    import hashlib
    import time
    with tempfile.TemporaryDirectory() as directory:
        root = Path(directory)
        token = root / "token"
        token.write_text("abcd01234567")
        token.chmod(0o600)
        source = root / "fixture.rs"
        cli = root / "agy"
        source.write_text(r'''
use std::{io::{Read,Write},net::TcpListener};
fn main() {
    let anchor=std::hint::black_box("x-codeium-csrf-token");
    assert_eq!(anchor.len(),20);
    let port:u16=std::env::args().find_map(|a|a.strip_prefix("--hub-port=").map(str::to_owned)).unwrap().parse().unwrap();
    let listener=TcpListener::bind(("127.0.0.1",port)).unwrap();
    for mut stream in listener.incoming().flatten() {
        let mut buf=[0u8;8192];
        let _=stream.read(&mut buf);
        let body=format!(r#"{{"csrfToken":"fixture-{}"}}"#,std::process::id());
        let _=write!(stream,"HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",body.len(),body);
    }
}
''')
        subprocess.run(["rustc", "--edition=2024", str(source), "-o", str(cli)], check=True, timeout=60)
        original = hashlib.sha256(cli.read_bytes()).hexdigest()
        account_dir = root / ".gemini"
        account_dir.mkdir(mode=0o700)
        live = account_dir / "jetski-standalone-oauth-token"
        def login(email, secret):
            return {"id_token_email":email,"auth_method":"oauth","token":{"refresh_token":secret}}
        def write_live(value):
            live.write_text(json.dumps(value))
            live.chmod(0o600)
        write_live(login("first@example.invalid", "first-secret"))
        with socket.socket() as sock:
            sock.bind(("127.0.0.1", 0))
            hub_port = str(sock.getsockname()[1])
        auth = {"X-Agabcd01234567_9qx":"1","Content-Type":"application/json"}
        with start(binary, "--server-managed", "--token-file", str(token),
                   "--home-dir", directory, "--agy-hub", core, str(cli), hub_port,
                   env=dict(os.environ, HOME=directory)) as (port, process):
            def post(path, body):
                code, _, raw = request(port, path, auth, "POST", json.dumps(body), timeout=20)
                assert "first-secret" not in raw.decode() and "second-secret" not in raw.decode()
                return code, json.loads(raw)
            def binding():
                for _ in range(50):
                    status = json.loads(request(port, "/api/agy/hub/status", auth)[2])
                    gen = status["generation"]
                    code, probe = post("/api/agy/hub/probe", {"generation":gen})
                    if code == 200 and probe["csrfCandidate"]:
                        return gen, probe["csrfCandidate"]
                    time.sleep(0.1)
                raise AssertionError("Hub owned listener not ready")
            def accounts(bind, action, observed_email=None, **kwargs):
                gen, csrf = bind
                req = {"generation":gen,"action":action,**kwargs}
                if observed_email:
                    req["expectedAccount"] = hashlib.sha256(observed_email.encode()).hexdigest()
                    req["nativeSignedIn"] = True
                return post("/api/agy/hub/accounts", {"csrf":csrf,"request":req})
            assert request(port, "/api/agy/hub/status")[0] == 401
            first = binding()
            code, state = accounts(first, "state", "first@example.invalid")
            assert code == 200 and state["result"]["current"]["email"] == "first@example.invalid"
            assert accounts(first, "save", "wrong@example.invalid")[1]["result"]["error"] == "native_account_unconfirmed"
            assert accounts((first[0], "wrong-csrf"), "save", "first@example.invalid")[0] == 409
            assert accounts(first, "clear", "first@example.invalid")[1]["result"]["error"] == "current_not_saved"
            assert binding() == first
            assert accounts(first, "save", "first@example.invalid")[1]["result"]["current"]["saved"]
            # Seed a second compatible saved account without returning credentials.
            saved = account_dir / "antigem-accounts" / "second.json"
            saved.write_text(json.dumps({"email":"second@example.invalid","name":"Second",
                                        "token":login("second@example.invalid","second-secret")}))
            saved.chmod(0o600)
            code, switched = accounts(first, "switch", "first@example.invalid", email="second@example.invalid")
            assert code == 200 and switched["result"]["current"]["email"] == "second@example.invalid"
            second = binding()
            assert second[0] == switched["generation"] and second[0] != first[0]
            assert accounts(first, "clear", "first@example.invalid", force=True)[0] == 409
            assert json.loads(live.read_text())["id_token_email"] == "second@example.invalid"
            code, cleared = accounts(second, "clear", "second@example.invalid", force=True)
            assert code == 200 and not cleared["result"]["current"]["signedIn"]
            assert not live.exists()
            last = binding()
            assert last[0] != second[0]
            assert request(port, "/api/shutdown", auth, "POST")[0] == 200
            assert process.wait(timeout=8) == 0
        with start(binary, "--server-managed", "--token-file", str(token),
                   "--home-dir", directory, "--agy-hub", core, str(cli), hub_port,
                   env=dict(os.environ, HOME=directory)) as (port, process):
            restarted = binding()
            assert restarted[0] not in {first[0], second[0], last[0]}, "Hub generation reused across service restart"
            assert post("/api/agy/hub/probe", {"generation":last[0]})[0] == 409
            assert accounts(last, "state")[0] == 409
            # Real archive service must preserve native files and resume the
            # existing Hub owner, not invoke a retired Go download handler.
            import io
            import zipfile
            native = root / ".gemini/antigravity-cli"
            (native / "conversations").mkdir(parents=True, exist_ok=True)
            (native / "brain/fixture-chat").mkdir(parents=True, exist_ok=True)
            transcript = native / "conversations/fixture-chat.db"
            transcript.write_bytes(b"fixture transcript")
            (native / "brain/fixture-chat/custom_title.txt").write_text("Fixture title")
            payload = {"generation":restarted[0],"csrf":restarted[1],"id":"fixture-chat"}
            code, _, _ = request(port, "/api/agy/hub/archive/export", auth, "POST",
                                 json.dumps({**payload,"id":"../token"}), timeout=20)
            assert code == 409 and binding() == restarted
            code, _, archived = request(port, "/api/agy/hub/archive/export", auth, "POST",
                                        json.dumps(payload), timeout=20)
            assert code == 200
            with zipfile.ZipFile(io.BytesIO(archived)) as archive:
                manifest = json.loads(archive.read("manifest.json"))
                assert manifest["conversation_id"] == "fixture-chat" and manifest["title"] == "Fixture title"
                assert archive.read("conversations/fixture-chat.db") == b"fixture transcript"
            assert transcript.read_bytes() == b"fixture transcript"
            assert binding()[0] != restarted[0]
            assert post("/api/agy/hub/probe", {"generation":restarted[0]})[0] == 409
            assert request(port, "/api/shutdown", auth, "POST")[0] == 200
            assert process.wait(timeout=8) == 0
        assert hashlib.sha256(cli.read_bytes()).hexdigest() == original
        assert not (root / ".antigem/rust-hub/hub-active.marker").exists()
    print("Native remote AGY account lifecycle passed")


if __name__ == "__main__":
    main(sys.argv[1])
    server_managed_lifecycle(sys.argv[1])
    if len(sys.argv) >= 3:
        host_opencode_instances(sys.argv[1], str(Path(sys.argv[2]).resolve()))
        host_codex_instances(sys.argv[1], str(Path(sys.argv[2]).resolve()))
        component_lifecycle(sys.argv[1])
        host_codex_lifecycle(sys.argv[1], str(Path(sys.argv[2]).resolve()))
        host_opencode_lifecycle(sys.argv[1], str(Path(sys.argv[2]).resolve()))
        remote_claude_lifecycle(sys.argv[1], str(Path(sys.argv[2]).resolve()))
        remote_opencode_lifecycle(sys.argv[1], str(Path(sys.argv[2]).resolve()))
        remote_agy_rejects_invalid_deployment(sys.argv[1], str(Path(sys.argv[2]).resolve()))
        remote_agy_accounts(sys.argv[1], str(Path(sys.argv[2]).resolve()))
    if len(sys.argv) == 4:
        direct_codex(sys.argv[1], sys.argv[2], sys.argv[3])
        direct_codex_exit(sys.argv[1], sys.argv[2])
