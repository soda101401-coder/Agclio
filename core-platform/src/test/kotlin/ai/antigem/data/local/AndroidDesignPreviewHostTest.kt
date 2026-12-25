package ai.antigem.data.local

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SecureDirectoryStream
import java.nio.file.attribute.BasicFileAttributeView
import org.junit.Assert.*
import org.junit.Test

class AndroidDesignPreviewHostTest {
    @Test fun verifiesRendererPathsAndNeverFollowsArtifactsOutsideTheStage() {
        val base = Files.createTempDirectory("compose-preview-host")
        try {
            val dir = Files.createDirectory(base.resolve("stage"))
            val other = Files.writeString(base.resolve("confidential"), "private")
            Files.writeString(dir.resolve("frame.png"), "frame")
            Files.createSymbolicLink(dir.resolve("escaped"), other)
            assertEquals(listOf("frame.png"), AndroidDesignPreviewHost.artifactPath("/tmp/stage/frame.png", "/tmp/stage"))
            assertTrue(runCatching { AndroidDesignPreviewHost.artifactPath("/tmp/stage2/frame.png", "/tmp/stage") }.isFailure)
            assertTrue(runCatching { AndroidDesignPreviewHost.artifactPath("../confidential", "/tmp/stage") }.isFailure)
            Files.newDirectoryStream(dir).use { handle ->
                val pinned = handle as SecureDirectoryStream<Path>
                assertEquals("frame", AndroidDesignPreviewHost.readArtifact(pinned, listOf("frame.png")).decodeToString())
                assertTrue(runCatching { AndroidDesignPreviewHost.readArtifact(pinned, listOf("escaped")) }.isFailure)
            }
            Files.newDirectoryStream(base).use { handle ->
                val pinned = handle as SecureDirectoryStream<Path>
                val name = Path.of("stage")
                val original = pinned.getFileAttributeView(name, BasicFileAttributeView::class.java,
                    LinkOption.NOFOLLOW_LINKS).readAttributes().fileKey()
                Files.move(dir, base.resolve("old"))
                Files.createDirectory(dir)
                Files.writeString(dir.resolve("keep"), "replacement")
                AndroidDesignPreviewHost.removeStage(pinned, name, original)
                assertTrue(Files.exists(dir.resolve("keep")))
                AndroidDesignPreviewHost.removeStage(pinned, Path.of("old"), original)
                assertFalse(Files.exists(base.resolve("old")))
                assertEquals("private", Files.readString(other))
            }
        } finally {
            base.toFile().deleteRecursively()
        }
    }
}
