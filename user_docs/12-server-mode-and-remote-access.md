# Remote Access

Use **This phone** to run Agents in independent Linux on Android. Use **SSH tunnel** to run them on another Linux host without exposing the service ports. If an administrator has configured an HTTPS reverse proxy, use **Server** with the endpoint they provide. See [server setup](../docs/remote-server.md).

## Connect

1. Open **Settings → Where agents run** and choose the connection mode.
2. For SSH, enter the host, port, user and credentials, then tap **Test SSH**. Use the app's prefilled service addresses unless your server uses different ports. Save the profile and start the service.
3. Test the Bridge and then the Agent you intend to use. If the server's SSH host key changed, confirm the new key with the administrator before accepting it.

**Saved profiles** let you switch servers. Only include credentials if you want them saved in that profile.

## Open a server web app

In **Port forwards**, add the server port and, optionally, a different phone port. For example, forward a development server's port 5173 and open `http://127.0.0.1:5173` on the phone once the forward is active. If it fails, check the SSH connection, the server listener and whether the phone port is already in use.

Do not expose an unencrypted Bridge or Hub directly to the internet.
