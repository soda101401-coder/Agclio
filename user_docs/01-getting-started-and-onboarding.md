# First Launch

1. Install the ARM64 Agclio APK on a supported Android device. To keep your data when updating, use an APK signed for the installed Agclio package.
2. Choose where to work from Chat. If this phone needs Linux, open the installation prompt in Chat or the empty terminal. To work on a server instead, open **Connect remotely** from the Chat prompt or follow [Remote access](12-server-mode-and-remote-access.md).
3. Choose an Agent. If its tool is missing, open the installer from chat and confirm the installation. Go back to the same conversation and sign in if prompted. If a check fails, retry before reinstalling. See [Agents & models](03-agents-and-models.md).
4. Grant permissions only when you need the related feature. Notifications show background work, microphone access enables voice input, and shared files use Android's file picker or storage access. A separate terminal launcher icon is optional.

## Local Linux and upgrades

- **Root Ubuntu** opens a local terminal on already-rooted phones. Select it explicitly and authorize Agclio in your existing Root manager when asked. No extra app is needed, and the selected ordinary Linux environment does not change.

- If you cannot download an image inside Agclio, choose **Import a local image** in the Linux setup screen or the selected distribution's details. Select an ARM64 archive for that distribution and release from a source you trust. Agclio checks the archive layout and runtime compatibility and records its SHA-256; it does not authenticate the file's source. Import installs into an empty slot only and does not automatically start Linux. A tar archive preserves Linux permissions and links; a ZIP can wrap one tar archive.

- Automatic Linux image downloads try mirrors in China first, regardless of device region. A verified international source may be checked while slower mirrors are still responding. Only one source downloads the image at a time. Existing installations and local archive imports are unchanged.
- No Root is required for independent Linux. Use your distribution's package manager, such as APT on Debian or Ubuntu. If installation fails, the distribution’s **Overview** keeps the error visible. Expand longer details there and use **Retry** when the environment is ready to accept a new attempt.
- When restoring a local archive, check whether the selected action preserves or overwrites HOME. Keep a backup before replacing an environment.
- After upgrading from an older Termux or rooted chroot setup, check projects, accounts and history before removing any old directories.

On the ARM64 release of Agclio running Android 17 or later, the optional Termux terminal can import the [original Agclio runtime ZIP](https://github.com/soda101401-coder/Agclio/releases/tag/runtime-2026.12.07-arm64) from the Linux settings page. Import checks the fixed release checksum, does not extract the archive's home folder or replace an existing installation, and keeps your Agent runtime unchanged. It does not enable Termux:API or manage new Termux packages.

Switch between chat, editor, terminal, files and run from the workspace navigation. More help: [Settings](13-settings-reference.md) · [Troubleshooting](14-troubleshooting-and-diagnostics.md).
