package ai.antigcn.rootchroot

import ai.agclio.rootterminal.FileRootTerminalState
import ai.agclio.rootterminal.RootTerminalLifecycle
import ai.agclio.rootterminal.RootTerminalLifecycle.*
import ai.antigem.data.local.LocalPtySession
import ai.antigem.theme.GeminiTheme
import ai.antigem.ui.components.LocalTerminalContent
import ai.antigem.ui.designsystem.DsButton
import android.app.Application
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.IBinder
import android.os.Process
import android.os.UserHandle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/** Manifest discovery marker. There is deliberately no Binder command API. */
class RootLifecycleService : Service() {
    override fun onBind(intent: Intent): IBinder? = null
}

private const val AGCLIO_APP = "ai.antigcn"

internal fun authenticLaunch(packageName: String?, callerUid: Int, ownerUid: Int, ownUid: Int,
    sameUser: Boolean, signed: Boolean): Boolean =
    packageName == AGCLIO_APP && callerUid >= 0 && callerUid == ownerUid && callerUid != ownUid && sameUser && signed

class RootSetupActivity : ComponentActivity() {
    private val model by viewModels<RootUiModel>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val caller = initialCaller
        val ownUid = Process.myUid()
        val ownerUid = runCatching { packageManager.getPackageUid(AGCLIO_APP, 0) }.getOrDefault(-1)
        if (Process.myUserHandle() != UserHandle.getUserHandleForUid(0) || !authenticLaunch(caller.`package`, caller.uid, ownerUid, ownUid,
                caller.uid >= 0 && UserHandle.getUserHandleForUid(caller.uid) == Process.myUserHandle(),
                packageManager.checkSignatures(AGCLIO_APP, packageName) == PackageManager.SIGNATURE_MATCH
            )) {
            finish()
            return
        }
        // Opening this screen does not request Root, start a process, or trust intent arguments.
        setContent {
            val ui by model.ui.collectAsState()
            GeminiTheme {
                val terminal = ui.terminal
                BackHandler(enabled = terminal != null || ui.busy) {
                    if (terminal != null && !ui.busy) model.close()
                }
                if (terminal != null) {
                    LocalTerminalContent(
                        onClose = model::close,
                        customSession = terminal,
                        showFloatingPill = false,
                        focusScreenMode = null,
                    )
                } else {
                    Column(
                        Modifier.fillMaxSize().padding(24.dp),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(stringResource(ui.message))
                        DsButton(
                            text = stringResource(if (ui.busy) R.string.root_ubuntu_busy else R.string.root_ubuntu_start),
                            enabled = !ui.busy && !ui.unconfirmed,
                            onClick = model::start,
                        )
                    }
                }
            }
        }
    }
}

internal class RootUiModel(application: Application) : AndroidViewModel(application) {
    data class Ui(val terminal: LocalPtySession? = null, val busy: Boolean = false,
        val unconfirmed: Boolean = false, val message: Int = R.string.root_ubuntu_explanation)

    val ui = MutableStateFlow(Ui())
    private val installer = RootUbuntuInstaller(application)
    // One installed image. The storage and registration never come from the launching intent.
    private val registration = Registration(
        UUID.fromString("16e86e5e-e8aa-4385-a1a6-91e665526720"),
        UUID.fromString("9ae9ced5-4d0f-4c2a-82fc-345bf3e58c41"),
    )
    private val fileState by lazy {
        val directory = Files.createDirectories(application.filesDir.toPath().resolve("ubuntu-root-state"))
        FileRootTerminalState(directory.toRealPath()).also { it.provision(registration) }
    }
    private data class Owned(val transport: RootUbuntuPty, val native: NativeRootReceipt, val receipt: Receipt)
    private var owned: Owned? = null
    private var localAuthorization = false
    private val driver = object : Driver {
        override fun start(registration: Registration, operation: UUID): Observation.OwnedRunning = runBlocking {
            require(registration == this@RootUiModel.registration)
            val transport = installer.open(viewModelScope)
            val native = transport.awaitReady() ?: run {
                transport.closeInput()
                error("Root Ubuntu did not confirm startup")
            }
            val receipt = Receipt(registration, native.boot, native.pid, native.start, UUID(0, native.mount))
            owned = Owned(transport, native, receipt)
            Observation.OwnedRunning(State.Starting(operation), receipt)
        }

        override fun stop(expected: Receipt, operation: UUID): Observation = runBlocking {
            val old = owned?.takeIf { it.receipt == expected } ?: return@runBlocking Observation.Unknown
            if (old.transport.stop(old.native)) {
                owned = null
                Observation.Clean(State.Stopping(operation, expected))
            } else Observation.Unknown
        }

        override fun observe(registration: Registration, state: State): Observation {
            val old = owned?.takeIf { it.receipt.registration == registration } ?: return Observation.Unknown
            val same = when (state) {
                is State.Running -> state.receipt == old.receipt
                is State.Stopping -> state.receipt == old.receipt
                else -> false
            }
            if (!same) return Observation.Unknown
            return when {
                old.transport.stillOwns(old.native) -> Observation.OwnedRunning(state, old.receipt)
                old.transport.provedClean(old.native) -> Observation.Clean(state)
                else -> Observation.Unknown
            }
        }
    }
    private val lifecycle by lazy {
        RootTerminalLifecycle(registration, fileState, fileState, driver, Authorization { req ->
            (localAuthorization && req.registration == registration && req.userInitiatedLocally).also {
                localAuthorization = false
            }
        })
    }

    fun start() {
        if (ui.value.busy || ui.value.unconfirmed || ui.value.terminal != null) return
        ui.value = Ui(busy = true, message = R.string.root_ubuntu_busy)
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    val state = fileState.load(registration)?.state ?: return@withContext null
                    if (state == State.Idle && installer.prepare() != 0) return@withContext Result.Rejected
                    localAuthorization = true
                    try { lifecycle.start(StartRequest(registration, true)) }
                    finally { localAuthorization = false }
                } catch (error: kotlinx.coroutines.CancellationException) {
                    throw error
                } catch (_: Exception) {
                    null
                }
            }
            val live = owned
            if (live != null && result is Result.Recorded && result.state == State.Running(live.receipt)) {
                val session = LocalPtySession(
                    id = live.receipt.privateMount.toString(),
                    initialTitle = "Root Ubuntu",
                    context = getApplication<Application>(),
                    showExitNotice = false,
                    externalTransport = live.transport,
                )
                ui.value = Ui(terminal = session)
            } else {
                val unconfirmed = withContext(Dispatchers.IO) {
                    runCatching { fileState.load(registration)?.state != State.Idle }.getOrDefault(true)
                }
                ui.value = Ui(unconfirmed = unconfirmed, message = if (unconfirmed)
                    R.string.root_ubuntu_not_confirmed else R.string.root_ubuntu_unavailable)
            }
        }
    }

    fun close() {
        val previous = ui.value
        if (previous.busy || previous.terminal == null) return
        ui.value = previous.copy(busy = true)
        viewModelScope.launch {
            val closed = withContext(Dispatchers.IO) { lifecycle.stop(registration) == Result.Recorded(State.Idle) }
            previous.terminal.close()
            ui.value = if (closed) Ui() else Ui(unconfirmed = true, message = R.string.root_ubuntu_not_confirmed)
        }
    }
}
