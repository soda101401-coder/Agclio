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
    class Catalog internal constructor(val scope: String, val profile: String, val commands: List<CustomSlashCommand>)

    // Display/read-only projection of Rust acknowledgements, never hydrated by legacy preferences.
    private var projection by mutableStateOf<Catalog?>(null)
    val catalog: Catalog? get() = projection?.takeIf { it.scope == RustPublicServices.sharedBridgeScope() }
    val commands: List<CustomSlashCommand> get() = catalog?.commands.orEmpty()

    @Volatile private var appContext: Context? = null
    private val operations = Mutex()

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
        publish(target, target.client().getSlashCommands(target.profile).getOrThrow())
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

    fun find(name: String): CustomSlashCommand? = commands.firstOrNull {
        (it.providerScope.isNullOrBlank() || it.providerScope.trim().equals("all", ignoreCase = true)) &&
            it.name.equals(name, ignoreCase = true)
    }

    fun slashItems(): List<SlashCommandItem> = commands.map {
        SlashCommandItem(it.name, "/${it.name}", it.description.ifBlank { it.expansion.lineSequence().firstOrNull().orEmpty().take(80) }, "custom",
            argumentHint = if (it.expansion.contains("\$ARGUMENTS")) "arguments" else "")
    }

}
