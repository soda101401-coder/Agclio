#!/usr/bin/env python3
"""Exercise exact upstream gh on Linux using only disposable profiles and loopback TLS.

Pass an executable built from the locked source for the host, or an Android
executable in a real Android test environment with Python/OpenSSL/Git available.
No real GitHub requests, default HOME/config, account credentials, or CA changes.
"""
import http.server
import json
import os
import pathlib
import ssl
import subprocess
import sys
import tempfile
import threading


def main():
    gh = str(pathlib.Path(sys.argv[1]).resolve(strict=True))
    with tempfile.TemporaryDirectory(prefix="gh-host-fixture-") as tmp:
        root = pathlib.Path(tmp)
        cert = root / "cert.pem"
        key = root / "key.pem"
        subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
                        "-subj", "/CN=127.0.0.1", "-addext", "subjectAltName=IP:127.0.0.1",
                        "-keyout", str(key), "-out", str(cert)], check=True, capture_output=True)
        seen = []

        class Handler(http.server.BaseHTTPRequestHandler):
            def do_GET(self):
                seen.append((self.path, self.headers.get("Authorization")))
                data = json.dumps({"login": "fixture"}).encode()
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

            def log_message(self, *_):
                pass

        server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        tls.load_cert_chain(cert, key)
        server.socket = tls.wrap_socket(server.socket, server_side=True)
        worker = threading.Thread(target=server.serve_forever, daemon=True)
        worker.start()
        try:
            url = f"https://127.0.0.1:{server.server_port}/user"
            base_env = {
                "PATH": os.environ.get("PATH", "/usr/bin:/bin"), "HOME": tmp,
                "XDG_CONFIG_HOME": str(root / "xdg"), "XDG_CACHE_HOME": str(root / "cache"),
                "XDG_STATE_HOME": str(root / "state"), "XDG_DATA_HOME": str(root / "data"),
                "GH_NO_UPDATE_NOTIFIER": "1", "GH_TELEMETRY": "disabled", "GH_PROMPT_DISABLED": "1",
                "GH_SPINNER_DISABLED": "1", "NO_COLOR": "1", "GH_PAGER": "cat",
                "BROWSER": "true", "GIT_CONFIG_NOSYSTEM": "1", "SSL_CERT_FILE": str(cert),
                "DBUS_SESSION_BUS_ADDRESS": f"unix:path={tmp}/nonexistent-dbus",
            }

            def run(args, env, data=None, check=True):
                result = subprocess.run(args, env=env, cwd=tmp, input=data, text=True,
                                        capture_output=True, timeout=30)
                if check and result.returncode != 0:
                    # Never log raw command outputs, even though these credentials are synthetic.
                    raise AssertionError(f"fixture command failed: {args[1:3]} ({result.returncode})")
                return result

            def profile(name):
                p = root / name
                p.mkdir(mode=0o700)
                hosts = p / "hosts.yml"
                # Deliberately non-production fixture tokens. Both execution
                # environments receive the same physical GH_CONFIG_DIR.
                token = f"fixture-only-{name}"
                hosts.write_text(f"github.com:\n    user: {name}\n    oauth_token: {token}\n    git_protocol: https\n"
                                 f"127.0.0.1:\n    user: {name}\n    oauth_token: {token}\n    git_protocol: https\n")
                hosts.chmod(0o600)
                env = dict(base_env, GH_CONFIG_DIR=str(p), GIT_CONFIG_GLOBAL=str(p / "gitconfig"))
                return env, token, hosts

            a, token_a, hosts_a = profile("alpha")
            b, token_b, hosts_b = profile("bravo")
            snapshots = {p: p.read_bytes() for p in (hosts_a, hosts_b)}
            for env, token in ((a, token_a), (b, token_b), (a, token_a)):
                r = run([gh, "api", "--hostname", "127.0.0.1", "--method", "GET", url], env)
                assert json.loads(r.stdout)["login"] == "fixture"
                assert seen[-1] == ("/user", f"token {token}")
            assert len(seen) == 3
            print("PASS profile-isolated native gh API with verified loopback TLS (A/B/A)")

            bad_ca = dict(a)
            bad_ca.pop("SSL_CERT_FILE")
            assert run([gh, "api", "--hostname", "127.0.0.1", url], bad_ca, check=False).returncode != 0
            assert len(seen) == 3
            print("PASS untrusted TLS certificate rejected")

            # The original guest gh command registers its own executable path.
            # Re-running setup from an APK-native path would replace that helper.
            run([gh, "auth", "setup-git", "-h", "github.com"], a)
            values = run(["git", "config", "--global", "--get-all", "credential.https://github.com.helper"], a).stdout
            assert f"{gh} auth git-credential" in values
            result = run(["git", "credential", "fill"], a, "protocol=https\nhost=github.com\n\n")
            assert f"password={token_a}\n" in result.stdout
            assert token_b not in result.stdout
            print("PASS real git credential helper reads same profile; setup binds executable path")

            # A keyring-only account has no plaintext file credential. With no
            # guest DBus service in the host, it must not become another login.
            empty = root / "keyring-only"
            empty.mkdir(mode=0o700)
            (empty / "hosts.yml").write_text("github.com:\n    user: fixture-keyring\n    git_protocol: https\n")
            env = dict(base_env, GH_CONFIG_DIR=str(empty))
            assert run([gh, "auth", "token", "--hostname", "github.com"], env, check=False).returncode != 0
            assert all(p.read_bytes() == content for p, content in snapshots.items())
            print("PASS absent keyring does not resolve file token; shared auth files unchanged")
        finally:
            server.shutdown()
            server.server_close()
            worker.join(timeout=5)


if __name__ == "__main__":
    main()
