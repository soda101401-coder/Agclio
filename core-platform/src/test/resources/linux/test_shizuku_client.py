"""Exercise the guest CLI on a private mock AF_UNIX endpoint, without Android privileges."""
import os
import socket
import struct
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path


def guest_client(guest_bin, socket_name):
    source = Path(__file__).resolve().parents[3] / "main/assets/linux/shizuku"
    script = guest_bin / "shizuku"
    code = source.read_text().replace("@APP_UID@", str(os.getuid()))
    # Exercise the actual executable entry point, not Python reading the
    # source directly (which would silently bypass a broken shebang).
    (guest_bin / "python3").symlink_to(sys.executable)
    broken_env = guest_bin / "env"
    broken_env.write_text(
        "#!/bin/sh\nprintf \"env: cannot change root directory to 'python3': no such directory\\n\" >&2\nexit 1\n"
    )
    broken_env.chmod(0o700)
    # Model the guest's broken absolute env interpreter if the old shebang
    # is still present. The fixed production asset is unchanged by this.
    code = code.replace("#!/usr/bin/env python3\n", f"#!{broken_env} python3\n", 1)
    script.write_text(code.replace("agclio.shizuku.v1.", socket_name))
    script.chmod(0o700)
    env = os.environ.copy()
    env["PATH"] = str(guest_bin)
    return env


class ShizukuLauncherTest(unittest.TestCase):
    def test_help_reaches_python_with_broken_guest_env(self):
        with tempfile.TemporaryDirectory() as directory:
            env = guest_client(Path(directory), "agclio.mock.launcher.")
            result = subprocess.run(["shizuku", "--help"], env=env, capture_output=True, timeout=4)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn(b"Usage: shizuku PROGRAM", result.stdout)
        self.assertEqual(result.stderr, b"")

    def test_invalid_args_reaches_python_and_keeps_error(self):
        with tempfile.TemporaryDirectory() as directory:
            env = guest_client(Path(directory), "agclio.mock.launcher.")
            result = subprocess.run(["shizuku", "-c"], env=env, capture_output=True, timeout=4)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn(b"Expected one shell command after -c", result.stderr)


class ShizukuClientTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        # Keep the mock separate even when running inside the real Agclio guest.
        name = "agclio.mock." + os.urandom(8).hex() + "."
        self.env = guest_client(Path(tmp.name), name)
        self.socket = socket.socket(socket.AF_UNIX)
        self.addCleanup(self.socket.close)
        self.socket.settimeout(4)
        self.socket.bind("\0" + name + str(os.getuid()))
        self.socket.listen()

    def client(self, *args):
        return subprocess.Popen(["shizuku", *args], env=self.env,
                                stdout=subprocess.PIPE, stderr=subprocess.PIPE)

    def exchange(self, args, response):
        with self.client(*args) as client:
            conn, _ = self.socket.accept()
            with conn, conn.makefile("rb") as stream:
                conn.settimeout(4)
                size, = struct.unpack(">I", stream.read(4))
                command = stream.read(size).decode()
                for chunk in response:
                    conn.sendall(chunk)
            out, err = client.communicate(timeout=4)
            return command, out, err, client.returncode

    def test_arguments_and_binary_output(self):
        data = bytes(range(256)) * 64
        packet = struct.pack(">Bi", 1, len(data)) + data
        result = self.exchange(["printf", "%s", "a ' $HOME; 中文"],
                               [packet[:2], packet[2:], packet, struct.pack(">Bi", 2, 3),
                                b"err", struct.pack(">Bi", 0, 42)])
        self.assertEqual(result, ("printf %s 'a '\"'\"' $HOME; 中文'", data * 2, b"err", 42))

    def test_shell_syntax(self):
        script = "echo x | sed 's/x/y/'"
        self.assertEqual(self.exchange(["-c", script], [struct.pack(">Bi", 0, 0)]),
                         (script, b"", b"", 0))

    def test_disconnect_and_invalid_frame(self):
        for response in ([], [struct.pack(">Bi", 1, 999999)], [struct.pack(">Bi", 2, 4), b"x"]):
            _, out, err, code = self.exchange(["id"], response)
            self.assertNotEqual(code, 0)
            self.assertFalse(out)
            self.assertIn(b"Shizuku", err)

    def test_reject_invalid_command_before_connect(self):
        for args in (["-c"], ["-c", " "], ["-c", "echo", "x"], ["x" * 65537]):
            with self.client(*args) as client:
                client.communicate(timeout=4)
                self.assertNotEqual(client.returncode, 0)


@unittest.skipUnless(os.environ.get("AGCLIO_TEST_SHIZUKU") == "1", "requires an authorized Android device")
class DeviceShellTest(unittest.TestCase):
    def test_real_shell_and_exit_status(self):
        result = subprocess.run(["shizuku", "id", "-u"], capture_output=True, timeout=30)
        self.assertEqual((result.returncode, result.stdout.strip()), (0, b"2000"), result.stderr)
        result = subprocess.run(["shizuku", "-c", "printf out; printf err >&2; exit 23"],
                                capture_output=True, timeout=30)
        self.assertEqual((result.returncode, result.stdout, result.stderr), (23, b"out", b"err"))


if __name__ == "__main__":
    unittest.main()
