package ai.antigem.data.agent.paseo

/** A request description kept independent from Android/JSON so the wire contract is unit-testable. */
data class PaseoRequestSpec(
    val type: String,
    val expectedResponseType: String,
    val fields: Map<String, Any?> = emptyMap()
)

enum class PaseoLegacySupport { OFFICIAL, LEGACY_COMPATIBLE, UNSUPPORTED }

enum class PaseoStartupPolicy {
    DISCOVERY_ONLY,
    MANAGED;

    companion object {
        fun fromStored(value: String?): PaseoStartupPolicy =
            entries.firstOrNull { it.name == value } ?: DISCOVERY_ONLY
    }
}

data class PaseoSelectionState(
    val hostId: String? = null,
    val workspaceId: String? = null,
    val provider: String? = null,
    val model: String? = null,
    val profileId: String? = null,
    val modeId: String? = null,
    val thinkingOptionId: String? = null,
    /** Raw provider options JSON. Keeping it raw preserves additive official values and nesting. */
    val featuresJson: String = "{}"
)

object PaseoSelectionPersistence {
    private const val HOST = "selected_host"
    private const val WORKSPACE = "selected_workspace"
    private const val PROVIDER = "selected_provider"
    private const val MODEL = "selected_model"
    private const val PROFILE = "selected_profile"
    private const val MODE = "selected_mode"
    private const val THINKING = "selected_thinking"
    private const val FEATURES = "selected_features_json"

    fun encode(state: PaseoSelectionState): Map<String, String> = buildMap {
        state.hostId?.takeIf(String::isNotBlank)?.let { put(HOST, it) }
        state.workspaceId?.takeIf(String::isNotBlank)?.let { put(WORKSPACE, it) }
        state.provider?.takeIf(String::isNotBlank)?.let { put(PROVIDER, it) }
        state.model?.takeIf(String::isNotBlank)?.let { put(MODEL, it) }
        state.profileId?.takeIf(String::isNotBlank)?.let { put(PROFILE, it) }
        state.modeId?.takeIf(String::isNotBlank)?.let { put(MODE, it) }
        state.thinkingOptionId?.takeIf(String::isNotBlank)?.let { put(THINKING, it) }
        put(FEATURES, state.featuresJson.ifBlank { "{}" })
    }

    fun decode(values: Map<String, String?>): PaseoSelectionState = PaseoSelectionState(
        hostId = values[HOST].notBlankOrNull(),
        workspaceId = values[WORKSPACE].notBlankOrNull(),
        provider = values[PROVIDER].notBlankOrNull(),
        model = values[MODEL].notBlankOrNull(),
        profileId = values[PROFILE].notBlankOrNull(),
        modeId = values[MODE].notBlankOrNull(),
        thinkingOptionId = values[THINKING].notBlankOrNull(),
        featuresJson = values[FEATURES].notBlankOrNull() ?: "{}"
    )

    fun keys(): Set<String> = setOf(HOST, WORKSPACE, PROVIDER, MODEL, PROFILE, MODE, THINKING, FEATURES)

    private fun String?.notBlankOrNull(): String? = this?.takeIf(String::isNotBlank)
}

data class PaseoHostInput(
    val connection: String,
    val label: String? = null,
    val metadata: Map<String, String> = emptyMap(),
    val sourceKey: String? = null
)

data class PaseoAgentSettings(
    val provider: String,
    val model: String? = null,
    val modeId: String? = null,
    val thinkingOptionId: String? = null,
    val features: Map<String, Any?> = emptyMap()
)

data class PaseoAgentProfile(
    val id: String,
    val name: String,
    val provider: String,
    val model: String?,
    val modeId: String?,
    val thinkingOptionId: String?,
    val options: Map<String, Any?>?,
    val notes: String? = null
) {
    fun toAgentSettings(): PaseoAgentSettings = PaseoAgentSettings(
        provider = provider,
        model = model,
        modeId = modeId,
        thinkingOptionId = thinkingOptionId,
        features = options.orEmpty()
    )
}

sealed interface PaseoWorkspaceSource {
    data class Directory(val path: String, val projectId: String? = null) : PaseoWorkspaceSource
    data class Worktree(
        val cwd: String? = null,
        val projectId: String? = null,
        val action: String? = null,
        val refName: String? = null,
        val baseBranch: String? = null,
        val branchName: String? = null,
        val worktreeSlug: String? = null
    ) : PaseoWorkspaceSource
}

data class PaseoWorkspaceCreate(
    val source: PaseoWorkspaceSource,
    val title: String? = null,
    val firstPrompt: String? = null,
    val idempotencyKey: String? = null,
    val background: Boolean? = null,
    val metadata: Map<String, Any?> = emptyMap()
)

data class PaseoAgentCreate(
    val title: String,
    val cwd: String,
    val workspaceId: String,
    val prompt: String,
    val settings: PaseoAgentSettings,
    val parentAgentId: String? = null,
    val idempotencyKey: String? = null,
    val labels: Map<String, String> = emptyMap(),
    val background: Boolean? = null,
    val subscribe: Boolean = true,
    val images: List<Map<String, String>> = emptyList(),
    val clientMessageId: String? = null,
    val attachments: List<Map<String, Any?>> = emptyList()
)

data class PaseoServerInfo(
    val serverId: String,
    val protocolVersion: Int?,
    val version: String?,
    val features: Set<String>,
    val capabilities: Map<String, Any?>
)

object PaseoProtocol {
    fun hostList(observe: Boolean = false) = request(
        "hosts.list.request",
        "hosts.list.response",
        mapOf("observe" to observe)
    )

    fun hostAdd(input: PaseoHostInput) = request(
        "hosts.add.request",
        "hosts.add.response",
        mapOf(
            "input" to optionalMap(
                "connection" to input.connection,
                "label" to input.label,
                "metadata" to input.metadata.takeIf { it.isNotEmpty() },
                "sourceKey" to input.sourceKey
            )
        )
    )

    fun hostUpdate(
        registrationId: String,
        label: String? = null,
        metadata: Map<String, String>? = null,
        enabled: Boolean? = null,
        connection: String? = null,
        replaceIdentity: Boolean? = null
    ) = request(
        "hosts.update.request",
        "hosts.update.response",
        mapOf(
            "registrationId" to registrationId,
            "patch" to optionalMap(
                "label" to label,
                "metadata" to metadata,
                "enabled" to enabled,
                "connection" to connection,
                "replaceIdentity" to replaceIdentity
            )
        )
    )

    fun hostRemove(registrationId: String) = request(
        "hosts.remove.request",
        "hosts.remove.response",
        mapOf("registrationId" to registrationId)
    )

    fun workspaceCreate(input: PaseoWorkspaceCreate): PaseoRequestSpec {
        val source = when (val value = input.source) {
            is PaseoWorkspaceSource.Directory -> optionalMap(
                "kind" to "directory",
                "path" to value.path,
                "projectId" to value.projectId
            )
            is PaseoWorkspaceSource.Worktree -> optionalMap(
                "kind" to "worktree",
                "cwd" to value.cwd,
                "projectId" to value.projectId,
                "action" to value.action,
                "refName" to value.refName,
                "baseBranch" to value.baseBranch,
                "branchName" to value.branchName,
                "worktreeSlug" to value.worktreeSlug
            )
        }
        return request(
            "workspace.create.request",
            "workspace.create.response",
            optionalMap(
                "source" to source,
                "title" to input.title,
                "firstAgentContext" to input.firstPrompt?.let { mapOf("prompt" to it) },
                "idempotencyKey" to input.idempotencyKey,
                "background" to input.background,
                "metadata" to input.metadata.takeIf { it.isNotEmpty() }
            )
        )
    }

    fun workspaceList(includeBackground: Boolean = false) = request(
        "fetch_workspaces_request",
        "fetch_workspaces_response",
        mapOf("includeBackground" to includeBackground)
    )

    fun workspaceRename(workspaceId: String, title: String?) = request(
        "workspace.title.set.request",
        "workspace.title.set.response",
        mapOf("workspaceId" to workspaceId, "title" to title)
    )

    fun workspaceArchive(workspaceId: String) = request(
        "archive_workspace_request",
        "archive_workspace_response",
        mapOf("workspaceId" to workspaceId)
    )

    fun agentCreate(input: PaseoAgentCreate): PaseoRequestSpec {
        val config = optionalMap(
            "provider" to input.settings.provider,
            "cwd" to input.cwd,
            "title" to input.title,
            "model" to input.settings.model,
            "modeId" to input.settings.modeId,
            "thinkingOptionId" to input.settings.thinkingOptionId,
            "providerOptions" to input.settings.features.takeIf { it.isNotEmpty() }
        )
        return request(
            "agent.create.request",
            "agent.create.response",
            optionalMap(
                "config" to config,
                "workspaceId" to input.workspaceId,
                "initialPrompt" to input.prompt,
                "clientMessageId" to input.clientMessageId,
                "callerAgentId" to input.parentAgentId,
                "idempotencyKey" to input.idempotencyKey,
                "labels" to input.labels,
                "images" to input.images.takeIf { it.isNotEmpty() },
                "attachments" to input.attachments,
                "subscribe" to input.subscribe,
                "background" to input.background
            )
        )
    }

    fun legacyAgentCreate(input: PaseoAgentCreate): PaseoRequestSpec =
        agentCreate(input).copy(type = "create_agent_request", expectedResponseType = "agent_create_status")

    fun agentStatus(agentId: String) = request(
        "fetch_agent_request",
        "fetch_agent_response",
        mapOf("agentId" to agentId)
    )

    fun agentActivity(agentId: String, limit: Int = 50) = request(
        "fetch_agent_timeline_request",
        "fetch_agent_timeline_response",
        mapOf(
            "agentId" to agentId,
            "direction" to "tail",
            "limit" to limit,
            "projection" to "projected"
        )
    )

    fun sendPrompt(
        agentId: String,
        prompt: String,
        messageId: String? = null,
        activeTurnBehavior: String? = null,
        sourceAgentId: String? = null,
        sourceAgentServerId: String? = null,
        sessionMode: String? = null,
        images: List<Map<String, String>> = emptyList(),
        attachments: List<Map<String, Any?>> = emptyList()
    ) = request(
        "send_agent_message_request",
        "send_agent_message_response",
        optionalMap(
            "agentId" to agentId,
            "text" to prompt,
            "messageId" to messageId,
            "activeTurnBehavior" to activeTurnBehavior,
            "sourceAgentId" to sourceAgentId,
            "sourceAgentServerId" to sourceAgentServerId,
            "sessionMode" to sessionMode,
            "images" to images.takeIf { it.isNotEmpty() },
            "attachments" to attachments
        )
    )

    fun agentUpdate(
        agentId: String,
        name: String? = null,
        labels: Map<String, String>? = null,
        settings: PaseoAgentSettings? = null
    ): List<PaseoRequestSpec> {
        val requests = mutableListOf<PaseoRequestSpec>()
        if (name != null || labels != null) {
            requests += request(
                "update_agent_request",
                "update_agent_response",
                optionalMap("agentId" to agentId, "name" to name, "labels" to labels)
            )
        }
        if (settings != null) {
            requests += request(
                "agent.config.apply.request",
                "agent.config.apply.response",
                mapOf(
                    "agentId" to agentId,
                    "config" to optionalMap(
                        "modelId" to settings.model,
                        "modeId" to settings.modeId,
                        "thinkingOptionId" to settings.thinkingOptionId,
                        "options" to settings.features.takeIf { it.isNotEmpty() }
                    )
                )
            )
        }
        return requests
    }

    fun promoteQueueItem(agentId: String, messageId: String) = request(
        "agent.queue.promote.request", "agent.queue.promote.response",
        mapOf("agentId" to agentId, "messageId" to messageId, "activeTurnBehavior" to "steer")
    )

    fun withdrawQueueItem(agentId: String, messageId: String) = request(
        "agent.queue.withdraw.request", "agent.queue.withdraw.response",
        mapOf("agentId" to agentId, "messageId" to messageId)
    )

    fun agentStop(agentId: String) = request(
        "cancel_agent_request",
        "cancel_agent_response",
        mapOf("agentId" to agentId)
    )

    fun agentDetach(agentId: String) = request(
        "agent.detach.request",
        "agent.detach.response",
        mapOf("agentId" to agentId)
    )

    fun agentArchive(agentId: String) = request(
        "archive_agent_request",
        "agent_archived",
        mapOf("agentId" to agentId)
    )

    fun agentKill(agentId: String) = request(
        "delete_agent_request",
        "agent_deleted",
        mapOf("agentId" to agentId)
    )

    fun profileList() = request("get_daemon_config_request", "get_daemon_config_response")

    fun listCommands(agentId: String, draftConfig: Map<String, Any?>? = null) = request(
        "list_commands_request",
        "list_commands_response",
        optionalMap(
            "agentId" to agentId,
            "draftConfig" to draftConfig
        )
    )

    private fun providerDraftConfig(settings: PaseoAgentSettings, cwd: String) = optionalMap(
            "provider" to settings.provider,
            "cwd" to cwd,
            "model" to settings.model,
            "modeId" to settings.modeId,
            "thinkingOptionId" to settings.thinkingOptionId,
            "providerOptions" to settings.features.takeIf { it.isNotEmpty() }
        )

    fun providerControls(settings: PaseoAgentSettings, cwd: String) = request(
        "provider.controls.list.request",
        "provider.controls.list.response",
        mapOf("draftConfig" to providerDraftConfig(settings, cwd))
    )

    fun providerInspection(settings: PaseoAgentSettings, cwd: String): List<PaseoRequestSpec> {
        val draftConfig = providerDraftConfig(settings, cwd)
        return listOf(
            request(
                "get_providers_snapshot_request",
                "get_providers_snapshot_response",
                mapOf("cwd" to cwd)
            ),
            request(
                "list_provider_features_request",
                "list_provider_features_response",
                mapOf("draftConfig" to draftConfig)
            ),
            providerControls(settings, cwd),
            request(
                "provider_diagnostic_request",
                "provider_diagnostic_response",
                mapOf("provider" to settings.provider)
            )
        )
    }

    fun diagnostics(): List<PaseoRequestSpec> = listOf(
        request("daemon.get_status.request", "daemon.get_status.response"),
        request("diagnostics.request", "diagnostics.response"),
        profileList()
    )

    fun legacySupport(type: String): PaseoLegacySupport = when (type) {
        "agent.create.request", "create_agent_request" -> PaseoLegacySupport.LEGACY_COMPATIBLE
        "hosts.list.request", "hosts.add.request", "hosts.update.request", "hosts.remove.request",
        "workspace.create.request", "workspace.title.set.request", "agent.config.apply.request",
        "agent.detach.request", "provider.controls.list.request", "daemon.get_status.request" ->
            PaseoLegacySupport.UNSUPPORTED
        else -> PaseoLegacySupport.OFFICIAL
    }

    fun unsupportedLegacyReason(type: String): String? = when (type) {
        "hosts.list.request", "hosts.add.request", "hosts.update.request", "hosts.remove.request" ->
            "旧版 Paseo Daemon 不支持官方 Host 目录操作"
        "workspace.create.request", "workspace.title.set.request" ->
            "旧版 Paseo Daemon 不支持官方 workspace 创建或标题操作"
        "agent.config.apply.request" -> "旧版 Paseo Daemon 不支持原子 Agent 设置更新"
        "agent.detach.request" -> "旧版 Paseo Daemon 不支持 Agent detach"
        "provider.controls.list.request" -> "旧版 Paseo Daemon 不支持 Provider controls"
        "daemon.get_status.request" -> "旧版 Paseo Daemon 不支持状态 RPC"
        else -> null
    }

    private fun request(type: String, response: String, fields: Map<String, Any?> = emptyMap()) =
        PaseoRequestSpec(type, response, fields)

    private fun optionalMap(vararg entries: Pair<String, Any?>): Map<String, Any?> =
        entries.filter { (_, value) -> value != null }.toMap()
}


fun paseoFileFrame(opcode: Int, id: String, payload: ByteArray = byteArrayOf(), length: Int = payload.size): ByteArray {
    val request = id.encodeToByteArray()
    require(request.size in 1..255 && length in 0..payload.size)
    require(opcode in 0x10..0x12 && (opcode != 0x10 || length <= 65535))
    require(opcode != 0x12 || length == 0)
    val header = if (opcode == 0x10) 4 else 2
    val frame = ByteArray(header + request.size + length)
    frame[0] = opcode.toByte()
    frame[1] = request.size.toByte()
    request.copyInto(frame, 2)
    if (opcode == 0x10) {
        frame[2 + request.size] = (length ushr 8).toByte()
        frame[3 + request.size] = length.toByte()
    }
    payload.copyInto(frame, header + request.size, endIndex = length)
    return frame
}
