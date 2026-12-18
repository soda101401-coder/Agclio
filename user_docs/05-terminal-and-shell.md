# 05 — Terminal & Linux Shell

Use the terminal in the selected independent Linux environment, or open an SSH tab for a remote host. Install packages using that environment's package manager.

Select the new executor in Runtime or on the distribution page. If the app needs to stop sessions, archive inactive run records, or convert links, save your work and stop detached processes before confirming. The app handles these steps together, without deleting chat history. If it cannot verify a prior run, the executor stays unchanged. Close running tools and retry on the same page.

When Android denies hard links, Burrow can emulate them within a writable project mount. Keep both names under the same mount. Use Agclio’s environment controls to switch executors or replace Linux so the app can restore linked files before removing the old filesystem.

---

## ⌨️ 1. Accessing the Terminal

To open the terminal at any moment:
- Tap the **Terminal (⌨️)** icon on the **Floating App Switcher**.
- Or, if you enabled the standalone launcher icon during setup, tap the **Agclio Terminal** or **Terminal** icon from your Android app drawer or home screen (configured under **Settings → Terminal & Shell**).

---

## 🖥️ 2. Virtual Key Rows & Modifier Keys

Because mobile soft keyboards lack physical control keys, Agclio provides an extra toolbar of dedicated terminal keys directly above your on-screen keyboard, laid out in **exactly two rows**:

### Row 1:
- **ESC**: Sends Escape (exits `vim` insert mode, closes menus, or interrupts search prompts).
- **/** (Slash): Enters a forward slash. **Repeats automatically while held down**.
- **-** (Dash / Hyphen): Enters a dash/minus symbol. **Repeats automatically while held down**.
- **HOME**: Jumps the cursor to the beginning of the current command line.
- **↑** (Up Arrow): Navigates backward through command history. **Repeats automatically while held down**.
- **END**: Jumps the cursor to the end of the current command line.
- **PGUP**: Scrolls the terminal buffer up one page. **Repeats automatically while held down**.

### Row 2:
- **↹** (Tab): Inserts a tab character or triggers shell autocompletion. **Repeats automatically while held down**.
- **CTRL**:
  - **Single tap (One-Shot)**: Arms Control for the next single keypress (e.g. tap `CTRL` then tap `C` to cancel a running program, or `CTRL` then `L` to clear the terminal).
  - **Long-press (Locked)**: Locks `CTRL` in an active state until you long-press it a second time.
- **ALT**:
  - **Single tap (One-Shot)**: Arms Alt for the next single keypress.
  - **Long-press (Locked)**: Locks `ALT` until long-pressed again.
- **←** (Left Arrow): Moves the cursor left. **Repeats automatically while held down**.
- **↓** (Down Arrow): Moves the cursor forward through command history. **Repeats automatically while held down**.
- **→** (Right Arrow): Moves the cursor right. **Repeats automatically while held down**.
- **PGDN**: Scrolls the terminal buffer down one page. **Repeats automatically while held down**.

---

## 📑 3. Managing Sessions & Tabs (`tmux`)

Agclio manages terminal sessions using **tmux**, ensuring long-running builds, servers, or scripts do not terminate when you switch workspaces or lock your phone.

### The Draggable Floating Tab Pill:
Instead of a static tab bar, Agclio uses a compact, floating pill anchored at the top right of the terminal screen:
- **Dragging**: You can touch and drag the pill anywhere on your screen so it never covers the text you are reading.
- **Active Session Indicator**: Displays a status dot (🟢 green for an active running session, 🔴 red for an exited session) and the active session name.
- **Header Actions**:
  - **Switch Tab** (dropdown arrow): Opens the active sessions list.
  - **Maximize** / **Minimize / Restore**: Toggles full-screen expansion.
  - **Retry**: Appears when a session has exited or failed to reconnect.
  - **Close**: Dismisses the terminal dialog and returns to your previous workspace.

### Switching & Adding Sessions:
Tap the **Switch Tab** arrow on the floating pill to open the sessions menu:
- Each open session is listed with its status dot (green or red), session title, and an individual **Close Tab** (X) icon.
- **Recent terminal output** previews up to 60 rows and 8 KiB from only the active tab’s in-memory buffer. Check for secrets before using **Copy output**. Nothing is copied or sent automatically.
- Tap any session row to switch to it instantly.
- **Find in output** searches a snapshot of the active terminal tab (including scrollback). Step through matches and tap **Show in terminal** to return to the verified row; if the output has moved, reopen Find. Search stays in memory and does not send or copy output.
- **New Session**:
  - **Tap**: Creates a new default shell session.
  - **Long-press**: Forces the creation of a Bash shell session (shows toast: *"Created Bash session"*).

### Closing Sessions:
- Tapping the **Close Tab** (X) button on a session row opens the confirmation dialog:
  - **Title**: **Close Tab?**
  - **Message**: *"Are you sure you want to close \"<name>\"? Any process running in this session will be terminated."*
  - **Buttons**: Tap **Close Tab** to confirm, or **Cancel** to abort.
- Alternatively, typing `exit` inside the shell and pressing Enter closes that session.
- When the last remaining session is closed, the terminal automatically closes itself.
- When opening the terminal, a spinner with *"Restoring active terminal sessions..."* appears while previous sessions are re-attached.

---

## 🔍 4. Pinch Zoom & Text Sizing

- You can resize terminal text at any time by performing a **two-finger pinch gesture** directly on the terminal view.
- Pinching smoothly steps font sizes between **16 sp** and **60 sp**.
- The terminal and Terminal & Shell settings share the same font size. Pinching saves just the font size when you change it, even if you close the terminal immediately.

---

## ⚙️ 5. Terminal Settings Reference (`Settings → Terminal & Shell`)

Under **Settings → Terminal & Shell**, you can configure whether the shell executes locally or remotely, manage the rootfs, and customize appearance:

The largest **Scrollback Buffer** option is **100k** (100,000 rows), not unlimited.

### A. Terminal Execution Mode:
- **Local Mode** (*"Built-in chroot rootfs environment"*): Shell commands execute directly on your device.
- **SSH**: Choose SSH in Terminal & Shell, then open **SSH connection settings**. It takes you to the shared runtime/server settings, where you edit the host, port, user and authentication. Return to Terminal & Shell to **test the SSH connection**.
- **Remote Server Mode**: Terminal sessions use the SSH login from **Settings → Servers & Connectivity**. Do not enter a second set of credentials in Terminal & Shell.

### B. Embedded Linux Rootfs (Local Tools):
- **Status Indicator**:
  - **Installed and ready** (badge: **Installed ✓**)
  - Or **Not installed (>30MB download)** (badge: **Not Installed**)
- **Buttons**:
  - If installed: **Delete All & Factory Reset** (prompts with safety dialog to wipe local rootfs).
  - If not installed: **Download & Install Local Tools** (opens the full-screen installer).

### C. Standalone Launcher Icon:
- **Separate Terminal App Icon**: Toggle to show an independent icon in your Android launcher.
- **Launcher Icon & Name Style**:
  - **Agclio Terminal**: Modern icon matching the Agclio aesthetic.
  - **Terminal**: Classic black `>_` prompt icon.

---

## 🛠️ Troubleshooting Terminal Issues

### ❌ Symptom: My terminal tab disappeared or reopened with my old session.
- **Explanation**: Agclio uses persistent **tmux** sessions. When you reopen the terminal, it connects to existing background sessions (*"Restoring active terminal sessions..."*). Your running programs, command history, and shell state are preserved.

### ❌ Symptom: I cannot type inside the terminal.
- **How to fix**: Tap anywhere on the terminal screen to focus the view and trigger your on-screen keyboard. Use the virtual key rows for terminal-specific keys like `CTRL`, `ALT`, `ESC`, and arrows.

### ❌ Symptom: The floating tab pill or Close button is missing.
- **How to fix**: The floating tab pill is draggable and may have been moved toward the edge of your screen. Look around the screen borders and drag it back toward the center or top-right.

### ❌ Symptom: SSH test fails with "Connection refused".
- **How to fix**:
  1. Verify the remote Linux host has OpenSSH server running (`sshd`).
  2. Check **SSH Host**, **Port** (e.g. `22` or the port configured on the server), **User**, and **Password**.
  3. Tap **Test SSH Connection** to verify reachability.

### ❌ Symptom: Text is too small or too large to read comfortably.
- **How to fix**: Use a two-finger pinch gesture directly on the terminal screen to zoom in or zoom out between 16 and 60 font size.

## Run Android commands with Shizuku

Start [Shizuku](https://shizuku.rikka.app/guide/setup/) 13 or later as Android shell (UID 2000). USB activation works without Wi-Fi. In local mode, open **Settings → ADB & Shizuku → Shizuku for Linux** and authorize Agclio. Leave this off if you run untrusted code. All local Linux environments, agents and project scripts can use this access without a prompt for each command.

The Linux client needs Python 3 on PATH. Try these in a local terminal.

```sh
shizuku id
shizuku getprop ro.product.model
shizuku -c 'getprop | head -n 5'
```

Arguments are passed literally. Use `-c` for Android shell syntax and Android paths. Each invocation runs one non-interactive command for up to 60 seconds. Output, errors and exit status return to Linux. Only one command can run at a time.

While Shizuku runs, no Wi-Fi or ADB connection is needed. After reboot you may need to start Shizuku again. Agclio listens for the service to return. Switching off access blocks new commands. ADB pairing, file transfer and APK installation through ADB remain separate.
