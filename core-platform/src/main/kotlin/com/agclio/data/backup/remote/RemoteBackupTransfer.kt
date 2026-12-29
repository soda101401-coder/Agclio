package com.agclio.data.backup.remote

import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

class BackupSourceReadException(cause: Throwable? = null) : IOException("无法读取或复制所选文件", cause)
class BackupUploadException(cause: Throwable) : IOException("云端加密上传失败", cause)

/** One operation's transient data. No passphrase or source file is kept for retry. */
object RemoteBackupTransfer {
    suspend fun <T> run(passphrase: CharArray? = null, operation: (() -> Unit) -> T): Result<T> = try {
        withContext(Dispatchers.IO) {
            val context = currentCoroutineContext()
            try {
                context.ensureActive()
                val result = operation { context.ensureActive() }
                context.ensureActive()
                Result.success(result)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                context.ensureActive()
                Result.failure(failure)
            }
        }
    } finally {
        passphrase?.fill('\u0000')
    }

    suspend fun uploadSelected(
        storage: BackupRemoteStorage,
        scratchDir: File,
        passphrase: CharArray,
        displayName: () -> String?,
        openSource: () -> InputStream?,
    ): Result<String> = run(passphrase) { checkActive ->
        checkActive()
        check(scratchDir.isDirectory || scratchDir.mkdirs()) { "无法创建备份临时目录" }
        val source = File.createTempFile("src-", ".part", scratchDir)
        try {
            val name = try {
                displayName()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // DocumentsProvider metadata is optional. Read the bytes rather than guessing from URI paths.
                null
            }
            try {
                checkActive()
                val input = openSource() ?: throw BackupSourceReadException()
                input.use {
                    source.outputStream().use { output ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        while (true) {
                            checkActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            if (count > 0) output.write(buffer, 0, count)
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                throw BackupSourceReadException(failure)
            }
            checkActive()
            val remoteName = RemoteBackupFiles.encryptedUploadName(name, source)
            try {
                RemoteBackupStore.uploadEncrypted(storage, source, remoteName, passphrase, scratchDir, checkActive).getOrThrow()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                throw BackupUploadException(failure)
            }
        } finally {
            source.delete()
        }
    }
}
