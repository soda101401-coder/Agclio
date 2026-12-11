# First Launch

1. Install the ARM64 Agclio APK on a supported Android device. To keep your data when updating, use an APK signed for the installed Agclio package.
2. Enable the Agents you want. Sign in on the selected Agent's settings page; some Agents use browser or terminal login. See [Agents & models](03-agents-and-models.md).
3. Choose where the work runs. For **This phone**, install an independent Linux distribution from the setup screen or **Settings → Where agents run**. Install the CLI and tools you need in that environment. For a server, you can skip phone-side Linux installation and follow [Remote access](12-server-mode-and-remote-access.md).
4. Grant permissions only when you need the related feature. Notifications show background work, microphone access enables voice input, and shared files use Android's file picker or storage access. A separate terminal launcher icon is optional.

## Local Linux and upgrades

- No Root is required for independent Linux. Use your distribution's package manager, such as APT on Debian or Ubuntu. Open the install log if a download, extraction or check fails.
- When restoring a local archive, check whether the selected action preserves or overwrites HOME. Keep a backup before replacing an environment.
- After upgrading from an older Termux or rooted chroot setup, check projects, accounts and history before removing any old directories.

Switch between chat, editor, terminal, files and run from the workspace navigation. More help: [Settings](13-settings-reference.md) · [Troubleshooting](14-troubleshooting-and-diagnostics.md).
