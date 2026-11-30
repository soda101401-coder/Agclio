"""Exercise the executable as a host would, using real local CLI processes."""
import json
import os
import pathlib
import secrets
import shutil
import signal
import struct
import subprocess
import sys
import time


def start(binary, mode="stdio-v1"):
    nonce = secrets.token_hex(16)
    process = subprocess.Popen(
        [binary, mode, nonce, str(os.getpid())],
        stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
        env={},
    )
    assert process.stdout.readline() == f"AGCLIO/1 {nonce} {os.getpid()}\n".encode()
    return process


def send_frame(process, payload):
    process.stdin.write(struct.pack(">I", len(payload)) + payload)
    process.stdin.flush()


def launch(process, argv, env, terminal=None, *, owned_tree=False):
    request = {"argv": argv, "env": env}
    if owned_tree:
        request["owned_tree"] = True
    if terminal is not None:
        request["terminal"] = terminal
    send_frame(process, json.dumps(request).encode())


def assert_gone(pid):
    for _ in range(100):
        stat = pathlib.Path(f"/proc/{pid}/stat")
        try:
            if stat.read_text().rsplit(")", 1)[1].split()[0] == "Z":
                return
        except (FileNotFoundError, ProcessLookupError):
            return
        time.sleep(0.02)
    raise AssertionError(f"Process {pid} is still running")


if __name__ == "__main__":
    binary = sys.argv[1]
    shell = shutil.which("sh")
    assert shell
    if "--orphan" in sys.argv:
        process = start(binary)
        launch(process, [shell, "-c", 'sleep 60 & echo "$!"; wait'], {"PATH": os.environ["PATH"]})
        print(int(process.stdout.readline()), flush=True)
        os._exit(0)
    for _ in range(2):
        process = start(binary)
        out, err = process.communicate(timeout=3)
        assert (process.returncode, out, err) == (0, b"", b"")

    process = start(binary)
    launch(process, [shell, "-c", "printf '%s:' \"$VALUE\"; cat; echo error >&2; exit 7"],
           {"VALUE": "ok", "PATH": os.environ["PATH"]})
    out, err = process.communicate(b"raw\x00data\xff\n", timeout=3)
    assert (process.returncode, out, err) == (7, b"ok:raw\x00data\xff\n", b"error\n")

    process = start(binary)
    out, err = process.communicate(struct.pack(">I", 2**30), timeout=3)
    assert (process.returncode, out, err) == (143, b"", b"Agclio runtime launch rejected: invalid launch frame length\n")

    for stop in ("exit", "cancel"):
        process = start(binary)
        launch(process, [shell, "-c", 'sleep 60 & echo "$!"; ' + (
            "exit 17" if stop == "exit" else "wait"
        )], {"PATH": os.environ["PATH"]})
        child = int(process.stdout.readline())
        if stop == "cancel":
            process.send_signal(signal.SIGTERM)
        assert process.wait(timeout=3) == (17 if stop == "exit" else 143)
        assert_gone(child)
        assert not pathlib.Path(f"/proc/{child}").exists(), "group child was not reaped"
    # Double fork and setsid put the descendant outside the original group.
    detached = """
import os
import time

r, w = os.pipe()
if os.fork():
    os.close(w)
    os.read(r, 1)
    os._exit(0)
os.close(r)
os.setsid()
if os.fork():
    os._exit(0)
print(os.getpid(), flush=True)
os.write(w, b"x")
os.close(w)
time.sleep(60)
"""
    for stop in ("exit", "cancel"):
        process = start(binary)
        command = '"$1" -c "$2"; ' + ('exit 17' if stop == "exit" else 'read -r unused')
        launch(process, [shell, "-c", command, "fixture", sys.executable, detached],
               {"PATH": os.environ["PATH"]}, owned_tree=True)
        child = int(process.stdout.readline())
        if stop == "cancel":
            process.send_signal(signal.SIGTERM)
        assert process.wait(timeout=3) == (17 if stop == "exit" else 143)
        assert not pathlib.Path(f"/proc/{child}").exists(), "detached child was not reaped"

    helper = subprocess.check_output([sys.executable, __file__, binary, "--orphan"], timeout=5)
    assert_gone(int(helper))

    process = start(binary)
    launch(process, [shell, "-c", 'echo "$$"; exec sleep 60'], {"PATH": os.environ["PATH"]})
    child = int(process.stdout.readline())
    process.kill()
    process.wait(timeout=3)
    assert_gone(child)
    print("Runtime core smoke tests passed")
