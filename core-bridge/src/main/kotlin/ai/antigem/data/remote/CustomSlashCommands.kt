package ai.antigem.data.remote

import android.content.Context
import androidx.compose.runtime.mutableStateListOf
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import kotlinx.coroutines.launch

/**
 * A slash command the user defines in Settings → Slash Commands. Sending `/name args` sends [expansion]
 * instead, with `$ARGUMENTS` replaced by what follows the command; the chat still shows `/name args`.
 * [pluginId]/[skill] optionally attach a custom Agclio plugin (and one of its skills) like `/plu:` does.
 */
data class CustomSlashCommand(
    val name: String,
    val description: String = "",
    val expansion: String = "",
    val pluginId: String = "",
    val skill: String = ""
)

object CustomSlashCommands {
    private const val PREFS = "custom_slash_commands"
    private const val KEY = "commands"
    /** Names of built-in commands already offered once, so a deleted one doesn't come back; new built-ins still do. */
    private const val SEEDED = "seeded_defaults"
    val NAME = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,47}")
    /** Unedited copies of older built-in /automation prompts, including the legacy AntiGem wording. */
    private val LEGACY_AUTOMATION_HASHES = setOf(
        "1c6c77f5a92b46be24d2098c5fa9e40040a0ed81cae271938cc65e02b9601e43",
        "9351187bcb8519837f38a0e171897d54d0a70a5ae32b44e6d01203a8a78137f1",
        "2e7b7d372414740457cb78c12ac236c5ea0a4fca542ef711d980e283e688f326",
    )
    // Baseline 8660d22be. Match every persisted field before removing an offered default.
    private val retiredDefaults = mapOf(
        "custom_plugin" to ("使用插件开发者 MCP 创建一个自定义 AntiGem 插件" to "65b566461c3f76633416b2dd7016be936ce109182bbc8d86ddf4605b3bfe9e8c"),
        "mini_app" to ("使用小程序开发者 MCP 构建一个小程序（AntiGem 内置应用）" to "3009ce3d11239080cc7ee9e7d3ab347b7fbb5e599bf4b876349f8c738e6a3142"),
        "browser_mcp" to ("使用浏览器自动化 MCP 在 AntiGem 内置浏览器中执行任务" to "44de41de78d21bbece952466fb77024c04def16b18d585476af802797c3d2624"),
    )

    /** Built-in commands, added once and then edited or deleted like the user's own. */
    val DEFAULTS = listOf(
        CustomSlashCommand(
            name = "automation",
            description = "使用安卓自动化 MCP 控制此手机（读取屏幕、点击、输入、打开应用）",
            expansion = """
                Use Android Automation to do this on the user's phone: ${'$'}ARGUMENTS
                If that is empty or unclear, first ask the user what they want done, then continue.

                1. Check that you have the Android Automation MCP: its tools start with android_ (server android_automation_mcp), such as android_get_ui_tree, android_screenshot and android_tap. It might not be set up yet. If you don't have these tools, or they return an error saying a permission is missing, stop and tell the user how to set it up:
                   - Allow it: open Agclio → Settings → Android Automation, tap "Open Accessibility" and turn on "Agclio Android Automation". On Android 13+, if the switch is greyed out ("Restricted setting"), tap "Open App info" on that page, then ⋮ (top right) → Allow restricted settings, and try again. If ADB is connected, "Turn on with ADB" on that page does it in one tap.
                   - Once Accessibility is on, every enabled local model receives the tools automatically; if this chat was already running, start a new or restored chat or reload its tools.
                   - For system commands enable Shizuku in Android Automation or connect ADB.
                   - Then reload the tools or start a new chat, and send this command again.
                   Don't try to do the task another way while the tools are missing.
                2. Start with android_get_status. If the screen is off or locked, ask the user to unlock the phone.
                3. Look before you act: android_get_ui_tree for elements and their ids, android_screenshot when you need to see the screen. Open apps with android_launch_app (android_list_apps to find the package).
                4. Act with element ids from the latest tree (android_tap, android_type_text, android_scroll), and read the tree again after each step, since ids change whenever the screen does. Verify the expected result with android_wait_for or a fresh UI tree.
                5. Respect the Android Automation permission mode. The app handles approval requests. Stop on refusal, timeout, pause or stop.
                6. Finish with what you did and the state the phone is in now.
            """.trimIndent()
        )
    )

    val commands = mutableStateListOf<CustomSlashCommand>()
    private var appContext: Context? = null
    private val syncScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO
    )
    private val v2Client by lazy { ai.antigem.data.session.AgclioV2ServicesClient.forSharedBridge() }

    private fun canSyncWithRust(): Boolean =
        ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint() ||
            ai.antigem.data.local.LocalServerManager.rustHostStatus.value is ai.antigem.data.local.LocalServerStatus.Running

    private fun CustomSlashCommand.toDto(): ai.antigem.data.session.SlashCommandEntryDto =
        ai.antigem.data.session.SlashCommandEntryDto(
            name = name,
            description = description,
            template = expansion,
            builtin = isDefault(name),
        )

    /** Syncs custom slash commands with Rust `/api/v2/prompts/slash` (Rust-first when populated, seeds Rust otherwise). */
    suspend fun syncFromRust(profile: String = "default") {
        if (!canSyncWithRust()) return
        val remote = v2Client.getSlashCommands(profile = profile).getOrNull() ?: return
        if (remote.commands.isNotEmpty()) {
            val localByName = commands.associateBy { it.name.lowercase() }
            val merged = remote.commands.map { dto ->
                val existing = localByName[dto.name.lowercase()]
                CustomSlashCommand(
                    name = dto.name,
                    description = dto.description,
                    expansion = dto.template,
                    pluginId = existing?.pluginId.orEmpty(),
                    skill = existing?.skill.orEmpty(),
                )
            }
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate) {
                commands.clear()
                commands.addAll(merged)
                persist()
            }
        } else if (commands.isNotEmpty()) {
            val snapshot = commands.map { it.toDto() }
            v2Client.replaceSlashCommands(snapshot, profile = profile)
        }
    }

    private fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
            .joinToString("") { "%02x".format(it) }

    private fun isRetiredBuiltIn(command: CustomSlashCommand, seeded: Set<String>): Boolean {
        val original = retiredDefaults[command.name] ?: return false
        return command.name in seeded && command.pluginId.isEmpty() && command.skill.isEmpty() &&
            command.description == original.first && sha256(command.expansion) == original.second
    }

    internal fun migrateStoredCommands(list: MutableList<CustomSlashCommand>, seeded: Set<String>): Boolean {
        val removed = list.removeAll { isRetiredBuiltIn(it, seeded) }
        val legacy = list.indexOfFirst { cmd ->
            cmd.name == "automation" && cmd.pluginId.isEmpty() && cmd.skill.isEmpty() &&
                sha256(cmd.expansion) in LEGACY_AUTOMATION_HASHES
        }
        if (legacy >= 0) {
            list[legacy] = list[legacy].copy(
                expansion = DEFAULTS.first { it.name == "automation" }.expansion
            )
        }
        return removed || legacy >= 0
    }

    fun init(context: Context) {
        if (appContext != null) return
        appContext = context.applicationContext
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.getString(KEY, null)?.let { stored ->
            runCatching {
                val array = JSONArray(stored)
                commands.addAll((0 until array.length()).map { i ->
                    array.getJSONObject(i).let {
                        CustomSlashCommand(it.getString("name"), it.optString("description"), it.optString("expansion"), it.optString("pluginId"), it.optString("skill"))
                    }
                })
            }.onFailure { return }
        }
        val seeded = prefs.getStringSet(SEEDED, emptySet()).orEmpty()
        val cleanedSeeded = seeded - retiredDefaults.keys
        val fresh = DEFAULTS.filter { it.name !in cleanedSeeded }
        val migrated = migrateStoredCommands(commands, seeded)
        if (fresh.isEmpty() && !migrated && cleanedSeeded == seeded) return
        fresh.filter { d -> commands.none { it.name.equals(d.name, ignoreCase = true) } }.forEach { commands.add(it) }
        persist(cleanedSeeded + fresh.map { it.name })
    }

    fun isDefault(name: String) = DEFAULTS.any { it.name.equals(name, ignoreCase = true) }

    /** Brings back deleted built-in commands, resets edited ones, from the current catalog; user commands stay untouched. */
    fun restoreDefaults() {
        for (d in DEFAULTS) {
            val index = commands.indexOfFirst { it.name.equals(d.name, ignoreCase = true) }
            if (index >= 0) commands[index] = d else commands.add(d)
        }
        persist()
        if (canSyncWithRust()) {
            val snapshot = commands.map { it.toDto() }
            syncScope.launch { v2Client.replaceSlashCommands(snapshot) }
        }
    }

    /** Adds [command], or replaces the one named [previousName]. Throws with a readable message if invalid. */
    fun save(command: CustomSlashCommand, previousName: String? = null) {
        require(NAME.matches(command.name)) { "Use 1–48 letters, numbers, underscores or hyphens, starting with a letter or number" }
        require(!command.name.equals("plu", ignoreCase = true)) { "/plu is reserved for custom Agclio plugins" }
        require(commands.none { it.name.equals(command.name, ignoreCase = true) && !it.name.equals(previousName, ignoreCase = true) }) { "/${command.name} already exists" }
        require(command.expansion.isNotBlank() || command.pluginId.isNotBlank() || command.skill.isNotBlank()) { "Write what the command expands to, or attach a plugin" }
        val index = commands.indexOfFirst { it.name.equals(previousName, ignoreCase = true) }
        if (index >= 0) commands[index] = command else commands.add(command)
        persist()
        if (canSyncWithRust()) {
            val renamed = previousName != null && !previousName.equals(command.name, ignoreCase = true)
            val dto = command.toDto()
            syncScope.launch {
                if (renamed) v2Client.deleteSlashCommand(previousName!!)
                v2Client.upsertSlashCommand(dto)
            }
        }
    }

    fun delete(name: String) {
        commands.removeAll { it.name == name }
        persist()
        if (canSyncWithRust()) {
            syncScope.launch { v2Client.deleteSlashCommand(name) }
        }
    }

    fun find(name: String): CustomSlashCommand? = commands.firstOrNull { it.name.equals(name, ignoreCase = true) }

    fun slashItems(): List<SlashCommandItem> = commands.map {
        SlashCommandItem(it.name, "/${it.name}", it.description.ifBlank { it.expansion.lineSequence().firstOrNull().orEmpty().take(80) }, "custom",
            argumentHint = if (it.expansion.contains("\$ARGUMENTS")) "arguments" else "")
    }

    private fun persist(seeded: Set<String>? = null) {
        val context = appContext ?: return
        val array = JSONArray(commands.map {
            JSONObject().put("name", it.name).put("description", it.description).put("expansion", it.expansion).put("pluginId", it.pluginId).put("skill", it.skill)
        })
        val edit = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, array.toString())
        if (seeded != null) edit.putStringSet(SEEDED, seeded)
        edit.apply()
    }
}
