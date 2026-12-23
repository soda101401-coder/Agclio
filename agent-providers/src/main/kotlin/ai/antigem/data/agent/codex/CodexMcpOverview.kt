package ai.antigem.data.agent.codex

import ai.antigem.data.agent.opencode.o
import ai.antigem.data.agent.opencode.obj
import ai.antigem.data.local.RustCodexRuntime
import kotlinx.coroutines.CancellationException

internal suspend fun CodexSessionFacade.mcpServerNamesImpl(): Result<Set<String>> = runCatching {
    val target = mcpSettingsTarget()
    readCodexMcpOverview(
        remote = target.startsWith("remote:"),
        existingLocalBinding = { RustCodexRuntime.existingBinding(application, target) },
    ) { binding ->
        checkMcpSettingsBinding(binding, target)
        val config = client.readMcpOverviewConfig(binding).getOrThrow().obj()
        checkMcpSettingsBinding(binding, target)
        config.o("config").o("mcp_servers")?.keys.orEmpty()
    }
}.onFailure { if (it is CancellationException) throw it }

/** No badge is needed when the local CLI is idle; remote settings still read their existing service. */
internal suspend fun <Binding : Any> readCodexMcpOverview(
    remote: Boolean,
    existingLocalBinding: () -> Binding?,
    read: suspend (Binding?) -> Set<String>,
): Set<String> {
    val binding = if (remote) null else existingLocalBinding() ?: return emptySet()
    return read(binding)
}
