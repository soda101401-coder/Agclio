package ai.antigem.data.ide

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Serializable
data class RunConfiguration(
    val name: String,
    val type: String = "terminal", // "terminal" or "webview"
    val command: String? = null,
    val file: String? = null,
    val cwd: String? = null,
    val env: Map<String, String>? = null,
    val args: List<String>? = null,
    val isDefault: Boolean = false
)

@Serializable
data class LaunchConfigFile(
    val version: String = "1.0",
    val configurations: List<RunConfiguration> = emptyList()
)

object RunConfigManager {
    /** The project's run commands, shared by the IDE's Run button, the Run panel and the agents. */
    const val PROJECT_FILE = ".agclio/run.json"
    /** Previous Agclio/AntiGem path; still read and carried over when [PROJECT_FILE] does not exist yet. */
    const val LEGACY_ANTIGEM_FILE = ".antigem/run.json"
    /** Where the IDE kept them before; still read when a project has no [PROJECT_FILE] yet. */
    const val LEGACY_FILE = ".ide/launch.json"
    /** Commands for any folder (Run panel → Global), in the app home. */
    const val GLOBAL_FILE = ".agclio/global-run.json"
    const val LEGACY_ANTIGEM_GLOBAL_FILE = ".antigem/global-run.json"

    private val projectFiles = listOf(PROJECT_FILE, LEGACY_ANTIGEM_FILE, LEGACY_FILE)

    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = true
        // run.json is edited by people and agents: leave unset fields out instead of writing "file": null
        explicitNulls = false
    }

    fun parseConfigurations(text: String): List<RunConfiguration> =
        json.decodeFromString<LaunchConfigFile>(text).configurations

    fun encodeConfigurations(configs: List<RunConfiguration>): String =
        json.encodeToString(LaunchConfigFile(version = "1.0", configurations = configs))

    /** The IDE and Run panel write the same project configuration, through the same file owner. */
    suspend fun addConfiguration(projectPath: String, config: RunConfiguration): Boolean {
        if (projectPath.isBlank()) return false
        val connection = ai.antigem.data.local.RustPublicServices.editorConnectionScope()
        val current = loadProject(projectPath)?.toMutableList() ?: return false
        if (connection != ai.antigem.data.local.RustPublicServices.editorConnectionScope()) return false
        current.removeAll { it.name.equals(config.name, ignoreCase = true) }
        current.add(config)
        return saveProject(projectPath, current)
    }

    // Shared/guest project paths (and remote projects) belong to the Rust file service.
    // Android-only external files retain the existing host filesystem path.
    private fun usesFileService(path: String): Boolean =
        ai.antigem.data.preferences.AuthPreferences.currentRemoteMode ||
            ai.antigem.data.local.RustPublicServices.isManagedFilePath(path)

    /** A text file's content, or null when it doesn't exist (or can't be read). */
    suspend fun readText(path: String): String? = withContext(Dispatchers.IO) {
        if (usesFileService(path)) {
            ai.antigem.data.daemon.IdeApiClient.readFile(path)
        } else {
            runCatching { File(path).takeIf { it.isFile }?.readText() }.getOrNull()
        }
    }

    suspend fun writeText(path: String, text: String): Boolean = withContext(Dispatchers.IO) {
        if (usesFileService(path)) {
            val parent = path.substringBeforeLast('/', "")
            if (parent.isNotEmpty()) ai.antigem.data.daemon.IdeApiClient.createFileOrDir(parent, isDir = true)
            ai.antigem.data.daemon.IdeApiClient.saveFileDetailed(path, text, force = true) is
                ai.antigem.data.daemon.FileSaveResult.Success
        } else {
            runCatching { File(path).apply { parentFile?.mkdirs() }.writeText(text) }.isSuccess
        }
    }

    /** Canonical command file first, then the existing legacy files.
     * Null means malformed or unreadable; never overwrite such a file as an empty configuration.
     */
    suspend fun loadProject(projectPath: String): List<RunConfiguration>? = withContext(Dispatchers.IO) {
        val text = if (usesFileService(projectPath)) {
            // The Rust file browser distinguishes a missing file from a failed read.
            // A 404-equivalent absence can use a legacy path; a failed connection cannot.
            val connection = ai.antigem.data.local.RustPublicServices.editorConnectionScope()
            val marker = ai.antigem.data.local.RustPublicServices.homeMutationMarker(listOf(projectPath))
            val root = ai.antigem.data.files.FileExplorerApi.listScoped(projectPath, connection, marker)
                .getOrNull() ?: return@withContext null
            var content: String? = null
            for (relative in projectFiles) {
                val (folder, name) = relative.split('/', limit = 2)
                val directory = root.entries.firstOrNull { it.name == folder && it.isDir } ?: continue
                val listing = ai.antigem.data.files.FileExplorerApi.listScoped(directory.path, connection, marker)
                    .getOrNull() ?: return@withContext null
                val file = listing.entries.firstOrNull { it.name == name } ?: continue
                if (file.isDir || connection != ai.antigem.data.local.RustPublicServices.editorConnectionScope()) {
                    return@withContext null
                }
                content = ai.antigem.data.daemon.IdeApiClient.readFile(file.path) ?: return@withContext null
                if (connection != ai.antigem.data.local.RustPublicServices.editorConnectionScope()) return@withContext null
                break
            }
            content
        } else {
            val file = projectFiles.firstNotNullOfOrNull { File(projectPath, it).takeIf(File::isFile) }
            if (file == null) null else runCatching { file.readText() }.getOrNull() ?: return@withContext null
        } ?: return@withContext emptyList()
        runCatching { parseConfigurations(text) }.getOrNull()
    }

    suspend fun saveProject(projectPath: String, configs: List<RunConfiguration>): Boolean =
        writeText("$projectPath/$PROJECT_FILE", encodeConfigurations(configs))

    private fun appHomeDir(context: android.content.Context) = File(context.filesDir, "home")

    private fun globalFile(context: android.content.Context) =
        File(appHomeDir(context), GLOBAL_FILE)

    suspend fun loadGlobal(context: android.content.Context): List<RunConfiguration> = withContext(Dispatchers.IO) {
        val home = appHomeDir(context)
        val file = listOf(File(home, GLOBAL_FILE), File(home, LEGACY_ANTIGEM_GLOBAL_FILE)).firstOrNull { it.isFile }
            ?: return@withContext emptyList()
        runCatching { parseConfigurations(file.readText()) }.getOrDefault(emptyList())
    }

    suspend fun saveGlobal(context: android.content.Context, configs: List<RunConfiguration>): Boolean = withContext(Dispatchers.IO) {
        runCatching { globalFile(context).apply { parentFile?.mkdirs() }.writeText(encodeConfigurations(configs)) }.isSuccess
    }


    /** Add literal arguments and environment values to an already resolved shell command. */
    fun commandWithOptions(command: String, args: List<String>?, env: Map<String, String>?): String {
        val withArgs = if (args.isNullOrEmpty()) command else command + " " + args.joinToString(" ") { shellQuote(it) }
        val exports = env.orEmpty().entries.joinToString("") { (k, v) -> "export $k=${shellQuote(v)}\n" }
        return exports + withArgs
    }

    fun resolveVariables(template: String, activeFilePath: String?, projectPath: String?): String {
        var resolved = template
        val activeFile = activeFilePath?.let { File(it) }

        val filePath = activeFile?.absolutePath ?: ""
        val fileBasename = activeFile?.name ?: ""
        val fileBasenameNoExt = activeFile?.nameWithoutExtension ?: ""
        val fileDirname = activeFile?.parentFile?.absolutePath ?: projectPath ?: ""
        val fileExt = activeFile?.extension?.let { if (it.isNotBlank()) ".$it" else "" } ?: ""
        val workspaceFolder = projectPath ?: fileDirname

        resolved = resolved.replace("\${file}", filePath)
        resolved = resolved.replace("\${fileBasename}", fileBasename)
        resolved = resolved.replace("\${fileBasenameNoExtension}", fileBasenameNoExt)
        resolved = resolved.replace("\${fileDirname}", fileDirname)
        resolved = resolved.replace("\${fileExt}", fileExt)
        resolved = resolved.replace("\${workspaceFolder}", workspaceFolder)

        return resolved
    }

    fun resolveWorkingDir(cwdTemplate: String?, activeFilePath: String?, projectPath: String?): String? {
        val cwd = cwdTemplate?.trim().orEmpty()
        if (cwd.isEmpty()) {
            return activeFilePath?.let { File(it).parentFile?.absolutePath } ?: projectPath
        }
        val resolved = resolveVariables(cwd, activeFilePath, projectPath)
        return when {
            projectPath.isNullOrBlank() || resolved.startsWith("/") || resolved.startsWith("~") -> resolved
            else -> projectPath.trimEnd('/') + "/" + resolved.removePrefix("./")
        }
    }

    fun getDefaultRunnerForFile(filePath: String, projectPath: String?): RunConfiguration? {
        val file = File(filePath)
        val ext = file.extension.lowercase()

        return when (ext) {
            "c" -> RunConfiguration(
                name = "Compile & Run C (${file.name})",
                type = "terminal",
                command = "mkdir -p \"\${TMPDIR:-\$PREFIX/tmp}\" && gcc -Wall -O2 \"\${file}\" -o \"\${TMPDIR:-\$PREFIX/tmp}/\${fileBasenameNoExtension}\" && \"\${TMPDIR:-\$PREFIX/tmp}/\${fileBasenameNoExtension}\"",
                cwd = "\${fileDirname}"
            )
            "cpp", "cc", "cxx", "c++" -> RunConfiguration(
                name = "Compile & Run C++ (${file.name})",
                type = "terminal",
                command = "mkdir -p \"\${TMPDIR:-\$PREFIX/tmp}\" && g++ -Wall -O2 \"\${file}\" -o \"\${TMPDIR:-\$PREFIX/tmp}/\${fileBasenameNoExtension}\" && \"\${TMPDIR:-\$PREFIX/tmp}/\${fileBasenameNoExtension}\"",
                cwd = "\${fileDirname}"
            )
            "py", "pyw" -> RunConfiguration(
                name = "Run Python (${file.name})",
                type = "terminal",
                command = "python3 \"\${file}\"",
                cwd = "\${fileDirname}"
            )
            "js", "mjs", "cjs" -> RunConfiguration(
                name = "Run Node.js (${file.name})",
                type = "terminal",
                command = "node \"\${file}\"",
                cwd = "\${fileDirname}"
            )
            "ts", "mts", "cts" -> RunConfiguration(
                name = "Run TypeScript (${file.name})",
                type = "terminal",
                command = "npx tsx \"\${file}\"",
                cwd = "\${fileDirname}"
            )
            "php" -> RunConfiguration(
                name = "Run PHP CLI (${file.name})",
                type = "terminal",
                command = "php \"\${file}\"",
                cwd = "\${fileDirname}"
            )
            "sh", "bash", "zsh" -> RunConfiguration(
                name = "Execute Shell Script (${file.name})",
                type = "terminal",
                command = "bash \"\${file}\"",
                cwd = "\${fileDirname}"
            )
            "rs" -> RunConfiguration(
                name = "Compile & Run Rust (${file.name})",
                type = "terminal",
                command = "mkdir -p \"\${TMPDIR:-\$PREFIX/tmp}\" && rustc \"\${file}\" -o \"\${TMPDIR:-\$PREFIX/tmp}/\${fileBasenameNoExtension}\" && \"\${TMPDIR:-\$PREFIX/tmp}/\${fileBasenameNoExtension}\"",
                cwd = "\${fileDirname}"
            )
            "go" -> RunConfiguration(
                name = "Run Go (${file.name})",
                type = "terminal",
                command = "go run \"\${file}\"",
                cwd = "\${fileDirname}"
            )
            "java" -> RunConfiguration(
                name = "Compile & Run Java (${file.name})",
                type = "terminal",
                command = "mkdir -p \"\${TMPDIR:-\$PREFIX/tmp}\" && javac -d \"\${TMPDIR:-\$PREFIX/tmp}\" \"\${file}\" && java -cp \"\${TMPDIR:-\$PREFIX/tmp}\" \"\${fileBasenameNoExtension}\"",
                cwd = "\${fileDirname}"
            )
            "kts" -> RunConfiguration(
                name = "Run Kotlin Script (${file.name})",
                type = "terminal",
                command = "kotlinc -script \"\${file}\"",
                cwd = "\${fileDirname}"
            )
            "rb" -> RunConfiguration(
                name = "Run Ruby (${file.name})",
                type = "terminal",
                command = "ruby \"\${file}\"",
                cwd = "\${fileDirname}"
            )
            "lua" -> RunConfiguration(
                name = "Run Lua (${file.name})",
                type = "terminal",
                command = "lua \"\${file}\"",
                cwd = "\${fileDirname}"
            )
            "r" -> RunConfiguration(
                name = "Run R Script (${file.name})",
                type = "terminal",
                command = "Rscript \"\${file}\"",
                cwd = "\${fileDirname}"
            )
            else -> null
        }
    }
}

internal fun shellQuote(s: String) = "'" + s.replace("'", "'\\''") + "'"
