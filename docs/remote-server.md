# Deploy Agclio on a Linux server

Use **SSH tunnel** for a private deployment. It needs no separate public Bridge or Hub port. If you already run a reverse proxy, use HTTPS, leave the Bridge listener on loopback, and preserve Agclio authentication and WebSocket forwarding. Managed AGY Hub uses SSH tunnel mode.

## Install

1. Use a non-root Linux account with SSH, `tmux`, `curl` and `git`. Verify the server's SSH host key. Run services as that same account.
2. Download the architecture-matched glibc artifact from [Linux server artifacts](../.github/workflows/linux-server.yml) for the source revision you intend to deploy. Use both executables from one archive, never those extracted from the Android APK. On incompatible hosts, use the matching source revision and the pinned Rust toolchain.
3. Inside the extracted archive, verify the checksums, then install the executables:

```sh
sha256sum -c SHA256SUMS
install -d -m 700 "$HOME/.antigem"
install -m 700 agclio-local-bridge agclio-runtime-core "$HOME/.antigem/"
```

4. Install only the Agent CLIs you plan to use. Prefer the app's component installer; for an explicitly managed CLI, set its executable path in the server profile.

## Connect the phone

Open **Settings → Where agents run → SSH tunnel**. Enter the SSH host, port, username and credentials, then use **Test SSH**. Keep the generated localhost addresses unless you changed the actual listener ports. Under advanced settings, point the Bridge field at `~/.antigem/agclio-local-bridge` (or the path you installed). Save, then start the service and test the Bridge or the selected Agent. Use the SSH forwarding card for development web ports, not a public firewall rule.

The app provisions the private Bridge token over SSH when needed. Stop if the token conflicts with an existing deployment; do not overwrite it blindly or pass it in command arguments. Store SSH credentials only in the intended profile. If SSH reports a changed host key, verify it independently before accepting the new key.

For phone navigation and port forwards, see [Remote access](../user_docs/12-server-mode-and-remote-access.md).

## Update or troubleshoot

- **SSH fails:** verify the server address, SSH port and host key first.
- **Bridge fails:** verify both binaries came from the same artifact, inspect the service log, check the configured path and listener, and confirm the authenticated status check. Do not terminate an unknown port owner.
- **One Agent fails:** check its executable, runtime dependencies and native login under the SSH account. A healthy Bridge is not proof that the Agent is ready.
- **Updating an existing deployment:** finish active sessions, back up user data, and stop the old service through its owner before replacing binaries. Validate a migration with a separate account or isolated HOME and port before changing a live deployment. Retain the previous verified artifact and backups for rollback.
