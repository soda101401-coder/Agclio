package ai.antigem.data.local

import android.content.Context
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.concurrent.CancellationException

private val sharedAgentPathKeys = setOf(
    "DSH_HOME", "CODEX_HOME", "CLAUDE_CONFIG_DIR", "PASEO_HOME", "CODEBUDDY_CONFIG_DIR",
    "OPENCODE_CONFIG", "XDG_CONFIG_HOME", "XDG_DATA_HOME", "XDG_STATE_HOME",
)

/** Explicit CLI homes survive the later request.environment overlay even if all
 * binds vanished. Never let those launches write into a private rootfs instead.
 * Keep the existing degraded path for plain shells and maintenance commands. */
internal inline fun RuntimeLaunchRequest.resolveLinuxAgentMounts(
    onDegraded: (Exception) -> Unit,
    prepare: () -> List<Pair<String, String>>,
): List<Pair<String, String>> = try {
    prepare()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Exception) {
    val root = AgentPersistentStorage.GUEST_AGENT_DATA
    if (environment.any { (key, value) ->
            key in sharedAgentPathKeys && (value == root || value.startsWith("$root/"))
        }) {
        throw IOException("Shared Agent storage unavailable", failure)
    }
    onDegraded(failure)
    emptyList()
}

internal fun RuntimeLaunchRequest.linuxAgentMounts(
    context: Context, distro: LinuxTerminalRuntime, root: File, activeProfile: String,
): List<Pair<String, String>> = resolveLinuxAgentMounts(
    onDegraded = { android.util.Log.w("LinuxEnvironmentManager", "Persistent agent volume setup degraded", it) },
) {
    val (dataRoot, cacheRoot) = AgentPersistentStorage.prepareForLinuxLaunch(context, distro, activeProfile)
    val agyGemini = AgentPersistentStorage.hostAgyGeminiDir(context, activeProfile)
    val qwenDir = AgentPersistentStorage.hostAgentDir(context, AgentPersistentStorage.AgentScope.QWEN, activeProfile)
    val kimiDir = AgentPersistentStorage.hostAgentDir(context, AgentPersistentStorage.AgentScope.KIMI, activeProfile)
    val sharedMemoryRoot = AgentPersistentStorage.hostMemoryRoot(context, activeProfile)
    // Ensure /root/.{gemini,qwen,kimi} and /root/.agclio/memory mountpoints exist before bind-mounting.
    LinuxRootfsIdentity.resolve(root, "/root")?.let { guestRootHome ->
        for (dotDir in listOf(".gemini", ".qwen", ".kimi", ".agclio", ".agclio/memory")) {
            val mountPoint = File(guestRootHome, dotDir)
            if (Files.notExists(mountPoint.toPath(), NOFOLLOW_LINKS)) mountPoint.mkdirs()
        }
    }
    listOf(
        dataRoot.absolutePath to AgentPersistentStorage.GUEST_AGENT_DATA,
        cacheRoot.absolutePath to AgentPersistentStorage.GUEST_AGENT_CACHE,
        agyGemini.absolutePath to "/root/.gemini",
        qwenDir.absolutePath to "/root/.qwen",
        kimiDir.absolutePath to "/root/.kimi",
        sharedMemoryRoot.absolutePath to "/root/.agclio/memory",
    )
}

internal fun linuxAgentEnvironment(activeProfile: String): Map<String, String> {
    val profileRoot = "${AgentPersistentStorage.GUEST_AGENT_DATA}/profiles/$activeProfile"
    return mapOf(
        "XDG_CONFIG_HOME" to "$profileRoot/xdg/config",
        "XDG_DATA_HOME" to "$profileRoot/xdg/data",
        "XDG_STATE_HOME" to "$profileRoot/xdg/state",
        "XDG_CACHE_HOME" to AgentPersistentStorage.GUEST_AGENT_CACHE,
        "CODEX_HOME" to "$profileRoot/codex",
        "CLAUDE_CONFIG_DIR" to "$profileRoot/claude",
        "DSH_HOME" to "$profileRoot/dsh",
        "PASEO_HOME" to "$profileRoot/paseo",
        "CODEBUDDY_CONFIG_DIR" to "$profileRoot/codebuddy",
        "GH_CONFIG_DIR" to "$profileRoot/xdg/config/gh",
        "GIT_CONFIG_GLOBAL" to "$profileRoot/xdg/config/git/config",
    )
}
