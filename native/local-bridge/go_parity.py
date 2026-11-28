"""Exercise Rust against a real Go Bridge with disposable state and no Agent CLIs."""

from contextlib import contextmanager
import base64
import hashlib
import json
import os
from pathlib import Path
import secrets
import socket
import subprocess
import sys
import tempfile
import time

from smoke import request, start

GO_SECRET = "agcliotest01"
RUST_SECRET = "rustlab00001"
GO_AUTH = {f"x-ag{GO_SECRET}_9qx": "1"}
RUST_AUTH = {f"x-ag{RUST_SECRET}_9qx": "1"}


@contextmanager
def go_bridge(binary, home):
    with socket.socket() as reservation:
        reservation.bind(("127.0.0.1", 0))
        port = reservation.getsockname()[1]
    env = dict(os.environ, HOME=str(home), WORKSPACE_DIR=str(home),
               BIND="127.0.0.1", PATH="/system/bin")
    with (home / "go.log").open("w+b") as log, subprocess.Popen(
        [binary, "-f", "--token", GO_SECRET, "-p", str(port), "--no-hub"],
        env=env, stdout=log, stderr=subprocess.STDOUT, cwd=home
    ) as process:
        try:
            deadline = time.monotonic() + 15
            while time.monotonic() < deadline and process.poll() is None:
                try:
                    if request(port, "/api/health")[0] == 200:
                        break
                except OSError:
                    pass
                time.sleep(0.1)
            else:
                log.seek(0)
                raise RuntimeError(f"Go Bridge startup failed: {log.read(4096)!r}")
            yield port
        finally:
            if process.poll() is None:
                try:
                    request(port, "/api/shutdown", GO_AUTH, "POST")
                    process.wait(timeout=5)
                except (OSError, subprocess.TimeoutExpired):
                    process.kill()
                    process.wait()


def read_frame(stream):
    first, second = stream.read(2)
    assert first == 0x81 and not second & 0x80, (first, second)
    length = second
    if length in (126, 127):
        length = int.from_bytes(stream.read(2 if length == 126 else 8), "big")
    assert length < 1_048_576
    return json.loads(stream.read(length))


def send_text(sock, value):
    body = json.dumps(value).encode()
    assert len(body) < 126
    mask = secrets.token_bytes(4)
    sock.sendall(bytes((0x81, 0x80 | len(body))) + mask +
                 bytes(byte ^ mask[i % 4] for i, byte in enumerate(body)))


@contextmanager
def websocket(port, path, auth):
    key = base64.b64encode(secrets.token_bytes(16)).decode()
    expected = base64.b64encode(hashlib.sha1(
        (key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encode()
    ).digest())
    headers = {"Host": f"127.0.0.1:{port}", "Connection": "Upgrade",
               "Upgrade": "websocket", "Sec-WebSocket-Key": key,
               "Sec-WebSocket-Version": "13", **auth}
    with socket.create_connection(("127.0.0.1", port), timeout=3) as sock:
        handshake = f"GET {path} HTTP/1.1\r\n"
        handshake += "".join(f"{name}: {value}\r\n" for name, value in headers.items())
        sock.sendall((handshake + "\r\n").encode())
        with sock.makefile("rb") as stream:
            result = stream.readline().split()
            assert len(result) >= 2 and result[1] == b"101", (path, result)
            fields = {}
            while (line := stream.readline()) not in (b"\r\n", b""):
                name, value = line.split(b":", 1)
                fields[name.lower()] = value.strip()
            assert fields[b"sec-websocket-accept"] == expected
            yield sock, stream


def check(go_port, rust_port):
    identity_status, _, body = request(go_port, "/api/server/info", GO_AUTH)
    assert identity_status == 200
    identity = json.loads(body)
    assert request(rust_port, "/api/server/info")[0] == 401
    rust_status, _, reported = request(rust_port, "/api/server/info", {
        **RUST_AUTH, "Host": f"127.0.0.1:{go_port}",
    })
    assert rust_status == 200
    snapshot = json.loads(reported)
    assert abs(snapshot.pop("uptime") - identity.pop("uptime")) < 3
    assert snapshot == identity, (snapshot, identity)
    generation = identity.get("generation")
    if generation:
        assert len(generation) == 32
        path = "/api/codex/status"
        current = {**GO_AUTH, "X-Agclio-Bridge-Generation": generation}
        stale = {**GO_AUTH, "X-Agclio-Bridge-Generation": "0" * 32}
        assert request(go_port, path, current)[0] == 200
        status, _, body = request(go_port, path, stale)
        assert status == 409 and json.loads(body)["code"] == "bridge_generation_changed"
    go_code, _, go_body = request(go_port, "/api/status", GO_AUTH)
    rust_code, _, rust_body = request(rust_port, "/api/status", RUST_AUTH)
    assert go_code == rust_code == 200
    go_status, rust_status = json.loads(go_body), json.loads(rust_body)
    assert abs(go_status.pop("uptime") - rust_status.pop("uptime")) < 3
    go_status.pop("timestamp")
    rust_status.pop("timestamp")
    assert go_status == rust_status
    paths = ("/api/agy/accounts", "/api/codex/status", "/api/claude/status")
    for path in paths:
        direct = request(go_port, path, GO_AUTH)
        relayed = request(rust_port, path, RUST_AUTH)
        assert direct[0] == relayed[0]
        assert json.loads(direct[2]) == json.loads(relayed[2]), path

    sockets = ("/ws", "/api/codex/ws?since=0",
               "/api/claude/session?id=6fcf06fa-aaaa-4800-8000-000000000001&since=0")
    for path in sockets:
        with websocket(go_port, path, GO_AUTH) as (go_sock, go_stream), \
             websocket(rust_port, path, RUST_AUTH) as (rust_sock, rust_stream):
            assert read_frame(go_stream) == read_frame(rust_stream), path
            if path == "/ws":
                send_text(go_sock, {"type": "ping"})
                send_text(rust_sock, {"type": "ping"})
                assert read_frame(go_stream) == read_frame(rust_stream) == {"type": "pong"}


def main(rust, go):
    rust, go = str(Path(rust).resolve()), str(Path(go).resolve())
    with tempfile.TemporaryDirectory() as directory:
        home = Path(directory)
        go_token, rust_token = home / "go-token", home / "rust-token"
        go_token.write_text(GO_SECRET)
        rust_token.write_text(RUST_SECRET)
        with go_bridge(go, home) as port, start(
            rust, "--token-file", str(rust_token),
            "--legacy-go-port", str(port), "--legacy-go-token-file", str(go_token)
        ) as (relay, _):
            check(port, relay)
    print("Real Go/Rust parity passed for AGY, Codex and Claude HTTP and WebSocket")


if __name__ == "__main__":
    main(*sys.argv[1:])
