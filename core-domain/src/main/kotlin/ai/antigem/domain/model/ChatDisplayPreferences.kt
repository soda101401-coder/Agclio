package ai.antigem.domain.model

import kotlinx.serialization.Serializable

/**
 * Unified message display density modes, independent of underlying session data and persistence.
 */
@Serializable
enum class ChatDisplayMode(val label: String, val description: String) {
    CONCISE("简洁", "以正文和交付成果为主，执行记录折叠为摘要"),
    STANDARD("标准", "实时及历史执行过程聚合折叠，可按需展开"),
    DETAILED("详细", "展开显示完整思考过程、工具参数、结果与技术详情")
}

@Serializable
data class ChatDisplayPolicy(
    val mode: ChatDisplayMode = ChatDisplayMode.STANDARD,
    val showThinking: Boolean = true,
    val showToolCalls: Boolean = true,
    val showToolResults: Boolean = true,
    val showIntermediateText: Boolean = true
) {
    companion object {
        fun forMode(mode: ChatDisplayMode): ChatDisplayPolicy = when (mode) {
            ChatDisplayMode.CONCISE -> ChatDisplayPolicy(
                mode = ChatDisplayMode.CONCISE,
                showThinking = true,
                showToolCalls = true,
                showToolResults = true,
                showIntermediateText = false
            )
            ChatDisplayMode.STANDARD -> ChatDisplayPolicy(
                mode = ChatDisplayMode.STANDARD,
                showThinking = true,
                showToolCalls = true,
                showToolResults = true,
                showIntermediateText = true
            )
            ChatDisplayMode.DETAILED -> ChatDisplayPolicy(
                mode = ChatDisplayMode.DETAILED,
                showThinking = true,
                showToolCalls = true,
                showToolResults = true,
                showIntermediateText = true
            )
        }
    }
}
