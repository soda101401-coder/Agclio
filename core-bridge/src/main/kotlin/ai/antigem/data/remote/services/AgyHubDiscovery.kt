package ai.antigem.data.remote.services

import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.local.routeSharedBridge
import ai.antigem.data.local.sharedBridgeScope
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.AgyAccounts
import ai.antigem.data.session.AgclioSessionClient
import ai.antigem.data.session.ProviderId
import ai.antigem.data.session.SessionKey
import android.content.Context
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Read-only, scope-bound projection from Rust; never an installer or credential source. */
object AgyHubDiscovery {
    data class Variable(val name: String, val title: String, val description: String)
    data class Variant(val platform: String, val executable: String, val arguments: List<String>,
        val environmentKeys: List<String>, val variables: List<Variable>)
    data class Template(val id: String, val title: String, val description: String,
        val documentation: String?, val variants: List<Variant>)
    data class Catalog(val templates: List<Template>, val omitted: Int)
    data class RemoteControl(val enabled: Boolean, val hasInstance: Boolean)

    data class Scope(
        val bridge: String, val managedScope: String, val runtimeId: String?, val profile: String,
        val bridgeGeneration: String?, val accountRevision: Long, val accountGeneration: Long,
    )

    fun scope(context: Context): Scope {
        val remote = AuthPreferences.isRemoteEndpoint()
        val runtime = if (remote) null else RuntimeEnvironments.current(context).id
        val host = if (remote) null else LocalServerManager.rustHostConnection().generation
        val revision = runtime?.let { LocalServerManager.agyHubStatuses.value[it]?.accountRevision } ?: 0
        return Scope(AuthPreferences.currentBridgeHttpUrl, RustPublicServices.sharedBridgeScope(), runtime,
            if (remote) "default" else AgentPersistentStorage.activeProfile(context),
            host, revision, AgyAccounts.executionGeneration)
    }

    private fun https(value: String?): String? {
        val uri = value?.takeIf { it.length in 1..2048 }?.toHttpUrlOrNull() ?: return null
        return value.takeIf { uri.isHttps && uri.username.isEmpty() && uri.password.isEmpty() &&
            uri.query == null && uri.fragment == null }
    }

    private suspend fun read(context: Context, selected: Scope, action: String, userInitiated: Boolean): JsonObject {
        fun current() = scope(context) == selected
        check(current()) { "AGY 连接已切换，请重试。" }
        // An explicitly opened catalog may wake the shared Android bridge. The
        // native provider itself is still prepared by Rust's selected runtime.
        if (selected.runtimeId != null && selected.bridgeGeneration == null && userInitiated) {
            LocalServerManager.prepareLocalChatHost(context)
        }
        val owner = scope(context)
        check(owner == selected || (userInitiated && selected.runtimeId != null &&
            selected.bridgeGeneration == null && owner.bridgeGeneration != null &&
            selected.copy(bridge = owner.bridge, managedScope = owner.managedScope,
                bridgeGeneration = owner.bridgeGeneration) == owner)) {
            "AGY 连接已切换，请重试。"
        }
        fun stillOwned() = scope(context) == owner
        val client = AgclioSessionClient(baseUrlProvider = { owner.bridge },
            requestAuthorizer = { request ->
                check(stillOwned()) { "AGY 连接已切换，请重试。" }
                val bound = owner.runtimeId?.let {
                    val generation = checkNotNull(owner.bridgeGeneration) { "Rust Bridge 未运行。" }
                    request.newBuilder().tag(RustPublicServices.ExistingSessionHost::class.java,
                        RustPublicServices.ExistingSessionHost(generation)).build()
                } ?: request
                RustPublicServices.routeSharedBridge(bound, owner.managedScope, AgclioSessionClient.CAPABILITY)
            })
        val key = SessionKey(owner.profile, ProviderId.AGY, "provider-defaults")
        val reply = client.nativeAction(key, action, runtimeId = owner.runtimeId,
            mayDispatch = ::stillOwned, prepareHostTransport = false).getOrThrow().jsonObject
        check(stillOwned()) { "AGY 连接已切换，请重试。" }
        return reply
    }

    suspend fun templates(context: Context, selected: Scope): Catalog {
        val response = read(context, selected, "GetMcpServerTemplates", userInitiated = true)
        return Catalog(response.getValue("templates").jsonArray.map { raw ->
            val template = raw.jsonObject
            Template(template.getValue("id").jsonPrimitive.content, template.getValue("title").jsonPrimitive.content,
                template.getValue("description").jsonPrimitive.content, https(template["documentation"]?.jsonPrimitive?.contentOrNull),
                template.getValue("variants").jsonArray.map { entry ->
                    val variant = entry.jsonObject
                    Variant(variant.getValue("platform").jsonPrimitive.content, variant.getValue("executable").jsonPrimitive.content,
                        variant.getValue("arguments").jsonArray.map { it.jsonPrimitive.content },
                        variant.getValue("environmentKeys").jsonArray.map { it.jsonPrimitive.content },
                        variant.getValue("variables").jsonArray.map {
                            val variable = it.jsonObject
                            Variable(variable.getValue("name").jsonPrimitive.content, variable.getValue("title").jsonPrimitive.content,
                                variable.getValue("description").jsonPrimitive.content)
                        })
                })
        }, response.getValue("omitted").jsonPrimitive.int)
    }

    suspend fun remoteControl(context: Context, selected: Scope): RemoteControl {
        val response = read(context, selected, "GetRemoteControlInfo", userInitiated = false)
        return RemoteControl(response.getValue("enabled").jsonPrimitive.boolean,
            response.getValue("hasInstance").jsonPrimitive.boolean)
    }
}
