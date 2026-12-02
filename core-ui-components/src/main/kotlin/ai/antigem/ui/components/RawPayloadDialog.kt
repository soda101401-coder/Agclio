package ai.antigem.ui.components

import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppColors
import ai.antigem.core.resources.R
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.dsGroupedCardColor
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
import ai.antigem.ui.designsystem.DsModalDialog
import org.json.JSONArray
import org.json.JSONObject

@Composable
fun RawPayloadDialog(
    payloadJson: String,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    var wrapLines by remember { mutableStateOf(true) }

    val prettyJson = remember(payloadJson) {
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

    val verticalScroll = rememberScrollState()
    val horizontalScroll = rememberScrollState()

    DsModalDialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(AntiGemDesign.radii.sheet),
            color = dsGroupedCardColor(),
            border = BorderStroke(AntiGemDesign.borders.hairline, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier
                .fillMaxWidth(0.98f)
                .fillMaxHeight(0.86f)
                .padding(AntiGemDesign.spacing.sm)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(AntiGemDesign.spacing.lg)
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
                            tint = AppColors.primary,
                            modifier = Modifier.size(DsRoundedIcons.popoverSize)
                        )
                        Spacer(modifier = Modifier.width(AntiGemDesign.spacing.sm))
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

                Spacer(modifier = Modifier.height(AntiGemDesign.spacing.xs))
                Text(
                    text = stringResource(R.string.raw_payload_dialog_formatted_json_payload_transmitted_to_google_cloudcode),
                    style = AntiGemDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Spacer(modifier = Modifier.height(AntiGemDesign.spacing.sm))

                // JSON Content Box
                Surface(
                    shape = RoundedCornerShape(AntiGemDesign.radii.md),
                    color = AppColors.codeBg,
                    border = BorderStroke(AntiGemDesign.borders.hairline, AppColors.codeText.copy(alpha = AntiGemDesign.alpha.hairlineBorder)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                ) {
                    val boxModifier = if (wrapLines) {
                        Modifier
                            .fillMaxSize()
                            .padding(AntiGemDesign.spacing.md)
                            .verticalScroll(verticalScroll)
                    } else {
                        Modifier
                            .fillMaxSize()
                            .padding(AntiGemDesign.spacing.md)
                            .verticalScroll(verticalScroll)
                            .horizontalScroll(horizontalScroll)
                    }

                    Box(modifier = boxModifier) {
                        Text(
                            text = prettyJson,
                            style = AntiGemDesign.typography.codeBlock,
                            color = AppColors.codeText,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }

                Spacer(modifier = Modifier.height(AntiGemDesign.spacing.md))

                DsActionPair(
                    secondaryLabel = stringResource(R.string.accounts_ui_close),
                    primaryLabel = stringResource(R.string.raw_payload_dialog_copy_json),
                    onSecondary = onDismiss,
                    onPrimary = {
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        clipboard.setPrimaryClip(ClipData.newPlainText("Raw Payload JSON", prettyJson))
                        AppToastHelper.showToast("格式化 JSON 已复制到剪贴板", ChatToastType.SUCCESS)
                    }
                )
            }
        }
    }
}
