# 09 — Tools & MCP Servers

Agclio features deep integration with the open-source **Model Context Protocol (MCP)**. MCP standardizes how AI agents communicate with local processes and remote services, giving agents the ability to run shell commands, automate mobile apps, browse the web, read files, and trigger assistant actions.

---

### Local pairing test / 超级小爱本机连接测试

In Local automations, enable temporary pairing. Add Agclio in a trusted MCP client, copy the server URL and paste the complete Auth Token (including Bearer). Call agclio_status and look for ready. A received initialization is not proof of a successful tool call. This is read-only; it cannot run saved tasks. Refresh the client tool list after changing access. Pair again after 10 minutes or when the app process exits.

在本机自动化开启临时连接，给可信客户端添加名为 Agclio 的 MCP 服务，复制服务器 URL 和完整 Auth Token（含 Bearer）。在小爱专家模式调用 agclio_status，返回 ready 才表示工具可用。可逐项允许检查本应用的精确闹钟、通知和电池优化豁免状态；变更后刷新工具列表。不能执行已保存任务。10 分钟后、关闭或进程退出后需重新配对。小爱能否直接访问手机回环 HTTP 尚待真机验证，若客户端要求公网 HTTPS，不要转发此端口。

## MCP in this chat

From the composer, open **+ → MCP** for a one-time status check of the current chat. An attached local Codex session can report live status. Other sessions may show **Unreported**; a saved server is not proof of connection. **Manage MCP** opens the existing settings.

## 💡 1. What is an MCP Server?

Large Language Models on their own can only generate text based on training data. An **MCP Server** acts as a bridge between the AI model and external tools:
- The server declares what functions or tools it can perform (for example, taking a browser screenshot or running a bash command).
- The agent calls these functions with arguments when reasoning through your prompt.
- Agclio routes the requests to the local bridge or process, enforces user permissions, and sends the structured response back to the agent.

For a shared definition, open **Settings → Shared extensions → Shared MCP → Add server → JSON**. Ask any Agent for one existing HTTPS MCP endpoint in this format (example only):

```json
{"mcpServers":{"docs":{"url":"https://example.org/mcp"}}}
```

Paste only the JSON. Check the server name and full address before saving. This import accepts one URL only, without credentials, query strings, commands or assignments. Saving adds an unassigned entry; it does not install a plugin, contact the endpoint or authorize an Agent. Select only the intended Agent in the shared list. Check its own MCP settings for connection and tool availability (DSH: Probe). Some Agents need a new session. Deselect the Agent to detach before deleting.

---

## ⚡ 2. Quick Presets & Built-In Integrations

In the MCP settings, **Presets** provides pre-configured server templates for servers you add by hand:

| Preset Name | Subtitle / Function | Transport & Connection |
| :--- | :--- | :--- |
| **Terminal** | *Run commands in the terminal* | Local bridge `/terminal` (`terminal_mcp`) for running shell commands and inspecting build processes |
| **Theme** | *Create & switch app themes* | Local bridge `/theme` (`theme_mcp`) for generating, previewing, and applying custom app color schemes |
| **Stitch** | *Google Stitch UI design · API key* | Remote SSE endpoint (`https://stitch.googleapis.com/mcp`) for generating UI prototypes using Google Stitch (requires entering your `X-Goog-Api-Key` in HTTP headers) |

Android phone control is not in **Presets** or Shared MCP. Granting Accessibility in **Settings → Android Automation** automatically injects the same Android MCP configuration into every enabled local model; no per-model setup is needed. The built-in `/automation <task>` command expands into the model instructions for calling these tools. See [Control this phone](#control-this-phone).

For a shorter Android view, request `android_get_ui_tree` with `compact: true` on an unlocked phone. This reads only the active window. Pass its snapshot token as `since_snapshot` on the next read for a diff. An entry like `e12>e20` means the same row now uses `e20`. A changed window, missing baseline or incomplete list gives a fresh snapshot. Omit these options for the normal tree.

For several steps on one screen, use `android_batch` with the latest complete default compact snapshot. It supports tap, replace text, scroll and wait for visible text. In review mode, review the entire list in Android Automation and return to the original app after approving. An accepted action is not proof that the page changed. Check the result with a wait, or request `include_final_snapshot` for one final view. If it stops, check the completed count, refresh the view and do not repeat the whole list.

Tapping any of these preset tiles opens the editor with all required arguments pre-filled, making it easy to configure or activate in seconds. If a preset is already active, its tile displays an added badge.

---

## 🛒 3. Cascade MCP Marketplace (1-Click Installs)

Below the header card, tap **Browse MCP Catalog / Marketplace (1-Click)** to open the **Cascade MCP Catalog** dialog:
- **Search Bar**: Type into the search input (*"Search MCP packages (e.g. Firebase, BigQuery, Firestore)..."*) to find community and enterprise integrations.
- **Package Details**: Each entry in the marketplace displays:
  - Package title and unique package identifier (`ID: ...`).
  - Trust level pill (e.g. verified or community badges).
  - Clear plain-language description of what capabilities the package adds.
  - Connection mode indicator: **⚡ Stdio** (showing CLI command and template arguments) or **🌐 Remote** (showing the SSE endpoint URL).
- **README Documentation**: Tap **README** on any package card to open a full markdown preview of the documentation, setup requirements, and available tools without leaving the app.
- **1-Click Install**: Tap the terracotta **Install** button. Agclio downloads the package configuration and writes it to your configuration file. When completed, the button updates to a green checkmark with an **Installed** badge.

---

## ➕ 4. Adding & Editing Custom Servers

To add any custom local or remote MCP server:
1. Tap the **Add Server** button under the overview card.
2. The **Add MCP Server** dialog opens (or **Edit MCP Server** when tapping an existing item in the list).
3. Select your configuration mode at the top:
   - **Stdio**: For local processes, Node.js scripts, Python utilities, and command-line binaries.
   - **SSE**: For remote HTTP Server-Sent Events endpoints (e.g. cloud services or web hooks).
   - **Raw**: For directly pasting or inspecting the raw JSON configuration block with a **Format** button.

### Stdio Mode Fields
- **Server Name \***: Unique identifier for the server (e.g. `filesystem`, `github`, or `postgres`).
- **Command \***: Executable command (e.g. `npx`, `python3`, `node`, or `uvx`).
- **Arguments (space separated)**: Command flags and target directory (e.g. `-y @modelcontextprotocol/server-filesystem .`). Quote an argument containing spaces (`"/work/My Project"`) or use `""` for an empty argument.
- **Working Directory (optional)**: Directory where the process will execute (e.g. `~/projects/my-app`).
- **Environment Variables (KEY=VALUE per line)**: API keys or configuration settings needed by the process (e.g. `API_KEY=xyz` or `DEBUG=true`).

### SSE Mode Fields
- **Server Name \***: Name identifying the remote tool server.
- **SSE Endpoint URL \***: Full HTTP/HTTPS address (e.g. `https://stitch.googleapis.com/mcp` or `http://127.0.0.1:8000/sse`).
- **HTTP Headers (Header: Value per line)**: Authentication and authorization headers (e.g. `Authorization: Bearer token` or `X-Goog-Api-Key: AQ...`).

*(Note: MCP in Agclio connects via local process Stdio or remote SSE HTTP streams; raw WebSockets are not used by the standard dialog).*

4. Tap **Save**.

---

## 📋 5. Server List, Tool Inspection & Deletion

The **Configured Servers** section lists all active connections:
- **Header**: Shows total active servers and cumulative tool count (e.g. *"Configured Servers (4)"* and *"28 tools available"*).
- **Server Card**: Each item displays the server name, connection status badge, transport type, and a collapsible list of all exposed tools with their input schema descriptions.
- **Removing a Server**: Tap the trash / delete icon next to any configured server to display the confirmation dialog:
  - Title: **Remove MCP Server?**
  - Message: *"Are you sure you want to remove \"[name]\" from global mcp_config.json? The server and its tools will be disconnected."*
  - Tap **Remove** to delete the server, or **Cancel** to abort.

---

## 🛠️ Troubleshooting MCP Issues

### ❌ Symptom: The server shows an error or fails to start in Stdio mode.
- **What to check**: Check if the command exists in the Agent’s selected environment (e.g. `node`, `python`, or `uvx`).
- **How to fix**:
  1. Open the **Terminal** screen.
  2. Run `which <command>` (for example, `which npx` or `which python3`).
  3. If missing, install it using that environment’s package manager.
  4. Ensure arguments do not contain syntax errors or invalid paths.

### ❌ Symptom: Remote SSE server displays connection timeout or HTTP error.
- **What to check**: Verify the server URL and HTTP headers.
- **How to fix**:
  1. Open **Settings → MCP Servers** and tap the server to edit.
  2. Verify that the **SSE Endpoint URL** is reachable from your phone network.
  3. In **HTTP Headers**, make sure each header is formatted as `HeaderName: HeaderValue` on its own line and check that your API key or token has not expired.
  4. Tap **Save** to reconnect.

### ❌ Symptom: A tool call from the agent is rejected or blocked.
- **What to check**: Check your agent command approval policies in **Settings → Commands & Permissions**.
- **How to fix**:
  1. If approval mode is set to require confirmation for all commands, watch for approval bottom sheets or toast alerts when the AI attempts a tool call.
  2. Tap **Approve** on the prompt to allow the action to proceed.

## Control this phone

Open **Settings → Android Automation** and grant Accessibility. That is the only switch: every enabled local model automatically receives the same Android MCP phone tools, with no per-model setup. Supported local ACP (including Antigravity) and managed Codex receive a per-session connection on the next new or restored chat; Claude, OpenCode, DSH and native Antigravity configurations receive the same Android MCP preset in their native MCP configuration and retry automatically when a backend finishes starting. Existing native or manual phone setups take precedence without being duplicated, and active chats are not restarted. Remote and custom launch commands do not receive this connection. Turning Accessibility off removes the app-managed assignments; your own manual setups are left untouched.

The built-in `/automation <task>` command is the prompt entry: sending it injects the current phone-tool instructions into that message so the model checks for the `android_` tools, follows the approval mode and verifies each action. If a chat was already running when Accessibility was enabled, start a new or restored chat or reload its tools. Unedited copies of older built-in `/automation` prompts are upgraded automatically; edited copies are left alone.

- **Confirm high-risk actions** is the default. Routine navigation runs directly. Review sensitive or unidentified taps, submissions, intents, app management and shell commands within 45 seconds in the notification or settings. Detection relies on screen labels and can miss actions. Returning to a different screen may invalidate approval.
- **Fully automatic** persists for all connected Android MCP clients. They can send messages, pay or delete data without another Agclio prompt. Android and client permission prompts can still appear.
- **Pause** blocks subsequent calls until resumed. After **Stop**, re-enable control in settings. Android may finish actions already dispatched.
- Shizuku for Android MCP has its own switch, independent of Linux terminal access. ADB remains available and is required for APK files in the Linux guest.

For UI actions with a known result, supply `expected_text` to check for visible text for up to five seconds. Inspect the screen if verification fails before repeating an action.
