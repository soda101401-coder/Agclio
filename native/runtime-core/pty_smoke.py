"""Drive a real controlling terminal using the native PTY protocol."""
import json
import os
import pathlib
import select
import shutil
import struct
import sys
import time

from smoke import assert_gone, send_frame, start


def receive(process, marker):
    output = b""
    until = time.monotonic() + 4
    while marker not in output:
        remaining = max(0, until - time.monotonic())
        assert select.select([process.stdout], [], [], remaining)[0], output
        data = process.stdout.read1(4096)
        assert data, output
        output += data
    return output


binary = str(pathlib.Path(sys.argv[1]).resolve())
shell = shutil.which("sh")
assert shell and shutil.which("stty")
process = start(binary, "pty-v1")
try:
    send_frame(process, json.dumps({
        "argv": [shell, "-c", '''
            test -t 0 && test -t 1 && test -t 2 || exit 41
            tty </dev/tty >/dev/null || exit 42
            stty -echo
            stty size
            printf 'first-ready\n'
            read -r input
            stty size
            printf 'answer=%s\n' "$input" >&2
            exit 19
        '''],
        "env": {"PATH": os.environ["PATH"], "TERM": "xterm-256color"},
        "terminal": {"rows": 24, "cols": 80},
    }).encode())
    assert b"24 80" in receive(process, b"first-ready\r\n")
    send_frame(process, b"\x02" + struct.pack(">HH", 37, 104))
    send_frame(process, b"\x01hello tty\n")
    output = receive(process, b"answer=hello tty\r\n")
    assert b"37 104" in output, output
    assert process.wait(timeout=4) == 19
finally:
    if process.poll() is None:
        process.terminate()
    process.communicate(timeout=5)

for frame in (b"\x03", b"\x02invalid"):
    process = start(binary, "pty-v1")
    try:
        send_frame(process, json.dumps({
            "argv": [shell, "-c", 'sleep 60 & echo "child=$!"; wait'],
            "env": {"PATH": os.environ["PATH"]},
            "terminal": {"rows": 24, "cols": 80},
        }).encode())
        output = receive(process, b"\r\n")
        child = int(output.split(b"child=")[1].split()[0])
        send_frame(process, frame)
        assert process.wait(timeout=4) == (143 if frame == b"\x03" else 125)
        assert_gone(child)
    finally:
        if process.poll() is None:
            process.terminate()
        process.communicate(timeout=5)

# Cancellation must work even when the consumer stops draining terminal output.
process = start(binary, "pty-v1")
try:
    send_frame(process, json.dumps({
        "argv": [shell, "-c", 'echo "pid=$$"; while :; do printf "%04096d" 0; done'],
        "env": {"PATH": os.environ["PATH"]},
        "terminal": {"rows": 24, "cols": 80},
    }).encode())
    head = receive(process, b"\r\n")
    pid = int(head.split(b"\r\n", 1)[0].removeprefix(b"pid="))
    time.sleep(0.15)
    process.terminate()
    assert process.wait(timeout=4) == 143
    assert_gone(pid)
finally:
    if process.poll() is None:
        process.terminate()
    process.communicate(timeout=5)

process = start(binary)
process.stdin.write(b"\0")
process.stdin.flush()
assert process.poll() is None
process.terminate()
assert process.wait(timeout=4) == 143
process.communicate(timeout=4)
print("PTY, malformed frames, cancellation and partial launch checks passed")
