package ai.antigem.data.local

import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
import kotlinx.coroutines.flow.firstOrNull

/** Login configuration for SSH-backed PTYs. The compatibility PATH belongs to the remote shell. */
internal data class SshPtyEnvironment(
    val host: String,
    val port: Int,
    val user: String,
    val password: String
) {
    override fun toString() = "$user@$host:$port"

    companion object {
        const val SHELL_PATH =
            "export PATH=\"\$HOME/.local/bin:\$HOME/bin:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin:/data/data/ai.antigcn/files/usr/bin:/data/data/ai.antigem/files/usr/bin:/data/data/com.termux/files/usr/bin:\$PATH\"; "

        suspend fun selected(context: Context): SshPtyEnvironment? {
            val prefs = AuthPreferences.getInstance(context)
            if (!AuthPreferences.remoteShell && prefs.useSshTerminal.firstOrNull() != true) return null
            return SshPtyEnvironment(
                host = prefs.termuxSshHost.firstOrNull() ?: "127.0.0.1",
                port = prefs.termuxSshPort.firstOrNull() ?: 8022,
                user = prefs.termuxSshUser.firstOrNull() ?: "root",
                password = prefs.termuxSshPass.firstOrNull() ?: "root"
            )
        }
    }
}
