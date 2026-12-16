# 14 — Self-Help, Troubleshooting & Diagnostics

When something in Agclio doesn’t work as expected, you don’t need to be a developer to diagnose and fix it. This guide provides plain-language troubleshooting steps for the most common issues, along with guidance for reporting problems.

---

## 🚦 Quick Diagnostic Health Check: What Healthy Looks Like

Before troubleshooting, check the status indicators across the app:
- 🟢 **Top Bar Dot (Green)**: The AI daemon is running normally and connected.
- 🟡 **Top Bar Dot (Yellow)**: The agent is busy thinking or executing a multi-step task.
- 🔴 **Top Bar Dot (Red)**: The app is disconnected from the local daemon or remote server.

---

## 🔌 1. Connection & Server Issues

### ❌ Symptom: Red status dot or "Failed to connect to daemon".
- **What to check**: Check whether the background Android service is active.
- **How to fix**:
  1. Swipe down your Android notification shade: check if the persistent **"Agclio Service"** notification is visible. If not, open Android **Settings → Apps → Agclio → Battery** and set to **Unrestricted**.
  2. If you are running locally on your phone, open **Settings → Servers & Connectivity** and make sure **Remote Mode** is turned **OFF**.
  3. Open **Android Settings → Apps → Agclio → Storage → "Manage space" → Agclio Space Manager**, tap **Clear Temporary Cache**, force-close the app from your Android Recent Apps switcher, and reopen it.

### ❌ Symptom: Remote Server Mode says "Connection Refused" or "Host Unreachable".
- **What to check**: Verify Wi-Fi network and firewall settings on your host machine.
- **How to fix**:
  1. Verify that your phone and your computer are on the exact same Wi-Fi network. Phones on cellular data (5G/LTE) cannot connect to local addresses like `192.168.x.x`.
  2. Check firewall rules on your computer to ensure ports `50051` (gRPC) and `8080` (IDE Bridge) allow inbound connections.

---

## 🤖 2. AI & Generation Issues

### ❌ Symptom: The agent is stuck in an endless thinking loop or won't finish.
- **What to check**: Check whether the agent is waiting on a long command or slow network request.
- **How to fix**: Look at the bottom-right corner of the chat input bar. While an agent is generating, the Send button turns into a **Red Square (Stop button)**. Tap it to halt execution immediately. Then ask the agent: *"What step were you working on?"* to diagnose the bottleneck.

### ❌ Symptom: "Error 429: Rate Limit Exceeded" or "Quota Exhausted".
- **What to check**: Check your token usage details by opening the top bar info icon (**Chat Telemetry & Tokens**).
- **How to fix**:
  1. Open the Model Selector bottom sheet by tapping the model pill at the top of Chat.
  2. Tap the refresh icon to re-check your 5-hour and 7-day quota windows.
  3. Select a faster or lighter model from your available model list, or wait a few minutes for the rate limit window to refresh.

---

## ⌨️ 3. Terminal & Linux Issues

### ❌ Symptom: A terminal command is frozen, typing does nothing.
- **What to check**: Check if the command is waiting for confirmation or trapped in a loop.
- **How to fix**:
  1. Tap the virtual **CTRL** key above your keyboard, then press **C** (`CTRL+C`). This sends an interrupt signal to stop the stuck program.
  2. If still unresponsive, open a new terminal session tab by tapping **(+) New Session** at the top of the terminal screen, and close the stuck tab with `exit`.

### ❌ Symptom: "No space left on device" error in the terminal.
- **What to check**: Check available internal storage in your phone's Android Settings.
- **How to fix**: Ensure you have at least 1 GB of free phone storage. Go to **Android Settings → Apps → Agclio → Storage → "Manage space" → Agclio Space Manager** and tap **Clear Temporary Cache**.

---

### ❌ Symptom: “Shared Agent storage unavailable”.

The app stopped a launch that explicitly requested a shared profile, rather than using an unrelated copy inside Linux. Check free space and the active profile, then retry. Do not clear app data, reinstall the CLI, or create a second session directory to work around this message.

### ❌ Symptom: DSH cannot open a chat and reports `waiting for cordisInspect`.

The session preset failed to load before the message reached the model. In **Agent CLI → DSH → Advanced settings**, turn off **Fast startup**, then choose **Restart now** after any other DSH tasks have finished. Return to the chat and send manually. Do not reinstall the CLI, remove plugins, or switch Linux executors for this error. Updated Agclio builds keep the required host dependencies even when Fast startup is on; they still need one local engine restart to replace the previous startup overlay.

### ❌ Symptom: DSH reports `EXDEV` while creating a session under Burrow.

If the app reports a session save failure, copy important content first. Open **Error details** from the notice or above the composer in that chat to copy a diagnostic without private file paths. An uncertain delivery or a failed save does not automatically resend the message.

On independent glibc Linux, open the DSH row under **Agent CLI**, then expand **DSH session write test**. **Prepare test version** downloads the pinned official distribution, checks temporary files on the device’s shared storage, and keeps the official version selected. If the environment or executor changes during preparation, repeat the check in the active environment before selecting the test version.

To try a successfully prepared package, stop local DSH, use a separate test profile, and explicitly choose **Use test version**. This affects only the current Linux environment and never starts DSH automatically. **Restore previous version** returns to the previously installed managed package without downloading it again. Selection checks the installed version and the managed executable path. It does not start the service or verify a conversation. If selection cannot be confirmed, refresh **Agent CLI** and check the active version before retrying. The trial covers new local session publication only; it does not repair old logs or affect remote DSH.

## 🔄 5. App Updates & Update Failures

### ❌ Symptom: An update is available, but the download fails or the installer errors.
- **What to check**: Check internet connection and Android "Install unknown apps" permission.
- **How to fix**:
  1. In the **App Update Dialog**, check the download progress bar.
  2. If the package installer fails to launch, grant Agclio permission to install APKs in Android **Settings → Apps → Agclio → Install unknown apps**.
  3. Alternatively, tap the browser link inside the update dialog to download the latest APK directly from GitHub Releases.

---

## ⚙️ 6. Settings & Visibility Issues

### ❌ Symptom: A settings page I read about is missing.
- **What to check**: Check your installed app build type and active operating mode:
  - **Backups & Restore**: Only appears when local Linux tools are installed AND you are in local mode. In remote/server mode, Backups is hidden because backups apply to the phone's local environment.
  - **Utilities**: Does not exist as a page in the UI because its former tools (GitHub, ADB & Shizuku, and Android Automation) now each have their own prominent top-level rows.
  - **Terminal Row**: Shows *"SSH"* when SSH mode or remote server mode is on, and *"Local"* otherwise.

---

## 📊 7. Reporting a problem

In **Settings → About → Build information**, use **Copy troubleshooting info** for a small shareable summary. It includes the APK version, packaged source baseline when recorded, the selected phone Linux executor preference, and the last recorded install stage. It does not include logs, paths, account data or messages.

If you encounter an issue that cannot be resolved:
1. Record the app version and commit from **Settings → About**.
2. Record the selected runtime, agent, and the exact error shown in the app or CLI.
3. Include reproduction steps and relevant logs, with credentials and private paths removed, when opening an issue on the Agclio repository.
