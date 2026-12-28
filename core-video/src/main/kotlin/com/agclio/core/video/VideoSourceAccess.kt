package com.agclio.core.video
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import java.io.File

/** One source authority for export and frame extraction. */
internal object VideoSourceAccess {
    fun authorized(context: Context, raw: String?): Uri {
        val uri = Uri.parse(requireNotNull(raw) { "视频工程没有源文件 URI" })
        when (uri.scheme) {
            "content" -> {
                val granted = context.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission } ||
                    context.checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION) ==
                    PackageManager.PERMISSION_GRANTED
                check(granted) { "源视频访问授权已失效，请重新选择源文件" }
            }
            "file" -> {
                val file = File(requireNotNull(uri.path)).canonicalFile
                val imports = listOf(File(context.filesDir, "video_imports"), File(context.cacheDir, "video_imports"))
                check(imports.any { file.toPath().startsWith(it.canonicalFile.toPath()) } && file.isFile) {
                    "源视频不是已导入的本地文件或已不存在"
                }
                return Uri.fromFile(file)
            }
            else -> error("视频工程必须引用已授权的本地源文件")
        }
        return uri
    }
}
