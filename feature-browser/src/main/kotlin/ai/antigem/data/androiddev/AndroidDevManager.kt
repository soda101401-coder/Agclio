package ai.antigem.data.androiddev

import android.content.Context
import android.os.PowerManager
import android.system.Os
import android.system.OsConstants
import android.util.Log
import ai.antigem.data.local.LocalEnvironmentManager
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.TermuxRelocation
import ai.antigem.data.local.chroot.ChrootInstall
import ai.antigem.data.local.chroot.ChrootManager
import ai.antigem.data.local.chroot.ChrootSetup
import ai.antigem.data.rea.ReaManager
import ai.antigem.ui.browser.BrowserExtensionManager
import ai.antigem.ui.browser.PluginRepositories
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Settings → Android Development: sets up what agents (and the user) need to build Android apps on the phone:
 * Kotlin / Java / Jetpack Compose with Gradle, Flutter and React Native, in the proot-distro Ubuntu container of the
 * terminal. It is the same container REA uses, so Java 21 and Node.js are shared.
 *
 * Nothing ships in the APK: the setup scripts live in the antigem_plugins repository
 * (android-dev/skills/android-dev/scripts) and are downloaded into $PREFIX/share/antigem-android when needed. Every
 * install step runs `android-setup.sh <step>`, the same script the Android Development skill tells agents to run.
 * Agents build with the `adev` command (a command in the container with the tools on PATH) and create projects
 * with `adev-new`.
 *
 * When AntiGem's Ubuntu chroot is the phone's runtime, the tools install into the chroot itself instead (the same
 * script, run there as root: see [ChrootSetup]), with Ubuntu's own arm64 aapt2, adb, fastboot and qemu-user.
 */
object AndroidDevManager {
    private const val TAG = "AndroidDevManager"
    private const val PREFS = "android_dev_settings"

    /** Where the setup files and the skill plugin come from (owner/repo@branch). */
    const val DEFAULT_SOURCE = ReaManager.DEFAULT_SOURCE
    private const val SCRIPTS_PATH = "android-dev/skills/android-dev/scripts"
    const val PLUGIN_ID = "android-dev"
    const val CONTAINER = ReaManager.CONTAINER
    /** Where the test builds (and, by default, agents' new projects) go, under the Termux home. */
    const val PROJECTS_DIR = "AndroidProjects"
    /** Where the setup files go in the Ubuntu chroot. */
    private val CHROOT_SHARE = ChrootSetup.shareDir("antigem-android")

    private const val JAVA_HOME = "usr/lib/jvm/java-21-openjdk-arm64"
    private const val SDK = "root/android-sdk"
    private const val PLATFORM = "android-36"

    /** What the user wants to build; each needs some [Component]s. */
    enum class Framework(val key: String, val label: String, val description: String, val size: String) {
        KOTLIN("compose", "Kotlin / Java · Jetpack Compose", "用 Gradle 构建原生 Android 应用：Kotlin 或 Java，Jetpack Compose 或 XML 视图。Flutter 和 React Native 也需要它。应用只为这台手机构建（仅 arm64-v8a）。", "≈1.2 GB（含 Gradle 首次下载）"),
        FLUTTER("flutter", "Flutter", "用 Flutter（stable 渠道）构建 Dart 应用，支持 debug 和 release 构建。", "+≈1.6 GB"),
        REACT_NATIVE("rn", "React Native", "用 React Native CLI 构建 JavaScript / TypeScript 应用。需要 Node.js 和 NDK（React Native 会编译 C++）；其余由 npm 按项目下载。", "+≈1.8 GB，每个项目约 400 MB")
    }

    /**
     * One part of the setup, installed by `android-setup.sh <step>`. [needs] are installed first when missing.
     * [size] is the approximate disk use.
     */
    enum class Component(
        val step: String,
        private val termuxLabel: String,
        private val termuxDescription: String,
        val size: String,
        /** The wording when the tools install into the Ubuntu chroot (null: the same). */
        private val chrootLabel: String? = null,
        private val chrootDescription: String? = null
    ) {
        CONTAINER("container", "Ubuntu 容器", "proot-distro 和一个 Ubuntu 24.04 容器，工具在其中运行（REA 用的也是它）。", "≈150 MB",
            "Ubuntu chroot", "这台手机上的 Ubuntu chroot：工具直接装进去，无需额外添加。"),
        BASE("base", "基础工具", "Ubuntu 里的 curl、git、zip、unzip、xz、Python 和 binutils。Flutter、SDK 下载以及剥离 .so 文件都需要它们。", "≈70 MB"),
        JAVA("java", "Java 21", "OpenJDK 21，无图形界面。Gradle 和 Android SDK 工具都在它上面运行（与 REA 共用）。", "≈290 MB"),
        SDK("sdk", "Android SDK", "命令行工具、Android 16（API 36）平台和 build-tools 36、Termux 的 arm64 aapt2（Google 的只有 x86_64 版）以及适合手机的 Gradle 设置。", "≈500 MB",
            chrootDescription = "命令行工具、Android 16（API 36）平台和 build-tools 36、Ubuntu 的 arm64 aapt2（Google 的只有 x86_64 版）以及适合手机的 Gradle 设置。"),
        LAUNCHER("launcher", "adev 命令", "adev 在容器里运行命令，所有工具都在 PATH 中（adev ./gradlew assembleDebug）；adev-new 会创建一个可用的 hello world 项目。", "<1 MB",
            chrootDescription = "adev 运行命令时所有工具都在 PATH 中（adev ./gradlew assembleDebug）；adev-new 会创建一个可用的 hello world 项目。"),
        FLUTTER("flutter", "Flutter", "从 GitHub 克隆的 Flutter stable 及其 Android 引擎文件。再次安装即可更新。", "≈1.5 GB"),
        FLUTTER_RELEASE("flutter-release", "Flutter 发布构建", "Flutter 的发布编译器（gen_snapshot）只有 x86-64 电脑版。这里通过 qemu（Termux）配合 Ubuntu 的 x86-64 C 库来运行它，因此 flutter build apk --release 可以正常使用；每次发布构建会多花几分钟。debug 构建不需要它。", "≈110 MB",
            chrootDescription = "Flutter 的发布编译器（gen_snapshot）只有 x86-64 电脑版。这里通过 Ubuntu 的 qemu-user 配合 Ubuntu 的 x86-64 C 库来运行它，因此 flutter build apk --release 可以正常使用；每次发布构建会多花几分钟。debug 构建不需要它。"),
        NODE("node", "Node.js 24", "通过 nvm 安装（REA 用的也是这个 Node.js）。React Native 和 Expo 依赖它运行。", "≈240 MB"),
        NDK("ndk", "C/C++ (NDK)", "用于 C/C++ 代码的 Android NDK 和 CMake：React Native 的新架构、带 CMake 的应用和插件。Google 只为 x86-64 电脑构建它们，所以其中的程序会换成 Ubuntu 的 arm64 LLVM、CMake 和 Ninja。", "≈1.5 GB"),
        ADB("adb", "adb", "终端里的 adb，用来安装和调试你在这台手机上构建的应用。在「ADB 连接」中连接它。", "≈10 MB",
            "adb 与 fastboot", "Ubuntu 的 adb 和 fastboot，用来安装和调试你在这台手机上构建的应用；不需要 sudo（USB / OTG 设备也可以）。在「ADB 连接」中连接 adb。");

        val label: String get() = chrootLabel?.takeIf { ChrootSetup.install() != null } ?: termuxLabel
        val description: String get() = chrootDescription?.takeIf { ChrootSetup.install() != null } ?: termuxDescription

        val needs: List<Component>
            get() = when (this) {
                CONTAINER, ADB -> emptyList()
                BASE, JAVA -> listOf(CONTAINER)
                SDK -> listOf(CONTAINER, BASE, JAVA)
                LAUNCHER -> listOf(CONTAINER)
                FLUTTER -> listOf(CONTAINER, BASE, JAVA, SDK, LAUNCHER)
                FLUTTER_RELEASE -> listOf(CONTAINER, BASE, JAVA, SDK, LAUNCHER, FLUTTER)
                NODE -> listOf(CONTAINER, BASE)
                NDK -> listOf(CONTAINER, BASE, JAVA, SDK)
            }
    }

    /** The parts each framework needs. */
    fun componentsFor(framework: Framework): List<Component> = when (framework) {
        Framework.KOTLIN -> listOf(Component.CONTAINER, Component.BASE, Component.JAVA, Component.SDK, Component.LAUNCHER)
        Framework.FLUTTER -> componentsFor(Framework.KOTLIN) + Component.FLUTTER + Component.FLUTTER_RELEASE
        Framework.REACT_NATIVE -> componentsFor(Framework.KOTLIN) + Component.NODE + Component.NDK
    }

    data class State(
        val ready: Boolean = false,
        val bootstrapInstalled: Boolean = false,
        /** The tools live in the Ubuntu chroot (the phone's runtime), not in a proot container of AntiGem's environment. */
        val chroot: Boolean = false,
        /** Where projects go: ~/AndroidProjects of the Termux home, or of the chroot user's home. */
        val projectsDir: String? = null,
        val source: String = DEFAULT_SOURCE,
        /** Version of the downloaded setup files, null when not downloaded. */
        val filesVersion: String? = null,
        /** Newer setup files seen in the source, or null. */
        val filesUpdate: String? = null,
        val installed: Set<Component> = emptySet(),
        val containerName: String? = null,
        val flutterVersion: String? = null,
        val nodeVersion: String? = null,
        val platforms: List<String> = emptyList(),
        /** What is running (a [Component] step, "files", "batch", "doctor", "test-<framework>", "plugin", "uninstall"…). */
        val task: String? = null,
        val installing: Component? = null,
        val batch: List<Component> = emptyList(),
        val batchIndex: Int = 0,
        val progress: String? = null,
        val log: List<String> = emptyList(),
        val logTask: String? = null,
        val message: String? = null,
        val isError: Boolean = false,
        /** APKs the test builds made, by framework key. */
        val testApks: Map<String, String> = emptyMap(),
        val pluginInstalled: Boolean = false,
        val pluginVersion: String? = null
    ) {
        val filesReady: Boolean get() = filesVersion != null
        val busy: Boolean get() = task != null
        fun ready(framework: Framework): Boolean = componentsFor(framework).all { it in installed }
        val anyReady: Boolean get() = Framework.entries.any { ready(it) }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private lateinit var appContext: Context
    private var job: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private val http by lazy {
        OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()
    }

    private val prefs get() = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // ---------------- paths ----------------

    private val prefix get() = LocalEnvironmentManager.getPrefixDir(appContext)
    private val home get() = File(RuntimeEnvironments.appRuntime(appContext).homePath)
    private val shareDir get() = File(prefix, "share/antigem-android")
    private val pidFile get() = File(shareDir, ".task.pid")
    private fun rootfs() = File(prefix, "var/lib/proot-distro/containers/$CONTAINER/rootfs")
    val setupScriptPath: String get() = File(shareDir, "android-setup.sh").absolutePath
    val projectsPath: String get() = File(home, PROJECTS_DIR).absolutePath

    fun init(context: Context) {
        if (::appContext.isInitialized) return
        appContext = context.applicationContext
        _state.update { it.copy(source = prefs.getString("source", null) ?: DEFAULT_SOURCE) }
    }

    fun clearMessage() = _state.update { it.copy(message = null, isError = false) }

    private fun report(message: String, isError: Boolean = false) = _state.update { it.copy(message = message, isError = isError) }

    // ---------------- state ----------------

    /**
     * Re-reads what is installed and the setup files: only files, cheap enough to poll. In the Ubuntu chroot what is
     * installed comes from the setup script (a root call), at most every [CHROOT_STATUS_MS] unless [force].
     */
    fun refresh(force: Boolean = false) = scope.launch { refreshNow(force) }

    private const val CHROOT_STATUS_MS = 15_000L
    @Volatile private var chrootStatus: Map<String, String>? = null
    @Volatile private var chrootStatusFor: String? = null
    @Volatile private var chrootStatusAt = 0L

    /** The setup script's `status` in [install] (cached); null when the chroot can't be asked. */
    private suspend fun chrootStatus(install: ChrootInstall, force: Boolean): Map<String, String>? {
        val fresh = chrootStatusFor == install.path && System.currentTimeMillis() - chrootStatusAt < CHROOT_STATUS_MS
        if (!force && fresh) return chrootStatus
        var status = ChrootSetup.status(appContext, install, CHROOT_SHARE, "android-setup.sh")
        // the setup files were downloaded but never copied into this chroot (e.g. it became the runtime later)
        if (status == null && File(shareDir, "android-setup.sh").exists() && copyFilesToChroot(install)) {
            status = ChrootSetup.status(appContext, install, CHROOT_SHARE, "android-setup.sh")
        }
        chrootStatus = status
        chrootStatusFor = install.path
        chrootStatusAt = System.currentTimeMillis()
        return status
    }

    /** [refreshNow] for the Ubuntu chroot: everything from the setup script's status. */
    private suspend fun refreshChroot(install: ChrootInstall, force: Boolean) {
        val status = chrootStatus(install, force).orEmpty()
        val installed = buildSet {
            // the chroot is the container
            add(Component.CONTAINER)
            Component.entries.filter { status[it.step] == "yes" }.forEach { add(it) }
        }
        val filesVersion = runCatching { JSONObject(File(shareDir, "files.json").readText()).optString("version").ifBlank { null } }
            .getOrNull()?.takeIf { File(shareDir, "android-setup.sh").exists() }
        val testApks = Framework.entries.mapNotNull { f -> status["apk_${f.key}"]?.ifBlank { null }?.let { f.key to it } }.toMap()
        val plugin = BrowserExtensionManager.instance.extensions.firstOrNull { it.id == PLUGIN_ID }
        _state.update {
            it.copy(
                ready = true,
                bootstrapInstalled = true,
                chroot = true,
                projectsDir = status["projects"]?.ifBlank { null },
                filesVersion = filesVersion,
                filesUpdate = it.filesUpdate?.takeIf { v -> v != filesVersion },
                installed = installed,
                containerName = status["os"]?.ifBlank { null } ?: install.os,
                flutterVersion = status["flutter_version"]?.ifBlank { null },
                nodeVersion = status["node_version"]?.ifBlank { null },
                platforms = status["platforms"].orEmpty().split(' ').filter { p -> p.isNotBlank() }.sorted(),
                testApks = testApks,
                pluginInstalled = plugin != null,
                pluginVersion = plugin?.version
            )
        }
    }

    /**
     * Whether the downloaded setup files know the Ubuntu chroot (1.1.0 and newer list adev-chroot). Older ones only know
     * Termux and would run their Termux steps inside the chroot.
     */
    private fun filesSupportChroot(): Boolean = runCatching {
        val arr = JSONObject(File(shareDir, "files.json").readText()).optJSONArray("files")
        (0 until (arr?.length() ?: 0)).any { arr!!.getString(it) == "adev-chroot" }
    }.getOrDefault(false)

    private fun chrootFilesError(): String {
        val v = runCatching { JSONObject(File(shareDir, "files.json").readText()).optString("version") }.getOrNull()?.ifBlank { null }
        return "这些安装文件（${v ?: "版本未知"}）早于支持 Ubuntu chroot 的版本。请等源里的版本到 1.1.0 或更新后重新获取安装文件。"
    }

    /** The downloaded setup files, copied into the chroot's [CHROOT_SHARE] (they run there). */
    private suspend fun copyFilesToChroot(install: ChrootInstall): Boolean {
        if (!filesSupportChroot()) return false
        val names = runCatching {
            val arr = JSONObject(File(shareDir, "files.json").readText()).optJSONArray("files")
            (0 until (arr?.length() ?: 0)).map { arr!!.getString(it) }
        }.getOrDefault(emptyList()).filter { Regex("[A-Za-z0-9._-]+").matches(it) } + "files.json"
        val r = ChrootSetup.copyIn(appContext, install, shareDir, names.distinct(), CHROOT_SHARE) { name -> !name.endsWith(".json") }
        if (!r.ok) Log.w(TAG, "copying the setup files into the chroot: ${r.message()}")
        return r.ok
    }

    private suspend fun refreshNow(force: Boolean = false) {
        val ctx = appContext
        ChrootSetup.install()?.let { refreshChroot(it, force); return }
        val root = rootfs()
        val bin = File(prefix, "bin")
        val sdk = File(root, SDK)
        val installed = buildSet {
            if (File(root, "usr/bin/apt-get").exists()) add(Component.CONTAINER)
            if (File(root, "usr/bin/git").exists() && File(root, "usr/bin/zip").exists() && File(root, "usr/bin/objcopy").exists()) add(Component.BASE)
            if (File(root, "$JAVA_HOME/bin/javac").exists()) add(Component.JAVA)
            if (File(sdk, "cmdline-tools/latest/lib/sdkmanager-classpath.jar").exists() && File(sdk, "platforms/$PLATFORM").isDirectory &&
                File(bin, "aapt2").exists()) add(Component.SDK)
            if (File(bin, "adev").exists() && File(shareDir, "adev-new").exists()) add(Component.LAUNCHER)
            if (File(root, "root/tools/flutter/bin/cache/dart-sdk/bin/dart").exists()) add(Component.FLUTTER)
            if (File(root, "root/tools/flutter/bin/cache/artifacts/engine/android-arm64-release/linux-arm64/gen_snapshot").exists() &&
                File(bin, "qemu-x86_64").exists()) add(Component.FLUTTER_RELEASE)
            if (File(root, "root/tools/node/bin/node").exists()) add(Component.NODE)
            if (File(sdk, "ndk-arm64.txt").exists() && File(root, "usr/bin/cmake").exists()) add(Component.NDK)
            if (File(bin, "adb").exists()) add(Component.ADB)
        }
        val flutterVersion = runCatching {
            JSONObject(File(root, "root/tools/flutter/bin/cache/flutter.version.json").readText()).optString("frameworkVersion").ifBlank { null }
        }.getOrNull()
        val nodeVersion = runCatching { File(root, "root/tools/node").canonicalFile.name }.getOrNull()?.takeIf { it.startsWith("v") }
        val filesVersion = runCatching { JSONObject(File(shareDir, "files.json").readText()).optString("version").ifBlank { null } }
            .getOrNull()?.takeIf { File(shareDir, "android-setup.sh").exists() }
        val testApks = Framework.entries.mapNotNull { f -> testApk(f)?.takeIf { File(it).exists() }?.let { f.key to it } }.toMap()
        val plugin = BrowserExtensionManager.instance.extensions.firstOrNull { it.id == PLUGIN_ID }
        _state.update {
            it.copy(
                ready = true,
                bootstrapInstalled = RuntimeEnvironments.appRuntime(ctx).isInstalled,
                chroot = false,
                projectsDir = projectsPath,
                filesVersion = filesVersion,
                filesUpdate = it.filesUpdate?.takeIf { v -> v != filesVersion },
                installed = installed,
                containerName = runCatching {
                    File(root, "etc/os-release").readLines().firstOrNull { l -> l.startsWith("PRETTY_NAME=") }
                        ?.substringAfter('=')?.trim('"')
                }.getOrNull(),
                flutterVersion = flutterVersion,
                nodeVersion = nodeVersion,
                platforms = File(sdk, "platforms").list()?.sorted().orEmpty(),
                testApks = testApks,
                pluginInstalled = plugin != null,
                pluginVersion = plugin?.version
            )
        }
    }

    /** Where `android-setup.sh test <framework>` leaves the APK. */
    fun testApk(framework: Framework): String? {
        val dir = File(home, "$PROJECTS_DIR/hello-${framework.key}")
        return when (framework) {
            Framework.KOTLIN -> File(dir, "app/build/outputs/apk/debug/app-debug.apk")
            Framework.FLUTTER -> File(dir, "build/app/outputs/flutter-apk/app-debug.apk")
            Framework.REACT_NATIVE -> File(dir, "android/app/build/outputs/apk/debug/app-debug.apk")
        }.absolutePath
    }

    // ---------------- setup files (downloaded, never bundled) ----------------

    fun setSource(source: String) {
        val value = source.trim().ifBlank { DEFAULT_SOURCE }
        val parsed = PluginRepositories.parse(value)
        val label = if (parsed.ref.isBlank()) "${parsed.slug}@main" else parsed.label
        prefs.edit().putString("source", label).apply()
        _state.update { it.copy(source = label, filesUpdate = null) }
    }

    private fun rawUrl(file: String): String {
        val repo = PluginRepositories.parse(_state.value.source)
        val ref = repo.ref.ifBlank { "main" }
        return "https://raw.githubusercontent.com/${repo.slug}/$ref/$SCRIPTS_PATH/$file"
    }

    fun downloadSetupFiles() = runTask("files") { fetchSetupFiles() }

    private suspend fun fetchSetupFiles() {
        _state.update { it.copy(progress = "正在读取文件列表…") }
        val listUrl = rawUrl("files.json")
        appendLog("Source: ${_state.value.source}")
        appendLog(listUrl)
        val index = JSONObject(httpGet(listUrl))
        val version = index.optString("version").ifBlank { throw IllegalStateException("files.json 缺少 version") }
        val files = index.optJSONArray("files") ?: throw IllegalStateException("files.json 没有列出文件")
        shareDir.mkdirs()
        for (i in 0 until files.length()) {
            val name = files.getString(i)
            require(Regex("[A-Za-z0-9._-]+").matches(name)) { "files.json 中的文件名无效：$name" }
            _state.update { it.copy(progress = "正在下载 $name（${i + 1}/${files.length()}）…") }
            val target = File(shareDir, name)
            val partial = File(shareDir, "$name.part")
            partial.writeText(httpGet(rawUrl(name)))
            if (!partial.renameTo(target)) { partial.copyTo(target, overwrite = true); partial.delete() }
            if (!name.endsWith(".json")) runCatching { Os.chmod(target.absolutePath, 493) }
            appendLog("✓ $name")
        }
        File(shareDir, "files.json").writeText(index.toString(1))
        relocateSetupFiles()
        appendLog("✓ Setup files $version in ${shareDir.absolutePath}")
        ChrootSetup.install()?.let { install ->
            if (!filesSupportChroot()) throw IllegalStateException(chrootFilesError())
            if (!copyFilesToChroot(install)) throw IllegalStateException("无法把安装文件复制进 Ubuntu chroot")
            appendLog("✓ Copied into the Ubuntu chroot: $CHROOT_SHARE")
        }
        _state.update { it.copy(filesUpdate = null) }
        // New adev / adev-new versions reach the terminal through the launcher step
        if (Component.LAUNCHER in _state.value.installed) shellTask("正在更新 adev 命令…", "launcher", 600)
    }

    fun checkForUpdate() = scope.launch {
        runCatching { JSONObject(httpGet(rawUrl("files.json"))).optString("version") }
            .onSuccess { remote ->
                val local = _state.value.filesVersion
                // only a newer version is an update (a repository behind the downloaded files is no downgrade offer)
                val newer = remote.isNotBlank() && (local == null || (ai.antigem.ui.browser.PluginVersions.compare(remote, local) ?: 0) > 0)
                _state.update { it.copy(filesUpdate = remote.takeIf { newer }) }
            }
            .onFailure { Log.w(TAG, "update check failed: ${it.message}") }
    }

    // ---------------- install ----------------

    /** [wanted] plus whatever they need that is missing, in install order. */
    fun plan(wanted: Collection<Component>, reinstall: Boolean = false): List<Component> {
        val installed = _state.value.installed
        val result = mutableSetOf<Component>()
        for (c in wanted) {
            c.needs.filter { it !in installed }.forEach { result.add(it) }
            if (reinstall || c !in installed) result.add(c)
        }
        return result.sortedBy { it.ordinal }
    }

    /** Installs one component (and what it needs); installs it again when it is already there (repair / update). */
    fun install(component: Component) = installAll(plan(listOf(component), reinstall = true), single = component)

    /** Installs [components] (already planned) one step after another, stopping at the first failure. */
    fun installAll(components: List<Component>, single: Component? = null) {
        if (components.isEmpty()) {
            report("所选部件都已安装。")
            return
        }
        runTask(single?.step ?: "batch") {
            if (!_state.value.filesReady) fetchSetupFiles()
            _state.update { it.copy(batch = components, batchIndex = 0) }
            for ((i, c) in components.withIndex()) {
                _state.update { it.copy(installing = c, batchIndex = i) }
                val label = if (components.size > 1) "第 ${i + 1}/${components.size} 步 · ${c.label}" else c.label
                if (!shellTask("$label…", c.step, 3600)) return@runTask
                refreshNow(force = true)
            }
            report(if (components.size == 1) "已安装 ${components[0].label}。" else "已安装 ${components.size} 个部件。")
        }
    }

    /** Creates (once) and builds a hello-world app of [framework] in ~/AndroidProjects, to check the setup works. */
    fun testBuild(framework: Framework) = runTask("test-${framework.key}") {
        if (shellTask("正在构建 ${framework.label} 的 hello world（首次构建要下载很多东西，需要几分钟）…", "test ${framework.key}", 3600)) {
            refreshNow(force = true)
            report("${framework.label} 可以正常工作：测试 APK 位于 ${_state.value.testApks[framework.key] ?: testApk(framework)}")
        }
    }

    /**
     * Opens Android's package installer for a built APK; first asks for "install unknown apps" when not allowed yet.
     * An APK in the Ubuntu chroot is copied out into the app's cache first (the app cannot read the chroot).
     */
    fun installApk(path: String) {
        val chroot = ChrootSetup.install()
        if (chroot != null) {
            scope.launch {
                val dest = File(appContext.cacheDir, "chroot-apk/${File(path).name}")
                val r = ChrootManager.copyOut(appContext, chroot, path, dest)
                if (!r.ok || !dest.isFile) {
                    report("无法从 Ubuntu chroot 复制出 APK：${r.message()}", isError = true)
                    return@launch
                }
                withContext(Dispatchers.Main) { openInstaller(dest.absolutePath) }
            }
            return
        }
        openInstaller(path)
    }

    private fun openInstaller(path: String) {
        val ctx = appContext
        runCatching {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O && !ctx.packageManager.canRequestPackageInstalls()) {
                ctx.startActivity(
                    android.content.Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, android.net.Uri.parse("package:${ctx.packageName}"))
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                )
                report("请允许 AntiGem 安装应用，然后再次点按「安装」。")
                return
            }
            val uri = androidx.core.content.FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", File(path))
            ctx.startActivity(
                android.content.Intent(android.content.Intent.ACTION_VIEW)
                    .setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }.onFailure { report("无法打开安装程序：${it.message}", isError = true) }
    }

    fun stop() {
        val chroot = ChrootSetup.install()
        if (chroot != null) {
            scope.launch { ChrootSetup.stopScript(appContext, chroot, CHROOT_SHARE) }
        } else {
            val pid = runCatching { pidFile.readText().trim().toInt() }.getOrNull()
            if (pid != null) scope.launch { killTree(pid) }
        }
        job?.cancel()
        report("已停止。再次运行该步骤即可完成，它会从上次中断处继续。", isError = true)
    }

    fun runDoctor() = runTask("doctor") { shellTask("正在检查工具…", "doctor", 300) }

    fun cleanCache() = runTask("clean-cache") {
        if (shellTask("正在删除 Gradle 缓存…", "clean-cache", 600)) report("已删除 Gradle 缓存。下次构建会重新下载所需内容。")
    }

    fun uninstallFlutter() = runTask("uninstall-flutter") {
        if (shellTask("正在移除 Flutter…", "uninstall-flutter", 600)) report("已移除 Flutter。")
    }

    fun uninstall() = runTask("uninstall") {
        if (shellTask("正在移除 Android 工具…", "uninstall", 900)) report("已移除 Android SDK、Flutter、Gradle 文件和 adev。容器、Java、Node.js 和你的项目都会保留。")
    }

    // ---------------- the skill plugin ----------------

    /** Installs (or updates) the Android Development skill plugin from the source repository. */
    fun installSkillPlugin() = runTask("plugin") {
        PluginRepositories.init(appContext)
        val wanted = PluginRepositories.parse(_state.value.source)
        _state.update { it.copy(progress = "正在把 ${wanted.label} 添加到插件仓库…") }
        val repo = PluginRepositories.repos.firstOrNull { it.slug.equals(wanted.slug, ignoreCase = true) }
            ?: withContext(Dispatchers.Main) {
                val plain = if (wanted.ref == "main") wanted.copy(ref = "") else wanted
                PluginRepositories.add(plain)
                plain
            }
        appendLog("Repository: ${repo.label}")
        _state.update { it.copy(progress = "正在读取 ${repo.label}…") }
        PluginRepositories.refresh(repo)
        val listing = PluginRepositories.listings[repo.label]
            ?: throw IllegalStateException(PluginRepositories.errors[repo.label] ?: "无法读取 ${repo.label}")
        val plugin = listing.plugins.firstOrNull { it.id == PLUGIN_ID || it.path.substringAfterLast('/') == PLUGIN_ID }
            ?: throw IllegalStateException("${repo.label} 中没有 Android 开发插件")
        val existing = PluginRepositories.installedFor(repo, plugin)
        _state.update { it.copy(progress = "正在安装 Android 开发技能 ${plugin.version}…") }
        val result = PluginRepositories.install(repo, plugin, existing?.folderName ?: PLUGIN_ID, existing?.id)
        appendLog("✓ ${result.name} ${result.version} in ${result.dirPath}")
        report("Android 开发技能 ${result.version} 已安装。可以在聊天中用 /plu: 交给 agent，或在 agent 的 MCP 设置里使用 Custom Plugin MCP 预设。")
    }

    // ---------------- helpers ----------------

    private fun runTask(task: String, block: suspend () -> Unit) {
        if (job?.isActive == true) {
            report("已有任务在运行。请等待，或点按「停止」。", isError = true)
            return
        }
        // REA installs into the same container: two apt runs at once would wait on each other's lock
        if (ReaManager.state.value.busy) {
            report("REA 的安装正在同一个容器里进行，请等它完成。", isError = true)
            return
        }
        job = scope.launch {
            _state.update {
                it.copy(task = task, logTask = task, log = emptyList(), progress = null, message = null, isError = false,
                    installing = null, batch = emptyList(), batchIndex = 0)
            }
            acquireWakeLock()
            try {
                block()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "$task failed", e)
                appendLog("✗ ${e.message ?: e.javaClass.simpleName}")
                report(e.message ?: "失败", isError = true)
            } finally {
                releaseWakeLock()
                pidFile.delete()
                // also after Stop (the job is cancelled; reading the chroot's status still has to happen)
                withContext(NonCancellable) { runCatching { refreshNow(force = true) } }
                _state.update { it.copy(task = null, progress = null, installing = null) }
            }
        }
    }

    /**
     * The setup files are written for com.termux (/data/data/com.termux/files/…). In ai.antigem (and the ai.antidev
     * debug build) they are rewritten for this app's package, like Termux packages, else the scripts look for the
     * container and their tools in com.termux's folder. Runs before every step too, for files downloaded before.
     */
    private fun relocateSetupFiles() {
        runCatching { TermuxRelocation.relocateIfNeeded(appContext, shareDir) }
            .onFailure { Log.w(TAG, "relocating the setup files: ${it.message}") }
    }

    /** Runs `android-setup.sh <step>`, streaming its output into the log; false (and an error message) on failure. */
    private suspend fun shellTask(progress: String, step: String, timeoutSeconds: Long): Boolean {
        val script = File(shareDir, "android-setup.sh")
        if (!script.exists()) throw IllegalStateException("缺少安装文件。请先点按「获取安装文件」。")
        ChrootSetup.install()?.let { return chrootTask(it, progress, step, timeoutSeconds) }
        relocateSetupFiles()
        _state.update { it.copy(progress = progress) }
        appendLog("$ bash android-setup.sh $step")
        // $$ is this shell, and exec keeps its PID for the script: Stop kills that process tree
        val command = "echo \$\$ > '${pidFile.absolutePath}'; exec bash '${script.absolutePath}' $step < /dev/null"
        val result = RuntimeEnvironments.appRuntime(appContext).executeCommand(
            command, timeoutSeconds = timeoutSeconds,
            customEnv = mapOf("DEBIAN_FRONTEND" to "noninteractive"),
            onOutputLine = { line -> if (line.isNotBlank()) appendLog(line.trimEnd()) }
        )
        if (result.exitCode != 0) {
            val last = _state.value.log.lastOrNull { it.startsWith("✗") }?.removePrefix("✗ ")
            report(last ?: "步骤「$step」失败（退出码 ${result.exitCode}）。请查看日志后重新运行。", isError = true)
            return false
        }
        return true
    }

    /** [shellTask] in the Ubuntu chroot: the same `android-setup.sh <step>`, run inside the chroot as root. */
    private suspend fun chrootTask(install: ChrootInstall, progress: String, step: String, timeoutSeconds: Long): Boolean {
        if (!filesSupportChroot()) throw IllegalStateException(chrootFilesError())
        if (!copyFilesToChroot(install)) throw IllegalStateException("无法把安装文件复制进 Ubuntu chroot（root 权限不足？）")
        _state.update { it.copy(progress = progress) }
        appendLog("$ bash android-setup.sh $step   (in the Ubuntu chroot, as root)")
        val r = ChrootSetup.runScript(appContext, install, CHROOT_SHARE, "android-setup.sh", step.split(' ').filter { it.isNotBlank() },
            timeoutSeconds * 1000) { line -> if (line.isNotBlank()) appendLog(line.trimEnd()) }
        if (!r.ok) {
            val last = _state.value.log.lastOrNull { it.startsWith("✗") }?.removePrefix("✗ ")
            report(last ?: "步骤「$step」失败（退出码 ${r.exitCode}）。请查看日志后重新运行。", isError = true)
            return false
        }
        return true
    }

    private fun appendLog(line: String) = _state.update { it.copy(log = (it.log + line).takeLast(600)) }

    private fun acquireWakeLock() {
        runCatching {
            val pm = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AntiGem:android-dev-setup").apply {
                setReferenceCounted(false)
                acquire(3 * 60 * 60 * 1000L)
            }
        }.onFailure { Log.w(TAG, "wake lock: ${it.message}") }
    }

    private fun releaseWakeLock() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
    }

    /** SIGTERM to [root] and every process under it (read from /proc; all run as this app's UID), SIGKILL to survivors. */
    private suspend fun killTree(root: Int) {
        fun children(): Map<Int, List<Int>> = File("/proc").listFiles().orEmpty().mapNotNull { dir ->
            val pid = dir.name.toIntOrNull() ?: return@mapNotNull null
            val stat = runCatching { File(dir, "stat").readText() }.getOrNull() ?: return@mapNotNull null
            val ppid = stat.substringAfterLast(')').trim().split(' ').getOrNull(1)?.toIntOrNull() ?: return@mapNotNull null
            ppid to pid
        }.groupBy({ it.first }, { it.second })

        fun tree(): List<Int> {
            val map = children()
            val out = mutableListOf(root)
            var i = 0
            while (i < out.size) { out.addAll(map[out[i]].orEmpty()); i++ }
            return out
        }
        tree().forEach { runCatching { Os.kill(it, OsConstants.SIGTERM) } }
        delay(1500)
        tree().forEach { pid -> if (File("/proc/$pid").exists()) runCatching { Os.kill(pid, OsConstants.SIGKILL) } }
    }

    private suspend fun httpGet(url: String): String = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(url).header("User-Agent", "AntiGem/${ai.antigem.data.preferences.AppBuildConfig.versionName}").build()
        http.newCall(request).execute().use { response ->
            if (response.code == 404) throw IllegalStateException("未找到：$url（仓库是否已推送、源是否填对？）")
            if (!response.isSuccessful) throw IllegalStateException("下载失败（HTTP ${response.code}）：$url")
            response.body?.string() ?: throw IllegalStateException("响应为空：$url")
        }
    }
}
