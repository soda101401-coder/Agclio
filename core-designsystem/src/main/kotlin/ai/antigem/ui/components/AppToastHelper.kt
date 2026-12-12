package ai.antigem.ui.components

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicLong

enum class ChatToastType {
    SUCCESS,
    ERROR,
    INFO
}

data class ChatToast(
    val id: Long = nextToastId(),
    val message: String,
    val subtitle: String? = null,
    val detail: String? = null,
    val type: ChatToastType = ChatToastType.INFO,
    val longDuration: Boolean = false,
    val actionLabel: String? = null,
    val onAction: (() -> Unit)? = null,
    val showDismiss: Boolean = false,
    val showAppLogo: Boolean = false,
    val dedupeKey: String? = null
)

private val toastIdCounter = AtomicLong(1L)

internal fun nextToastId(): Long = toastIdCounter.getAndIncrement()

object AppToastHelper {
    private val _toastFlow = MutableSharedFlow<ChatToast>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val toastFlow = _toastFlow.asSharedFlow()

    private val hostLock = Any()
    private val hostStack = mutableListOf<Any>()
    private val _activeHost = MutableStateFlow<Any?>(null)
    val activeHost: StateFlow<Any?> = _activeHost.asStateFlow()

    fun registerHost(token: Any) {
        synchronized(hostLock) {
            hostStack.remove(token)
            hostStack.add(token)
            _activeHost.value = hostStack.lastOrNull()
        }
    }

    fun unregisterHost(token: Any) {
        synchronized(hostLock) {
            hostStack.remove(token)
            _activeHost.value = hostStack.lastOrNull()
        }
    }

    fun showToast(message: String, type: ChatToastType? = null) = showToast(message, type, false)

    fun showToast(message: String, type: ChatToastType? = null, longDuration: Boolean) =
        showNotice(message = message, type = type, longDuration = longDuration)

    fun showNotice(
        message: String,
        type: ChatToastType? = null,
        longDuration: Boolean = false,
        actionLabel: String? = null,
        onAction: (() -> Unit)? = null,
        showDismiss: Boolean = false,
        dedupeKey: String? = null,
        subtitle: String? = null,
        detail: String? = null,
        showAppLogo: Boolean = false
    ) {
        val trimmed = message.trim()
        if (trimmed.isBlank()) return
        val resolvedType = type ?: inferType(trimmed)
        _toastFlow.tryEmit(
            ChatToast(
                message = trimmed,
                subtitle = subtitle?.trim()?.takeIf { it.isNotEmpty() },
                detail = detail?.trim()?.takeIf { it.isNotEmpty() },
                type = resolvedType,
                longDuration = longDuration || (actionLabel != null && onAction != null),
                actionLabel = actionLabel?.takeIf { it.isNotBlank() },
                onAction = onAction,
                showDismiss = showDismiss,
                showAppLogo = showAppLogo,
                dedupeKey = dedupeKey
            )
        )
    }

    private fun inferType(trimmed: String): ChatToastType {
        val lower = trimmed.lowercase()
        return when {
            listOf(
                "error", "fail", "cannot", "can't", "invalid", "refused", "timeout",
                "exception", "denied", "unavailable", "disconnected", "not connected",
                "失败", "错误", "无法", "不可用", "未连接", "超时", "拒绝"
            ).any { it in lower } -> ChatToastType.ERROR

            listOf(
                "success", "signed in", "logged in", "saved", "switched", "copied",
                "connected", "ready", "成功", "已保存", "已复制", "已创建", "已连接", "已删除"
            ).any { it in lower } -> ChatToastType.SUCCESS

            else -> ChatToastType.INFO
        }
    }
}
