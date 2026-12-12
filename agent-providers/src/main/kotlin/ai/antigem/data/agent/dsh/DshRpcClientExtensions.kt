package ai.antigem.data.agent.dsh

import ai.antigem.protocol.dsh.DshActionCardResult
import ai.antigem.protocol.dsh.DshAgentPreset
import ai.antigem.protocol.dsh.DshBackgroundJob
import ai.antigem.protocol.dsh.DshConnectorAccount
import ai.antigem.protocol.dsh.DshExtensionsProtocol
import ai.antigem.protocol.dsh.DshGoalState
import ai.antigem.protocol.dsh.DshJobOutputFrame
import ai.antigem.protocol.dsh.DshMarketIndexSummary
import ai.antigem.protocol.dsh.DshMarketPlugin
import ai.antigem.protocol.dsh.DshMcpProbeResult
import ai.antigem.protocol.dsh.DshMcpServerView
import ai.antigem.protocol.dsh.DshPermissionPreset
import ai.antigem.protocol.dsh.DshPluginBundle
import ai.antigem.protocol.dsh.DshPluginEntry
import ai.antigem.protocol.dsh.DshPluginOperationResult
import ai.antigem.protocol.dsh.DshPluginRegistries
import ai.antigem.protocol.dsh.DshRemoteException
import ai.antigem.protocol.dsh.DshScheduleDelivery
import ai.antigem.protocol.dsh.DshScheduleEntry
import ai.antigem.protocol.dsh.DshSessionRefCandidate
import ai.antigem.protocol.dsh.DshSettingsNamespace
import ai.antigem.protocol.dsh.DshSettingsOp
import ai.antigem.protocol.dsh.DshSkillInfo
import ai.antigem.protocol.dsh.DshSlashCommand
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull

// Extension DSH RPC implementations: plugins & market, MCP & settings, goals & agent teams,
// background jobs, connector accounts, session refs, skills/commands/presets, action cards, and schedules.

// ── Plugins & Plugin Market (`pluginManager/*`, `pluginMarket/*`) ───────────

internal suspend fun DshRpcClient.listPluginBundlesImpl(): List<DshPluginBundle> =
    DshExtensionsProtocol.decodePluginBundles(call("pluginManager/listBundles"))

internal suspend fun DshRpcClient.listPluginEntriesImpl(): List<DshPluginEntry> =
    DshExtensionsProtocol.decodePluginEntries(call("pluginManager/listPlugins"))

internal suspend fun DshRpcClient.setPluginBundleEnabledImpl(
    name: String,
    enabled: Boolean
): DshPluginOperationResult =
    DshExtensionsProtocol.decodePluginOperationResult(
        call(
            "pluginManager/setBundleEnabled",
            buildJsonObject {
                put("name", JsonPrimitive(name))
                put("enabled", JsonPrimitive(enabled))
            }
        )
    )

internal suspend fun DshRpcClient.setPluginEntryEnabledImpl(
    entryId: String,
    enabled: Boolean
): DshPluginOperationResult =
    DshExtensionsProtocol.decodePluginOperationResult(
        call(
            "pluginManager/setPluginEnabled",
            buildJsonObject {
                put("id", JsonPrimitive(entryId))
                put("enabled", JsonPrimitive(enabled))
            }
        )
    )

internal suspend fun DshRpcClient.installPluginBundleImpl(
    spec: String,
    enabled: Boolean,
    registry: String?,
    requestId: String
): DshPluginOperationResult {
    val options = buildJsonObject {
        put("enabled", JsonPrimitive(enabled))
        put("requestId", JsonPrimitive(requestId))
        registry?.takeIf { it.isNotBlank() }?.let { put("registry", JsonPrimitive(it)) }
    }
    return DshExtensionsProtocol.decodePluginOperationResult(
        call(
            "pluginManager/installBundle",
            buildJsonObject {
                put("spec", JsonPrimitive(spec.trim()))
                put("options", options)
            }
        )
    )
}

internal suspend fun DshRpcClient.cancelPluginInstallImpl(requestId: String) {
    call("pluginManager/cancelInstall", buildJsonObject { put("requestId", JsonPrimitive(requestId)) })
}

internal suspend fun DshRpcClient.removePluginBundleImpl(name: String): DshPluginOperationResult =
    DshExtensionsProtocol.decodePluginOperationResult(
        call("pluginManager/removeBundle", buildJsonObject { put("name", JsonPrimitive(name)) })
    )

internal suspend fun DshRpcClient.updatePluginBundleImpl(
    name: String,
    version: String
): DshPluginOperationResult =
    DshExtensionsProtocol.decodePluginOperationResult(
        call(
            "pluginManager/updateBundle",
            buildJsonObject {
                put("name", JsonPrimitive(name))
                put("version", JsonPrimitive(version))
            }
        )
    )

internal suspend fun DshRpcClient.pluginRegistriesImpl(): DshPluginRegistries =
    DshExtensionsProtocol.decodePluginRegistries(call("pluginManager/registries"))

internal suspend fun DshRpcClient.listMarketIndexesImpl(): List<DshMarketIndexSummary> =
    DshExtensionsProtocol.decodeMarketIndexes(call("pluginMarket/listIndexes"))

internal suspend fun DshRpcClient.searchMarketImpl(
    url: String,
    text: String,
    offset: Int,
    limit: Int
): List<DshMarketPlugin> = DshExtensionsProtocol.decodeMarketSearchResults(
    call(
        "pluginMarket/search",
        buildJsonObject {
            put("url", JsonPrimitive(url))
            put("query", buildJsonObject {
                if (text.isNotBlank()) put("text", JsonPrimitive(text.trim()))
                put("offset", JsonPrimitive(offset))
                put("limit", JsonPrimitive(limit))
            })
        }
    )
)

// ── MCP Manager & Settings (`mcpManager/*`, `settings/*`) ───────────────────

internal fun DshRpcClient.watchMcpServersImpl(): Flow<List<DshMcpServerView>> =
    watchStream("mcpManager/watch", initialBackoffMs = 1_000L) { DshExtensionsProtocol.decodeMcpServerViews(it) }

internal suspend fun DshRpcClient.probeMcpServerImpl(name: String): DshMcpProbeResult =
    DshExtensionsProtocol.decodeMcpProbeResult(
        call("mcpManager/probe", buildJsonObject { put("name", JsonPrimitive(name)) })
    )

internal suspend fun DshRpcClient.restartMcpServerImpl(name: String) {
    call("mcpManager/restart", buildJsonObject { put("name", JsonPrimitive(name)) })
}

internal suspend fun DshRpcClient.describeSettingsImpl(): List<DshSettingsNamespace> =
    DshExtensionsProtocol.decodeSettingsNamespaces(call("settings/describe"))

internal suspend fun DshRpcClient.mutateSettingsImpl(
    ns: String,
    ops: List<DshSettingsOp>,
    expectedRevision: Int?
): JsonElement = call(
    "settings/mutate",
    buildJsonObject {
        put("ns", JsonPrimitive(ns))
        put("ops", buildJsonArray { ops.forEach { add(it.toJson()) } })
        expectedRevision?.let { put("expectedRevision", JsonPrimitive(it)) }
    }
)

// ── Goals, Agent Teams, Background Jobs, Connector Accounts & @session ──────

internal suspend fun DshRpcClient.goalGetImpl(sessionId: String): DshGoalState? =
    DshExtensionsProtocol.decodeGoalState(
        call("goals/get", buildJsonObject { put("sessionId", JsonPrimitive(sessionId)) })
    )

internal suspend fun DshRpcClient.goalEditImpl(
    sessionId: String,
    id: String,
    revision: Int,
    objective: String
): DshGoalState? =
    DshExtensionsProtocol.decodeGoalState(
        call(
            "goals/edit",
            buildJsonObject {
                // Goal mutations are agent-scoped on the wire: the gateway descriptor
                // expects `agentId` (the live agent, i.e. this session id) and rejects `sessionId`.
                put("agentId", JsonPrimitive(sessionId))
                put("ref", buildJsonObject {
                    put("id", JsonPrimitive(id))
                    put("revision", JsonPrimitive(revision))
                })
                put("request", buildJsonObject {
                    put("objective", JsonPrimitive(objective))
                })
            }
        )
    )

internal suspend fun DshRpcClient.goalPauseImpl(sessionId: String, id: String, revision: Int): DshGoalState? =
    goalSimpleTransition("goals/pause", sessionId, id, revision)

internal suspend fun DshRpcClient.goalResumeImpl(sessionId: String, id: String, revision: Int): DshGoalState? =
    goalSimpleTransition("goals/resume", sessionId, id, revision)

internal suspend fun DshRpcClient.goalClearImpl(sessionId: String, id: String, revision: Int) {
    goalSimpleTransition("goals/clear", sessionId, id, revision)
}

private suspend fun DshRpcClient.goalSimpleTransition(
    method: String,
    sessionId: String,
    id: String,
    revision: Int
): DshGoalState? = DshExtensionsProtocol.decodeGoalState(
    call(
        method,
        buildJsonObject {
            // pause / resume / clear are agent-scoped: the descriptor requires `agentId`,
            // and an extra `sessionId` fails strict argument validation.
            put("agentId", JsonPrimitive(sessionId))
            put("ref", buildJsonObject {
                put("id", JsonPrimitive(id))
                put("revision", JsonPrimitive(revision))
            })
        }
    )
)

internal suspend fun DshRpcClient.setAgentTeamEnabledImpl(sessionId: String, enabled: Boolean) {
    call(
        "agentTeams/setEnabled",
        buildJsonObject {
            put("sessionId", JsonPrimitive(sessionId))
            put("enabled", JsonPrimitive(enabled))
        }
    )
}

internal fun DshRpcClient.watchJobsImpl(sessionId: String): Flow<List<DshBackgroundJob>> =
    watchStream(
        endpoint = "job/list",
        args = requestArgs { put("sessionId", JsonPrimitive(sessionId)) },
        initialBackoffMs = 1_000L
    ) { DshExtensionsProtocol.decodeJobListFrame(it) }

internal fun DshRpcClient.followJobOutputImpl(
    sessionId: String?,
    jobId: String,
    from: Long?
): Flow<DshJobOutputFrame> = flow {
    val handle = mux.openStream(
        "job/follow",
        requestArgs {
            sessionId?.takeIf { it.isNotBlank() }?.let { put("sessionId", JsonPrimitive(it)) }
            put("jobId", JsonPrimitive(jobId))
            from?.let { put("from", JsonPrimitive(it)) }
        }
    )
    handle.asFlow().collect { item ->
        DshExtensionsProtocol.decodeJobOutputFrame(item)?.let { emit(it) }
    }
}

internal suspend fun DshRpcClient.killJobImpl(sessionId: String, jobId: String): String {
    val res = call(
        "job/kill",
        requestArgs {
            put("sessionId", JsonPrimitive(sessionId))
            put("jobId", JsonPrimitive(jobId))
        }
    ) as? JsonObject
    return res?.str("outcome") ?: "requested"
}

internal fun DshRpcClient.watchConnectorAccountsImpl(): Flow<List<DshConnectorAccount>> =
    watchStream("connectorAccounts/watch", initialBackoffMs = 1_000L) {
        DshExtensionsProtocol.decodeConnectorAccounts(it)
    }

internal suspend fun DshRpcClient.startConnectorOperationImpl(key: String, operation: String): String {
    val res = call(
        "connectorAccounts/start",
        buildJsonObject {
            put("key", JsonPrimitive(key))
            put("operation", JsonPrimitive(operation))
        }
    )
    return (res as? JsonPrimitive)?.contentOrNull
        ?: (res as? JsonObject)?.str("id")
        ?: ""
}

internal suspend fun DshRpcClient.cancelConnectorOperationImpl(key: String, id: String) {
    call(
        "connectorAccounts/cancel",
        buildJsonObject {
            put("key", JsonPrimitive(key))
            put("id", JsonPrimitive(id))
        }
    )
}

internal suspend fun DshRpcClient.sessionRefCandidatesImpl(
    sessionId: String,
    query: String
): List<DshSessionRefCandidate> =
    DshExtensionsProtocol.decodeSessionRefCandidates(
        call(
            "sessionReferenceResolver/candidates",
            buildJsonObject {
                put("sessionId", JsonPrimitive(sessionId))
                put("query", JsonPrimitive(query))
            }
        )
    )

// ── Skills, Slash Commands, Presets & Action Cards ──────────────────────────

internal suspend fun DshRpcClient.listSkillsImpl(sessionId: String): List<DshSkillInfo> =
    DshExtensionsProtocol.decodeSkills(
        call("skills/list", requestArgs { put("sessionId", JsonPrimitive(sessionId)) })
    )

internal suspend fun DshRpcClient.listCommandsImpl(sessionId: String?): List<DshSlashCommand> =
    DshExtensionsProtocol.decodeCommands(
        call(
            "commands/list",
            buildJsonObject {
                sessionId?.takeIf { it.isNotBlank() }?.let { put("agentId", JsonPrimitive(it)) }
            }
        )
    )

internal suspend fun DshRpcClient.executeCommandImpl(sessionId: String, commandLine: String): JsonElement {
    return try {
        call(
            "commands/execute",
            buildJsonObject {
                put("agentId", JsonPrimitive(sessionId))
                put("line", JsonPrimitive(commandLine))
                put("submittedAttachments", JsonArray(emptyList()))
            }
        )
    } catch (e: DshRemoteException) {
        val msg = e.remoteMessage.lowercase()
        if ((e.code == "gateway/arguments-invalid" || e.code == "gateway/input-invalid") &&
            msg.contains("submittedattachments")
        ) {
            call(
                "commands/execute",
                buildJsonObject {
                    put("agentId", JsonPrimitive(sessionId))
                    put("line", JsonPrimitive(commandLine))
                    if (msg.contains("images")) {
                        put("images", JsonArray(emptyList()))
                    }
                }
            )
        } else {
            throw e
        }
    }
}

internal suspend fun DshRpcClient.listPermissionPresetsWithDefaultImpl(): Pair<List<DshPermissionPreset>, String?> {
    val raw = call("permissionPresets/catalog")
    return DshExtensionsProtocol.decodePermissionPresets(raw) to
        DshExtensionsProtocol.decodeDefaultPermissionPreset(raw)
}

internal suspend fun DshRpcClient.listPermissionPresetsImpl(): List<DshPermissionPreset> =
    listPermissionPresetsWithDefault().first

internal suspend fun DshRpcClient.listAgentPresetsImpl(): List<DshAgentPreset> =
    DshExtensionsProtocol.decodeAgentPresets(call("agentPresets/list"))

internal suspend fun DshRpcClient.selectAgentPresetImpl(presetId: String) {
    call("agentPresets/select", buildJsonObject { put("agentPreset", JsonPrimitive(presetId)) })
}

internal suspend fun DshRpcClient.actOnActionCardImpl(
    sessionId: String,
    cardId: String,
    verb: String,
    payload: JsonObject?
): DshActionCardResult {
    val res = call(
        "actionCards/act",
        buildJsonObject {
            put("agentId", JsonPrimitive(sessionId))
            put("cardId", JsonPrimitive(cardId))
            put("verb", JsonPrimitive(verb))
            payload?.let { put("payload", it) }
        }
    ) as? JsonObject
    val decision = res?.get("decision") as? JsonObject
    return DshActionCardResult(
        status = res?.str("status") ?: "settled",
        reason = res?.str("reason"),
        phase = decision?.str("phase")
    )
}

// ── Schedules (`schedule/*`) ────────────────────────────────────────────────

internal suspend fun DshRpcClient.listSchedulesImpl(): List<DshScheduleEntry> =
    DshExtensionsProtocol.decodeScheduleCatalog(call("schedule/catalog"))

internal suspend fun DshRpcClient.createScheduleImpl(
    title: String,
    prompt: String,
    timing: JsonObject,
    targetSessionId: String?
): DshScheduleEntry? {
    val res = call(
        "schedule/create",
        requestArgs {
            put("title", JsonPrimitive(title))
            put("prompt", JsonPrimitive(prompt))
            put("timing", timing)
            if (!targetSessionId.isNullOrBlank()) {
                put("target", buildJsonObject {
                    put("kind", JsonPrimitive("session"))
                    put("sessionId", JsonPrimitive(targetSessionId))
                })
            } else {
                put("target", buildJsonObject { put("kind", JsonPrimitive("new")) })
            }
        }
    )
    return DshExtensionsProtocol.decodeScheduleEntry(res)
}

internal suspend fun DshRpcClient.setScheduleActiveImpl(
    id: String,
    active: Boolean,
    expectedUpdatedAt: String?
): DshScheduleEntry? {
    val res = call(
        "schedule/edit",
        requestArgs {
            put("id", JsonPrimitive(id))
            put("action", JsonPrimitive("update"))
            put("patch", buildJsonObject { put("active", JsonPrimitive(active)) })
            expectedUpdatedAt?.let { put("expectedUpdatedAt", JsonPrimitive(it)) }
        }
    )
    return DshExtensionsProtocol.decodeScheduleEntry(res)
}

internal suspend fun DshRpcClient.deleteScheduleImpl(id: String, expectedUpdatedAt: String?) {
    call(
        "schedule/edit",
        requestArgs {
            put("id", JsonPrimitive(id))
            put("action", JsonPrimitive("delete"))
            expectedUpdatedAt?.let { put("expectedUpdatedAt", JsonPrimitive(it)) }
        }
    )
}

internal suspend fun DshRpcClient.runScheduleNowImpl(id: String) {
    call("schedule/run", requestArgs { put("id", JsonPrimitive(id)) })
}

internal suspend fun DshRpcClient.deleteInactiveSchedulesImpl(): Int {
    return DshExtensionsProtocol.decodeScheduleCleanupCount(call("schedule/deleteInactive"))
        ?: error("DSH did not confirm how many schedules were deleted")
}

internal suspend fun DshRpcClient.scheduleHistoryImpl(id: String, limit: Int): List<DshScheduleDelivery> =
    DshExtensionsProtocol.decodeScheduleHistory(
        call("schedule/history", requestArgs {
            put("id", JsonPrimitive(id))
            put("limit", JsonPrimitive(limit))
        })
    )
