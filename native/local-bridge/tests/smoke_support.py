"""Bridge process, HTTP and CLI fixture helpers."""

from contextlib import contextmanager
from http.client import HTTPConnection
import json
import struct
import subprocess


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
