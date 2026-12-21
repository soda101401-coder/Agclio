package ai.antigem.data.agent.acp

import ai.antigem.data.agent.AgentControlBinding
import ai.antigem.data.agent.AgentControlCategory
import ai.antigem.data.agent.AgentControlRequest
import ai.antigem.data.agent.AgentControlScope
import ai.antigem.data.agent.AgentControlWriteState
import ai.antigem.data.local.LocalCliSandboxAgent
import ai.antigem.data.local.LocalCliSandboxPrefs
import ai.antigem.protocol.acp.AcpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private data class AcpControlOwner(
    val executor: AcpChatBackend.Executor,
    val client: AcpClient,
    val connectionRevision: Long,
    val authRevision: Long,
    val provider: String,
    val account: String?,
    val runtime: String?,
    val directory: String?,
    val workingDirectory: String?,
)


private fun AcpChatBackend.sandboxModeAvailable() =
    LocalCliSandboxPrefs.isEnabled(app, LocalCliSandboxAgent.AGY)

internal fun AcpChatBackend.acpControlBinding(id: String, kind: AgentControlScope): AgentControlBinding? {
    val state = stateOrNull(id)?.takeIf { it.connected && !it.connecting } ?: return null
    val record = state.transcript
    val conversation = record.conversation
    if (conversation.sessionId.isBlank() || conversation.readOnly || kind != AgentControlScope.SESSION) return null
    val executor = executors[id]?.takeUnless { it.restoring } ?: return null
    val client = executor.client?.takeIf { it.isOpen } ?: return null
    return AgentControlBinding(
        AcpControlOwner(executor, client, executor.connectionRevision, executor.authRevision,
            record.provider.id, record.accountIdentity, record.runtimeId, record.nativeSessionDirectory,
            conversation.workingDirectory),
        kind, id, conversation.sessionId, conversation.workspaceUri,
        state.mapControls(false, allowAgySandboxMode = sandboxModeAvailable()).controls.modelId,
    )
}

internal fun AcpChatBackend.selectModelImpl(id: String, model: String) {
    val binding = acpControlBinding(id, AgentControlScope.SESSION) ?: return
    val map = stateOrNull(id)?.mapControls(false, allowAgySandboxMode = sandboxModeAvailable()) ?: return
    if (map.controls.models.none { it.id == model }) return
    submitAcpControl(AgentControlRequest(binding, map.modelOption ?: LEGACY_MODEL_CONTROL, model, AgentControlCategory.MODEL))
}

internal fun AcpChatBackend.selectOptionImpl(id: String, option: String, choice: String) {
    val offered = controls(id)?.options?.firstOrNull { it.id == option } ?: return
    val binding = acpControlBinding(id, offered.scope) ?: return
    submitAcpControl(AgentControlRequest(binding, option, choice, offered.semantic))
}

internal fun AcpChatBackend.submitAcpControl(
    request: AgentControlRequest, onComplete: (AgentControlWriteState) -> Unit = {},
) {
    val binding = request.binding
    val id = binding.conversationId
    val owner = binding.owner as? AcpControlOwner
    val session = binding.sessionId
    if (id == null || owner == null || session == null) {
        onComplete(AgentControlWriteState.Rejected("会话已变化，请重新选择设置。"))
        return
    }
    scope.launch {
        var outcome: AgentControlWriteState = AgentControlWriteState.Rejected("会话已变化，请重新选择设置。")
        try {
            owner.executor.controlWrites.withLock {
                fun owns() = acpControlBinding(id, binding.scope) == binding && executionUnavailable(id) == null
                check(owns()) { "会话已变化，请重新选择设置。" }
                val record = state(id).transcript
                if (record.provider.usesManagedAgyAccount && agyAuthBusy(record.runtimeId)) {
                    error("AGY 正在登录或退出，请稍后重试。")
                }
                checkAccount(id)
                // No stale selection may reconnect and be applied to a different native session.
                check(owns()) { "会话已变化，请重新选择设置。" }

                fun choice() = state(id).mapControls(false, allowAgySandboxMode = sandboxModeAvailable())
                    .wireChoice(request.optionId, request.choiceId, request.category)
                val value = choice() ?: error("原生配置已变化，请重新选择。")
                fun checkWrite() {
                    check(owns() && choice() == value) { "原生配置已变化，请重新选择。" }
                }
                when (value.route) {
                    AcpConfigRoute.LEGACY_MODE -> {
                        var nativeAtWrite = 0L
                        owner.client.setMode(session, request.choiceId, beforeWrite = {
                            checkWrite()
                            nativeAtWrite = owner.executor.legacyModeOrder.beforeWrite()
                        }, onResponse = {
                            withContext(Dispatchers.Main.immediate) {
                                if (owns() && choice() == value && owner.executor.legacyModeOrder.canApplyAck(nativeAtWrite)) {
                                    change(id, persist = true) {
                                        val setup = it.transcript.setup?.withLegacyCurrentMode(request.choiceId) ?: return@change it
                                        it.copy(transcript = it.transcript.copy(setup = setup, selectedMode = setup.nativeMode()))
                                    }
                                    outcome = AgentControlWriteState.Accepted
                                } else if (owns()) outcome = AgentControlWriteState.AwaitingNative
                            }
                        })
                    }
                    AcpConfigRoute.LEGACY_MODEL -> owner.client.setModel(session, request.choiceId, beforeWrite = ::checkWrite, onResponse = {
                        withContext(Dispatchers.Main.immediate) {
                            if (owns() && choice() == value) change(id, persist = true) {
                                val setup = it.transcript.setup ?: return@change it
                                val models = setup.obj("models") ?: return@change it
                                val next = JsonObject(setup + ("models" to JsonObject(models +
                                    ("currentModelId" to JsonPrimitive(request.choiceId)))))
                                outcome = AgentControlWriteState.Accepted
                                it.copy(transcript = it.transcript.copy(setup = next))
                            }
                        }
                    })
                    AcpConfigRoute.NATIVE_OPTION -> owner.client.setConfigOption(session, request.optionId, value.value, beforeWrite = ::checkWrite, onResponse = { reply ->
                        // The native full snapshot is applied in wire order before subsequent push updates.
                        withContext(Dispatchers.Main.immediate) {
                            if (owns()) {
                                val setup = state(id).transcript.setup.updatedAcpConfigOptions(reply)
                                if (setup != null) {
                                    change(id, persist = true) {
                                        it.copy(transcript = it.transcript.copy(setup = setup, selectedMode = setup.nativeMode()))
                                    }
                                }
                                if (setup?.observedAcpConfigValue(request.optionId) == value.value) {
                                    outcome = AgentControlWriteState.Accepted
                                } else {
                                    outcome = AgentControlWriteState.AwaitingNative
                                    controlNotice("ACP 设置已提交，原生配置状态暂未确认。")
                                }
                            }
                        }
                    })
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            val reason = failure.message ?: "ACP 设置未获确认。"
            outcome = AgentControlWriteState.Rejected(reason)
            controlNotice(reason)
        } finally {
            onComplete(outcome)
        }
    }
}
