"""Exercise runtime leases, concurrent execution and crash recovery."""
import concurrent.futures
import json
import os
from pathlib import Path
import secrets
import select
import shutil
import subprocess
import sys
import tempfile
import time

from smoke import launch, assert_gone, start


def check(binary, root, shell, index):
    directory = root / secrets.token_hex(16)
    directory.mkdir(mode=0o700)
    mode = "pty-v1" if index % 2 else "stdio-v1"
    nonce = secrets.token_hex(16)
    args = [binary, mode, nonce, str(os.getpid()), str(directory)]
    terminal = {"rows": 24, "cols": 80} if index % 2 else None

    def state():
        return json.loads(subprocess.check_output(
            [binary, "session-status-v1", str(directory)], timeout=3))

    with subprocess.Popen(args, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                          stderr=subprocess.PIPE, env={}) as process:
        try:
            assert select.select([process.stdout], [], [], 4)[0]
            assert process.stdout.readline() == f"AGCLIO/1 {nonce} {os.getpid()}\n".encode()
            assert state()["phase"] == "launching"
            duplicate = subprocess.run(args, capture_output=True, timeout=4)
            assert duplicate.returncode == 125 and duplicate.stdout == b""
            env = {"PATH": os.environ["PATH"], "TERM": "xterm-256color"}
            launch(process, [shell, "-c", 'echo "$$"; exec sleep 60'], env, terminal)
            assert select.select([process.stdout], [], [], 4)[0]
            pid = int(process.stdout.readline())
            for _ in range(40):
                snapshot = state()
                if snapshot["phase"] == "running":
                    break
                time.sleep(0.025)
            else:
                raise AssertionError(snapshot)
            assert snapshot["id"] == directory.name and snapshot["transport"] == mode
            if index % 3 == 0:
                process.kill()
                assert process.wait(timeout=4) == -9
                assert state()["phase"] == "lost"
            else:
                process.terminate()
                assert process.wait(timeout=4) == 143
                assert state()["phase"] == "cancelled"
            assert_gone(pid)
            assert not subprocess.run(args, capture_output=True, timeout=4).stdout
        finally:
            if process.poll() is None:
                process.terminate()
            process.communicate(timeout=5)


def detached_child(binary, stop="cancel"):
    process = start(binary)
    child = None
    try:
        snippet = """
import os, signal
worker = os.getppid()
if os.fork() == 0:
    os.setsid()
    print(os.getpid(), os.getsid(0), worker, flush=True)
    signal.pause()
else:
    signal.pause()
"""
        launch(process, [sys.executable, "-c", snippet], {"PATH": os.environ["PATH"]}, owned_tree=True)
        assert select.select([process.stdout], [], [], 4)[0]
        child, session, worker = map(int, process.stdout.readline().split())
        assert child == session
        if stop == "cancel":
            process.terminate()
            expected = 143
        elif stop == "outer":
            process.kill()
            expected = -9
        else:
            assert worker != process.pid
            os.kill(worker, 9)
            expected = 137
        assert process.wait(timeout=4) == expected
        deadline = time.monotonic() + 3
        while Path(f"/proc/{child}").exists() and time.monotonic() < deadline:
            time.sleep(0.025)
        assert not Path(f"/proc/{child}").exists(), f"{stop}: detached descendant still exists"
    finally:
        if process.poll() is None:
            process.terminate()
        if child is not None and Path(f"/proc/{child}").exists():
            try:
                os.kill(child, 9)
            except ProcessLookupError:
                pass
        process.communicate(timeout=5)


if __name__ == "__main__":
    binary = str(Path(sys.argv[1]).resolve())
    shell = shutil.which("sh")
    assert shell
    with tempfile.TemporaryDirectory(prefix="ac-sessions-") as directory:
        with concurrent.futures.ThreadPoolExecutor(max_workers=6) as pool:
            jobs = [pool.submit(check, binary, Path(directory), shell, i) for i in range(12)]
            for job in jobs:
                job.result()
    for stop in ("cancel", "outer", "worker"):
        detached_child(binary, stop)
    print("12 concurrent stdio/PTY leases, crash recovery and detached descendant cleanup passed")
