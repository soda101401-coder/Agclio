package com.agclio.data.backup.remote

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class RemoteBackupTransferTest {
    private class MockStorage : BackupRemoteStorage {
        val objects = linkedMapOf<String, ByteArray>()
        var calls = 0
        var fail = false
        override fun upload(name: String, source: File): Result<Unit> {
            calls++
            if (fail) return Result.failure(IOException("synthetic-private-password"))
            objects[name] = source.readBytes()
            return Result.success(Unit)
        }
        override fun testConnection() = Result.success(Unit)
        override fun list() = Result.success(emptyList<RemoteBackupItem>())
        override fun download(name: String, target: File) = runCatching {
            target.writeBytes(objects.getValue(name))
        }
        override fun download(item: RemoteBackupItem, target: File) = download(item.remoteId, target)
        override fun delete(name: String) = Result.failure<Unit>(UnsupportedOperationException())
        override fun delete(item: RemoteBackupItem) = delete(item.name)
    }

    private fun password() = "test-secret-123".toCharArray()
    private fun assertWiped(chars: CharArray) = assertTrue(chars.all { it == '\u0000' })
    private fun root() = Files.createTempDirectory("backup-transfer-").toFile()

    @Test fun safFailureAndNetworkFailureLeaveNoPlainOrEncryptedScratchAndRetryWorks() = runBlocking {
        val dir = root()
        try {
            val storage = MockStorage()
            val badRead = password()
            val failed = RemoteBackupTransfer.uploadSelected(storage, dir, badRead, { "notes.txt" }, {
                object : InputStream() {
                    override fun read(): Int = throw IOException("synthetic-private-source")
                }
            })
            assertTrue(failed.exceptionOrNull() is BackupSourceReadException)
            assertFalse(failed.exceptionOrNull()!!.message!!.contains("synthetic-private"))
            assertEquals(0, storage.calls)
            assertWiped(badRead)
            assertTrue(dir.listFiles().orEmpty().isEmpty())
            val failedUpload = password()
            storage.fail = true
            val network = RemoteBackupTransfer.uploadSelected(storage, dir, failedUpload, { "notes.txt" },
                { ByteArrayInputStream("original".toByteArray()) })
            assertTrue(network.exceptionOrNull() is BackupUploadException)
            assertFalse(network.exceptionOrNull()!!.message!!.contains("synthetic-private"))
            assertWiped(failedUpload)
            assertTrue(dir.listFiles().orEmpty().isEmpty())
            storage.fail = false
            val retry = password()
            val result = RemoteBackupTransfer.uploadSelected(storage, dir, retry, { "notes.txt" },
                { ByteArrayInputStream("original".toByteArray()) })
            assertTrue(result.isSuccess)
            assertEquals(2, storage.calls)
            assertWiped(retry)
            assertTrue(dir.listFiles().orEmpty().isEmpty())
        } finally { dir.deleteRecursively() }
    }

    @Test fun cancellationDuringCopyDoesNotStartRemoteUploadAndWipesSecrets() = runBlocking {
        val dir = root()
        try {
            val storage = MockStorage()
            val chars = password()
            val started = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val job = launch {
                RemoteBackupTransfer.uploadSelected(storage, dir, chars, { "cancel.zip" }, {
                    object : InputStream() {
                        override fun read(): Int {
                            started.complete(Unit)
                            check(release.await(5, TimeUnit.SECONDS))
                            return -1
                        }
                    }
                })
                fail("Cancellation must not become a success or ordinary failure result")
            }
            started.await()
            job.cancel()
            release.countDown()
            job.join()
            assertTrue(job.isCancelled)
            assertEquals(0, storage.calls)
            assertWiped(chars)
            assertTrue(dir.listFiles().orEmpty().isEmpty())
        } finally { dir.deleteRecursively() }
    }

    @Test fun encryptionCheckpointAbortsBeforeNetworkAndCleansCiphertext() {
        val dir = root()
        try {
            val scratch = File(dir, "scratch")
            val source = File(dir, "source").apply { writeBytes(ByteArray(600_000)) }
            val storage = MockStorage()
            var checks = 0
            try {
                RemoteBackupStore.uploadEncrypted(storage, source, "safe.test.agclbk", password(), scratch) {
                    if (++checks >= 4) throw CancellationException("fixture")
                }
                fail("Cancellation must propagate")
            } catch (_: CancellationException) { }
            assertEquals(0, storage.calls)
            assertTrue(scratch.listFiles().orEmpty().isEmpty())
        } finally { dir.deleteRecursively() }
    }

    @Test fun uploadedZipTarGzipAndAnyBytesKeepOriginalNamesAndContents() = runBlocking {
        val dir = root()
        try {
            val scratch = File(dir, "scratch")
            val storage = MockStorage()
            val zip = File(dir, "source.zip").apply {
                ZipOutputStream(outputStream()).use { out ->
                    out.putNextEntry(ZipEntry("hello.txt"))
                    out.write("zip content".toByteArray())
                    out.closeEntry()
                }
            }
            val tar = File(dir, "source.tar.gz").apply {
                GZIPOutputStream(outputStream()).use { out -> out.write(tarFixture()) }
            }
            val arbitrary = File(dir, "other").apply { writeBytes(byteArrayOf(0, 91, 7, 100)) }
            for ((name, source) in listOf("草稿.zip" to zip, "project.tar.gz" to tar, "memo.agclbk" to arbitrary)) {
                val chars = password()
                val result = RemoteBackupTransfer.uploadSelected(storage, scratch, chars, { name }, { source.inputStream() }).getOrThrow()
                assertWiped(chars)
                val encrypted = storage.objects.getValue(result)
                val item = RemoteBackupItem(result, encrypted.size.toLong(), 0L, result)
                val decryptPass = password()
                val decrypted = RemoteBackupTransfer.run(decryptPass) { checkActive ->
                    RemoteBackupStore.downloadAndDecryptIntoDirectory(storage, item, File(dir, "restore"),
                        decryptPass, scratch, checkActive).getOrThrow()
                }.getOrThrow()
                assertWiped(decryptPass)
                assertArrayEquals(source.readBytes(), decrypted.readBytes())
                assertEquals(name, RemoteBackupFiles.displayName(result))
                assertEquals(name, RemoteBackupFiles.restoredName(result, decrypted, true))
                assertEquals(name, decrypted.name)
            }
            assertTrue(scratch.listFiles().orEmpty().isEmpty())
            val old = "agclio-20261229-123456.tar.gz.agclbk"
            assertEquals("agclio-20261229-123456.zip", RemoteBackupFiles.restoredName(old, zip, true))
            assertEquals("agclio-20261229-123456.tar.gz", RemoteBackupFiles.restoredName(old, tar, true))
            assertEquals("agclio-20261229-123456.bin", RemoteBackupFiles.restoredName(old, arbitrary, true))
            assertEquals(old, RemoteBackupFiles.restoredName(old, zip, false))
            val first = RemoteBackupFiles.encryptedUploadName("same.zip", zip)
            val second = RemoteBackupFiles.encryptedUploadName("same.zip", zip)
            assertNotEquals(first, second)
            assertEquals("unnamed.zip", RemoteBackupFiles.restoredName(RemoteBackupFiles.encryptedUploadName(null, zip), zip, true))
        } finally { dir.deleteRecursively() }
    }

    @Test fun encryptedHeaderWithoutSuffixRequestsPassphraseAndRetriesSameNativeObject() = runBlocking {
        val dir = root()
        try {
            val storage = MockStorage()
            val scratch = File(dir, "scratch")
            val restore = File(dir, "restore")
            val source = File(dir, "source").apply { writeBytes("selected exact bytes".toByteArray()) }
            val ciphertext = File(dir, "selected").also { BackupCrypto.encryptFile(source, it, password()) }
            storage.objects["native-selected"] = ciphertext.readBytes()
            storage.objects["same-name-on-another-id"] = "wrong bytes".toByteArray()
            val selected = RemoteBackupItem("same-name.bin", ciphertext.length(), 0L, "native-selected")
            val first = RemoteBackupTransfer.run(charArrayOf()) { active ->
                RemoteBackupStore.downloadAndDecryptIntoDirectory(storage, selected, restore, charArrayOf(), scratch, active).getOrThrow()
            }
            assertTrue(first.exceptionOrNull() is BackupPassphraseRequiredException)
            assertTrue(scratch.listFiles().orEmpty().isEmpty())
            assertTrue(restore.listFiles().orEmpty().isEmpty())
            val chars = password()
            val second = RemoteBackupTransfer.run(chars) { active ->
                RemoteBackupStore.downloadAndDecryptIntoDirectory(storage, selected, restore, chars, scratch, active).getOrThrow()
            }.getOrThrow()
            assertEquals("same-name.bin", second.name)
            assertArrayEquals(source.readBytes(), second.readBytes())
            assertWiped(chars)
            assertTrue(scratch.listFiles().orEmpty().isEmpty())
        } finally { dir.deleteRecursively() }
    }

    private fun tarFixture(): ByteArray {
        val header = ByteArray(512)
        fun put(offset: Int, value: String) = value.toByteArray(Charsets.US_ASCII).copyInto(header, offset)
        put(0, "hello.txt"); put(100, "0000644"); put(108, "0000000"); put(116, "0000000")
        put(124, "00000000000"); put(136, "00000000000"); put(148, "        "); put(156, "0")
        put(257, "ustar"); put(263, "00")
        val checksum = header.sumOf { it.toInt() and 0xff }
        put(148, checksum.toString(8).padStart(6, '0') + "\u0000 ")
        return header + ByteArray(1024)
    }
}
