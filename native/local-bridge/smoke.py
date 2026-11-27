"""Verify Rust bridge startup, Go-compatible HTTP contracts, and the owner pipe."""

from contextlib import contextmanager
from http.client import HTTPConnection
from pathlib import Path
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


def request(port, path, headers=None, method="GET"):
    connection = HTTPConnection("127.0.0.1", port, timeout=3)
    try:
        connection.request(method, path, headers=headers or {})
        response = connection.getresponse()
        return response.status, response.headers, response.read()
    finally:
        connection.close()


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
    print("Rust bridge smoke checks passed")


if __name__ == "__main__":
    main(sys.argv[1])
