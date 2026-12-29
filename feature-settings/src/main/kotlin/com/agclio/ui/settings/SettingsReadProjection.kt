package com.agclio.ui.settings

import com.agclio.data.agent.extensions.SharedMcpManager
import com.agclio.data.agent.extensions.SharedMcpReadOwner
import com.agclio.data.agent.extensions.SharedMcpSnapshot
import com.agclio.data.local.AgentPersistentStorage
import com.agclio.data.local.LinuxEnvironmentManager
import com.agclio.data.local.RuntimeEnvironment
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.local.SharedMcpCatalogStore
import com.agclio.data.local.RustPublicServices
import com.agclio.data.local.sharedBridgeScope
import com.agclio.data.memory.MemoryBridgeClient
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.session.ScopedReadProjection
import com.agclio.data.session.ScopedReadState
import com.agclio.ui.designsystem.rememberDeferredDuringRouteMotion
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.agclio.data.skills.AgentSkillsClient
import com.agclio.data.skills.AgentSkillsListResponse
import com.agclio.domain.model.AgentKind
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

    fun target(context: Context, runtime: RuntimeEnvironment) = AgentSkillsClient.Target(
        if (AuthPreferences.isRemoteEndpoint()) null else runtime.id,
        if (AuthPreferences.isRemoteEndpoint()) AuthPreferences.currentBridgeHttpUrl.trimEnd('/') else null,
        if (AuthPreferences.isRemoteEndpoint()) null else AgentPersistentStorage.activeProfileOrNull(context),
    )

    fun owner(context: Context, agent: AgentKind?, target: AgentSkillsClient.Target): Owner {
        val scope = RustPublicServices.sharedBridgeScope() + (target.runtimeId?.let {
            "\u0000" + RustPublicServices.memoryScope(it) + "\u0000" + LinuxEnvironmentManager.executorChanges.value
        } ?: "")
        return Owner(agent, target, scope, target.profile)
    }

    suspend fun refresh(context: Context, owner: Owner, force: Boolean = false) = projection.refresh(owner, force) {
        val app = context.applicationContext
        fun current() = SkillsSettingsRead.owner(app, owner.agent, target(app, RuntimeEnvironments.current(app))) == owner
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

/** The active route prefetches this exact read owner. Independent sheets have no route owner. */
internal sealed interface ExtensionRouteRead {
    data class Skills(val owner: SkillsSettingsRead.Owner) : ExtensionRouteRead
    data class Mcp(val owner: SharedMcpReadOwner) : ExtensionRouteRead
}
internal val LocalExtensionRouteRead = compositionLocalOf<ExtensionRouteRead?> { null }

internal fun extensionRouteRead(
    section: SettingsSection, context: Context, runtime: RuntimeEnvironment,
    sharedMcpManager: SharedMcpManager, claudePage: com.agclio.ui.claude.ClaudeSettingsPage,
    codexPage: com.agclio.ui.codex.CodexSettingsPage, openCodePage: com.agclio.ui.opencode.OpenCodeSettingsPage,
    dshPage: com.agclio.ui.dsh.DshSettingsPage, providerReady: (AgentKind) -> Boolean,
): ExtensionRouteRead? {
    fun skills(agent: AgentKind?) = ExtensionRouteRead.Skills(
        SkillsSettingsRead.owner(context, agent, SkillsSettingsRead.target(context, runtime)))
    fun mcp() = ExtensionRouteRead.Mcp(sharedMcpManager.readOwner())
    return when (section) {
        SettingsSection.SHARED_SKILLS -> skills(null)
        SettingsSection.SHARED_MCP -> mcp()
        SettingsSection.CLAUDE_PAGE -> if (providerReady(AgentKind.CLAUDE)) when (claudePage) {
            com.agclio.ui.claude.ClaudeSettingsPage.MCP -> mcp()
            com.agclio.ui.claude.ClaudeSettingsPage.SKILLS -> skills(AgentKind.CLAUDE)
            else -> null
        } else null
        SettingsSection.CODEX_PAGE -> if (providerReady(AgentKind.CODEX)) when (codexPage) {
            com.agclio.ui.codex.CodexSettingsPage.MCP -> mcp()
            com.agclio.ui.codex.CodexSettingsPage.SKILLS -> skills(AgentKind.CODEX)
            else -> null
        } else null
        SettingsSection.OPENCODE_PAGE -> if (providerReady(AgentKind.OPENCODE)) when (openCodePage) {
            com.agclio.ui.opencode.OpenCodeSettingsPage.MCP -> mcp()
            com.agclio.ui.opencode.OpenCodeSettingsPage.SKILLS -> skills(AgentKind.OPENCODE)
            else -> null
        } else null
        SettingsSection.DSH_PAGE -> if (providerReady(AgentKind.DSH) && dshPage == com.agclio.ui.dsh.DshSettingsPage.MCP) mcp() else null
        else -> null
    }
}

/** Cached content stays visible; only an exact same-route request may replace entry refresh. */
internal fun needsExtensionEntryRead(owner: ExtensionRouteRead, prefetched: ExtensionRouteRead?, changed: Boolean = false) =
    changed || owner != prefetched

@Composable
internal fun PrefetchSettingsRoute(
    isActive: Boolean,
    currentSection: SettingsSection,
    context: Context,
    runtime: RuntimeEnvironment,
    sharedMcpManager: SharedMcpManager,
    mcpManager: com.agclio.data.agent.agy.AgyMcpManager,
    extensionRead: ExtensionRouteRead?,
    nativeAgyMcp: Boolean,
    ownerEpoch: String,
) {
    // Trigger only the selected route's existing read, in parallel with navigation.
    // No animation-settled dependency and no speculative CLI launch or sibling-page scan.
    LaunchedEffect(isActive, currentSection, runtime.identity, ownerEpoch, sharedMcpManager,
        extensionRead, nativeAgyMcp) {
        if (!isActive) return@LaunchedEffect
        when (extensionRead) {
            is ExtensionRouteRead.Skills -> { SkillsSettingsRead.refresh(context, extensionRead.owner); return@LaunchedEffect }
            is ExtensionRouteRead.Mcp -> { SharedMcpSettingsRead.refresh(sharedMcpManager, extensionRead.owner); return@LaunchedEffect }
            null -> Unit
        }
        when (currentSection) {
            SettingsSection.AGENT_MEMORY -> MemorySettingsRead.refresh(context, MemorySettingsRead.owner(context))
            SettingsSection.SHARED_TOOLS -> SharedToolsRouteProjection.prefetch(context, runtime)
            SettingsSection.MCP -> if (!nativeAgyMcp) mcpManager.loadMcpServers() else Unit
            else -> Unit
        }
    }

}
