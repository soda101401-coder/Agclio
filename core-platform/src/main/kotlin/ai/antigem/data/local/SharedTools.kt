package ai.antigem.data.local

import android.content.Context
import android.os.Build
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class SharedTool(val id: String, val title: String, val source: String, val executable: String = id,
    val sdkData: Boolean = false) {
    NODE("node", "Node.js / npm", "nodejs.org"),
    PYTHON("python", "Python 3.12 / pip", "Astral python-build-standalone", "python3.12"),
    BUN("bun", "Bun", "oven-sh/bun"),
    GO("go", "Go", "go.dev"),
    RUST("rust", "Rust / Cargo", "static.rust-lang.org", "rustc"),
    JAVA("java", "Java 21 / JDK", "Eclipse Adoptium"),
    GIT("git", "Git", "系统原生软件包"),
    CODEX_ACP("codex-acp", "Codex ACP", "Agent Client Protocol"),
    RIPGREP("rg", "ripgrep", "BurntSushi/ripgrep"),
    JQ("jq", "jq", "jqlang/jq"),
    FD("fd", "fd", "sharkdp/fd"),
    UV("uv", "uv / uvx", "astral-sh/uv"),
    CMAKE("cmake", "CMake", "Kitware/CMake"),
    NINJA("ninja", "Ninja", "ninja-build/ninja"),
    GRADLE("gradle", "Gradle", "Gradle"),
    ANDROID_BUILD_TOOLS("android-build-tools", "Android ARM64 Build-tools 36", "Commit451 · AOSP rebuild", "aapt2"),
    ANDROID_PLATFORM_36("android-platform-36", "Android SDK Platform 36", "Google", "platforms/android-36/android.jar", true),
    ANDROID_PLATFORM_37_1("android-platform-37-1", "Android SDK Platform 37.1", "Google", "platforms/android-37.1/android.jar", true),
    ANDROID_JAVA_TOOLS("android-java-tools", "Android Build-tools 36 · D8 / apksigner", "Google", "build-tools/36.0.0/lib/d8.jar", true),
    ANDROID_NDK_28("android-ndk-28", "Android NDK 28.2 · C/C++", "Google + ARM64 rebuild", "ndk/28.2.13676358/source.properties", true);

    val entryPath: String get() = if (sdkData) executable else "bin/$executable"
    val onlineVersions: Boolean get() = this == NODE || this == GO

    fun compareReleaseVersions(latest: String, installed: String): Int? {
        if (latest == installed) return 0
        val order = SharedTools.compareCliVersions(latest, installed)
        // Astral publishes interpreter rebuilds as x.y.z+YYYYMMDD.
        if (this == PYTHON && order == 0 && pythonBuildVersion.matches(latest) && pythonBuildVersion.matches(installed))
            return latest.takeLast(8).compareTo(installed.takeLast(8))
        return order
    }
}

private val pythonBuildVersion = Regex("""\d+\.\d+\.\d+\+\d{8}""")

data class SharedToolState(val running: Boolean = false, val message: String = "", val failed: Boolean = false,
    val downloadedBytes: Long? = null, val totalBytes: Long? = null, val extracting: Boolean = false,
    val inventoryRevision: Long = 0, val retryInstall: Boolean = false, val requestedVersion: String? = null,
    val repositoryJobId: String? = null)

data class SharedToolRelease(val version: String, val bytes: Long)
data class SharedToolInventory(val active: String?, val releases: List<SharedToolRelease>, val cacheBytes: Long = 0) {
    val bytes: Long get() = releases.sumOf { it.bytes }
}

/** Shared component UI and Android environment integration for the native repository. */
object SharedTools {
    internal const val TARGET = "linux-arm64"
    internal val segment = Regex("[a-zA-Z0-9][a-zA-Z0-9._+-]{0,127}")
    internal val lock = ComponentTasks.lock
    internal val _states = MutableStateFlow<Map<SharedTool, SharedToolState>>(emptyMap())
    val states = _states.asStateFlow()

    internal fun root(context: Context) = File(context.filesDir, "components")
    fun supported(context: Context): Boolean =
        Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a" && RustLocalBridge.packaged(context)

    internal fun activeRelease(root: File, tool: SharedTool): File? = activeReleaseImpl(root, tool)

    fun version(context: Context, tool: SharedTool): String? = activeRelease(root(context), tool)?.name

    suspend fun inventory(context: Context): Map<SharedTool, SharedToolInventory> = inventoryImpl(context)

    internal suspend fun cliInventory(context: Context, agent: String): SharedToolInventory =
        cliInventoryImpl(context, agent)

    /** One inventory read for the CLI management page, not one worker per CLI. */
    suspend fun cliInventories(context: Context): Map<String, SharedToolInventory> = cliInventoriesImpl(context)

    /** Explicit update check: no download, activation, or runtime startup. */
    suspend fun latestCliVersion(context: Context, agent: String,
        runtimeId: String = RuntimeEnvironments.current(context).id): String =
        latestCliVersionImpl(context, agent, runtimeId)

    /** Publisher metadata for shared tools, including fixed SDK releases. No installation. */
    suspend fun latestComponentVersion(context: Context, tool: SharedTool): String =
        latestComponentVersionImpl(context, tool)

    /** Compare release numbers, ignoring build metadata. Null means not comparable. */
    fun compareCliVersions(latest: String, installed: String): Int? = compareCliVersionsImpl(latest, installed)

    fun select(context: Context, tool: SharedTool, version: String?) = selectImpl(context, tool, version)

    suspend fun onlineVersions(context: Context, tool: SharedTool): List<String> = onlineVersionsImpl(context, tool)

    fun install(context: Context, tool: SharedTool, acceptedSdkLicense: Boolean = false,
        requestedVersion: String? = null) = installImpl(context, tool, acceptedSdkLicense, requestedVersion)

    /** Explicit target-native installation, separate from portable SDK/tool releases. */
    fun canInstallNative(context: Context, tool: SharedTool): Boolean =
        canInstallNative(RuntimeEnvironments.current(context), tool)

    fun canInstallNative(runtime: RuntimeEnvironment, tool: SharedTool): Boolean =
        NativeToolPackages.supports(runtime, tool)

    fun installNative(context: Context, tool: SharedTool, cachedOnly: Boolean = false,
        runtime: RuntimeEnvironment = RuntimeEnvironments.current(context)) =
        installNativeImpl(context, tool, cachedOnly, runtime)

    /** GitHub settings prefer the shared Rust component store so `gh` downloads once and imports cleanly across environments. */
    suspend fun installNativeGitHubCli(
        context: Context,
        runtime: RuntimeEnvironment,
        onTransfer: (downloaded: Long?, total: Long?, processing: Boolean) -> Unit,
        onLine: (String) -> Unit,
    ): String = installNativeGitHubCliImpl(context, runtime, onTransfer, onLine)

    fun clearDownloadCache(context: Context, tool: SharedTool) = clearDownloadCacheImpl(context, tool)

    fun remove(context: Context, tool: SharedTool) = removeImpl(context, tool)

    fun cancel(tool: SharedTool) = cancelRepositoryInstall(tool)

    suspend fun restoreRepositoryJobs(context: Context) = restoreRepositoryJobsImpl(context)

    internal data class Mount(val source: String, val guest: String, val pathEntry: String = "$guest/bin")

    /** A single launch snapshot: paths and mounts cannot disagree during an update. */
    internal data class Binding(val mounts: List<Mount>, val sdk: SharedAndroidSdk.Layout? = null,
        val privateTools: Map<SharedTool, String> = emptyMap(),
        val nativeTools: Map<SharedTool, String> = emptyMap(),val plannedPath:String?=null) {
        fun compatibleWith(policy: LinuxExecPolicy, libc: RuntimeLibc): Boolean =
            when {
                libc != RuntimeLibc.GLIBC -> sdk == null && privateTools.isEmpty() &&
                    mounts.all { it.guest.startsWith("/opt/agclio/cli/") } &&
                    (policy != LinuxExecPolicy.KERNEL_EXEC || mounts.isEmpty())
                policy == LinuxExecPolicy.KERNEL_EXEC ->
                    mounts.isEmpty() && sdk?.mounts.orEmpty().isEmpty()
                else -> true
            }
        fun requireComponents(requirements: LinuxExecutorRequirements) {
            require(!requirements.sharedSdk || sdk != null) { "Required shared SDK is unavailable" }
            val missing = requirements.sharedTools.filter { it !in nativeTools && guestRoot(it).isBlank() }
            require(missing.isEmpty()) { "Required shared components unavailable: " + missing.joinToString { it.id } }
        }
        fun path(base: String): String = plannedPath ?: (privateTools.filterKeys { it !in nativeTools }.values.map { "$it/bin" } + mounts.map(Mount::pathEntry) + listOfNotNull(sdk?.let { "${it.guestRoot}/build-tools/36.0.0" }) + base).joinToString(":")
        fun encodedMounts(): String = (mounts + sdk?.mounts.orEmpty()).joinToString("\n") { "${it.source}:${it.guest}" }
        fun guestRoot(tool: SharedTool): String = if (tool in nativeTools) "" else privateTools[tool] ?: mounts.firstOrNull {
            it.guest == "/opt/agclio/tools/${tool.id}"
        }?.guest.orEmpty()
    }

    /** Match the actual binding implementation before looking at the inventory. */
    internal fun componentMappingFailure(libc: RuntimeLibc, policy: LinuxExecPolicy,
        requirements: LinuxExecutorRequirements): String? =
        componentMappingFailureImpl(libc, policy, requirements)

    /** Read-only inventory check; never project, download or assemble during selection. */
    internal fun missingRequirements(context: Context, distro: LinuxTerminalRuntime, policy: LinuxExecPolicy,
        requirements: LinuxExecutorRequirements): String? =
        missingRequirementsImpl(context, distro, policy, requirements)

    fun canImportAndroidSdk(context: Context, runtimeId: String): Boolean = canImportAndroidSdkImpl(context, runtimeId)

    fun importAndroidSdk(context: Context, runtimeId: String) = importAndroidSdkImpl(context, runtimeId)

    // Portable releases are copied only by an explicit install action. Each
    // guest owns its selected release; changing the repository does not change PATH.
    fun canImportPortableTool(context: Context, tool: SharedTool): Boolean = canImportPortableToolImpl(context, tool)

    fun importPortableTool(context: Context, tool: SharedTool) = importPortableToolImpl(context, tool)

    /** Offline-imports all already-downloaded store tools missing from the current glibc Linux environment. */
    fun importAllStoreToolsToCurrentEnvironment(context: Context) = importAllStoreToolsToCurrentEnvironmentImpl(context)

    internal fun localPortableRelease(root: File, tool: SharedTool): File? = localPortableReleaseImpl(root, tool)

    internal fun capturePortableRelease(store: File, tool: SharedTool, source: File): String =
        capturePortableReleaseImpl(store, tool, source)

    // =========================================================================
    // Decoupled Software Repository: Environment Inspection & Offline Import
    // =========================================================================

    data class CliToolDescriptor(val id: String, val title: String, val source: String)

    val cliTools: List<CliToolDescriptor> = listOf(
        CliToolDescriptor("agy", "AGY CLI", "Antigravity"),
        CliToolDescriptor("codex", "Codex CLI", "openai/codex"),
        CliToolDescriptor("opencode", "OpenCode CLI", "opencode.ai"),
        CliToolDescriptor("claude", "Claude Code CLI", "Anthropic"),
        CliToolDescriptor("dsh", "DeepSeek Harness (dsh)", "deepseek-ai/deepseek-harness"),
        CliToolDescriptor("gh", "GitHub CLI (gh)", "cli/cli"),
    )

    internal val cliToolIds: Set<String> = cliTools.map { it.id }.toSet()

    data class EnvironmentTarget(
        val id: String,
        val title: String,
        val libc: RuntimeLibc,
        val abi: String,
        val supportsGlibcLoader: Boolean,
        val distro: LinuxTerminalRuntime? = null,
    )

    data class EnvToolStatus(
        val environmentId: String,
        val toolId: String,
        val installed: Boolean,
        val path: String?,
        val version: String?,
        val compatible: Boolean,
        val managedImport: Boolean,
        val hostPath:String?=null,
    )

    data class ImportOutcome(
        val toolId: String,
        val environmentId: String,
        val environmentTitle: String,
        val success: Boolean,
        val version: String? = null,
        val missingInStore: Boolean = false,
        val message: String = "",
        val executablePath: String? = null,
        val activated: Boolean = false,
        val executionVerified: Boolean = false,
    )

    fun installedEnvironment(context: Context, runtimeId: String): EnvironmentTarget? =
        installedEnvironmentImpl(context, runtimeId)

    fun installedEnvironments(context: Context): List<EnvironmentTarget> = installedEnvironmentsImpl(context)

    internal fun termuxManagedPayload(context: Context, executable: File): File? =
        termuxManagedPayloadImpl(context, executable)

    /** Version identity follows the actual pinned payload, not the mutable active alias.
     * Custom binaries and unverified legacy paths must not inherit another CLI's version. */
    internal fun versionForResolvedCli(runtime: RuntimeEnvironment, toolId: String, executable: String): String? =
        versionForResolvedCliImpl(runtime, toolId, executable)

    internal fun versionForHomeCli(home: File, toolId: String, relative: String, guest: Boolean): String? =
        versionForHomeCliImpl(home, toolId, relative, guest)

    internal fun cliHomePath(home: String): String = cliHomePathImpl(home)

    fun inspectEnvironmentCli(context: Context, env: EnvironmentTarget, toolId: String): EnvToolStatus =
        inspectEnvironmentCliImpl(context, env, toolId)

    /** Batch readback of the one native tool authority. Errors remain errors, not a false missing inventory. */
    suspend fun inspectEnvironment(context:Context,env:EnvironmentTarget):List<EnvToolStatus> = readEnvironment(context,env).tools

    data class AcpDistributionChoice(val kind:String,val index:Int?,val bucket:String)
    suspend fun selectAcpDistribution(context:Context,abi:String,libc:RuntimeLibc,binaries:org.json.JSONArray,npx:Boolean,uvx:Boolean):AcpDistributionChoice {
        val request=org.json.JSONObject().put("abi",abi).put("libc",libc.name.lowercase()).put("binaries",binaries).put("npx",npx).put("uvx",uvx)
        val result=ComponentTasks.execute(context,listOf("--acp-route-json=$request"),10,trimOutput=true)
        check(result.exitCode==0){result.output.takeLast(1024).ifBlank{"ACP native distribution unavailable"}}
        val reply=org.json.JSONObject(result.output)
        return AcpDistributionChoice(reply.getString("kind"),reply.takeIf{it.has("index")}?.getInt("index"),reply.getString("bucket"))
    }

    suspend fun inspectSelectedExecutables(
        context: Context,
        runtime: RuntimeEnvironment,
        commands: Collection<String>,
    ): Map<String, String>? = inspectSelectedExecutablesImpl(context, runtime, commands)

    suspend fun inspectSelectedCli(context: Context, runtime: RuntimeEnvironment, toolId: String): EnvToolStatus? =
        inspectSelectedCliImpl(context, runtime, toolId)

    internal fun parseCliVersionOutput(output: String): String? = parseCliVersionOutputImpl(output)

    /** Direct O(1) lookup for whether a non-SDK development tool (node, git, python, etc.)
     * is already installed in the given environment's fixed bin directories. */
    fun inspectEnvironmentDevTool(context: Context, env: EnvironmentTarget, tool: SharedTool): EnvToolStatus =
        inspectEnvironmentDevToolImpl(context, env, tool)

    /** Import or retain a verified Paseo npm tree through the component worker. */
    suspend fun restorePaseoPackage(context: Context, fingerprint: String, version: String, candidate: File): Boolean =
        restorePaseoPackageImpl(context, fingerprint, version, candidate)

    suspend fun retainPaseoPackage(context: Context, fingerprint: String, version: String, source: File) =
        retainPaseoPackageImpl(context, fingerprint, version, source)

    /** Rust owns release selection, download, import and launcher generation.
     * The caller holds the existing environment use lease. */
    internal suspend fun deployCli(
        context: Context, toolId: String, env: EnvironmentTarget, requestedVersion: String?,
        action: String, targetRuntime: RuntimeEnvironment, preserveExisting: Boolean = false,
        verifyExecution: Boolean = false, executionId: String? = null,
        onVersion: (String) -> Unit = {}, onOutput: (String) -> Unit = {},
        onImported: (ImportOutcome) -> Unit = {},
    ): ImportOutcome = deployCliImpl(
        context, toolId, env, requestedVersion, action, targetRuntime, preserveExisting,
        verifyExecution, executionId, onVersion, onOutput, onImported
    )

    /** Offline import preserves an existing compatible user installation unless requested otherwise. */
    suspend fun importCliToEnvironment(
        context: Context, toolId: String, env: EnvironmentTarget,
        requestedVersion: String? = null, force: Boolean = false,
    ): ImportOutcome = importCliToEnvironmentImpl(context, toolId, env, requestedVersion, force)

    suspend fun importCliBatch(
        context: Context,
        toolIds: List<String>,
        envIds: List<String>,
        versionOverrides: Map<String, String> = emptyMap(),
    ): List<ImportOutcome> = importCliBatchImpl(context, toolIds, envIds, versionOverrides)

    internal fun dshStoreTarget(env: EnvironmentTarget): String = dshStoreTargetImpl(env)

    /** Publish a verified self-contained DSH npm package directory into the shared component store. */
    internal suspend fun captureDshPackageToStore(
        context: Context,
        env: EnvironmentTarget,
        packageDir: File,
        version: String? = null,
    ): String = captureDshPackageToStoreImpl(context, env, packageDir, version)

    /** Capture an already-installed compatible CLI from an existing environment into
     * the App Software Repository so other compatible environments can import it offline. */
    suspend fun importCliFromEnvironmentToStore(
        context: Context,
        toolId: String,
        env: EnvironmentTarget,
    ): ImportOutcome = importCliFromEnvironmentToStoreImpl(context, toolId, env)
}
