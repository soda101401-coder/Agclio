package ai.antigem.data.local

import android.content.Context
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/** Existing private PATH mount shared by the three independent Linux executors. */
internal object LinuxGuestBin {
    fun directory(context: Context, distro: LinuxTerminalRuntime): File {
        val dir = File(context.filesDir, "linux-browser/" + distro.container)
        Files.createDirectories(dir.toPath())
        return dir
    }

    fun install(dir: File, name: String, bytes: ByteArray) {
        val file = File(dir, name)
        if (Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) && file.canExecute() &&
            file.length() == bytes.size.toLong() &&
            runCatching { file.readBytes().contentEquals(bytes) }.getOrDefault(false)) return
        val stage = Files.createTempFile(dir.toPath(), ".tool-", ".tmp")
        try {
            Files.write(stage, bytes)
            check(stage.toFile().setExecutable(true, true))
            Files.move(stage, file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(stage)
        }
    }
}
