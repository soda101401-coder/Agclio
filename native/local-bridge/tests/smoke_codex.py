"""Codex app-server and host lifecycle smoke scenarios."""

from pathlib import Path
import base64
import json
import os
import socket
import subprocess
import sys
import tempfile
from tests.smoke_support import request, start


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
            code, error = post("/api/components/install", {})
            assert code == 422 and error["success"] is False and "missing field `tool`" in error["error"], error
            code, _, body = request(port, "/api/components/jobs", auth)
            assert code == 200 and json.loads(body)["success"] and json.loads(body)["jobs"] == []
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
