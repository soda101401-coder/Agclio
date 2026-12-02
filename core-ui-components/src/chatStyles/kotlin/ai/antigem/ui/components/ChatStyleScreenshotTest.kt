package ai.antigem.ui.components

import ai.antigem.data.preferences.ChatVisualStyle
import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.tooling.preview.PreviewParameter
import androidx.compose.ui.tooling.preview.PreviewParameterProvider
import com.android.tools.screenshot.PreviewTest

class ChatStylePreviewParameters : PreviewParameterProvider<ChatVisualStyle> {
    override val values: Sequence<ChatVisualStyle> = ChatVisualStyle.entries.asSequence()
}

@PreviewTest
@Preview(showBackground = true, widthDp = 380)
@Composable
fun ChatStyleScreenshot(
    @PreviewParameter(ChatStylePreviewParameters::class) style: ChatVisualStyle
) {
    ChatStylePreview(style)
}
