package ai.antigem.ui.components

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.theme.AntiGemDesign
import ai.antigem.core.resources.R
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsIconKind
import ai.antigem.ui.designsystem.DsCompactRow
import ai.antigem.ui.designsystem.dsGroupedCardColor
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog

@Composable
fun SpeechToTextModeDialog(
    onSelectAutoTranscribe: () -> Unit,
    onSelectLiveDictation: () -> Unit,
    onDismiss: () -> Unit
) {
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(AntiGemDesign.radii.sheet),
            color = dsGroupedCardColor(),
            tonalElevation = AntiGemDesign.elevation.flat,
            modifier = Modifier.fillMaxWidth(0.92f)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp)
            ) {
                // Header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.speech_to_text_mode_dialog_speech_to_text),
                            fontSize = 17.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = stringResource(R.string.speech_to_text_mode_dialog_select_speech_recognition_method),
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                        )
                    }

                    DsIconButton(
                        icon = DsIconKind.Close.vector,
                        label = stringResource(R.string.accounts_ui_close),
                        onClick = onDismiss
                    )
                }

                Spacer(modifier = Modifier.height(18.dp))

                // Option 1: Auto Transcribe (Record & Transcribe via AGY Hub)
                SpeechModeOptionCard(
                    title = stringResource(R.string.speech_mode_auto_transcribe_title),
                    subtitle = stringResource(R.string.speech_mode_auto_transcribe_subtitle),
                    icon = DsRoundedIcons.AudioWave,
                    onClick = onSelectAutoTranscribe
                )

                Spacer(modifier = Modifier.height(10.dp))

                // Option 2: Live Dictation (Real-Time Speech-to-Text)
                SpeechModeOptionCard(
                    title = stringResource(R.string.speech_mode_live_dictation_title),
                    subtitle = stringResource(R.string.speech_mode_live_dictation_subtitle),
                    icon = DsRoundedIcons.Mic,
                    onClick = onSelectLiveDictation
                )

                Spacer(modifier = Modifier.height(14.dp))

                // Cancel Button
                DsButton(
                    text = stringResource(R.string.accounts_ui_cancel),
                    onClick = onDismiss,
                    kind = DsButtonKind.TEXT,
                    modifier = Modifier.align(Alignment.End)
                )
            }
        }
    }
}

@Composable
private fun SpeechModeOptionCard(
    title: String,
    subtitle: String,
    icon: ImageVector,
    onClick: () -> Unit
) {
    DsCompactRow(
        title = title,
        subtitle = subtitle,
        onClick = onClick,
        leading = {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.size(AntiGemDesign.iconSizes.lg)
            )
        }
    )
}
