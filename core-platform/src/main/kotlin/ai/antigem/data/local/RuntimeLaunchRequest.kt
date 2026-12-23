package ai.antigem.data.local

import java.io.File

/** Paths are interpreted by the selected runtime. A host workspace is an explicit mapping. */
data class RuntimeLaunchRequest(
    val argv: List<String>,
    val workingDirectory: String? = null,
    val environment: Map<String, String> = emptyMap(),
    val workspace: File? = null,
    val redirectErrorStream: Boolean = false,
    val owner: RuntimeExecutionOwner = RuntimeExecutionOwner(),
    val storageProfile: String? = null,
) {
    init {
        require(argv.isNotEmpty() && argv.first().isNotBlank() && argv.none { '\u0000' in it })
        require(workingDirectory == null || workingDirectory.startsWith("/") && '\u0000' !in workingDirectory)
        require(environment.all { (name, value) -> variable.matches(name) && '\u0000' !in value })
        require(workspace == null || workspace.isAbsolute)
    }

    private companion object {
        val variable = Regex("[A-Za-z_][A-Za-z0-9_]*")
    }
}
