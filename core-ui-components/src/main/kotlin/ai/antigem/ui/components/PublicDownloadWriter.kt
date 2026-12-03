package ai.antigem.ui.components

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.io.IOException
import java.io.OutputStream

/** Publish a Downloads item only after its contents have been written successfully. */
internal inline fun writePublicDownload(
    context: Context,
    fileName: String,
    mimeType: String,
    export: Boolean = false,
    beforePublish: () -> Unit = {},
    write: (OutputStream) -> Unit
): Uri? {
    val resolver = context.contentResolver
    val values = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
        put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
        put(MediaStore.MediaColumns.RELATIVE_PATH,
            "${Environment.DIRECTORY_DOWNLOADS}/AntiGem" + if (export) "/Exports" else "")
        put(MediaStore.MediaColumns.IS_PENDING, 1)
    }
    val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    val item = resolver.insert(collection, values) ?: return null
    var published = false
    try {
        val output = resolver.openOutputStream(item) ?: throw IOException("Cannot open download")
        output.use { write(it) }
        beforePublish()
        values.clear()
        values.put(MediaStore.MediaColumns.IS_PENDING, 0)
        if (resolver.update(item, values, null, null) != 1) throw IOException("Cannot publish download")
        published = true
        return item
    } finally {
        if (!published) runCatching { resolver.delete(item, null, null) }
    }
}

/** Open an already published Downloads URI with the caller's existing viewer policy. */
internal fun openPublicDownload(
    context: Context,
    uri: Uri,
    mimeType: String,
    chooserTitle: String,
    chooserNewTask: Boolean = false
) {
    val intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, mimeType)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    val chooser = Intent.createChooser(intent, chooserTitle)
    if (chooserNewTask) chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    context.startActivity(chooser)
}
