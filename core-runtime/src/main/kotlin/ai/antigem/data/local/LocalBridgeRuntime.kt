package ai.antigem.data.local

import ai.antigem.data.local.chroot.ChrootManager
import ai.antigem.data.preferences.AuthPreferences

internal data class BridgeExecutables(
    val bridge: String,
    val agy: String,
    val claude: String,
    val openCode: String,
    val codex: String
)

internal sealed interface LocalBridgeRuntime {
    val environment: RuntimeEnvironment
    val executables: BridgeExecutables
    fun isAvailable(): Boolean

    interface Foreground : LocalBridgeRuntime {
        val launchEnvironment: Map<String, String> get() = emptyMap()
        fun syncExecutable(): Boolean
        suspend fun prepare()
    }

    interface Detached : LocalBridgeRuntime {
        suspend fun prepare(): DetachedBridgePreparation
        suspend fun start(command: String): String?
        suspend fun stop(): String?
    }
}

internal data class DetachedBridgePreparation(
    val executableUpdated: Boolean,
    val runningPid: Int?,
    val error: String?
)

internal fun RuntimeEnvironment.bridgeRuntime(): LocalBridgeRuntime? = when (this) {
    is RuntimeEnvironment.Termux -> TermuxBridgeRuntime(this)
    is RuntimeEnvironment.Ubuntu -> UbuntuBridgeRuntime(this)
    is RuntimeEnvironment.IndependentLinux -> IndependentLinuxBridgeRuntime(this)
    else -> null
}

private class TermuxBridgeRuntime(
    override val environment: RuntimeEnvironment.Termux
) : LocalBridgeRuntime.Foreground {
    private val context get() = environment.context

    override val executables: BridgeExecutables
        get() {
            val prefs = AuthPreferences.getInstance(context)
            return BridgeExecutables(
                bridge = prefs.getAgyBridgeBinaryPathSync().trim().ifBlank { AuthPreferences.DEFAULT_BRIDGE_BINARY_PATH },
                agy = prefs.getAgyBinaryPathSync().trim().ifBlank { AuthPreferences.DEFAULT_AGY_BINARY_PATH },
                claude = prefs.getClaudeBinaryPathSync().trim(),
                openCode = prefs.getOpenCodeBinaryPathSync().trim(),
                codex = prefs.getCodexBinaryPathSync().trim()
            )
        }

    override val launchEnvironment: Map<String, String>
        get() = mapOf("AGCLIO_COMPONENTS_DIR" to context.filesDir.resolve("components").absolutePath)

    override fun isAvailable() = TermuxBridgeAssets.isAvailable(context)

    override fun syncExecutable() = TermuxBridgeAssets.ensureBridgeBinary(context)

    override suspend fun prepare() {
        LocalEnvironmentManager.ensureGlibcEnvironment(context)
        LocalEnvironmentManager.ensureClaudeWrapper(context)
        TermuxRelocation.ensurePackageHooks(context)
        LocalEnvironmentManager.ensureTermuxApiDispatcher(context)
        LocalEnvironmentManager.ensureTermuxApiPackage(context)
    }
}

private class IndependentLinuxBridgeRuntime(
    private val selected: RuntimeEnvironment.IndependentLinux
) : LocalBridgeRuntime.Foreground {
    override var environment: RuntimeEnvironment.IndependentLinux = selected
        private set
    private var managedAgy: String? = null

    override val executables: BridgeExecutables
        get() = BridgeExecutables(
            bridge = LinuxEnvironmentManager.GUEST_BRIDGE,
            agy = managedAgy ?: "${environment.homePath}/.local/bin/agy",
            claude = environment.resolveManagedCli("claude") ?: RuntimeBridgeHooks.DEFAULT_CLAUDE_BIN,
            openCode = environment.sharedCliPath("opencode") ?: RuntimeBridgeHooks.DEFAULT_OPENCODE_BIN,
            codex = environment.sharedCliPath("codex") ?: RuntimeBridgeHooks.DEFAULT_CODEX_BIN
        )

    override val launchEnvironment: Map<String, String>
        get() {
            val path = environment.processEnvironmentDefaults().getValue("PATH")
            return buildMap {
                put("PATH", path)
                put("WORKSPACE_DIR", environment.projectsPath)
                put("AGCLIO_PROJECTS_DIR", environment.projectsPath)
                if (managedAgy != null) put("AGY_CLI_DISABLE_AUTO_UPDATE", "true")
            }
        }

    override fun isAvailable(): Boolean =
        selected.supportsStdio && ChrootManager.hasLinuxBridgeAsset(selected.context)

    // The APK bundle is fixed for the lifetime of the app process.
    override fun syncExecutable() = false

    override suspend fun prepare() {
        LinuxEnvironmentManager.prepareCliReuse(selected.context, selected.distro)
        val executable = ChrootManager.linuxBridgeFile(selected.context)?.takeIf { it.canExecute() }
            ?: throw java.io.IOException("此 APK 没有可用的 Linux Go Bridge。")
        managedAgy = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { selected.prepareManagedAgy() }
        environment = selected.withBridge(executable)
    }
}

private class UbuntuBridgeRuntime(
    override val environment: RuntimeEnvironment.Ubuntu
) : LocalBridgeRuntime.Detached {
    private val context get() = environment.context
    private val install get() = environment.install

    override val executables: BridgeExecutables
        get() {
            val prefs = AuthPreferences.getInstance(context)
            return BridgeExecutables(
                bridge = prefs.getChrootBridgeBinSync().trim().ifBlank { ChrootManager.BRIDGE_IN_CHROOT },
                agy = prefs.getChrootAgyBinSync().trim().ifBlank { RuntimeBridgeHooks.DEFAULT_AGY_BIN },
                claude = prefs.getChrootClaudeBinSync().trim().ifBlank { RuntimeBridgeHooks.DEFAULT_CLAUDE_BIN },
                openCode = prefs.getChrootOpenCodeBinSync().trim().ifBlank { RuntimeBridgeHooks.DEFAULT_OPENCODE_BIN },
                codex = prefs.getChrootCodexBinSync().trim().ifBlank { RuntimeBridgeHooks.DEFAULT_CODEX_BIN }
            )
        }

    override fun isAvailable() = install != null && ChrootManager.hasLinuxBridgeAsset(context)

    override suspend fun prepare(): DetachedBridgePreparation {
        val result = ChrootManager.start(context, install = install, withBridge = true)
        if (result.ok) {
            // Older installs still have the original Termux defaults. Custom ports are preserved.
            AuthPreferences.getInstance(context).applyLocalRuntimeUrls(chroot = true)
        }
        return DetachedBridgePreparation(
            executableUpdated = result.bridgeUpdated,
            runningPid = result.bridgePid,
            error = result.message.takeUnless { result.ok }
        )
    }

    override suspend fun start(command: String): String? {
        val result = ChrootManager.startBridge(context, command, install)
        return if (result.ok) null else result.message()
    }

    override suspend fun stop(): String? {
        val result = ChrootManager.stopBridge(context, install)
        return if (result.ok) null else result.message()
    }
}
