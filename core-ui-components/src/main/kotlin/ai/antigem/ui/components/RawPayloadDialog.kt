package ai.antigem.ui.components

import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.core.resources.R
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsPresetChip
import androidx.compose.ui.res.stringResource
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.WrapText
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

private const val MAX_PRETTY_PRINT_LENGTH = 256 * 1024

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RawPayloadDialog(
    payloadJson: String,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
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
            } catch (e: Exception) {
                payloadJson
            }
        }
    }

    val verticalScroll = rememberScrollState()
    val horizontalScroll = rememberScrollState()

    DsBottomSheet(
        onDismiss = onDismiss,
        skipPartiallyExpanded = true
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.85f)
                .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.sm)
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = DsRoundedIcons.Code,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(DsRoundedIcons.popoverSize)
                    )
                    Spacer(modifier = Modifier.width(AgclioDesign.spacing.sm))
                    Text(
                        text = stringResource(R.string.raw_payload_dialog_raw_request_payload),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }

                // Wrap Lines Toggle Button
                DsPresetChip(
                    label = if (wrapLines) stringResource(R.string.raw_payload_dialog_wrap_on) else stringResource(R.string.raw_payload_dialog_wrap_off),
                    selected = wrapLines,
                    onClick = { wrapLines = !wrapLines },
                    leadingIcon = DsRoundedIcons.WrapText
                )
            }

            Spacer(modifier = Modifier.height(AgclioDesign.spacing.xs))
            Text(
                text = stringResource(R.string.raw_payload_dialog_formatted_json_payload),
                style = AgclioDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(modifier = Modifier.height(AgclioDesign.spacing.sm))

            // JSON Content Box
            Surface(
                shape = RoundedCornerShape(AgclioDesign.radii.md),
                color = AppColors.codeBg,
                border = BorderStroke(AgclioDesign.borders.hairline, AppColors.codeText.copy(alpha = AgclioDesign.alpha.hairlineBorder)),
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            ) {
                val boxModifier = if (wrapLines) {
                    Modifier
                        .fillMaxSize()
                        .padding(AgclioDesign.spacing.md)
                        .verticalScroll(verticalScroll)
                } else {
                    Modifier
                        .fillMaxSize()
                        .padding(AgclioDesign.spacing.md)
                        .verticalScroll(verticalScroll)
                        .horizontalScroll(horizontalScroll)
                }

                Box(modifier = boxModifier) {
                    Text(
                        text = prettyJson,
                        style = AgclioDesign.typography.codeBlock,
                        color = AppColors.codeText,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            Spacer(modifier = Modifier.height(AgclioDesign.spacing.md))

            DsButton(
                text = stringResource(R.string.raw_payload_dialog_copy_json),
                onClick = {
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText("Raw Payload JSON", prettyJson))
                    AppToastHelper.showToast(context.getString(R.string.raw_payload_dialog_copied), ChatToastType.SUCCESS)
                },
                kind = DsButtonKind.PRIMARY,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}
