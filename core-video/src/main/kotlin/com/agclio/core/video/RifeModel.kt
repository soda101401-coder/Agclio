package com.agclio.core.video

import android.content.Context
import com.agclio.data.local.SharedHttpClient
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Request

/** Download only when an eligible export requests interpolation. Keep model files out of backups. */
internal object RifeModel {
    private const val REVISION = "a7532fc3f9f8f008cd6eecd6f2ffe2a9698e0cf7"
    private const val ROOT = "https://raw.githubusercontent.com/nihui/rife-ncnn-vulkan/$REVISION/models/rife-v4.6"
    private val mutex = Mutex()
    private val client by lazy {
        SharedHttpClient.root.newBuilder().callTimeout(3, TimeUnit.MINUTES).build()
    }

    suspend fun prepare(context: Context): File = withContext(Dispatchers.IO) {
        mutex.withLock {
            val dir = File(context.noBackupFilesDir, "rife/$REVISION")
            check(dir.isDirectory || dir.mkdirs()) { "无法创建补帧模型目录" }
            install(dir, "flownet.param", 16532, "724569596bcd1e7b9fa50455c604777ebed99746d2ef40aa86e31b5725f1053c")
            install(dir, "flownet.bin", 10614320, "f334ed2260149ce0188a6dcf049844e8b0cdd912e01cbcfb63553157d2508958")
            dir
        }
    }

    private suspend fun install(dir: File, name: String, length: Long, hash: String) {
        val dest = File(dir, name)
        if (dest.isFile && dest.length() == length && digest(dest) == hash) return
        val tmp = File.createTempFile(name, ".part", dir)
        try {
            val request = Request.Builder().url("$ROOT/$name").build()
            client.newCall(request).execute().use { response ->
                check(response.isSuccessful) { "补帧模型下载失败 HTTP ${response.code}" }
                val source = requireNotNull(response.body).byteStream()
                tmp.outputStream().use { sink ->
                    val bytes = ByteArray(65536)
                    var received = 0L
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = source.read(bytes)
                        if (n < 0) break
                        received += n
                        check(received <= length) { "补帧模型大小异常" }
                        sink.write(bytes, 0, n)
                    }
                }
            }
            check(tmp.length() == length && digest(tmp) == hash) { "补帧模型校验失败，请重试" }
            check(tmp.renameTo(dest)) { "无法保存补帧模型" }
        } finally {
            tmp.delete()
        }
    }

    private fun digest(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { stream ->
            val bytes = ByteArray(65536)
            while (true) {
                val n = stream.read(bytes)
                if (n < 0) break
                digest.update(bytes, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
