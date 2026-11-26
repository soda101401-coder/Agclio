package ai.antigem.ui.components

import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.ThinkingPreference
import ai.antigem.domain.model.TokenUsage
import ai.antigem.domain.model.ToolCall
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.GeminiTheme
import android.content.res.Configuration
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.tooling.preview.Preview

@Preview(name = "Chat components · Light", widthDp = 400, showBackground = true)
@Preview(name = "Chat components · Dark", widthDp = 400, uiMode = Configuration.UI_MODE_NIGHT_YES, showBackground = true)
@Composable
private fun ChatComponentsPreview() {
    val isDark = LocalConfiguration.current.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    GeminiTheme(darkTheme = isDark) {
        Surface(color = MaterialTheme.colorScheme.background) {
            Column(
                modifier = Modifier.padding(AntiGemDesign.spacing.md),
                verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)
            ) {
                val reply = remember {
                    ChatMessage(
                        id = "preview-reply",
                        conversationId = "preview",
                        role = MessageRole.ASSISTANT,
                        content = "The build settings are ready to review.",
                        tokenUsage = TokenUsage(promptTokens = 1400, outputTokens = 180, cachedTokens = 900, durationMs = 4500)
                    )
                }
                ThinkingAccordion("Reviewed the project settings and identified the shared defaults.", 1800, false)
                AgentToolCallCard(
                    toolCall = remember {
                        ToolCall(id = "preview-tool", name = "Read settings", command = "gradle.properties", status = "SUCCESS", output = "The file contains project defaults.")
                    }
                )
                TurnStatusPill(ai.antigem.domain.model.AgentRunSnapshot(phase = ai.antigem.domain.model.AgentRunPhase.RUNNING_COMMAND))
                TurnStatusPill(ai.antigem.domain.model.AgentRunSnapshot(phase = ai.antigem.domain.model.AgentRunPhase.WAITING_APPROVAL))
                TurnStatusPill(ai.antigem.domain.model.AgentRunSnapshot(phase = ai.antigem.domain.model.AgentRunPhase.COMPLETED))
                AgentWorkingSpinner(color = AppColors.primary)
                AssistantMessageFooter(message = reply, canRetry = false)
                ChatInputBar(
                    selectedModel = AiModel("preview-model", "Demo model"),
                    quota = null,
                    thinkingPreference = ThinkingPreference(),
                    textFieldState = remember { TextFieldState("Describe the next change") },
                    onOpenModelSelector = {},
                    onOpenThinkingSelector = {},
                    isStreaming = false,
                    onSendMessage = {},
                    onStopStreaming = {}
                )
            }
        }
    }
}
