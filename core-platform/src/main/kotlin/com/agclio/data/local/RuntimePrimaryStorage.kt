package com.agclio.data.local

import android.content.Context
import android.os.Environment
import java.io.File

/** Existing Android all-files authorization, exposed at the same primary
 * shared-storage guest location as Root Chroot. This is not App private HOME
 * and does not grant or impersonate any additional Android permissions. */
internal object RuntimePrimaryStorage {
    const val GUEST = "/mnt/android/sdcard"

    fun authorized(context: Context): PrimaryStorageMapping? {
        return mappingIfGranted(AppStoragePermissionManager.hasStoragePermission(context)) {
            Environment.getExternalStorageDirectory()
        }
    }

    internal fun mappingIfGranted(granted: Boolean, primaryRoot: () -> File): PrimaryStorageMapping? {
        if (!granted) return null
        return runCatching {
            val root = primaryRoot().canonicalFile
            if (root.isDirectory && root.canExecute()) PrimaryStorageMapping(root) else null
        }.getOrNull()
    }

    fun isGuestPath(path: String): Boolean = path == GUEST || path.startsWith("$GUEST/")
}

/** Pure mapping, tested with actual directories and symlinks. */
internal class PrimaryStorageMapping(private val root: File) {
    val binding: String get() = "${root.path}:${RuntimePrimaryStorage.GUEST}"

    fun hostPath(guest: String): File? {
        if (!RuntimePrimaryStorage.isGuestPath(guest) || guest.split('/').contains("..")) return null
        val suffix = guest.removePrefix(RuntimePrimaryStorage.GUEST).trimStart('/')
        return runCatching {
            File(root, suffix).canonicalFile.takeIf { it.toPath().startsWith(root.toPath()) }
        }.getOrNull()
    }

    fun guestPath(host: String): String? {
        val file = File(host)
        if (!file.isAbsolute || host.split('/').contains("..")) return null
        return runCatching {
            val path = file.canonicalFile.toPath()
            if (!path.startsWith(root.toPath())) null
            else root.toPath().relativize(path).toString().let {
                if (it.isEmpty()) RuntimePrimaryStorage.GUEST else "${RuntimePrimaryStorage.GUEST}/$it"
            }
        }.getOrNull()
    }
}
