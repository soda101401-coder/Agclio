package com.agclio.core.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class VideoBrollFileAccessTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun registeredMediaUsesOnlyRegularFilesInTheStockCache() {
        val appFiles = temporary.newFolder("app-files")
        val stock = File(appFiles, VIDEO_BROLL_CACHE_DIRECTORY).apply { mkdir() }
        val photo = File(stock, "broll_pexels_p_123.jpg").apply { writeText("photo") }
        val video = File(stock, "broll_pexels_v_456.mp4").apply { writeText("video") }
        assertEquals(photo.canonicalFile, registeredBrollFile(appFiles, photo))
        assertEquals(video.canonicalFile, registeredBrollFile(appFiles, video))
        assertNull(registeredBrollFile(appFiles, File(stock, "broll_missing.jpg")))
        val unrelated = File(appFiles, photo.name).apply { writeText("other") }
        assertNull(registeredBrollFile(appFiles, unrelated))
        val outside = File(temporary.root, photo.name).apply { writeText("outside") }
        val alias = File(stock, "broll_link.jpg")
        Files.createSymbolicLink(alias.toPath(), outside.toPath())
        assertNull(registeredBrollFile(appFiles, alias))
    }

    @Test
    fun refusesStockCacheSymlinkToAnExternalDirectory() {
        val appFiles = temporary.newFolder("app-files")
        val external = temporary.newFolder("external")
        val photo = File(external, "broll_pexels_p_123.jpg").apply { writeText("outside") }
        val alias = File(appFiles, VIDEO_BROLL_CACHE_DIRECTORY)
        Files.createSymbolicLink(alias.toPath(), external.toPath())
        assertNull(registeredBrollFile(appFiles, File(alias, photo.name)))
    }
}
