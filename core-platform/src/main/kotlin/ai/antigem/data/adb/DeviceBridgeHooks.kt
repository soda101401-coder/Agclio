package ai.antigem.data.adb

import android.content.Context

/**
 * App-layer ADB tunnel / remote SSH hooks registered in AntiGemApplication.onCreate(),
 * decoupling :core-platform from :app's RemoteServerManager and AdbTunnel.
 */
object DeviceBridgeHooks {
    @Volatile var remoteExec: suspend (command: String, timeoutMs: Int) -> Pair<Int, String> = { _, _ ->
        -1 to "远程控制会话未就绪"
    }
    @Volatile var installServerAdb: suspend () -> Result<String> = {
        Result.failure(IllegalStateException("远程 ADB 安装能力未注册"))
    }
    @Volatile var connectServerAdb: suspend (Context, Int?) -> Result<String> = { _, _ ->
        Result.failure(IllegalStateException("远程 ADB 隧道未注册"))
    }
    @Volatile var disconnectServerAdb: suspend (Context) -> Unit = {}
    @Volatile var pairServerAdb: suspend (Context, String, Int) -> Result<String> = { _, _, _ ->
        Result.failure(IllegalStateException("远程 ADB 配对能力未注册"))
    }
}
