package ai.antigem.data.agent.acp

import ai.antigem.core.resources.R
import ai.antigem.data.agent.acp.AcpChatBackend.Companion.str
import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.local.LinuxEnvironmentManager
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.domain.model.AiModel
import ai.antigem.protocol.acp.AcpClient
import ai.antigem.protocol.acp.AcpConnection
import ai.antigem.protocol.acp.AcpInitialConfigValue
import android.system.Os
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

enum class AcpDraftModelsPhase { LOADING, READY, UNSUPPORTED, FAILED }

data class AcpDraftModelsUi internal constructor(
    val conversationId: String,
    val phase: AcpDraftModelsPhase,
    val models: List<AiModel> = emptyList(),
    val modelId: String = "",
    val pending: Boolean = false,
)

internal data class AcpDraftModelOrigin(
    val conversationId: String,
    val provider: AcpProvider,
    val profile: String,
    val runtimeId: String,
    val executorGeneration: Long?,
    val rootfsIdentity: String?,
    val workspace: String,
    val directory: String,
)

internal data class AcpDraftModelRequest(
    val origin: AcpDraftModelOrigin,
    val account: String?,
    val configuration: AcpInitialConfigValue,
) {
    fun matches(scope: AcpDraftModelOrigin?, liveAccount: String?) =
        origin == scope && account == liveAccount

    fun confirmedBy(response: JsonObject): Boolean {
        val option = (response["configOptions"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
            .singleOrNull { it["id"] == JsonPrimitive(configuration.configId) } ?: return false
        return option["type"] in listOf(null, JsonPrimitive("select")) && option["currentValue"] == configuration.value
    }
}

/** The protocol preview is short-lived, and its selection is not a live session setting. */
class AcpDraftModels internal constructor(private val backend: AcpChatBackend) {
    private data class Preview(val origin: AcpDraftModelOrigin, val guestDirectory: String, val account: String?,
        val optionId: String, val choices: Set<String>)

    private val mutableUi = MutableStateFlow<AcpDraftModelsUi?>(null)
    val ui = mutableUi.asStateFlow()
    private var job: Job? = null
    private var visibleOrigin: AcpDraftModelOrigin? = null
    private var preview: Preview? = null
    private data class Selection(val request: AcpDraftModelRequest, val guestDirectory: String, val display: AcpDraftModelsUi)

    // Retain a deliberate choice for its own draft when another chat is opened.
    private val selections = MutableStateFlow<Map<String, Selection>>(emptyMap())

    private fun origin(id: String): AcpDraftModelOrigin? {
        return with(backend) {
            val record = stateOrNull(id)?.transcript ?: return null
            val chat = record.conversation
            if (chat.sessionId.isNotBlank() || chat.readOnly || chat.isCloud || chat.paseo ||
                record.provider.usesManagedAgyAccount) return null
            val runtime = RuntimeEnvironments.current(app)
            if (record.runtimeId != runtime.id || executionUnavailable(runtime, record) != null ||
                providerStopped(record.provider.id, runtime.id)) return null
            val distro = RuntimeEnvironments.independentDistro(runtime)
            val rootfs = if (distro != null) {
                val home = LinuxEnvironmentManager.installedHomeDirectory(app, distro) ?: return null
                try { Os.stat(home.path).let { "${it.st_dev}:${it.st_ino}" } }
                catch (_: android.system.ErrnoException) { return null }
            } else null
            AcpDraftModelOrigin(id, record.provider, AgentPersistentStorage.activeProfile(app), runtime.id,
                LinuxEnvironmentManager.executorChanges.value.takeIf { distro != null }, rootfs,
                chat.workspaceUri, selectedDirectory(chat))
        }
    }

    fun canLoad(id: String): Boolean = with(backend) {
        stateOrNull(id)?.let {
            !it.connecting && !it.busy && !hasLocalTeamOwner(id) && origin(id) != null
        } == true
    }

    fun current(id: String, latest: AcpDraftModelsUi? = mutableUi.value): AcpDraftModelsUi? {
        val owner = origin(id) ?: return null
        return latest?.takeIf { it.conversationId == id && visibleOrigin == owner }
            ?: selections.value[id]?.takeIf { it.request.origin == owner }?.display
    }

    fun load(id: String) {
        with(backend) {
            if (mutableUi.value?.let { it.conversationId == id && it.phase == AcpDraftModelsPhase.LOADING } == true ||
                !canLoad(id)) return
            val original = origin(id) ?: return
            val runtime = runtimeForSession(id) ?: return
            clearPreview()
            visibleOrigin = original
            mutableUi.value = AcpDraftModelsUi(id, AcpDraftModelsPhase.LOADING)
            job = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    val directory = resolveDirectory(original.directory, runtime)
                    // Only the explicit model chooser runs this read. It negotiates an independent
                    // transport, refuses unsolicited permissions, and never creates a native session.
                    val transport = withContext(NonCancellable + Dispatchers.IO) {
                        launch(runtime, original.provider, original.directory, applyPermissionMode = false)
                    }
                    AcpConnection(transport, onNotification = {}, onPermission = { permissionResult(null) },
                        onDiagnostic = {}).use { connection ->
                        currentCoroutineContext().ensureActive()
                        if (origin(id) != original || !canLoad(id)) return@launch
                        val client = AcpClient.initialize(connection)
                        if (!client.canGetSessionOptions) {
                            if (origin(id) == original && canLoad(id)) {
                                mutableUi.value = AcpDraftModelsUi(id, AcpDraftModelsPhase.UNSUPPORTED)
                            }
                            return@launch
                        }
                        val authentication = client.authenticationStatus()
                        check(authentication?.str("state") != "unauthenticated")
                        val account = authentication?.let { accountIdentity(it) }
                        val response = client.sessionOptions(directory)
                        if (origin(id) != original || !canLoad(id)) return@launch
                        val mapped = project(id, response) ?: return@launch
                        val models = mapped.controls.models.distinctBy { it.id }
                        val optionId = mapped.modelOption
                        if (optionId == null || models.isEmpty()) {
                            mutableUi.value = AcpDraftModelsUi(id, AcpDraftModelsPhase.UNSUPPORTED)
                            return@launch
                        }
                        preview = Preview(original, directory, account, optionId, models.map { it.id }.toSet())
                        val selected = selections.value[id]?.takeIf { selection ->
                            val requested = selection.request
                            requested.matches(original, account) && selection.guestDirectory == directory &&
                                requested.configuration.configId == optionId &&
                                models.any { it.id == requested.configuration.value.content }
                        }
                        mutableUi.value = AcpDraftModelsUi(id, AcpDraftModelsPhase.READY, models,
                            selected?.request?.configuration?.value?.content ?: mapped.controls.modelId, pending = selected != null)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    if (origin(id) == original && canLoad(id)) mutableUi.value = AcpDraftModelsUi(id, AcpDraftModelsPhase.FAILED)
                } finally {
                    if (job === currentCoroutineContext()[Job]) {
                        job = null
                        if (mutableUi.value?.phase == AcpDraftModelsPhase.LOADING) mutableUi.value = null
                    }
                }
            }
            job?.start()
        }
    }

    fun select(id: String, model: String): Boolean {
        val visible = current(id)?.takeIf { it.phase == AcpDraftModelsPhase.READY } ?: return false
        val existing = selections.value[id]
        val result = preview?.takeIf { it.origin.conversationId == id } ?: existing?.let {
            Preview(it.request.origin, it.guestDirectory, it.request.account, it.request.configuration.configId,
                visible.models.map { option -> option.id }.toSet())
        } ?: return false
        if (!canLoad(id) || origin(id) != result.origin || model !in result.choices) return false
        val selected = visible.copy(modelId = model, pending = true)
        val request = AcpDraftModelRequest(result.origin, result.account, AcpInitialConfigValue(result.optionId, JsonPrimitive(model)))
        selections.value += id to Selection(request, result.guestDirectory, selected)
        if (mutableUi.value?.conversationId == id) mutableUi.value = selected
        return true
    }

    private fun currentAccount(id: String) =
        backend.stateOrNull(id)?.transcript?.authentication?.let { backend.accountIdentity(it) }

    internal suspend fun forNewSession(id: String, client: AcpClient, directory: String): AcpDraftModelRequest? {
        val selected = selections.value[id] ?: return null
        val requested = selected.request
        fun validate(allowed: Boolean) {
            if (!allowed) {
                discard(id)
                error(backend.app.getString(R.string.acp_start_model_stale))
            }
        }
        validate(requested.matches(origin(id), currentAccount(id)) &&
            selected.guestDirectory == directory && client.canGetSessionOptions)
        val actual = project(id, client.sessionOptions(directory))
        validate(selections.value[id] === selected && requested.matches(origin(id), currentAccount(id)) &&
            actual != null && actual.modelOption == requested.configuration.configId &&
            actual.controls.models.any { it.id == requested.configuration.value.content })
        return requested
    }

    /** Called immediately before the transport write; only immutable snapshots and read-only bindings. */
    internal fun requireCurrent(request: AcpDraftModelRequest) {
        val id = request.origin.conversationId
        check(selections.value[id]?.request === request && request.matches(origin(id), currentAccount(id))) {
            backend.app.getString(R.string.acp_start_model_stale)
        }
    }

    internal fun discard(id: String) {
        selections.value -= id
        if (mutableUi.value?.conversationId == id) clearPreview()
    }

    private fun clearPreview() {
        job?.cancel()
        job = null
        preview = null
        visibleOrigin = null
        mutableUi.value = null
    }

    private fun project(id: String, snapshot: JsonObject): AcpChatControlMapping? =
        backend.stateOrNull(id)?.let { it.copy(transcript = it.transcript.copy(setup = snapshot)).mapControls(false) }
}
