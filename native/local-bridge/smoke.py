"""Verify Rust bridge startup, Go-compatible HTTP contracts, and the owner pipe."""

from pathlib import Path
import json
import os
import socket
import subprocess
import sys
import tempfile
from tests.smoke_support import (
    request,
    start,
    write_cli_elf_fixture,
)
from tests.smoke_codex import (
    direct_codex,
    direct_codex_exit,
    host_codex_instances,
    host_codex_lifecycle,
)
from tests.smoke_opencode import (
    host_opencode_instances,
    host_opencode_lifecycle,
    opencode_proxy,
    shutdown_during_stream,
)
from tests.smoke_remote import (
    remote_agy_accounts,
    remote_agy_rejects_invalid_deployment,
    remote_claude_lifecycle,
    remote_opencode_lifecycle,
)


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
            initial = inventory()
            assert initial == {"tool": "node", "kind": "shared", "missing": True,
                               "active": None, "releases": [], "bytes": 0, "cacheBytes": 0}, initial
            root = Path(work) / "components"
            target = root / "node" / "linux-arm64"
            for version in ("v1.0.0", "v2.0.0"):
                entry = target / version / "bin" / "node"
                entry.parent.mkdir(parents=True)
                entry.write_bytes(b"fixture")
                entry.chmod(0o700)
                (entry.parent.parent / ".agclio-source-sha256").write_text("a" * 64 + "\n")
            (target / "active").write_text("v1.0.0\n")
            installed = inventory()
            assert installed["active"] == "v1.0.0"
            assert installed["missing"] is False
            assert len(installed["releases"]) == 2
            assert [item["target"] for item in installed["targets"]] == ["linux-arm64"]
            assert installed["targets"][0]["releases"] == installed["releases"]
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
