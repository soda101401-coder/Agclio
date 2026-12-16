"""Verify guest Ctrl-C signals a foreground command without closing its shell."""
import os
import pty
import select
import signal
import sys
import time


def receive_line(fd, marker, pending, deadline):
    marker += b"\r\n"
    while (end := pending.find(marker)) < 0:
        remaining = deadline - time.monotonic()
        if remaining <= 0 or not select.select([fd], [], [], remaining)[0]:
            raise TimeoutError(f"PTY did not report {marker!r}: {pending[-512:]!r}")
        chunk = os.read(fd, 4096)
        if not chunk:
            raise EOFError(f"PTY closed before {marker!r}")
        pending = (pending + chunk)[-65536:]
    return pending[end + len(marker):]


def wait_for_exit(pid, deadline):
    while True:
        waited, status = os.waitpid(pid, os.WNOHANG)
        if waited:
            return os.waitstatus_to_exitcode(status)
        if time.monotonic() >= deadline:
            raise TimeoutError("PTY shell did not exit")
        time.sleep(0.02)


def main():
    pid, fd = pty.fork()
    if pid == 0:
        try:
            # User startup scripts and pre-existing terminal state are not part
            # of the guest probe. Use the distro's native interactive /bin/sh.
            os.execve("/bin/sh", ["sh", "-i"], {
                "PATH": os.defpath,
                "TERM": "dumb",
                "LC_ALL": "C",
                "PS1": "",
                "PS2": "",
            })
        finally:
            os._exit(127)

    deadline = time.monotonic() + 6
    reaped = False
    try:
        os.write(fd, b"stty isig intr '^C' -echo && printf 'AGCLIO_PTY_%s\\n' 'READY'\n")
        pending = receive_line(fd, b"AGCLIO_PTY_READY", b"", deadline)
        os.write(fd, b'''sh -c 'trap "echo AGCLIO_PTY_INTERRUPTED; exit 42" INT; printf "AGCLIO_PTY_%s\\n" RUNNING; while :; do sleep 1; done'\n''')
        pending = receive_line(fd, b"AGCLIO_PTY_RUNNING", pending, deadline)
        os.write(fd, b"\x03")
        pending = receive_line(fd, b"AGCLIO_PTY_INTERRUPTED", pending, deadline)
        os.write(fd, b"printf 'AGCLIO_PTY_EXIT_%s\\n' \"$?\"\n")
        receive_line(fd, b"AGCLIO_PTY_EXIT_42", pending, deadline)
        os.write(fd, b"exit 19\n")
        status = wait_for_exit(pid, deadline)
        reaped = True
        if status != 19:
            raise RuntimeError(f"PTY shell exited with {status}, expected 19")
    finally:
        os.close(fd)
        if not reaped:
            try:
                wait_for_exit(pid, time.monotonic() + 0.5)
            except TimeoutError:
                os.kill(pid, signal.SIGKILL)
                os.waitpid(pid, 0)


if __name__ == "__main__":
    try:
        main()
    except (OSError, EOFError, RuntimeError) as error:
        print(f"PTY interrupt: {error}", file=sys.stderr)
        sys.exit(1)
