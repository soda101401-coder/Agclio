package ai.antigem.ui.components

import android.content.Context
import android.net.Uri
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Only supplied by the owning transcript / Android host after resolving a delivery receipt. */
class VerifiedDeliveryFile(
    val uri: Uri,
    val mimeType: String,
    private val size: Long?,
    val isCurrent: () -> Boolean,
) {
    internal suspend fun save(context: Context, name: String): SavedArtifactDownload? = withContext(Dispatchers.IO) {
        if (!isCurrent() || uri.scheme != "content") return@withContext null
        val written = writePublicDownload(context, name, mimeType, beforePublish = {
            if (!isCurrent()) throw IOException("File receipt changed")
        }) { output ->
            val input = context.contentResolver.openInputStream(uri) ?: throw IOException("File unavailable")
            val length = input.use { it.copyTo(output) }
            if (size != null && length != size) throw IOException("File changed while saving")
        } ?: return@withContext null
        SavedArtifactDownload(written.uri, mimeType, written.displayName)
    }
}
