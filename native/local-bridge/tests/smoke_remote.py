"""Remote Claude, OpenCode and AGY lifecycle smoke scenarios."""

from pathlib import Path
import json
import os
import socket
import subprocess
import sys
import tempfile
from tests.smoke_support import request, start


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
