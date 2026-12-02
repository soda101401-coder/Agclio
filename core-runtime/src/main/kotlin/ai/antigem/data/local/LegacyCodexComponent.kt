package ai.antigem.data.local

import java.io.File

/** Validates the flat static Codex executable used by earlier installations. */
internal object LegacyCodexComponent {
    fun isStaticArm64(file: File): Boolean {
        if (!file.isFile || !file.canExecute() || file.canonicalFile != file.absoluteFile) return false
        val elf = RuntimeElf.read(file)
        return elf?.abi == "arm64-v8a" && elf.interpreter == null
    }
}
