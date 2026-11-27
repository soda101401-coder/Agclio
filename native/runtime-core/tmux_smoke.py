"""Verify native PTY reconnects to a caller-owned tmux session."""
import os
import pathlib
import shutil
import subprocess
import sys
import tempfile
import time

from smoke import launch, send_frame, start


def smoke(binary, tmux, shell, directory):
    socket = str(pathlib.Path(directory) / "s")
    argv = [tmux, "-f", "/dev/null", "-S", socket]
    env = {"PATH": os.environ["PATH"], "HOME": directory, "SHELL": shell, "TERM": "xterm-256color"}

    def command(*args):
        process = start(binary)
        launch(process, argv + list(args), env)
        out, err = process.communicate(timeout=5)
        assert process.returncode == 0, (args, out, err)
        return out.strip()

    try:
        command("new-session", "-d", "-s", "agclio")
        pane = command("display-message", "-p", "-t", "agclio", "#{pane_id}:#{pane_pid}")
        command("set-option", "-t", "agclio", "@agclio_smoke", "retained")
        for _ in range(2):
            process = start(binary, "pty-v1")
            try:
                launch(process, argv + ["attach-session", "-t", "agclio"], env,
                       terminal={"rows": 24, "cols": 80})
                for _ in range(20):
                    if command("list-clients", "-t", "agclio", "-F", "#{client_pid}"):
                        break
                    time.sleep(0.05)
                else:
                    raise AssertionError("tmux client did not attach")
                send_frame(process, b"\x03")
                assert process.wait(timeout=4) == 143
            finally:
                if process.poll() is None:
                    process.terminate()
                process.communicate(timeout=5)
            assert command("display-message", "-p", "-t", "agclio", "#{pane_id}:#{pane_pid}") == pane
            assert command("show-options", "-v", "-t", "agclio", "@agclio_smoke") == b"retained"
    finally:
        subprocess.run(argv + ["kill-server"], env=env, capture_output=True, timeout=5)


if __name__ == "__main__":
    binary = str(pathlib.Path(sys.argv[1]).resolve())
    tmux = shutil.which("tmux")
    shell = shutil.which("sh")
    assert tmux and shell, "tmux and sh are required"
    with tempfile.TemporaryDirectory(prefix="ac-") as directory:
        smoke(binary, tmux, shell, directory)
    print("tmux PTY reattach preserved both the pane process and session state")
