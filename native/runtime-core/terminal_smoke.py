"""Drive the same outer TTY adapter used by Android TerminalSession."""
import errno
import fcntl
import json
import os
from pathlib import Path
import pty
import secrets
import select
import shutil
import struct
import subprocess
import sys
import tempfile
import termios
import time


binary = str(Path(sys.argv[1]).resolve())
shell = shutil.which("sh")
assert shell and shutil.which("stty")


def resize(fd, rows, cols):
    fcntl.ioctl(fd, termios.TIOCSWINSZ, struct.pack("HHHH", rows, cols, 0, 0))


def read_until(fd, marker):
    data = b""
    deadline = time.monotonic() + 4
    while marker not in data:
        assert select.select([fd], [], [], max(0, deadline - time.monotonic()))[0], data
        try:
            chunk = os.read(fd, 4096)
        except OSError as err:
            if err.errno == errno.EIO:
                raise AssertionError(data) from err
            raise
        assert chunk, data
        data += chunk
    return data


with tempfile.TemporaryDirectory(prefix="ac-terminal-") as root:
    record = Path(root) / secrets.token_hex(16)
    record.mkdir(mode=0o700)
    master, slave = pty.openpty()
    resize(slave, 24, 80)
    argv = [binary, "terminal-v1", str(os.getpid()), str(record), "owned", shell, "sh", "-c",
            "stty -echo; stty size; echo READY; read -r line; stty size; echo GOT:$line; exit 17"]
    process = subprocess.Popen(argv, stdin=slave, stdout=slave, stderr=slave)
    os.close(slave)
    try:
        assert b"24 80" in read_until(master, b"READY\r\n")
        resize(master, 35, 101)
        time.sleep(0.15)
        os.write(master, b"terminal-data\r")
        data = read_until(master, b"GOT:terminal-data\r\n")
        assert b"35 101" in data, data
        assert process.wait(timeout=4) == 17
        snapshot = json.loads(subprocess.check_output([binary, "session-status-v1", str(record)], timeout=4))
        assert snapshot["phase"] == "exited" and snapshot["exit_code"] == 17
    finally:
        os.close(master)
        if process.poll() is None:
            process.terminate()
        process.wait(timeout=4)
print("Android terminal adapter CLI, raw input, resize and cross-process status passed")


def persistent_tmux(root):
    tmux = shutil.which("tmux")
    assert tmux, "tmux is required for the persistence test"
    socket = str(Path(root) / "s")
    args = [tmux, "-f", "/dev/null", "-S", socket]
    env = dict(os.environ, SHELL=shell, HOME=root, TERM="xterm-256color")
    name = "agclio-" + secrets.token_hex(16)

    def tmux_query(*command):
        return subprocess.check_output(args + list(command), env=env, timeout=3).strip()

    identities = []
    try:
        for command in (["new-session", "-s", name], ["attach-session", "-t", "=" + name]):
            record = Path(root) / secrets.token_hex(16)
            record.mkdir(mode=0o700)
            master, slave = pty.openpty()
            resize(slave, 24, 80)
            process = subprocess.Popen(
                [binary, "terminal-v1", str(os.getpid()), str(record), "group", tmux, "tmux"]
                + args[1:] + command, stdin=slave, stdout=slave, stderr=slave, env=env)
            os.close(slave)
            try:
                until = time.monotonic() + 4
                while True:
                    client = subprocess.run(
                        args + ["list-clients", "-t", name, "-F", "#{client_pid}"],
                        env=env, capture_output=True, timeout=3)
                    if client.returncode == 0 and client.stdout.strip():
                        break
                    assert time.monotonic() < until and process.poll() is None, client.stderr
                    time.sleep(0.05)
                assert tmux_query("list-sessions", "-F", "#{session_name}") == name.encode()
                identities.append(tmux_query("display-message", "-p", "-t", name, "#{pane_id}:#{pane_pid}"))
                process.terminate()
                assert process.wait(timeout=4) == 143
            finally:
                os.close(master)
                if process.poll() is None:
                    process.terminate()
                process.wait(timeout=4)
        assert identities[0] == identities[1], identities
        tmux_query("kill-session", "-t", "=" + name)
    finally:
        subprocess.run(args + ["kill-server"], env=env, capture_output=True, timeout=3)


if "--tmux" in sys.argv:
    with tempfile.TemporaryDirectory(prefix="ac-restore-") as directory:
        persistent_tmux(directory)
    print("Android terminal adapter restored a persistent tmux pane from a fresh execution")
