package ai.antigem.data.local

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.junit.Assert.*
import org.junit.Test

/** Archive admission does not require Android or materialize any filesystem. */
class LinuxBackupTarTest {
    private fun archive(block: (TarArchiveOutputStream) -> Unit): ByteArray {
        val bytes = ByteArrayOutputStream()
        TarArchiveOutputStream(GZIPOutputStream(bytes), "UTF-8").use { tar ->
            tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
            tar.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX)
            tar.setAddPaxHeadersForNonAsciiNames(true)
            block(tar)
        }
        return bytes.toByteArray()
    }

    private fun TarArchiveOutputStream.entry(name: String, flag: Byte, data: ByteArray = byteArrayOf(), link: String = "") {
        val item = TarArchiveEntry(name, flag, true)
        item.size = data.size.toLong()
        if (link.isNotEmpty()) item.linkName = link
        putArchiveEntry(item)
        if (data.isNotEmpty()) write(data)
        closeArchiveEntry()
    }

    private fun inspect(data: ByteArray, entries: Int, bytes: Long) =
        LinuxBackupTar.inspect(ByteArrayInputStream(data), LinuxBackupTar.Count(entries, bytes), {}, {})

    @Test fun validatesNativePaxAndHardlinkInventory() {
        val name = "root/" + "文件".repeat(35)
        val data = archive { tar ->
            tar.entry("root/", TarConstants.LF_DIR)
            tar.entry(name, TarConstants.LF_NORMAL, byteArrayOf(1, 2, 3))
            tar.entry("root/second", TarConstants.LF_LINK, link = name)
            tar.entry("root/third", TarConstants.LF_SYMLINK, link = "/root/second")
        }
        assertEquals(LinuxBackupTar.Count(4, 3), inspect(data, 4, 3))
    }

    @Test fun rejectsTraversalAbsolutePathsAndGeneratedPaths() {
        for (name in listOf("../escape", "/etc/passwd", "opt/agclio/kernel-cli/payload", ".l2s/backing", "a/.proot.l2s.data")) {
            val data = archive { it.entry(name, TarConstants.LF_NORMAL, byteArrayOf(1)) }
            assertTrue(name, runCatching { inspect(data, 1, 1) }.isFailure)
        }
    }

    @Test fun rejectsSymlinkParentAndUnresolvedHardlink() {
        val symlink = archive { tar ->
            tar.entry("outside", TarConstants.LF_SYMLINK, link = "/data")
            tar.entry("outside/child", TarConstants.LF_NORMAL, byteArrayOf(1))
        }
        assertTrue(runCatching { inspect(symlink, 2, 1) }.isFailure)
        val hardlink = archive { it.entry("link", TarConstants.LF_LINK, link = "../host") }
        assertTrue(runCatching { inspect(hardlink, 1, 0) }.isFailure)
    }

    @Test fun rejectsInventoryMismatchDuplicateAndOversizedPax() {
        val normal = archive { it.entry("user", TarConstants.LF_NORMAL, byteArrayOf(1, 2)) }
        assertTrue(runCatching { inspect(normal, 1, 1) }.isFailure)
        assertTrue(runCatching { inspect(normal, 2, 2) }.isFailure)
        val duplicate = archive { tar ->
            tar.entry("user", TarConstants.LF_NORMAL)
            tar.entry("user", TarConstants.LF_NORMAL)
        }
        assertTrue(runCatching { inspect(duplicate, 2, 0) }.isFailure)
        val pax = archive { tar ->
            tar.entry("PaxHeader", TarConstants.LF_PAX_EXTENDED_HEADER_LC, ByteArray(16385))
            tar.entry("user", TarConstants.LF_NORMAL)
        }
        assertTrue(runCatching { inspect(pax, 1, 0) }.isFailure)
    }

    @Test fun rejectsUnsupportedSparseMetadataAndSpecialFile() {
        val data = archive { tar ->
            tar.entry("pipe", TarConstants.LF_FIFO)
        }
        assertTrue(runCatching { inspect(data, 1, 0) }.isFailure)
        assertTrue(runCatching { inspect(data, 1, LinuxBackupTar.MAX_BYTES + 1) }.isFailure)
    }
}
