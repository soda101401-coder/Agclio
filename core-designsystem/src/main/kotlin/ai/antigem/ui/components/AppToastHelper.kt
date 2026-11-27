package ai.antigem.ui.components

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

enum class ChatToastType {
    SUCCESS,
    ERROR,
    INFO
}

data class ChatToast(
    val id: Long = System.currentTimeMillis(),
    val message: String,
    val type: ChatToastType = ChatToastType.INFO,
    val longDuration: Boolean = false
)

object AppToastHelper {
    private val _toastFlow = MutableSharedFlow<ChatToast>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val toastFlow = _toastFlow.asSharedFlow()

    fun showToast(message: String, type: ChatToastType? = null) = showToast(message, type, false)

    fun showToast(message: String, type: ChatToastType? = null, longDuration: Boolean) {
        val trimmed = message.trim()
        if (trimmed.isBlank()) return
        val resolvedType = type ?: run {
            val lower = trimmed.lowercase()
            when {
                listOf("error", "fail", "cannot", "can't", "invalid", "refused", "timeout",
                    "exception", "denied", "unavailable", "disconnected", "not connected",
                    "失败", "错误", "无法", "不可用", "未连接", "超时", "拒绝").any { it in lower } ->
                    ChatToastType.ERROR

                listOf("success", "signed in", "logged in", "saved", "switched", "copied",
                    "connected", "ready", "成功", "已保存", "已复制", "已创建", "已连接", "已删除").any { it in lower } ->
                    ChatToastType.SUCCESS

                else -> ChatToastType.INFO
            }
        }
        _toastFlow.tryEmit(ChatToast(message = trimmed, type = resolvedType, longDuration = longDuration))
    }
}
