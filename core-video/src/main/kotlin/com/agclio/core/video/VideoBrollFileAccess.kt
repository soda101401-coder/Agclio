package com.agclio.core.video

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

internal const val VIDEO_BROLL_CACHE_DIRECTORY = "video-broll"

/** Only the picker-owned files registered by the current export plan qualify for this path. */
internal fun registeredBrollFile(appFilesDir: File, candidate: File): File? {
    if (!candidate.isAbsolute || !candidate.name.startsWith("broll_") ||
        (candidate.extension != "jpg" && candidate.extension != "mp4")
    ) return null

    val cache = File(appFilesDir.canonicalFile, VIDEO_BROLL_CACHE_DIRECTORY)
    if (candidate.parentFile?.canonicalFile != cache || Files.isSymbolicLink(cache.toPath())) return null

    return File(cache, candidate.name).takeIf { Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS) }
}
