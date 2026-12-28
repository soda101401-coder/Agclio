package com.agclio.data.local

import android.content.Context
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.preferences.SshConnectionSettings
import kotlinx.coroutines.flow.first

/** Login configuration for SSH-backed PTYs. The compatibility PATH belongs to the remote shell. */
internal object SshPtyEnvironment {
    const val SHELL_PATH =
        "export PATH=\"\$HOME/.local/bin:\$HOME/bin:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin:/data/data/com.agclio/files/usr/bin:/data/data/ai.antigcn/files/usr/bin:/data/data/ai.antigem/files/usr/bin:/data/data/com.termux/files/usr/bin:\$PATH\"; "

    suspend fun selected(context: Context): SshConnectionSettings? {
        val settings = AuthPreferences.getInstance(context).sshSettings.first()
        return settings.takeIf { AuthPreferences.remoteShell || it.useSshTerminal }
    }
}
