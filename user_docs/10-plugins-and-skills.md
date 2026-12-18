# 10 — Skills, Plugins & Slash Commands

Agclio provides an extensible customization system that lets you equip AI agents with specialized knowledge, install supported agent plugins, and create productivity slash shortcuts.

---

## Community picks in Settings → Extensions → Discover

- **Skills**: choose Frontend Design (Anthropic) or Verification Before Completion (Superpowers). **Chinese** also includes [Humanizer-zh](https://github.com/op7418/Humanizer-zh) (MIT, Chinese editing, no additional service) and [Guizang HTML PPT](https://github.com/op7418/guizang-ppt-skill) (AGPL-3.0, browser slides rather than PPTX; checks use Node and image generation can require another service). Files are downloaded from the original projects at fixed revisions with their licenses; neither skill is bundled into the APK. The app downloads a pinned GitHub archive for inspection; confirm the selected folder, then assign it to an agent in **Installed**. An existing skill with the same ID is not replaced. These picks do not install the full plugin or run an installer.
- **MCP**: add [Astro Docs](https://docs.astro.build/en/guides/build-with-ai/), [Nuxt UI](https://ui.nuxt.com/docs/getting-started/ai/mcp), or [AIHOT](https://aihot.news/agent) for Chinese AI news, then assign it in **Installed**. No extra key is required. Queries go to the service; do not include private project content. Service limits may apply.
- **Plugins**: with Claude Code enabled, use the official marketplace source in the app if it is missing. [Claude Code Setup](https://claude.com/marketplace/plugins/claude-code-setup) and [Code Simplifier](https://claude.com/marketplace/plugins/code-simplifier) appear when the native inventory lists them. Claude installs the version offered by the marketplace. Normal Claude access and usage charges apply; Code Simplifier needs Opus and may edit files with your permission.

### Browse the entire Claude marketplace

In **Plugins → Claude catalog**, the app fetches the [official index](https://github.com/anthropics/claude-plugins-official) on demand. Search by name, category or description on this device, then use **Load more** to browse further. If you have not enabled Claude Code, the catalog is read-only. When prompted, select **Add source** to register the official marketplace with Claude, not to install all plugins. Refresh the native inventory, review the selected plugin and confirm installation. Entries not offered by Claude or requiring a command-based source are browse-only here. The directory includes third-party entries; fees, permissions, licenses and Linux ARM64 support vary.

### Keep shared extensions and native plugins separate

**Extensions → Installed** contains Agclio's shared MCP servers and skills. The **Plugins** browse tab keeps Agclio's source recommendations separate from each agent's native inventory. Select an agent explicitly to see its catalog; opening the general list does not load native catalogs.

For **Codex**, open **Settings → Codex → Codex plugin marketplace**, or use the Codex shortcut in Extensions. The page opens on **Marketplace**, which shows the catalog returned by the active Codex instance, including OpenAI curated results when available. Installed plugins stay visible and are marked as installed. Use **View capabilities** to see skills, apps and MCP servers that Codex reports for a plugin before installing it. **Installed** manages your Codex inventory, and **Sources** manages its repositories. Choosing a suggested Codex source only opens and prefills **Sources**; tap **Add** there to register it. A catalog error does not remove previously installed plugins or affect shared MCP servers or skills.

For **OpenCode** on a remote connection, **Copy name** copies the plugin's npm package name without installing it.

Installing or assigning an extension is not proof of use. Check the selected agent’s native status and open a new chat if needed. Only a skill or tool discovered in that session is available there.

### Attach shared skill text to one chat message

In a supported local chat, open **+ → Skills**, choose an installed shared skill, read the preview, then select **Attach to message**. You can remove the attachment before sending. The selected agent receives the exact preview text as a message attachment; no CLI setup or global skill assignment is required. This does not run scripts, attach referenced files, or add MCP servers. The **Agent commands** row preserves the original slash-command picker.

This initial path uses inline text on local Codex, Claude, OpenCode, AGY Hub and connected ACP agents that advertise embedded context. For DSH, Paseo, remote mode or ACP without that capability, this attachment action is not offered. Only shared skills in the selected runtime are available; docs over 32 KiB are rejected rather than sent partially.

## 🧠 1. Agent Skills & Official Google Plugins (`Settings → Skills & Plugins`)

Under **Settings → Skills & Plugins** (*"Agent capabilities, Google plugins, and extensions"*), the row badge displays `<N> skills · <M> plugins`. Tapping it opens the hub with three tabs:

### Tab 1: Skills (`Skills (N)`)
The **Skills** tab inspects all discovered agent instruction sets:
- **Scope Filter Chips**:
  - **Global (Default)**: Discovers global agent capabilities.
  - **Project / Workspace**: Filters to skills found within your active project workspace.
  - **All**: Displays all discovered skills across all scopes.
- **Refresh**: Tap the refresh icon to re-scan discovery paths.
- **Skill Cards**:
  - **Command**: Displays `/{name}` in bold monospace (e.g. `/generative_ui`, `/migrate-workflows`).
  - **Display Name**: Shows an optional `({displayName})` if defined in metadata.
  - **Plugin Origin**: Shows `from {pluginName}` when provided by an installed plugin bundle.
  - **Scope Badge**: Badges indicate where the skill originates: **Built-in**, **Global**, **Workspace**, or **Installed Plugin**.
  - **Description**: Summary of agent capability instructions and workflows.
  - **Path**: Displays the absolute or project-relative directory path.
  - **View SKILL.md**: Tap to open the markdown dialog to inspect the full instructions, tool definitions, and system prompts. If empty, it alerts *"No markdown content found in SKILL.md"*.
- **Empty States**:
  - In workspace view when no project skills exist: *"No workspace-scoped skills (.agents/skills/) found for active project."*
  - In global or all view: *"No skills discovered."*

### Tab 2: Installed Plugins (`Plugins (N)`)
The **Plugins** tab lists installed bundles under the title **Installed Bundles & Extensions**:
- Displays each installed bundle with its logo or extension icon, display name, identifier, and version (e.g. `v1.2.0`).
- **Global Badge**: Displays `Global` if the bundle is configured globally.
- **Bundled Skills ({N})**: Shows horizontal assist chips for each bundled skill (e.g. `/{skill_name}`). Tap any chip to inspect its `SKILL.md`.
- **Deleting a Plugin**:
  - Tap the trash icon to open the confirmation dialog:
    - **Title**: **Delete Plugin?**
    - **Message**: *"Are you sure you want to delete '{display}' ({name})? This will remove its bundled skills from ~/.gemini/config/plugins/."*
    - **Buttons**: Tap **Delete** (in red) to confirm, or **Cancel** to abort.
- **Empty State**:
  - If no bundles are installed: *"No plugin bundles installed in ~/.gemini/config/plugins/."*

### Tab 3: Google Marketplace (`Store`)
The **Store** tab displays **Official 'Build with Google' Plugins**:
- Browse the catalog of verified Google agent capabilities and extensions.
- Tap **Install** next to an entry to download and register the plugin. Once active, the button updates to **Installed**.
- **Empty State**: If the catalog is offline or empty: *"No official Google plugins catalog available."*

---

## 📁 2. Where Skills & Plugins Live on Disk

- **Project / Workspace Skills**: Stored inside `.agents/skills/` in your active project directory (Claude also reads `.claude/skills/`). Workspace skills only take effect when working inside that project.
- **Plugin Bundles**: Stored in `~/.gemini/config/plugins/`. When you delete a plugin from the **Plugins** tab, it removes its folder and bundled skills from this directory.
- **Built-in Skills**: Shipped internally with the app runtime and exposed across all sessions.

---

## ⚡ 4. Custom Slash Commands (`Settings → Slash Commands`)

Save time on frequent instructions by setting up custom trigger commands under **Settings → Slash Commands** (`CustomSlashCommandsScreen`).

### How to Create a Custom Slash Command:
1. Open **Settings → Slash Commands**.
2. Tap **Add command** (or tap **Restore defaults** to reset standard commands).
3. If no custom shortcuts exist yet, the screen displays *"No custom commands yet."*
4. In the **New slash command** dialog (or **Edit /name** when editing), fill in:
   - **Name**: The command keyword without the leading slash (e.g. `audit`, `review`).
   - **Description (shown in the / list)**: Explanation shown in the auto-complete menu.
   - **Expands to**: Full prompt template. Use `$ARGUMENTS` to insert any text you type after the command (e.g. *"Review $ARGUMENTS for syntax errors and explain fixes"*).
   - **Plugin**: Optionally link the command to an installed plugin (or `None`).
   - **Skill**: If linked to a plugin, pick a specific skill (or `None (whole plugin)`).
5. Tap **Save**.

### Deleting a Command:
- Tap **Delete** next to any custom command and confirm in the dialog: **Delete /name?**.

### Using Commands in Chat:
- In the chat box, type `/` followed by your keyword (e.g. `/audit main.py`) and tap Send. Agclio automatically replaces the shortcut with your full expanded prompt template!

---

## 🛠️ Troubleshooting Skills & Plugins

### ❌ Symptom: A workspace skill is not showing up in chat or the Skills tab.
- **What to check**: Check the folder location.
- **How to fix**: Ensure the skill folder contains a valid `SKILL.md` and is placed in `.agents/skills/<skill-name>/SKILL.md` in the root of your active project workspace (or `.claude/skills/` for Claude). Open **Settings → Skills & Plugins**, select the **Project / Workspace** scope chip, and tap **Refresh**.
