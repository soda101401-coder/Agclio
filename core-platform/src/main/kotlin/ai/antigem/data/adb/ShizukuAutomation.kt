package ai.antigem.data.adb

import android.content.Context
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.Parcel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuProvider

/** This integration accepts only shell UID 2000, including USB-started Shizuku. */
class WirelessShizukuProvider : ShizukuProvider() {
    override fun onCreate(): Boolean {
        disableAutomaticSuiInitialization()
        return super.onCreate()
    }
}

/** The accessibility helper and Linux shell have separate services and consent. */
object ShizukuAutomation {
    private val operation = Mutex()

    enum class Status(val label: String) {
        STOPPED("请在 Shizuku 应用中启动服务"),
        OLD("需要 Shizuku 13 或更新版本"),
        WRONG_UID("请以 shell 身份启动 Shizuku（不支持 Root 模式）"),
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
            withService(context, ShizukuAutomationService::class.java, "automation_setup") { binder ->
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
            Result.success(Unit)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.failure(error)
        }
    }

    internal suspend fun <T> withService(
        context: Context,
        service: Class<*>,
        tag: String,
        block: suspend (IBinder) -> T,
    ): T {
        val session = ShizukuUserServiceSession(context, service, tag)
        return try {
            session.use(block)
        } finally {
            withContext(NonCancellable) { runCatching { session.close() } }
        }
    }
}
