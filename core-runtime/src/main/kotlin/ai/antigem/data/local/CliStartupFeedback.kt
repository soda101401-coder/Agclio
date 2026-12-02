package ai.antigem.data.local

import java.io.InputStream
import java.util.Locale

/** Extract useful failure causes from already available CLI output.
 * Only fixed labels leave this object: no raw credentials, paths or OAuth URLs. */
internal class CliStartupFeedback {
    @Volatile private var reason: String? = null

    fun summary(): String? = reason

    internal fun accept(line: String) {
        val text = line.lowercase(Locale.ROOT)
        val cause = when {
            "address already in use" in text || "eaddrinuse" in text -> "监听端口已被占用"
            "cannot open shared object file" in text || "error while loading shared libraries" in text ||
                "cannot link executable" in text || "ld-linux" in text && "not found" in text -> "动态加载器或共享库不可用"
            "exec format error" in text || "enoexec" in text -> "可执行文件格式或 ABI 不兼容"
            "permission denied" in text || "eacces" in text -> "文件或进程访问被拒绝"
            "read-only file system" in text || "erofs" in text -> "文件系统只读"
            "no space left on device" in text || "enospc" in text -> "存储空间不足"
            "certificate verify failed" in text || "unable to verify the first certificate" in text ||
                "self signed certificate" in text || "unknown certificate authority" in text -> "TLS 证书验证失败"
            "enotfound" in text || "eai_again" in text || "temporary failure in name resolution" in text ||
                "no such host" in text -> "DNS 域名解析失败"
            "network is unreachable" in text || "enetunreach" in text -> "网络不可达"
            "connection refused" in text || "econnrefused" in text -> "连接被拒绝"
            "no such file or directory" in text || "enoent" in text -> "运行所需文件不存在"
            "invalid config" in text || "failed to parse config" in text -> "CLI 配置无效"
            "illegal instruction" in text || "sigill" in text -> "CPU 指令不兼容"
            "segmentation fault" in text || "sigsegv" in text -> "CLI 进程发生段错误"
            else -> null
        }
        if (cause != null) reason = cause
    }

    fun drain(input: InputStream) {
        val chunk = ByteArray(4096)
        val line = ByteArray(16384)
        var size = 0
        var oversized = false
        fun finish() {
            if (!oversized && size > 0) accept(String(line, 0, size, Charsets.UTF_8))
            size = 0
            oversized = false
        }
        while (true) {
            val count = input.read(chunk)
            if (count < 0) break
            for (index in 0 until count) {
                val byte = chunk[index]
                if (byte == 10.toByte()) finish()
                else if (!oversized) {
                    if (size == line.size) oversized = true
                    else line[size++] = byte
                }
            }
        }
        finish()
    }
}
