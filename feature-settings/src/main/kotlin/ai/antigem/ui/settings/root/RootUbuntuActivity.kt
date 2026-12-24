package ai.antigem.ui.settings.root

import ai.antigem.core.resources.R
import ai.antigem.data.local.LocalPtySession
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.GeminiTheme
import ai.antigem.theme.ThemeManager
import ai.antigem.theme.isSystemInDarkThemeRobust
import ai.antigem.ui.components.LocalTerminalContent
import ai.antigem.ui.designsystem.DsButton
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Bundle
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class RootUbuntuActivity : ComponentActivity() {
    private val model by viewModels<RootUiModel>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // This screen has no exported/automatic route. Entering from the explicit
        // Root Ubuntu action starts once; recreation does not reissue a Root request.
        if (Process.myUserHandle() != UserHandle.getUserHandleForUid(0)) {
            finish()
            return
        }
        if (savedInstanceState == null) model.start()
        setContent {
            val ui by model.ui.collectAsStateWithLifecycle()
            val terminal = ui.terminal
            val darkTheme = isSystemInDarkThemeRobust()
            GeminiTheme(
                darkTheme = darkTheme,
                workspaceSurface = terminal?.let { ThemeManager.colorsOf(ThemeManager.themeFor(darkTheme)).terminalBg },
            ) {
                BackHandler(enabled = terminal != null || ui.busy) {
                    if (terminal != null && !ui.busy) model.close(::finish)
                }
                if (terminal != null) {
                    LocalTerminalContent(
                        onClose = { model.close(::finish) },
                        customSession = terminal,
                        showFloatingPill = false,
                        focusScreenMode = null,
                    )
                } else {
                    Column(
                        Modifier.fillMaxSize().padding(AgclioDesign.spacing.lg),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(stringResource(ui.message))
                        DsButton(
                            text = stringResource(if (ui.busy) R.string.root_ubuntu_busy else R.string.root_ubuntu_start),
                            enabled = !ui.busy,
                            onClick = model::start,
                        )
                    }
                }
            }
        }
    }

    companion object {
        internal fun open(context: Context) {
            val intent = Intent(context, RootUbuntuActivity::class.java)
            if (context !is android.app.Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }
    }
}

internal class RootUiModel(application: Application) : AndroidViewModel(application) {
    data class Ui(
        val terminal: LocalPtySession? = null,
        val busy: Boolean = false,
        val message: Int = R.string.root_ubuntu_explanation,
    )

    val ui = MutableStateFlow(Ui())
    private val installer = RootUbuntuInstaller(application)
    private data class Owned(val transport: RootUbuntuPty, val receipt: NativeRootReceipt)
    private var owned: Owned? = null

    fun start() {
        if (ui.value.busy || ui.value.terminal != null) return
        ui.value = Ui(busy = true, message = R.string.root_ubuntu_busy)
        viewModelScope.launch {
            var starting: RootUbuntuPty? = null
            val ready = try {
                if (installer.prepare() != 0) null else {
                    val transport = withContext(Dispatchers.IO) {
                        installer.open(viewModelScope).also { starting = it }
                    }
                    transport.awaitReady()?.let { Owned(transport, it) }
                        .also { if (it == null) transport.closeInput() }
                }
            } catch (error: CancellationException) {
                withContext(NonCancellable) { starting?.closeInput() }
                throw error
            } catch (_: java.io.IOException) {
                null
            } catch (_: IllegalStateException) {
                null
            }
            if (ready == null) {
                ui.value = Ui(message = R.string.root_ubuntu_unavailable)
                return@launch
            }
            // The native volume lock, not stale Activity state, decides whether this
            // process can open. Never take over or kill a process from a prior viewer.
            owned = ready
            ui.value = Ui(terminal = LocalPtySession(
                id = ready.receipt.mount.toString(),
                initialTitle = "Root Ubuntu",
                context = getApplication<Application>(),
                showExitNotice = false,
                externalTransport = ready.transport,
            ))
        }
    }

    fun close(onClosed: () -> Unit) {
        val current = ui.value
        val session = current.terminal ?: return
        val active = owned ?: return
        if (current.busy) return
        ui.value = current.copy(busy = true)
        viewModelScope.launch {
            val clean = active.transport.stop(active.receipt)
            session.close()
            owned = null
            ui.value = if (clean) Ui() else Ui(message = R.string.root_ubuntu_not_confirmed)
            if (clean) onClosed()
        }
    }

    override fun onCleared() {
        // Dropping input lets only this native supervisor reap its own private guest.
        // A fresh user action can try the native lock again; no stale PID is trusted.
        owned?.transport?.disconnect()
        owned = null
    }
}
