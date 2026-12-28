package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.ui.designsystem.DsPresetChip
import ai.antigem.ui.designsystem.DsRoundedIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

private const val MAX_PRETTY_PRINT_LENGTH = 256 * 1024

@Composable
fun RawPayloadDialog(
    payloadJson: String,
    onDismiss: () -> Unit
) {
    var wrapLines by remember { mutableStateOf(true) }

    val prettyJson by produceState(initialValue = payloadJson, payloadJson) {
        if (payloadJson.length > MAX_PRETTY_PRINT_LENGTH) {
            value = payloadJson
            return@produceState
        }
        value = withContext(Dispatchers.Default) {
            try {
                val trimmed = payloadJson.trim()
                if (trimmed.startsWith("{")) {
                    JSONObject(trimmed).toString(2)
                } else if (trimmed.startsWith("[")) {
                    JSONArray(trimmed).toString(2)
                } else {
                    payloadJson
                }
            } catch (_: Exception) {
                payloadJson
            }
        }
    }

    DsTextInspectionSheet(
        title = stringResource(R.string.raw_payload_dialog_raw_request_payload),
        subtitle = stringResource(R.string.raw_payload_dialog_formatted_json_payload),
        text = AnnotatedString(prettyJson),
        copyText = prettyJson,
        clipLabel = "Raw Payload JSON",
        copyLabel = stringResource(R.string.raw_payload_dialog_copy_json),
        copiedMessage = stringResource(R.string.raw_payload_dialog_copied),
        onDismiss = onDismiss,
        wrapLines = wrapLines,
        headerActions = {
            DsPresetChip(
                label = if (wrapLines) stringResource(R.string.raw_payload_dialog_wrap_on) else stringResource(R.string.raw_payload_dialog_wrap_off),
                selected = wrapLines,
                onClick = { wrapLines = !wrapLines },
                leadingIcon = DsRoundedIcons.WrapText
            )
        },
    )
}
