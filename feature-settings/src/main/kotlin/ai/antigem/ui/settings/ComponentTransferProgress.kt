package ai.antigem.ui.settings

import ai.antigem.ui.designsystem.DsTransferProgress
import ai.antigem.ui.designsystem.dsTransferFraction
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

internal fun componentTransferFraction(downloaded: Long?, total: Long?): Float? =
    dsTransferFraction(downloaded, total)

/** Equal file weights. An unknown length contributes only after advancing to the next file. */
internal fun componentBatchFraction(part: Int, parts: Int, current: Float?): Float? {
    if (parts <= 1 || part !in 1..parts) return null
    return (part - 1 + (current ?: 0f)) / parts
}

/** Renders transfer data, never treating package-manager output or another stage as a percentage. */
@Composable
internal fun ComponentTransferProgress(
    label: String,
    modifier: Modifier = Modifier,
    downloaded: Long? = null,
    total: Long? = null,
    progress: Float? = null,
    processingLabel: String? = null,
    onCancel: (() -> Unit)? = null,
    cancelLabel: String? = null,
) {
    DsTransferProgress(
        label = label,
        modifier = modifier,
        downloadedBytes = downloaded,
        totalBytes = total,
        progress = progress,
        processingLabel = processingLabel,
        onCancel = onCancel,
        cancelLabel = cancelLabel,
    )
}
