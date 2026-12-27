package ai.antigem.ui.settings

import ai.antigem.data.agent.extensions.SharedMcpManager
import ai.antigem.data.agent.extensions.SharedMcpReadOwner
import ai.antigem.data.agent.extensions.SharedMcpSnapshot
import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.local.LinuxEnvironmentManager
import ai.antigem.data.local.RuntimeEnvironment
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.SharedMcpCatalogStore
import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.local.sharedBridgeScope
import ai.antigem.data.memory.MemoryBridgeClient
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.session.ScopedReadProjection
import ai.antigem.data.session.ScopedReadState
import ai.antigem.ui.designsystem.rememberDeferredDuringRouteMotion
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ai.antigem.data.skills.AgentSkillsClient
import ai.antigem.data.skills.AgentSkillsListResponse
import ai.antigem.domain.model.AgentKind
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn

/** Existing owner events only; credentials are never retained in a projection key or display. */
@Composable
internal fun observedSettingsReadEpoch(context: Context): String {
    fun scope(profile: String?, runtime: RuntimeEnvironment) =
        RustPublicServices.sharedBridgeScope() + "\u0000" + (profile ?: "unavailable") +
            "\u0000" + runtime.id + "\u0000" + LinuxEnvironmentManager.executorChanges.value
    val events = remember(context) {
        val prefs = AuthPreferences.getInstance(context)
        combine(
            prefs.observeBridgeEndpoints(),
            prefs.observeRemoteRequestHeaders(),
            AgentPersistentStorage.observeActiveProfile(context),
            RuntimeEnvironments.observeCurrent(context),
        ) { _, _, profile, runtime -> scope(profile, runtime) }
            .distinctUntilChanged().flowOn(Dispatchers.IO)
    }
    return events.collectAsStateWithLifecycle(initialValue = remember(context) {
        scope(runCatching { SharedMcpCatalogStore.currentProfile(context) }.getOrNull(), RuntimeEnvironments.current(context))
    }).value
}

/** Freeze only a read-only presentation during motion, never the request or operation status. */
@Composable
internal fun <K, V : Any> settingsReadDisplay(projection: ScopedReadProjection<K, V>, owner: K): ScopedReadState<V>? =
    key(owner) {
        val current by remember(projection, owner) { projection.observe(owner) }
            .collectAsStateWithLifecycle(initialValue = projection.states.value[owner])
        rememberDeferredDuringRouteMotion(current)
    }

internal object MemorySettingsRead {
    data class Owner(val storageScope: String, val bridgeScope: String, val namespace: String, val profile: String?)
    val projection = ScopedReadProjection<Owner, List<MemoryBridgeClient.Memory>>(capacity = 4)

    fun owner(context: Context, storageScope: String = MemoryBridgeClient.storageScope(), namespace: String = MemoryBridgeClient.DEFAULT_NAMESPACE) =
        Owner(storageScope, RustPublicServices.sharedBridgeScope(), MemoryBridgeClient.normalizeNamespace(namespace),
            if (AuthPreferences.isRemoteEndpoint()) null else runCatching { SharedMcpCatalogStore.currentProfile(context) }.getOrNull())

    suspend fun refresh(context: Context, owner: Owner, force: Boolean = false) = projection.refresh(owner, force) {
        if (owner != MemorySettingsRead.owner(context, namespace = owner.namespace)) Result.failure(IllegalStateException("Memory scope changed"))
        else MemoryBridgeClient.list(owner.storageScope, namespace = owner.namespace).mapCatching { (_, notes) ->
            check(owner == MemorySettingsRead.owner(context, namespace = owner.namespace)) { "Memory scope changed" }
            notes
        }
    }
}

internal object SkillsSettingsRead {
    data class Owner(val agent: AgentKind?, val target: AgentSkillsClient.Target, val scope: String, val profile: String?)
    val projection = ScopedReadProjection<Owner, AgentSkillsListResponse>(capacity = 8)

    fun target(runtime: RuntimeEnvironment) = AgentSkillsClient.Target(
        if (AuthPreferences.isRemoteEndpoint()) null else runtime.id,
        if (AuthPreferences.isRemoteEndpoint()) AuthPreferences.currentBridgeHttpUrl.trimEnd('/') else null,
    )

    fun owner(context: Context, agent: AgentKind?, target: AgentSkillsClient.Target): Owner {
        val scope = RustPublicServices.sharedBridgeScope() + (target.runtimeId?.let {
            "\u0000" + RustPublicServices.memoryScope(it) + "\u0000" + LinuxEnvironmentManager.executorChanges.value
        } ?: "")
        return Owner(agent, target, scope, target.runtimeId?.let { runCatching { SharedMcpCatalogStore.currentProfile(context) }.getOrNull() })
    }

    suspend fun refresh(context: Context, owner: Owner, force: Boolean = false) = projection.refresh(owner, force) {
        val app = context.applicationContext
        fun current() = SkillsSettingsRead.owner(app, owner.agent, target(RuntimeEnvironments.current(app))) == owner
        if (!current()) Result.failure(IllegalStateException("Skills scope changed"))
        else AgentSkillsClient.list(owner.agent, owner.target).mapCatching { response ->
            check(current()) { "Skills scope changed" }
            response
        }
    }
}

internal object SharedMcpSettingsRead {
    val projection = ScopedReadProjection<SharedMcpReadOwner, SharedMcpSnapshot>(capacity = 4)

    suspend fun refresh(manager: SharedMcpManager, owner: SharedMcpReadOwner, force: Boolean = false) =
        projection.refresh(owner, force) {
            runCatching {
                check(manager.readOwner(owner.workspace) == owner) { "MCP scope changed" }
                manager.snapshot(owner.workspace).also {
                    check(manager.readOwner(owner.workspace) == owner) { "MCP scope changed" }
                }
            }.onFailure { if (it is CancellationException) throw it }
        }
}

@Composable
internal fun PrefetchSettingsRoute(
    isActive: Boolean,
    currentSection: SettingsSection,
    context: Context,
    runtime: RuntimeEnvironment,
    sharedMcpManager: SharedMcpManager,
    mcpManager: ai.antigem.data.agent.agy.AgyMcpManager,
    claudePage: ai.antigem.ui.claude.ClaudeSettingsPage,
    codexPage: ai.antigem.ui.codex.CodexSettingsPage,
    openCodePage: ai.antigem.ui.opencode.OpenCodeSettingsPage,
    dshPage: ai.antigem.ui.dsh.DshSettingsPage,
    nativeAgyMcp: Boolean,
    ownerEpoch: String,
    providerReady: (AgentKind) -> Boolean,
) {
    // Trigger only the selected route's existing read, in parallel with navigation.
    // No animation-settled dependency and no speculative CLI launch or sibling-page scan.
    LaunchedEffect(isActive, currentSection, runtime.identity, ownerEpoch, sharedMcpManager,
        claudePage, codexPage, openCodePage, dshPage, nativeAgyMcp) {
        if (!isActive) return@LaunchedEffect
        val target = SkillsSettingsRead.target(runtime)
        suspend fun skills(agent: AgentKind?) {
            SkillsSettingsRead.refresh(context, SkillsSettingsRead.owner(context, agent, target))
        }
        suspend fun sharedMcp() {
            SharedMcpSettingsRead.refresh(sharedMcpManager, sharedMcpManager.readOwner())
        }
        when (currentSection) {
            SettingsSection.AGENT_MEMORY -> MemorySettingsRead.refresh(context, MemorySettingsRead.owner(context))
            SettingsSection.SHARED_SKILLS -> skills(null)
            SettingsSection.SHARED_MCP -> sharedMcp()
            SettingsSection.SHARED_TOOLS -> SharedToolsRouteProjection.prefetch(context, runtime)
            SettingsSection.MCP -> if (!nativeAgyMcp) mcpManager.loadMcpServers() else Unit
            SettingsSection.CLAUDE_PAGE -> if (providerReady(AgentKind.CLAUDE)) when (claudePage) {
                ai.antigem.ui.claude.ClaudeSettingsPage.MCP -> sharedMcp()
                ai.antigem.ui.claude.ClaudeSettingsPage.SKILLS -> skills(AgentKind.CLAUDE)
                else -> Unit
            } else Unit
            SettingsSection.CODEX_PAGE -> if (providerReady(AgentKind.CODEX)) when (codexPage) {
                ai.antigem.ui.codex.CodexSettingsPage.MCP -> sharedMcp()
                ai.antigem.ui.codex.CodexSettingsPage.SKILLS -> skills(AgentKind.CODEX)
                else -> Unit
            } else Unit
            SettingsSection.OPENCODE_PAGE -> if (providerReady(AgentKind.OPENCODE)) when (openCodePage) {
                ai.antigem.ui.opencode.OpenCodeSettingsPage.MCP -> sharedMcp()
                ai.antigem.ui.opencode.OpenCodeSettingsPage.SKILLS -> skills(AgentKind.OPENCODE)
                else -> Unit
            } else Unit
            SettingsSection.DSH_PAGE -> if (providerReady(AgentKind.DSH) && dshPage == ai.antigem.ui.dsh.DshSettingsPage.MCP) sharedMcp() else Unit
            else -> Unit
        }
    }

}
