package ai.antigem.data.session

import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.local.SharedHttpClient
import ai.antigem.data.local.routeSharedBridge
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.AgyBridgeService
import ai.antigem.data.remote.AgyHubClient
import ai.antigem.data.remote.RemoteServerManager
import ai.antigem.data.remote.services.AgyHubPinnedOperation
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import java.net.Proxy
import java.util.concurrent.TimeUnit

@Serializable
internal data class AgyWorkspaceSecurityIntent(
    val action: String,
    val generation: Long,
    val runtimeId: String? = null,
    val projectId: String? = null,
    val autoExecutionPolicy: String? = null,
    val fileAccessPolicy: String? = null,
    val artifactReviewMode: String? = null,
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val inheritGlobal: Boolean = false,
)

@Serializable
data class AgyWorkspaceSecurityProject(
    val id: String,
    val name: String,
    val autoExecutionPolicy: String? = null,
    val fileAccessPolicy: String? = null,
    val artifactReviewMode: String? = null,
    val sandboxMode: Boolean? = null,
    val isInheritingGlobal: Boolean,
    val conversationIds: Set<String> = emptySet(),
    val localExecution: Boolean,
) {
    fun toProjectItem() = AgyHubClient.ProjectItem(
        id, name, autoExecutionPolicy, fileAccessPolicy, artifactReviewMode,
        sandboxMode, isInheritingGlobal, conversationIds, localExecution,
    )
}

@Serializable
data class AgyWorkspaceSecurityReceipt(
    val runtimeId: String,
    val generation: Long,
    val projects: List<AgyWorkspaceSecurityProject>,
    val applied: Boolean,
)

/** Thin, owner-bound transport. Native policy decisions and confirmation belong to Rust. */
object AgyWorkspaceSecurityV2 {
    private val http by lazy {
        SharedHttpClient.root.newBuilder().proxy(Proxy.NO_PROXY).connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS).writeTimeout(20, TimeUnit.SECONDS).retryOnConnectionFailure(false).build()
    }

    private suspend fun request(
        pinned: AgyHubPinnedOperation,
        call: suspend (AgclioV2ServicesClient, String?, Long) -> Result<AgyWorkspaceSecurityReceipt>,
    ): Result<AgyWorkspaceSecurityReceipt> = runCatching {
        pinned.verifyWorkspaceScope()
        val runtime = pinned.runtimeId
        val remote = if (pinned.binding == null && RemoteServerManager.usesManagedRustAgy()) {
            checkNotNull(AgyBridgeService.instance.currentRemoteHubBinding()) { "远程 AGY 工作区所属 Hub 未确认。" }
        } else null
        val generation = pinned.binding?.generation ?: remote?.generation
            ?: error("AGY 工作区权限需要已验证的 Rust Bridge。")
        if (remote?.auth?.loggedIn == true) check(!remote.auth.accountIdentity.isNullOrBlank())
        fun verify() {
            pinned.verifyWorkspaceScope()
            if (remote != null) check(AgyBridgeService.instance.isCurrentRemoteHubBinding(remote, strictAccount = true)) {
                "远程 AGY 工作区所属 Hub 或账号已变化。"
            }
        }
        verify()
        val base = AuthPreferences.currentBridgeHttpUrl
        val client = AgclioV2ServicesClient(
            baseUrlProvider = { base }, httpClient = http,
            requestAuthorizer = { req ->
                verify()
                RustPublicServices.routeSharedBridge(req, pinned.workspaceBridgeScope, AgclioSessionClient.CAPABILITY)
                    .also { verify() }
            },
        )
        call(client, runtime, generation).getOrThrow().also { receipt ->
            verify()
            check(receipt.generation == generation && (runtime == null || receipt.runtimeId == runtime)) {
                "AGY 工作区回执不属于当前 Hub。"
            }
        }
    }.onFailure { if (it is CancellationException) throw it }

    suspend fun list(pinned: AgyHubPinnedOperation): Result<AgyWorkspaceSecurityReceipt> =
        request(pinned) { client, runtime, generation -> client.agyWorkspaceSecurity(runtime, generation) }

    suspend fun patch(
        pinned: AgyHubPinnedOperation, projectId: String, autoExecutionPolicy: String? = null,
        fileAccessPolicy: String? = null, artifactReviewMode: String? = null, inheritGlobal: Boolean = false,
    ): Result<AgyWorkspaceSecurityReceipt> = request(pinned) { client, runtime, generation ->
        client.updateAgyWorkspaceSecurity(AgyWorkspaceSecurityIntent(
            action = "patch", generation = generation, runtimeId = runtime, projectId = projectId,
            autoExecutionPolicy = autoExecutionPolicy, fileAccessPolicy = fileAccessPolicy,
            artifactReviewMode = artifactReviewMode, inheritGlobal = inheritGlobal,
        ))
    }

    suspend fun disableLocalSandboxOverrides(pinned: AgyHubPinnedOperation): Result<AgyWorkspaceSecurityReceipt> =
        request(pinned) { client, runtime, generation ->
            client.updateAgyWorkspaceSecurity(AgyWorkspaceSecurityIntent("disableLocalSandboxOverrides", generation, runtime))
        }
}
