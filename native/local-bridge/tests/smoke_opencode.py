"""OpenCode proxy, shutdown and host lifecycle smoke scenarios."""

from http.client import HTTPConnection
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from threading import Event, Thread
from pathlib import Path
import base64
import json
import os
import subprocess
import sys
import tempfile
from uuid import UUID
from tests.smoke_support import request, start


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
                assert request(
                    port, base + "/session",
                    {**headers, "Origin": "https://fixture.invalid"},
                    method="POST", body=b'{}',
                )[0] == 403
                assert not upstream_calls
                status, response_headers, body = request(
                    port, base + "/session?directory=%2Fwork%2Ftwo%20words",
                    {**headers, "Authorization": "Bearer fixture",
                     "Cookie": "private=1",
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
                # The child can answer RPC after spawn but before runtime-core
                # durably transitions its owned receipt from launching to running.
                deadline = time.monotonic() + 5
                while True:
                    receipt = json.loads(subprocess.check_output([core, "session-status-v1", str(record)]))
                    if receipt["phase"] != "launching" or receipt["lease_inactive"] or time.monotonic() >= deadline:
                        break
                    time.sleep(.02)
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
