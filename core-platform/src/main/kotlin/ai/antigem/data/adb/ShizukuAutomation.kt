package ai.antigem.data.adb

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.Parcel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuProvider
import kotlin.coroutines.resume

/** This integration accepts the wireless-debugging shell backend only. */
class WirelessShizukuProvider : ShizukuProvider() {
    override fun onCreate(): Boolean {
        disableAutomaticSuiInitialization()
        return super.onCreate()
    }
}

/** Shizuku access belongs to the local Android automation setup screen. */
object ShizukuAutomation {
    private val operation = Mutex()

    enum class Status(val label: String) {
        STOPPED("请在 Shizuku 应用中启动服务"),
        OLD("需要 Shizuku 13 或更新版本"),
        WRONG_UID("请使用无线调试启动 Shizuku（shell 身份）"),
        UNAUTHORIZED("等待 Shizuku 授权"),
        READY("Shizuku 已授权")
    }

    fun status(): Status = runCatching {
        when {
            !Shizuku.pingBinder() -> Status.STOPPED
            Shizuku.getVersion() < 13 -> Status.OLD
            Shizuku.getUid() != 2000 -> Status.WRONG_UID
            Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED -> Status.UNAUTHORIZED
            else -> Status.READY
        }
    }.getOrDefault(Status.STOPPED)

    fun requestPermission(): Result<Unit> = runCatching {
        check(status() == Status.UNAUTHORIZED) { status().label }
        Shizuku.requestPermission(4320)
    }

    suspend fun enable(context: Context): Result<Unit> = operation.withLock {
        try {
            withContext(Dispatchers.Main.immediate) {
                check(status() == Status.READY) { status().label }
                val args = Shizuku.UserServiceArgs(
                    ComponentName(context, ShizukuAutomationService::class.java)
                ).tag("automation_setup").processNameSuffix("automation_setup").daemon(false)
                var connection: ServiceConnection? = null
                try {
                    val binder = withTimeoutOrNull(10_000) {
                        suspendCancellableCoroutine<IBinder> { continuation ->
                            val callback = object : ServiceConnection {
                                override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                                    if (binder != null && continuation.isActive) continuation.resume(binder)
                                }

                                override fun onServiceDisconnected(name: ComponentName?) = Unit
                            }
                            connection = callback
                            Shizuku.bindUserService(args, callback)
                        }
                    } ?: error("Shizuku 未能启动设置助手，请确认服务仍在运行。")
                    withContext(Dispatchers.IO) {
                        check(status() == Status.READY) { status().label }
                        val data = Parcel.obtain()
                        val reply = Parcel.obtain()
                        try {
                            data.writeInterfaceToken(ShizukuAutomationService.DESCRIPTOR)
                            check(binder.transact(ShizukuAutomationService.ENABLE, data, reply, 0)) {
                                "Shizuku 设置助手不可用。"
                            }
                            reply.readException()
                        } finally {
                            data.recycle()
                            reply.recycle()
                        }
                    }
                } finally {
                    connection?.let { runCatching { Shizuku.unbindUserService(args, it, true) } }
                }
            }
            Result.success(Unit)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.failure(error)
        }
    }
}
