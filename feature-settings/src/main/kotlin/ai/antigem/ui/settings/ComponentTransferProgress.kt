package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.ui.designsystem.DsIndeterminateProgress
import ai.antigem.ui.designsystem.DsProgress
import android.text.format.Formatter
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource

internal fun componentTransferFraction(downloaded: Long?, total: Long?): Float? {
    if (downloaded == null || total == null || downloaded <= 0L || total < downloaded) return null
    return (downloaded.toDouble() / total.toDouble()).toFloat()
}

/** Renders transfer data, never treating package-manager output or another stage as a percentage. */
@Composable
internal fun ComponentTransferProgress(
    label: String,
    modifier: Modifier = Modifier,
    downloaded: Long? = null,
    total: Long? = null,
    processingLabel: String? = null,
) {
    val context = LocalContext.current
    val fraction = if (processingLabel == null) componentTransferFraction(downloaded, total) else null
    if (fraction != null && downloaded != null && total != null) {
        DsProgress(
            progress = fraction,
            label = stringResource(
                R.string.component_transfer_bytes,
                Formatter.formatFileSize(context, downloaded),
                Formatter.formatFileSize(context, total)
            ),
            modifier = modifier.fillMaxWidth(),
            showPercent = true
        )
    } else {
        val text = processingLabel ?: downloaded?.takeIf { it > 0L }?.let {
            stringResource(R.string.component_transfer_received, Formatter.formatFileSize(context, it))
        } ?: label
        DsIndeterminateProgress(text, modifier = modifier.fillMaxWidth())
    }
}
