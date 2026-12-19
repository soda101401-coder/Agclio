# Settings Reference

Some entries only appear when the corresponding Agent, runtime or Android capability is enabled. Use the status shown by the app rather than a screenshot of another version.

| Find it in Settings | Use it for |
| --- | --- |
| **Appearance** | Theme, colors, interface material, capsule selector style, **Popup & card motion** (`Crisp`, `Bouncy`, or `Soft jelly` with an inline **Try bounce** preview; dismiss the menu to see its return to the button), and chat font size with preview. **Chat pet · Crimson Iris** is off by default. Turn it on to see the current task above the message box; tap the pet to interact. It stays inside the app. |
| **Chat** | Message display, execution records, history grouping, charts and diagrams. **Workspace & subagent layout** switches between bottom twin capsules (workspace and execution status) and a top-right workspace button with an execution card above the composer. Both open the same plans and subagent details upward. When the composer collapses, its glass capsule shows the status summary. Use **New chat** in the history drawer or the existing pull-up gesture. Under **Notifications & Feedback**, switch **Live updates and Dynamic Island** on or off. Regular notifications remain available. Android and Xiaomi control eligibility. |
| **Where agents run** | Choose independent Linux on this phone or [connect to a server](12-server-mode-and-remote-access.md). |
| **Agents & ACP** | Enable Agents and configure the protocol or a custom ACP Provider. Updating or reinstalling an ACP provider keeps its enabled setting. Sign in and manage models on the relevant Agent page. |
| **Components & tools** | Install or update tools for compatible Linux environments. Checking an installed CLI shows confirmed updates in a bottom sheet; review them in the same CLI list. Updates are not installed automatically. |
| **Global defaults & sharing → App runtime strategy** | Set how local agents start and stay ready. **Save memory** keeps fewer idle agents; **Balanced** (default) favors your current and recently used agents; **Fast** preloads installed agents that can safely stay running. Changes apply without restarting. Active tasks and approvals continue. Idle grace when switching away: 15 seconds / 3 minutes / no foreground timeout. In the background: immediate / 1 minute / 15 minutes. These limits apply only when the app can prove the local instance is idle and safe to release. Shared or externally controlled processes may stay open. |
| **Shared extensions** | [MCP servers](09-mcp-servers-and-tools.md) and [skills](10-plugins-and-skills.md) assigned to selected Agents. Per-Agent configuration stays separate. |
| **Terminal** | Font, cursor, colors and [SSH terminal sessions](05-terminal-and-shell.md). |
| **GitHub** | [CLI sign-in, repositories and Git identity](08-github-integration.md). |
| **ADB & Shizuku / Android Automation** | [Use Shizuku from Linux](05-terminal-and-shell.md#run-android-commands-with-shizuku), connect ADB or authorize accessibility separately. Accessibility is the only phone MCP switch: every enabled local model gets the same Android MCP tools automatically ([details](09-mcp-servers-and-tools.md#control-this-phone)). For manual pairing, distinguish the pairing port from the connection port. |
| **Local Automations** | Schedule a local CLI task. Android may delay wake-ups. Each run is limited to eight minutes. Verify the selected directory and account before saving. If credentials rotate, edit and save again. An interrupted run is paused for review: stopping cannot undo external changes. |
| **Settings home** | Open backups, project checkpoints, preserved legacy chats, Space Manager and data protection directly when available. |
| **About** | Version, updates and repository. |

In **Components & tools → Git**, **Check and update** refreshes the current Linux environment's configured repositories and applies the latest Git package they offer. It does not switch repositories, clear the shared Git cache, or install the GitHub CLI (`gh`). A distribution can patch the package without changing `git --version`; Ubuntu 24.04, for example, may still show `2.43.0` after installing a newer package revision. On Ubuntu, compare the installed and candidate revisions with `apt-cache policy git`.

For a one-time task whose scheduled time has passed, select **Reschedule**, enter a new delay, then save. The task stays off until you confirm.

## Appearance colors

In **Settings → Appearance**, choose an accent preset or enter a custom hex color, then choose **Vivid**, **Tinted**, **Soft**, or **Monochrome**. **Pure black OLED** affects dark mode only. Colored settings icons and smooth theme transitions can be switched off independently; reduced-motion settings disable the transition. Reset accent colors to return to the default accent and Vivid style.

## Local project review

In **Settings → Local Automations → Local project review**, select a registered local Linux project and choose **On-device checks**. Run once, or explicitly enable a check every 1, 6 or 24 hours. Android may delay a wake-up; delayed runs are not replayed in a burst. Stop a running check, pause a schedule or delete it in the task list. If the project is replaced, the environment changes or the process is interrupted, review the paused task before enabling it again.

Open a run in recent history to see the counts and up to six findings. The check looks for paired merge-conflict markers and source files over 1,000 lines. It ignores hidden, build and dependency folders and does not follow links. Large files, unreadable entries, incomplete scans and empty scans are flagged for review. Each run is limited to 30 seconds, 12,000 entries, 24 MiB total and 512 KiB per file.

This is a read-only local check, not an AI review. It never runs repository scripts or uploads files. If **Codex draft** is available, save a request or copy it with the latest report, review it, then paste and send it in chat yourself. The draft does not enable background model access.

## 4. Chat History, Context, and Instructions

- Keep using the **chat sidebar** to find and continue a conversation. **Preserved legacy chats** are for reading or exporting old archives, not resuming the original process. OpenCode's JSON import lives in OpenCode settings.
- **Global context** manages app-wide instructions. Use the project selector for project instructions; those apply to the selected project only.
- **Agent memory** controls the shared memory capability, not the conversation history. Native Agent memory remains separate; its shortcut appears only when the corresponding Agent is enabled. Slash commands are configured under **Slash Commands**.

## Backups and space

- Back up important projects and accounts before replacing an environment or reinstalling. Project checkpoints follow the selected runtime, not the shared Agent memory profile. If the runtime was still starting, **Reload** checks its storage again. A project checkpoint rolls back project files after you preview the changes; it is not a device backup.
- **Space manager** separates temporary cache from stored files. Clear temporary cache first if storage is tight. Check what is selected before removing tools or old environments; do not erase app data to fix a download.
- Old Termux or rooted chroot data can still exist after upgrading. Verify access to your projects and keep a backup before removing legacy directories.

See [Troubleshooting](14-troubleshooting-and-diagnostics.md) if a setting is unavailable or does not take effect.

### Token statistics

In **Settings → Token statistics**, turn on **Record token usage on this device** to start collecting usage. It is off by default. The app counts usage reported by recognized active chats; it does not read message text, upload usage records, or import old history. Background tasks and engines that do not report usage may be missing. Turning recording off stops new entries. To delete existing records, select **Clear statistics** and confirm.
