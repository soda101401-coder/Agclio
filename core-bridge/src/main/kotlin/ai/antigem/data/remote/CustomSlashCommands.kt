package ai.antigem.data.remote

import android.content.Context
import androidx.compose.runtime.mutableStateListOf
import org.json.JSONArray
import org.json.JSONObject

/**
 * A slash command the user defines in Settings → Slash Commands. Sending `/name args` sends [expansion]
 * instead, with `$ARGUMENTS` replaced by what follows the command; the chat still shows `/name args`.
 * [pluginId]/[skill] optionally attach a custom AntiGem plugin (and one of its skills) like `/plu:` does.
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
            }
        }
        val seeded = prefs.getStringSet(SEEDED, emptySet()).orEmpty()
        val fresh = DEFAULTS.filter { it.name !in seeded }
        // Upgrade only the unedited original. Deleted or customized commands stay untouched.
        val legacy = commands.indexOfFirst { cmd ->
            cmd.name == "automation" && cmd.pluginId.isEmpty() && cmd.skill.isEmpty() &&
                java.security.MessageDigest.getInstance("SHA-256").digest(cmd.expansion.toByteArray())
                    .joinToString("") { "%02x".format(it) } in LEGACY_AUTOMATION_HASHES
        }
        if (legacy >= 0) commands[legacy] = commands[legacy].copy(
            expansion = DEFAULTS.first { it.name == "automation" }.expansion
        )
        if (fresh.isEmpty() && legacy < 0) return
        fresh.filter { d -> commands.none { it.name.equals(d.name, ignoreCase = true) } }.forEach { commands.add(it) }
        prefs.edit().putStringSet(SEEDED, seeded + fresh.map { it.name }).apply()
        persist()
    }

    fun isDefault(name: String) = DEFAULTS.any { it.name.equals(name, ignoreCase = true) }

    /** Brings back deleted built-in commands and resets edited ones; the user's own commands are untouched. */
    fun restoreDefaults() {
        for (d in DEFAULTS) {
            val index = commands.indexOfFirst { it.name.equals(d.name, ignoreCase = true) }
            if (index >= 0) commands[index] = d else commands.add(d)
        }
        persist()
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
    }

    fun delete(name: String) {
        commands.removeAll { it.name == name }
        persist()
    }

    fun find(name: String): CustomSlashCommand? = commands.firstOrNull { it.name.equals(name, ignoreCase = true) }

    fun slashItems(): List<SlashCommandItem> = commands.map {
        SlashCommandItem(it.name, "/${it.name}", it.description.ifBlank { it.expansion.lineSequence().firstOrNull().orEmpty().take(80) }, "custom",
            argumentHint = if (it.expansion.contains("\$ARGUMENTS")) "arguments" else "")
    }

    private fun persist() {
        val context = appContext ?: return
        val array = JSONArray(commands.map {
            JSONObject().put("name", it.name).put("description", it.description).put("expansion", it.expansion).put("pluginId", it.pluginId).put("skill", it.skill)
        })
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, array.toString()).apply()
    }
}
