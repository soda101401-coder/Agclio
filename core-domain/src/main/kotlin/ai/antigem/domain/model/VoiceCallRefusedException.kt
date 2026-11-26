package ai.antigem.domain.model

/** Shared domain exception raised when a backend refuses starting a voice call (e.g. cloud-only chat). */
class VoiceCallRefusedException(message: String) : Exception(message) {
    companion object {
        const val CLOUD_CHAT_NO_VOICE =
            "云聊天不支持语音通话：agy 只允许在 Antigravity 服务器上运行的聊天中通话。" +
                "请先给这个聊天选一个本地项目（发送前），或从本地聊天发起通话。"
    }
}
