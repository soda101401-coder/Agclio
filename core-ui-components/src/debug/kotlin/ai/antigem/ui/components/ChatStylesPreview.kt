package ai.antigem.ui.components

import ai.antigem.data.preferences.ChatVisualStyle
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.GeminiTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview

@Preview(name = "Minimal", showBackground = true, widthDp = 380)
@Composable
private fun MinimalChatPreview() = ChatStylePreview(ChatVisualStyle.MINIMAL)

@Preview(name = "Reading", showBackground = true, widthDp = 380)
@Composable
private fun StandardChatPreview() = ChatStylePreview(ChatVisualStyle.STANDARD)

@Preview(name = "Engineering", showBackground = true, widthDp = 380)
@Composable
private fun EngineeringChatPreview() = ChatStylePreview(ChatVisualStyle.ENGINEERING)

@Composable
fun ChatStylePreview(style: ChatVisualStyle) {
    GeminiTheme(darkTheme = false) {
        Surface {
            CompositionLocalProvider(LocalChatVisualStyle provides style) {
                Column(Modifier.padding(AntiGemDesign.spacing.lg)) {
                    MarkdownContent(
                        "## Build summary\nAll checks passed.\n\n" +
                            "> Review the generated files before merging.\n\n" +
                            "- [x] Compile Kotlin\n- [x] Run tests\n\n| Check | Result |\n|---|---|\n| Build | Passed |\n| Tests | Passed |\n\n```bash\ncargo check\ncargo test\n```"
                    )
                }
            }
        }
    }
}
