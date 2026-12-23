package ai.antigem.data.agent.dsh

import ai.antigem.core.resources.R
import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.protocol.dsh.DshExtensionsProtocol
import ai.antigem.protocol.dsh.DshScheduleDelivery
import ai.antigem.protocol.dsh.DshScheduleEntry
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal typealias DshScheduleCall = suspend (String, JsonObject) -> JsonElement

private suspend fun <T> DshBackendService.withScheduleCall(
    write: Boolean = false,
    targetSession: String? = null,
    block: suspend (DshScheduleCall) -> T,
): Result<T> = nativeScheduleOwner?.takeIf {
    preferences.remoteBaseUrl.value.isBlank() || it.remoteRoute?.configured() == true
}?.withScheduleOwner(targetSession, block) ?: withRpc(replaySafe = !write) { client ->
    // No Rust-owned match only for the explicitly separate DSH transport.
    val origin = currentCacheOrigin()
    val authority = preferences.remoteHostHeader.value
    val storage = AgentPersistentStorage.activeProfile(context)
    block { action, params ->
        fun current() = rpc === client && currentCacheOrigin() == origin &&
            preferences.remoteHostHeader.value == authority && AgentPersistentStorage.activeProfile(context) == storage
        check(current()) { "DSH schedule connection changed" }
        val (path, args) = legacyScheduleWire(action, params)
        client.call(path, args, replaySafe = !write)
            .also { check(current()) { "DSH schedule connection changed" } }
    }
}

internal fun legacyScheduleWire(action: String, params: JsonObject): Pair<String, JsonObject> = when (action) {
    "schedules_list" -> "schedule/catalog" to params
    "schedules_delete_inactive" -> "schedule/deleteInactive" to params
    else -> {
        val method = when (action) {
            "schedule_create" -> "create"
            "schedule_set_active", "schedule_delete" -> "edit"
            "schedule_run" -> "run"
            "schedule_history" -> "history"
            else -> error("Unknown DSH schedule request")
        }
        "schedule/$method" to buildJsonObject {
            put("request", if (method != "edit") params else buildJsonObject {
                params["id"]?.let { put("id", it) }
                put("action", if (action == "schedule_set_active") "update" else "delete")
                if (action == "schedule_set_active") put("patch", buildJsonObject {
                    params["active"]?.let { put("active", it) }
                })
                params["expectedUpdatedAt"]?.let { put("expectedUpdatedAt", it) }
            })
        }
    }
}

private suspend fun DshBackendService.loadSchedules(call: DshScheduleCall): List<DshScheduleEntry> =
    DshExtensionsProtocol.decodeScheduleCatalog(call("schedules_list", buildJsonObject {}))
        .also { _schedules.value = it }

private suspend fun DshBackendService.afterScheduleWrite(call: DshScheduleCall) {
    runCatching { loadSchedules(call) }.onFailure { if (it is CancellationException) throw it }
}

internal suspend fun DshBackendService.refreshSchedulesImpl(): Result<List<DshScheduleEntry>> =
    withScheduleCall { call -> loadSchedules(call) }

internal suspend fun DshBackendService.createScheduleImpl(
    title: String, prompt: String, timing: JsonObject, targetSessionId: String? = null,
): Result<DshScheduleEntry?> = withScheduleCall(write = true, targetSession = targetSessionId) { call ->
    val result = call("schedule_create", buildJsonObject {
        put("title", title); put("prompt", prompt); put("timing", timing)
        put("target", buildJsonObject {
            put("kind", if (targetSessionId.isNullOrBlank()) "new" else "session")
            if (!targetSessionId.isNullOrBlank()) put("sessionId", targetSessionId)
        })
    })
    afterScheduleWrite(call)
    DshExtensionsProtocol.decodeScheduleEntry(result)
}

internal suspend fun DshBackendService.setScheduleActiveImpl(
    id: String, active: Boolean, expectedUpdatedAt: String? = null,
): Result<DshScheduleEntry?> = withScheduleCall(write = true) { call ->
    val result = call("schedule_set_active", buildJsonObject {
        put("id", id); put("active", active)
        expectedUpdatedAt?.let { put("expectedUpdatedAt", it) }
    })
    afterScheduleWrite(call)
    DshExtensionsProtocol.decodeScheduleEntry(result)
}

internal suspend fun DshBackendService.deleteScheduleImpl(id: String, expectedUpdatedAt: String? = null): Result<Unit> =
    withScheduleCall(write = true) { call ->
        call("schedule_delete", buildJsonObject {
            put("id", id)
            expectedUpdatedAt?.let { put("expectedUpdatedAt", it) }
        })
        afterScheduleWrite(call)
    }

internal suspend fun DshBackendService.runScheduleNowImpl(id: String): Result<Unit> =
    withScheduleCall(write = true) { call ->
        val receipt = call("schedule_run", buildJsonObject { put("id", id) }) as? JsonObject
        check(receipt != null && receipt.str("id") == id && "code" !in receipt) {
            context.getString(R.string.agclio_dsh_schedule_trigger_failed)
        }
        afterScheduleWrite(call)
    }

internal suspend fun DshBackendService.deleteInactiveSchedulesImpl(): Result<Int> =
    withScheduleCall(write = true) { call ->
        val count = DshExtensionsProtocol.decodeScheduleCleanupCount(call("schedules_delete_inactive", buildJsonObject {}))
            ?: error("DSH did not confirm how many schedules were deleted")
        afterScheduleWrite(call)
        count
    }

internal suspend fun DshBackendService.scheduleHistoryImpl(id: String, limit: Int = 15): Result<List<DshScheduleDelivery>> =
    withScheduleCall { call ->
        DshExtensionsProtocol.decodeScheduleHistory(call("schedule_history", buildJsonObject {
            put("id", id); put("limit", limit)
        }))
    }
