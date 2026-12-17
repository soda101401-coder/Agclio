package ai.antigem.ui.components

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FileTypeIconColorTest {
    private val fallback = Color(0xFF777777)

    @Test fun stripsLineColFragmentAndQuerySuffixes() {
        for (isDark in listOf(false, true)) {
            val expectedKt = fileTypeIconColor("AppMotion.kt", isDir = false, isDark = isDark, fallback = fallback)
            assertNotEquals(fallback, expectedKt)
            assertEquals(expectedKt, fileTypeIconColor("AppMotion.kt:295", isDir = false, isDark = isDark, fallback = fallback))
            assertEquals(expectedKt, fileTypeIconColor("ChatScreen.kt:120:4", isDir = false, isDark = isDark, fallback = fallback))
            assertEquals(expectedKt, fileTypeIconColor("src/Main.kt#L12", isDir = false, isDark = isDark, fallback = fallback))
            assertEquals(expectedKt, fileTypeIconColor("src/Main.kt#L12-L24", isDir = false, isDark = isDark, fallback = fallback))
            assertEquals(expectedKt, fileTypeIconColor("src/Main.kt?foo=bar", isDir = false, isDark = isDark, fallback = fallback))
            assertEquals(expectedKt, fileTypeIconColor("src/Main.kt?foo=bar#L12", isDir = false, isDark = isDark, fallback = fallback))
            assertEquals(expectedKt, fileTypeIconColor("file:///workspace/src/Main.kt:128:24", isDir = false, isDark = isDark, fallback = fallback))
        }
    }

    @Test fun directoryColorAndDirectoryReferenceClassification() {
        for (isDark in listOf(false, true)) {
            val dirColor = fileTypeIconColor("/tmp/output/", isDir = true, isDark = isDark, fallback = fallback)
            assertNotEquals(fallback, dirColor)
        }
        assertTrue(isDirectoryReference("/tmp/output/"))
        assertTrue(isDirectoryReference("/opt/agclio/projects/Agclio-latest"))
        assertTrue(isDirectoryReference(".github"))
        assertFalse(isDirectoryReference(""))
        assertFalse(isDirectoryReference("AppMotion.kt:295"))
        assertFalse(isDirectoryReference("src/ChatScreen.kt:120:4"))
        assertFalse(isDirectoryReference("src/Dockerfile:12"))
        assertFalse(isDirectoryReference("src/Makefile:4:2"))
        assertFalse(isDirectoryReference("src/notes:42"))
    }

    @Test fun newlyAddedExtensionsResolveToSemanticTints() {
        val samplePaths = listOf(
            // PDF
            "report.pdf",
            "docs/SPEC.PDF",
            // APK / Android packages
            "app-release.apk",
            "bundle.aab",
            "classes.dex",
            // Archives
            "archive.zip",
            "backup.tar",
            "dump.gz",
            "pkg.tgz",
            "data.bz2",
            "image.xz",
            "bundle.7z",
            "files.rar",
            "library.jar",
            // Logs & diffs
            "build.log",
            "changes.diff",
            "fix.patch",
            // Video
            "demo.mp4",
            "clip.mkv",
            "capture.mov",
            "screen.webm",
            "sample.avi",
            // Audio
            "track.mp3",
            "voice.wav",
            "lossless.flac",
            "sound.ogg",
            "memo.m4a",
            "stream.aac",
            // Data / spreadsheets / docs
            "metrics.csv",
            "table.tsv",
            "budget.xlsx",
            "legacy.xls",
            "proposal.docx",
            "notes.doc",
            "deck.pptx",
            "slides.ppt",
            "schema.sql",
            "cache.db",
            "app.sqlite",
            // Additional code & config languages
            "App.swift",
            "main.dart",
            "App.vue",
            "Widget.svelte",
            "Rakefile.rb",
            "index.php",
            "init.lua",
            "build.zig",
            "api.proto",
            "app.dockerfile",
            "Dockerfile",
            "php.ini",
            "nginx.conf",
            ".env",
            "setup.cfg",
            "Cargo.lock"
        )
        for (isDark in listOf(false, true)) {
            for (path in samplePaths) {
                val color = fileTypeIconColor(path, isDir = false, isDark = isDark, fallback = fallback)
                assertNotEquals("Expected semantic tint for $path (isDark=$isDark)", fallback, color)
            }
            // Distinct media tints for image, video, and audio
            val imageColor = fileTypeIconColor("photo.png", isDir = false, isDark = isDark, fallback = fallback)
            val videoColor = fileTypeIconColor("demo.mp4", isDir = false, isDark = isDark, fallback = fallback)
            val audioColor = fileTypeIconColor("track.mp3", isDir = false, isDark = isDark, fallback = fallback)
            assertNotEquals(imageColor, videoColor)
            assertNotEquals(imageColor, audioColor)
            assertNotEquals(videoColor, audioColor)
        }
    }

    @Test fun unknownExtensionUsesFallback() {
        assertEquals(fallback, fileTypeIconColor("mystery.unknownext", isDir = false, isDark = false, fallback = fallback))
        assertEquals(fallback, fileTypeIconColor("/path/with.dot/README", isDir = false, isDark = true, fallback = fallback))
    }
}
