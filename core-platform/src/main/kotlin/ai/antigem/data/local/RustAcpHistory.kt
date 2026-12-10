package ai.antigem.data.local

import android.content.Context
import org.json.JSONObject

object RustAcpHistory {
    suspend fun read(
        context: Context,
        runtime: RuntimeEnvironment,
        root: String,
        selected: String? = null,
        tasks: Boolean = false,
    ): JSONObject = RuntimeEnvironments.withUse(runtime) {
        val environment = when (runtime) {
            is RuntimeEnvironment.Termux -> "termux"
            is RuntimeEnvironment.IndependentLinux -> runtime.distro.container
            else -> error("AGY 原生记录所属运行环境不可用。")
        }
        LocalServerManager.ensureRustHost(context).call(
            "/api/local/acp/agy/history",
            JSONObject().put("root", root).put("selected", selected).put("tasks", tasks),
            timeoutSeconds = 20,
            headers = mapOf(
                "x-agclio-persistence-environment" to environment,
                "x-agclio-agent-profile" to AgentPersistentStorage.activeProfile(context),
            ),
        )
    }
}
