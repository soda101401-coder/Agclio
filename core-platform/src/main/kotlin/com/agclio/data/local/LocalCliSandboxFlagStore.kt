package com.agclio.data.local

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/** One atomic host-owned launch intent per CLI. Readers in :runtime never use
 * SharedPreferences' cross-process cache; missing files retain legacy intent. */
internal class LocalCliSandboxFlagStore(private val directory: File) {
    private fun path(agent: LocalCliSandboxAgent) = File(directory, "${agent.key}.flag").toPath()

    fun read(agent: LocalCliSandboxAgent, legacy: () -> Boolean): Boolean {
        val path = path(agent)
        if (!Files.exists(path, NOFOLLOW_LINKS)) return legacy()
        check(Files.isRegularFile(path, NOFOLLOW_LINKS)) { "Invalid CLI sandbox launch setting" }
        return Files.newInputStream(path, NOFOLLOW_LINKS).use { input ->
            when (input.readNBytes(3).decodeToString()) {
                "1\n" -> true
                "0\n" -> false
                else -> error("Invalid CLI sandbox launch setting")
            }
        }
    }

    fun write(agent: LocalCliSandboxAgent, enabled: Boolean) {
        check(directory.isDirectory || directory.mkdirs()) { "Cannot save CLI sandbox launch setting" }
        check(directory.canonicalFile == directory.absoluteFile) { "CLI sandbox launch directory is redirected" }
        val temp = Files.createTempFile(directory.toPath(), ".sandbox-", ".tmp")
        try {
            FileOutputStream(temp.toFile()).use {
                it.write(if (enabled) byteArrayOf(49, 10) else byteArrayOf(48, 10))
                it.fd.sync()
            }
            Files.move(temp, path(agent), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
    }
}
