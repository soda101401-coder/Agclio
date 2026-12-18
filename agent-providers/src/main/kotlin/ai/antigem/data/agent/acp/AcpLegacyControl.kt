package ai.antigem.data.agent.acp

import ai.antigem.data.local.LocalCliSandboxAgent
import ai.antigem.data.local.LocalCliSandboxPrefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal fun AcpChatBackend.setLegacyOptionImpl(id: String, model: Boolean, value: String) = runControl(id) { executor, client ->
    val current = state(id)
    val record = current.transcript
    val live = current.mapControls(false, allowAgySandboxMode = LocalCliSandboxPrefs.isEnabled(app, LocalCliSandboxAgent.AGY))
    val offered = if (model) live.modelOption == null && live.controls.models.any { it.id == value }
        else live.controls.options.any { it.id == LEGACY_MODE && it.choices.any { choice -> choice.id == value } }
    if (!offered) {
        controlNotice("原生配置已变化，请重新选择。")
        return@runControl
    }
    check(model || record.provider.id != "agy" || value != "auto" || LocalCliSandboxPrefs.isEnabled(app, LocalCliSandboxAgent.AGY)) {
        "AGY 自动模式需要终端沙箱，请在 AGY 权限设置中开启终端沙箱后再切换。"
    }
    val sessionId = record.conversation.sessionId
    if (!model) {
        val connectionRevision = executor.connectionRevision
        val authRevision = executor.authRevision
        fun ownsMode() = executors[id] === executor && executor.client === client && client.isOpen &&
            executor.connectionRevision == connectionRevision && executor.authRevision == authRevision &&
            stateOrNull(id)?.transcript?.let {
                it.conversation.sessionId == sessionId && it.accountIdentity == record.accountIdentity &&
                    it.runtimeId == record.runtimeId && it.conversation.workspaceUri == record.conversation.workspaceUri &&
                    it.setup?.modeOption() == null
            } == true && executionUnavailable(id) == null

        var nativeAtWrite = 0L
        client.setMode(sessionId, value, beforeWrite = {
            if (!ownsMode()) throw CancellationException("ACP mode owner changed before dispatch")
            nativeAtWrite = executor.legacyModeOrder.beforeWrite()
        }, onResponse = {
            withContext(Dispatchers.Main.immediate) {
                if (ownsMode() && executor.legacyModeOrder.canApplyAck(nativeAtWrite)) {
                    change(id, persist = true) { state ->
                        val setup = state.transcript.setup?.withLegacyCurrentMode(value) ?: return@change state
                        state.copy(transcript = state.transcript.copy(setup = setup, selectedMode = setup.nativeMode()))
                    }
                }
            }
        })
        return@runControl
    }
    client.setModel(sessionId, value)
    if (executors[id] !== executor || executor.client !== client) return@runControl
    change(id, persist = true) { state ->
        val transcript = state.transcript
        if (transcript.conversation.sessionId != sessionId) return@change state
        val setup = transcript.setup ?: return@change state
        val options = setup.obj("models") ?: return@change state
        val next = JsonObject(setup + ("models" to JsonObject(options + ("currentModelId" to JsonPrimitive(value)))))
        state.copy(transcript = transcript.copy(setup = next))
    }
}

internal fun JsonObject.withLegacyCurrentMode(value: String): JsonObject? {
    val modes = obj("modes") ?: return null
    return JsonObject(this + ("modes" to JsonObject(modes + ("currentModeId" to JsonPrimitive(value)))))
}
