package com.agclio.data.local

import android.content.Context
import com.agclio.data.preferences.AuthPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

/** Standard launch recipes are discovery defaults, not a language or executable admission list.
 * Only the Android host resolves and builds the actual selected runtime's launch plan.
 */
data class LspServerRecipe(val languageId: String, val command: String, val arguments: List<String> = emptyList()) {
    companion object {
        fun forFile(path: String): LspServerRecipe? = when (path.substringAfterLast('.', "").lowercase()) {
            "rs" -> LspServerRecipe("rust", "rust-analyzer")
            "ts" -> LspServerRecipe("typescript", "typescript-language-server", listOf("--stdio"))
            "tsx" -> LspServerRecipe("typescriptreact", "typescript-language-server", listOf("--stdio"))
            "js" -> LspServerRecipe("javascript", "typescript-language-server", listOf("--stdio"))
            "jsx" -> LspServerRecipe("javascriptreact", "typescript-language-server", listOf("--stdio"))
            "py" -> LspServerRecipe("python", "pyright-langserver", listOf("--stdio"))
            "kt", "kts" -> LspServerRecipe("kotlin", "kotlin-language-server")
            "go" -> LspServerRecipe("go", "gopls")
            "c", "h" -> LspServerRecipe("c", "clangd")
            "cc", "cpp", "cxx", "hpp", "hh" -> LspServerRecipe("cpp", "clangd")
            else -> null
        }
    }
}

/** Android owns the OS launch plan and lease, not the LSP protocol or its document states. */
object LocalLspHost {
    class Connection internal constructor(
        private val app: Context, private val host: RustLocalBridge.Session,
        val editorScope: String, private val runtimeScope: String, private val accountScope: String,
        val runtimeId: String, val profile: String, val serverId: String, val documentId: String,
        val uri: String, val workspaceUri: String, val capabilities: JSONObject,
        private val workspace: File,
    ) {
        val configuredEndpoint: String = AuthPreferences.currentBridgeHttpUrl
        fun isCurrent(): Boolean = !AuthPreferences.isRemoteEndpoint() && host.isAlive &&
            LocalServerManager.rustHostConnection().generation == host.generation &&
            AgentPersistentStorage.configuredProfile(app) == profile &&
            RuntimeEnvironments.current(app).id == runtimeId &&
            RustPublicServices.editorConnectionScope() == editorScope &&
            RustPublicServices.gitConnectionScope(runtimeId) == runtimeScope &&
            RustPublicServices.mediaCacheScope() == accountScope

        fun owner(): JSONObject = JSONObject().put("serverId",serverId).put("documentId",documentId)

        internal fun route(request: Request): Request {
            if (!isCurrent()) throw IOException("LSP editor runtime changed")
            if (!request.url.encodedPath.startsWith("/api/lsp/")) throw IOException("Invalid LSP route")
            val address = host.baseUrl.toHttpUrl()
            return request.newBuilder().url(request.url.newBuilder().scheme(address.scheme).host(address.host).port(address.port).build())
                .removeHeader("Host").removeHeader(AuthPreferences.currentFramedHeader)
                .removeHeader("Authorization").removeHeader("Cookie")
                .header(host.authHeaderName,"1").build()
        }

        /** Only actual delivery locations within this exact workspace become an IDE path. */
        fun hostLocation(rawUri: String): String? = runCatching {
            if (!isCurrent()) return null
            val root = java.net.URI(workspaceUri)
            val target = java.net.URI(rawUri)
            if (root.scheme != "file" || target.scheme != "file" || !target.host.isNullOrBlank()) return null
            val rootPath = java.nio.file.Paths.get(root.path).normalize()
            val targetPath = java.nio.file.Paths.get(target.path).normalize()
            if (!targetPath.startsWith(rootPath)) return null
            val file = workspace.resolve(rootPath.relativize(targetPath).toString()).canonicalFile
            file.absolutePath.takeIf { file.isFile && file.toPath().startsWith(workspace.toPath()) }
        }.getOrNull()

        suspend fun close(pressure: Boolean = false) = runInterruptible(Dispatchers.IO) {
            // Disposal may occur after a profile/host switch. Never re-resolve another bridge.
            if (host.isAlive) runCatching { host.call(if (pressure) "/api/lsp/stop" else "/api/lsp/close",owner(),8) }
            Unit
        }
    }

    suspend fun prepare(
        context: Context, editorScope: String, workspacePath: String, documentPath: String, recipe: LspServerRecipe,
    ): Connection = withContext(Dispatchers.IO) {
        val app=context.applicationContext
        check(!AuthPreferences.isRemoteEndpoint() && RustPublicServices.editorConnectionScope()==editorScope) {
            "This editor has no local language-server runtime"
        }
        val workspace=File(RustPublicServices.projectPath(app,workspacePath,true)).canonicalFile
        val file=File(RustPublicServices.projectPath(app,documentPath,false)).canonicalFile
        check(workspace.isDirectory && file.isFile && file.toPath().startsWith(workspace.toPath())) {
            "Document is outside the selected shared workspace"
        }
        val runtime=RuntimeEnvironments.current(app)
        val profile=AgentPersistentStorage.configuredProfile(app)
        val runtimeScope=RustPublicServices.gitConnectionScope(runtime.id)
        val accountScope=RustPublicServices.mediaCacheScope()
        val root=LocalEnvironmentManager.getProjectsDir(app).canonicalFile
        val guestRoot=runtime.projectsPath
        val guestWorkspace=File(guestRoot,root.toPath().relativize(workspace.toPath()).toString()).path
        check(workspace.toPath().startsWith(root.toPath()) && runtime.supportsStdio) { "Runtime cannot launch a workspace language server" }
        val host=LocalServerManager.activeRustHost() ?: LocalServerManager.ensureRustHost(app)
        val binding=AndroidRuntimeBinding(app,host.generation).observe()
        fun verify(){
            check(!AuthPreferences.isRemoteEndpoint() && host.isAlive &&
                LocalServerManager.rustHostConnection().generation==host.generation &&
                AgentPersistentStorage.configuredProfile(app)==profile &&
                RuntimeEnvironments.current(app).id==runtime.id &&
                RustPublicServices.editorConnectionScope()==editorScope &&
                RustPublicServices.gitConnectionScope(runtime.id)==runtimeScope &&
                RustPublicServices.mediaCacheScope()==accountScope) { "LSP runtime changed" }
        }
        verify()
        RuntimeEnvironments.withUse(runtime) {
            val executable=RuntimeEnvironments.resolveManagedCli(runtime,recipe.command)
                ?:runtime.resolveExecutable(recipe.command,guestWorkspace)
            val plan=runtime.buildLaunchPlan(RuntimeLaunchRequest(listOf(executable)+recipe.arguments,
                workingDirectory=guestWorkspace,environment=runtime.processEnvironmentDefaults(),storageProfile=profile))
            verify()
            val payload=JSONObject().put("profile",profile).put("runtimeId",runtime.id)
                .put("ownerGeneration",host.generation).put("installIdentity",binding.getString("installIdentity"))
                .put("executorRevision",binding.getLong("executorRevision")).put("workspace",workspace.path)
                .put("path",file.path).put("guestRoot",guestRoot).put("languageId",recipe.languageId)
                .put("argv",JSONArray(plan.execArgv)).put("cwd",plan.cwd).put("env",JSONObject(plan.envMap))
            val lease=RustHostProcessLease.bindWithLease(
                context=app,runtime=runtime,host=host,leaseThreadName="ide-lsp",checkActive=::verify,
                onExecutorSwitch={ id -> runCatching { host.call("/api/local/lsp/retire",JSONObject().put("executionId",id),8) } },
                onFailureCleanup={ id,_ -> host.call("/api/local/lsp/abandon",JSONObject().put("executionId",id),8) },
                executionIdOf={ it.getString("executionId") },
            ){ id ->
                host.call("/api/local/lsp/bind",payload.put("executionId",id),45).also {
                    check(it.getString("profile")==profile && it.getString("runtimeId")==runtime.id &&
                        it.getString("documentId")==id) { "LSP owner receipt changed" }
                }
            }
            val reply=lease.result
            val connection=Connection(app,host,editorScope,runtimeScope,accountScope,runtime.id,profile,
                reply.getString("serverId"),reply.getString("documentId"),reply.getString("uri"),
                reply.getString("workspaceUri"),reply.getJSONObject("capabilities"),workspace)
            if(!connection.isCurrent()){
                connection.close(true); error("LSP editor runtime changed")
            }
            connection
        }
    }
}
