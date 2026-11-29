package ai.antigem.data.agent.codex

import ai.antigem.data.agent.opencode.str
import ai.antigem.data.local.RuntimeLaunchRequest
import ai.antigem.data.local.RustCodexRuntime
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

/** Runs the official Cloud CLI with the same binary, account and environment as local Codex. */
internal object LocalCodexCloud {
    private const val OUTPUT_LIMIT = 2 * 1024 * 1024

    suspend fun execute(binding: RustCodexRuntime.Binding, body: JsonObject): CodexCloudResult {
        val operation = body.str("operation").orEmpty()
        val attempt = body["attempt"]?.jsonPrimitive?.intOrNull ?: 0
        require(attempt in 0..4) { "Invalid Cloud attempt" }

        fun argument(name: String, limit: Int, required: Boolean = false): String {
            val value = body.str(name).orEmpty()
            require((value.isNotEmpty() || !required) && value.encodeToByteArray().size <= limit &&
                !value.startsWith("-") && value.none { it == '\u0000' || it == '\r' || it == '\n' }) {
                "Invalid Cloud $name"
            }
            return value
        }

        val args = buildList {
            add("cloud")
            when (operation) {
                "list" -> {
                    addAll(listOf("list", "--json", "--limit", "20"))
                    argument("cursor", 4096).takeIf { it.isNotEmpty() }?.let { addAll(listOf("--cursor", it)) }
                }
                "submit" -> {
                    val prompt = body.str("prompt").orEmpty()
                    require(prompt.isNotBlank() && prompt.encodeToByteArray().size <= 65536 && '\u0000' !in prompt) {
                        "Invalid Cloud prompt"
                    }
                    addAll(listOf("exec", "--env", argument("environment", 512, required = true), "--attempts", "1"))
                    argument("branch", 512).takeIf { it.isNotEmpty() }?.let { addAll(listOf("--branch", it)) }
                    addAll(listOf("--", prompt))
                }
                "status", "diff", "apply" -> {
                    add(if (operation == "apply") "diff" else operation)
                    add(argument("task_id", 512, required = true))
                    if (operation != "status" && attempt > 0) addAll(listOf("--attempt", attempt.toString()))
                }
                else -> error("Unknown Codex Cloud operation")
            }
        }

        val workspace = body.str("workspace").orEmpty()
        val expected = body.str("digest").orEmpty()
        require(workspace.isEmpty() || workspace.startsWith("/") && '\u0000' !in workspace) { "Absolute workspace required" }
        if (operation == "apply") {
            require(attempt > 0 && workspace.isNotEmpty() && expected.matches(Regex("[0-9a-f]{64}"))) {
                "Review a specific attempt and select a repository first"
            }
        }
        val cwd = workspace.ifBlank { binding.runtime.homePath }
        return withTimeoutOrNull(90_000) {
            val result = run(binding, listOf(binding.executable) + args, cwd)
            when {
                result.exitCode != 0 -> result
                operation == "diff" -> result.copy(digest = digest(result.output))
                operation == "apply" -> apply(binding, cwd, result.output, expected)
                else -> result
            }
        } ?: error("Codex Cloud command timed out. Refresh task history or inspect the working tree before retrying.")
    }

    private fun digest(patch: String): String = MessageDigest.getInstance("SHA-256")
        .digest(patch.encodeToByteArray()).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private suspend fun apply(binding: RustCodexRuntime.Binding, cwd: String, patch: String, expected: String): CodexCloudResult {
        check(patch.isNotEmpty() && digest(patch) == expected) { "Cloud diff changed. Review again." }
        val git = withContext(Dispatchers.IO) {
            binding.runtime.resolveExecutable("git", cwd, binding.environment)
        }
        val root = run(binding, listOf(git, "rev-parse", "--show-toplevel"), cwd)
        check(root.exitCode == 0 && root.output.trim() == cwd.trimEnd('/')) { "Select the root of a local Git repository" }
        val clean = run(binding, listOf(git, "status", "--porcelain", "--untracked-files=all"), cwd)
        check(clean.exitCode == 0 && clean.output.isBlank()) { "Working tree must be clean before applying Cloud changes" }
        val bytes = patch.encodeToByteArray()
        val check = run(binding, listOf(git, "apply", "--check", "--"), cwd, bytes)
        return if (check.exitCode != 0) check else run(binding, listOf(git, "apply", "--"), cwd, bytes)
    }

    private suspend fun run(
        binding: RustCodexRuntime.Binding, argv: List<String>, cwd: String, input: ByteArray? = null,
    ): CodexCloudResult = withContext(Dispatchers.IO) {
        coroutineScope {
            val handle = binding.runtime.start(RuntimeLaunchRequest(argv, cwd, binding.environment))
            val child = handle.process
            try {
                val stdout = async { runInterruptible { child.inputStream.use { it.readNBytes(OUTPUT_LIMIT + 1) } } }
                val stderr = async { runInterruptible { child.errorStream.use { it.readNBytes(OUTPUT_LIMIT + 1) } } }
                val stdin = async {
                    runInterruptible {
                        try {
                            child.outputStream.use { output -> input?.let { output.write(it) } }
                            null
                        } catch (failure: java.io.IOException) {
                            failure
                        }
                    }
                }
                val exited = runInterruptible { child.waitFor(90, TimeUnit.SECONDS) }
                check(exited) { "Codex Cloud command did not exit" }
                val code = child.exitValue()
                val writeFailure = stdin.await()
                if (code == 0 && writeFailure != null) throw writeFailure
                val output = stdout.await()
                val errors = stderr.await()
                check(output.size <= OUTPUT_LIMIT && errors.size <= OUTPUT_LIMIT) { "Codex Cloud command output exceeded limit" }
                val text = output.decodeToString(throwOnInvalidSequence = code == 0).let { if (code != 0 && it.isBlank()) errors.decodeToString() else it }
                CodexCloudResult(text, code)
            } finally {
                if (child.isAlive) handle.terminateTree()
            }
        }
    }
}
