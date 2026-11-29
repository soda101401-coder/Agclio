package ai.antigem.data.local

import android.content.Context
import java.io.File

/** Reads the static Codex binary already installed by the earlier Rust preview. */
internal object LegacyCodexComponent {
    fun activeBinary(context: Context): File? = runCatching {
        val store = File(context.filesDir.canonicalFile, "components/codex/linux-arm64")
        val version = File(store, "active").readText().trim()
        require(version.matches(Regex("[0-9]+\\.[0-9]+\\.[0-9]+")))
        val release = File(store, version)
        val marker = File(release, ".agclio-source-sha256")
        require(marker.canonicalFile == marker.absoluteFile && marker.length() in 64L..65L &&
            marker.readText().trim().matches(Regex("[0-9a-f]{64}")))
        File(release, "codex").also(::checkStaticArm64)
    }.getOrNull()

    private fun checkStaticArm64(file: File) {
        val elf = RuntimeElf.read(file)
        require(file.canonicalFile == file.absoluteFile && file.canExecute() &&
            elf?.abi == "arm64-v8a" && elf.interpreter == null) { "Codex release is not a static ARM64 executable" }
    }
}
