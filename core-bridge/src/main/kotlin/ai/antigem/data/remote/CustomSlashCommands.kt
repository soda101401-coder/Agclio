package ai.antigem.data.remote

import android.content.Context
import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.local.routeSharedBridge
import ai.antigem.data.local.sharedBridgeScope
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.session.AgclioSessionClient
import ai.antigem.data.session.AgclioV2ServicesClient
import ai.antigem.data.session.SessionRuntimeJson
import ai.antigem.data.session.SlashCommandEntryDto
import ai.antigem.data.session.SlashCommandsResponse
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import org.json.JSONArray
import java.security.MessageDigest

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
    val skill: String = "",
    val providerScope: String? = null,
    val builtin: Boolean = false,
)

object CustomSlashCommands {
    private const val PREFS = "custom_slash_commands"
    private const val KEY = "commands"
    /** Names of built-in commands already offered once, so a deleted one doesn't come back; new built-ins still do. */
    private const val SEEDED = "seeded_defaults"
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


    class Catalog internal constructor(val scope: String, val profile: String, val commands: List<CustomSlashCommand>)

    // Display/read-only projection of Rust acknowledgements, never hydrated by legacy preferences.
    private var projection by mutableStateOf<Catalog?>(null)
    val catalog: Catalog? get() = projection?.takeIf { it.scope == RustPublicServices.sharedBridgeScope() }
    val commands: List<CustomSlashCommand> get() = catalog?.commands.orEmpty()

    @Volatile private var appContext: Context? = null
    private val operations = Mutex()
    private var checkedLegacy = false

    private data class Target(val scope: String, val url: String, val profile: String, val remote: Boolean) {
        fun requireCurrent() {
            check(scope == RustPublicServices.sharedBridgeScope() &&
                url == AuthPreferences.currentBridgeHttpUrl &&
                remote == AuthPreferences.isRemoteEndpoint()) { "Rust Bridge connection changed" }
        }

        fun client() = AgclioV2ServicesClient(
            baseUrlProvider = { url },
            requestAuthorizer = { request ->
                requireCurrent()
                RustPublicServices.routeSharedBridge(request, scope, AgclioSessionClient.CAPABILITY).also { routed ->
                    requireCurrent()
                    if (!remote && routed.header(AgclioV2ServicesClient.PROFILE_HEADER)?.removePrefix("shared:") != profile) {
                        error("Slash catalog profile changed")
                    }
                }
            },
        )
    }

    fun init(context: Context) {
        appContext = context.applicationContext
        SlashCommandsCache.initialize(context)
    }

    private fun target(remoteProfile: String): Target {
        val context = checkNotNull(appContext) { "Slash catalog is not initialized" }
        val remote = AuthPreferences.isRemoteEndpoint()
        return Target(RustPublicServices.sharedBridgeScope(), AuthPreferences.currentBridgeHttpUrl,
            if (remote) remoteProfile else AgentPersistentStorage.activeProfile(context), remote)
    }

    private fun CustomSlashCommand.toDto(builtin: Boolean = this.builtin) = SlashCommandEntryDto(
        name = name, description = description, template = expansion, builtin = builtin,
        providerScope = providerScope, pluginId = pluginId, skill = skill,
    )

    private fun SlashCommandEntryDto.toCommand() =
        CustomSlashCommand(name, description, template, pluginId, skill, providerScope, builtin)

    /** Called by the existing bridge refresh, and explicitly when the settings page opens. */
    suspend fun syncFromRust(profile: String = "default"): Result<Catalog> = runCatalogue {
        val target = target(profile)
        val client = target.client()
        val legacy = if (!target.remote && target.profile == AgentPersistentStorage.DEFAULT_PROFILE && !checkedLegacy) {
            withContext(Dispatchers.IO) { legacyForLocalImport() }
        } else null
        val response = if (legacy == null) {
            client.getSlashCommands(target.profile)
        } else {
            client.postSlashMutation(buildJsonObject {
                put("import_legacy", SessionRuntimeJson.encodeToJsonElement(legacy))
            }, target.profile)
        }.getOrThrow()
        publish(target, response).also {
            if (!target.remote && target.profile == AgentPersistentStorage.DEFAULT_PROFILE) checkedLegacy = true
        }
    }

    suspend fun save(
        owner: Catalog,
        command: CustomSlashCommand,
        previousName: String? = null,
        previousProviderScope: String? = command.providerScope,
    ): Result<Catalog> {
        val scopeChanged = previousName != null && previousProviderScope != command.providerScope
        val saved = mutate(owner, buildJsonObject {
            put("save_command", SessionRuntimeJson.encodeToJsonElement(command.toDto()))
            if (previousName != null && !scopeChanged) put("previous_name", previousName)
        })
        if (!scopeChanged || saved.isFailure) return saved
        val updatedOwner = saved.getOrNull() ?: return saved
        return mutate(updatedOwner, buildJsonObject {
            put("delete_command", buildJsonObject {
                put("name", previousName!!)
                previousProviderScope?.let { put("provider_scope", it) }
            })
        })
    }

    suspend fun delete(owner: Catalog, command: CustomSlashCommand) =
        mutate(owner, buildJsonObject {
            put("delete_command", buildJsonObject {
                put("name", command.name)
                command.providerScope?.let { put("provider_scope", it) }
            })
        })

    suspend fun restoreDefaults(owner: Catalog) =
        mutate(owner, buildJsonObject { put("restore_defaults", true) })

    private suspend fun mutate(owner: Catalog, request: JsonObject): Result<Catalog> = runCatalogue {
        val target = target(owner.profile)
        check(target.scope == owner.scope && target.profile == owner.profile) { "Slash catalog connection changed" }
        publish(target, target.client().postSlashMutation(request, target.profile).getOrThrow())
    }

    private suspend fun publish(target: Target, response: SlashCommandsResponse): Catalog =
        withContext(Dispatchers.Main.immediate) {
            target.requireCurrent()
            check(response.success && response.profile == target.profile) { "Rust did not acknowledge this slash catalog" }
            Catalog(target.scope, target.profile, response.commands.map { it.toCommand() }).also { projection = it }
        }

    private suspend fun runCatalogue(block: suspend () -> Catalog): Result<Catalog> = try {
        Result.success(operations.withLock { block() })
    } catch (failure: CancellationException) {
        throw failure
    } catch (failure: Exception) {
        Result.failure(failure)
    }

    /** Read-only, one-time migration data. Never dispatch this snapshot to a remote server. */
    private fun legacyForLocalImport(): List<SlashCommandEntryDto>? {
        val context = appContext ?: return null
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.contains(KEY) && !prefs.contains(SEEDED)) return null
        val saved = JSONArray(prefs.getString(KEY, "[]") ?: "[]")
        val commands = (0 until saved.length()).map { i ->
            saved.getJSONObject(i).let {
                CustomSlashCommand(it.getString("name"), it.optString("description"), it.optString("expansion"),
                    it.optString("pluginId"), it.optString("skill"))
            }
        }.toMutableList()
        val seeded = prefs.getStringSet(SEEDED, emptySet()).orEmpty()
        migrateStoredCommands(commands, seeded)
        DEFAULTS.filter { entry ->
            entry.name !in seeded && commands.none { it.name.equals(entry.name, ignoreCase = true) }
        }.forEach { commands.add(it) }
        return commands.map { it.toDto(builtin = DEFAULTS.any { d -> d.name.equals(it.name, ignoreCase = true) }) }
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

    fun find(name: String): CustomSlashCommand? = commands.firstOrNull {
        (it.providerScope.isNullOrBlank() || it.providerScope.trim().equals("all", ignoreCase = true)) &&
            it.name.equals(name, ignoreCase = true)
    }

    fun slashItems(): List<SlashCommandItem> = commands.map {
        SlashCommandItem(it.name, "/${it.name}", it.description.ifBlank { it.expansion.lineSequence().firstOrNull().orEmpty().take(80) }, "custom",
            argumentHint = if (it.expansion.contains("\$ARGUMENTS")) "arguments" else "")
    }

}
