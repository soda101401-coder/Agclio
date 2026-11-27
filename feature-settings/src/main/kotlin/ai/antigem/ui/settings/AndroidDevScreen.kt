package ai.antigem.ui.settings

import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.core.resources.R
import ai.antigem.data.adb.AdbConnectManager
import ai.antigem.data.androiddev.AndroidDevManager
import ai.antigem.data.androiddev.AndroidDevManager.Component
import ai.antigem.data.androiddev.AndroidDevManager.Framework
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.QuotaGreen
import ai.antigem.ui.components.bouncyVerticalScroll
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsCheckbox
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsDisclosureHeader
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsProgress
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

/**
 * Settings → Android Development: installs what is needed to build Android apps on the phone (Kotlin / Java /
 * Compose, Flutter, React Native) in the proot-distro Ubuntu container or Ubuntu chroot, builds a hello world
 * to verify, and installs the skill. Detailed `adev` commands & terminal instructions are curated in the Guide dialog.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AndroidDevScreen(
    cardBg: Color,
    cardBorder: BorderStroke,
    onOpenAdbConnect: () -> Unit,
    onOpenPlugins: () -> Unit
) {
    val context = LocalContext.current
    LaunchedEffect(Unit) {
        AndroidDevManager.init(context)
        AdbConnectManager.init(context)
        AdbConnectManager.refresh(quiet = true)
        AndroidDevManager.refresh()
        AndroidDevManager.checkForUpdate()
        while (true) {
            delay(2000)
            if (!AndroidDevManager.state.value.busy) AndroidDevManager.refresh()
        }
    }
    val state by AndroidDevManager.state.collectAsState()
    val adb by AdbConnectManager.state.collectAsState()
    val busy = state.busy

    val view = LocalView.current
    DisposableEffect(busy) {
        view.keepScreenOn = busy
        onDispose { view.keepScreenOn = false }
    }

    var confirm by remember { mutableStateOf<String?>(null) }
    var page by remember { mutableStateOf<String?>(null) }
    var chosenFramework by remember { mutableStateOf(Framework.KOTLIN) }
    var showGuide by remember { mutableStateOf(false) }

    Column(
        Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).padding(SettingsDesign.PageGutter),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        IntroCard(state, cardBg)

        state.message?.let { msg ->
            DsHintBanner(
                text = msg,
                icon = if (state.isError) Icons.Outlined.ErrorOutline else Icons.Outlined.CheckCircle,
                tone = if (state.isError) DsStatusTone.DANGER else DsStatusTone.SUCCESS,
                actionLabel = stringResource(R.string.browser_screen_dismiss),
                onAction = AndroidDevManager::clearMessage
            )
        }

        if (!state.ready) {
            DsLoadingRow(stringResource(R.string.bridge_ui_checking))
            return@Column
        }
        if (!state.bootstrapInstalled) {
            DevInfoCard("先安装终端", cardBg, cardBorder) {
                Hint(stringResource(R.string.android_dev_screen_the_tools_install_into_antigem_s_terminal))
            }
            return@Column
        }

        SettingsSectionTitle("开发框架")
        DevToolMenu(Framework.entries.map { framework ->
            DevToolEntry(framework.label, Icons.Outlined.Code,
                if (state.ready(framework)) "已就绪" else "未就绪", state.ready(framework)) {
                chosenFramework = framework
                page = "安装与更新"
            }
        }, cardBg)
        SettingsSectionTitle("工具链")
        DevToolMenu(listOf(
            DevToolEntry("安装与更新", Icons.Outlined.Download, state.filesUpdate?.let { "可更新" } ?: state.filesVersion?.let { "v$it" }) { page = "安装与更新" },
            DevToolEntry("组件管理", Icons.Outlined.Build, "${state.installed.size}/${Component.entries.size}") { page = "组件管理" },
            DevToolEntry("测试构建", Icons.Outlined.PlayArrow, state.testApks.size.takeIf { it > 0 }?.toString()) { page = "测试构建" },
            DevToolEntry("环境诊断", Icons.Outlined.HealthAndSafety) { page = "环境诊断" },
            DevToolEntry("技能与插件", Icons.Outlined.Extension) { page = "技能与插件" },
            DevToolEntry("ADB 连接", Icons.Outlined.PhonelinkSetup, if (adb.connectedDevice != null) "已连接" else "未连接", adb.connectedDevice != null, onClick = onOpenAdbConnect)
        ), cardBg)
        DevToolMenu(buildList {
            add(DevToolEntry("使用指南", Icons.Outlined.MenuBook) { showGuide = true })
            if (state.installed.any { it == Component.SDK || it == Component.FLUTTER || it == Component.LAUNCHER })
                add(DevToolEntry("存储管理", Icons.Outlined.Storage) { page = "存储管理" })
        }, cardBg)
        if (busy) {
            DsLoadingRow(state.progress ?: state.task.orEmpty())
            DsButton(text = stringResource(R.string.chat_input_bar_stop), kind = DsButtonKind.OUTLINE, onClick = AndroidDevManager::stop)
        }
        if (page == null) DevToolLog(state.log)
    }
    page?.let { selected ->
        SettingsSubPage(title = selected, onBack = { page = null }) {
            when (selected) {
                "安装与更新" -> {
                    DevToolSetupFiles(cardBg, state.filesVersion?.toString(), state.filesUpdate?.toString(),
                        state.source, AndroidDevManager.DEFAULT_SOURCE, busy,
                        stringResource(R.string.android_dev_screen_the_setup_script_android_setup_sh_and),
                        onSource = { AndroidDevManager.setSource(it); AndroidDevManager.checkForUpdate() },
                        onDownload = AndroidDevManager::downloadSetupFiles, onCheck = AndroidDevManager::checkForUpdate) {
                        TaskOutput(state, "files")
                    }
                    InstallStep(state, cardBg, cardBorder, chosenFramework)
                }
                "组件管理" -> {
                    DsSettingsGroup(Component.entries.size, containerColor = cardBg) { index ->
                        PartRow(Component.entries[index], state, checked = false, busy = busy, onCheck = null)
                    }
                    if (isInstallTask(state.task) || isInstallTask(state.logTask)) BatchProgress(state)
                    if (isInstallTask(state.task)) DsButton(text = stringResource(R.string.chat_input_bar_stop), kind = DsButtonKind.OUTLINE, onClick = AndroidDevManager::stop)
                }
                "测试构建" -> {
        // Step 3: test build
        StepCard(
            3,
            stringResource(R.string.android_dev_screen_build_a_test_app),
            if (state.testApks.isNotEmpty()) stringResource(R.string.android_dev_screen_built, state.testApks.size.toString()) else null,
            cardBg,
            cardBorder
        ) {
            Hint(stringResource(R.string.android_dev_screen_creates_a_hello_world_app_in_and, AndroidDevManager.PROJECTS_DIR.toString()))
            Framework.entries.forEach { f -> TestBuildRow(f, state, busy) }
            if (state.task?.startsWith("test-") == true || state.logTask?.startsWith("test-") == true) {
                TaskOutput(state, state.task ?: state.logTask!!)
            }
        }


                }
                "环境诊断" -> {
        DevInfoCard("检查工具", cardBg, cardBorder) {
            Hint("列出 Ubuntu 中各工具版本：Java、SDK 平台、aapt2、adb、Node.js、Flutter、CMake。")
            DsButton(
                text = stringResource(R.string.android_dev_screen_check),
                enabled = !busy && Component.CONTAINER in state.installed && state.filesReady,
                kind = DsButtonKind.OUTLINE,
                leadingIcon = Icons.Outlined.HealthAndSafety,
                onClick = AndroidDevManager::runDoctor
            )
            TaskOutput(state, "doctor")
        }


                }
                "技能与插件" -> SkillCard(state, busy, cardBg, cardBorder) { page = null; onOpenPlugins() }
                "存储管理" -> RemoveCard(state, busy, cardBg, cardBorder, initiallyOpen = true) { confirm = it }
            }
        }
    }

    confirm?.let { what ->
        val (title, text, action) = when (what) {
            "uninstall-flutter" -> Triple("移除 Flutter？", "会删除 Flutter 及其包缓存（约 1.5 GB）。你的 Flutter 项目会保留。", { AndroidDevManager.uninstallFlutter() })
            "clean-cache" -> Triple("删除 Gradle 缓存？", "释放 Gradle 下载占用的空间。之后每个项目重新构建时会再次下载（较慢）。", { AndroidDevManager.cleanCache() })
            else -> Triple(
                "移除 Android 工具？",
                if (state.chroot) "会删除 Android SDK、Flutter、Gradle 的文件和 adev 命令。Java、Node.js、adb 和 fastboot（REA 会用到）以及你的项目都保留在 Ubuntu chroot 中。"
                else "会删除 Android SDK、Flutter、Gradle 的文件和 adev 命令。Ubuntu 容器、Java、Node.js（REA 会用到）以及你的项目都会保留。",
                { AndroidDevManager.uninstall() }
            )
        }
        DsConfirmDialog(
            title = title,
            message = text,
            confirmLabel = stringResource(R.string.browser_screen_delete),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onConfirm = { action(); confirm = null },
            onDismiss = { confirm = null }
        )
    }

    if (showGuide) {
        AndroidDevFeatureGuideDialog(state = state, onDismiss = { showGuide = false })
    }
}

@Composable
private fun AndroidDevFeatureGuideDialog(state: AndroidDevManager.State, onDismiss: () -> Unit) {
    val repo = runCatching { ai.antigem.ui.browser.PluginRepositories.parse(state.source) }.getOrNull()
    val raw = "https://raw.githubusercontent.com/${repo?.slug ?: "Santoshkurmi/antigem_plugins"}/${repo?.ref?.ifBlank { "main" } ?: "main"}/android-dev/skills/android-dev/scripts"
    val s = "\$PREFIX/share/antigem-android/android-setup.sh"
    val c = "sudo env ANTIGEM_RUNTIME=chroot bash /opt/antigem/share/antigem-android/android-setup.sh"
    val steps = if (state.chroot) listOf(
        "1. 查看全部步骤（文件位于 /opt/antigem/share/antigem-android）" to "$c help",
        "2. 安装 Kotlin / Java / Compose 工具链" to "$c kotlin",
        "3. 安装 Flutter 与 React Native 依赖" to "$c flutter flutter-release node ndk",
        "4. 检查环境并构建测试应用" to "$c doctor && $c test compose"
    ) else listOf(
        "1. 下载安装脚本" to
            "mkdir -p \$PREFIX/share/antigem-android && cd \$PREFIX/share/antigem-android && for f in files.json android-setup.sh adev adev-new; do curl -fsSLO $raw/\$f; done",
        "2. 查看全部步骤" to "bash $s help",
        "3. 安装 Kotlin / Java / Compose 工具链" to "bash $s kotlin",
        "4. 安装 Flutter 与 React Native 依赖" to "bash $s flutter flutter-release node ndk",
        "5. 检查环境并构建测试应用" to "bash $s doctor && bash $s test compose"
    )

    FeatureGuideDialog(title = "Android 开发使用指南", onDismiss = onDismiss) {
        DsGroupedCard {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("使用 adev 构建与创建项目", fontSize = 15.sp, fontWeight = FontWeight.Bold)
                Hint(stringResource(R.string.android_dev_screen_any_agent_that_can_run_terminal_commands))
                if (Component.LAUNCHER !in state.installed) Hint(stringResource(R.string.android_dev_screen_install_kotlin_java_above_first))
                DevCopyLine("adev-new compose ~/${AndroidDevManager.PROJECTS_DIR}/my-app", mono = true)
                DevCopyLine("cd ~/${AndroidDevManager.PROJECTS_DIR}/my-app && adev ./gradlew assembleDebug", mono = true)
                Hint("adev 会在当前目录自动配置 Java、Android SDK、Gradle、Flutter 和 Node.js 路径。adev-new 支持 compose、flutter 和 rn 模板。")
                DsHintBanner(
                    text = "路径约束：项目请放在 Termux / Ubuntu 主目录（例如 ~/${AndroidDevManager.PROJECTS_DIR}），不要放在共享存储（/sdcard），否则文件权限与符号链接会导致 Gradle / Flutter 构建失败。",
                    icon = DsRoundedIcons.About,
                    tone = DsStatusTone.WARNING
                )
            }
        }
        DsGroupedCard {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(stringResource(R.string.android_dev_screen_set_up_in_the_terminal), fontSize = 15.sp, fontWeight = FontWeight.Bold)
                steps.forEach { (label, command) ->
                    Hint(label)
                    DevCopyLine(command, mono = true)
                }
                Hint(stringResource(R.string.android_dev_screen_each_step_can_be_run_again_to))
            }
        }
        DsGroupedCard {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.android_dev_screen_try_in_chat), fontSize = 15.sp, fontWeight = FontWeight.Bold)
                listOf(
                    "在 ~/AndroidProjects/notes 里创建一个叫 Notes 的 Jetpack Compose 应用，构建 debug APK。",
                    "在 ~/AndroidProjects/counter 里做一个 Flutter 计数器应用，构建 debug APK 并安装到这台手机上。"
                ).forEach { DevCopyLine(it) }
            }
        }
    }
}

@Composable
private fun IntroCard(state: AndroidDevManager.State, cardBg: Color) {
    DsGroupedCard(containerColor = cardBg) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Android, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(22.dp))
                Spacer(Modifier.width(10.dp))
                Text(stringResource(R.string.android_dev_screen_build_android_apps_on_this_phone), fontSize = 15.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                when {
                    state.anyReady -> Pill(stringResource(R.string.android_dev_screen_ready), QuotaGreen)
                    state.installed.isNotEmpty() -> Pill(stringResource(R.string.android_dev_screen_partly_set_up), Amber)
                    else -> Pill(stringResource(R.string.android_dev_screen_not_set_up), MaterialTheme.colorScheme.primary)
                }
            }
            Hint(
                "本机 Android 工具链（Kotlin / Compose、Flutter、React Native），运行在" +
                    if (state.chroot) "Ubuntu chroot 中。" else "终端 Ubuntu 容器（与 REA 共用）中。"
            )
            val facts = listOfNotNull(
                state.containerName?.let { if (state.chroot) "Ubuntu chroot：$it" else "容器：$it" },
                state.platforms.takeIf { it.isNotEmpty() }?.let { "SDK：${it.joinToString()}" },
                state.flutterVersion?.let { "Flutter $it" },
                state.nodeVersion?.let { "Node.js $it" }
            )
            if (facts.isNotEmpty()) Mono(facts.joinToString(" · "))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun InstallStep(state: AndroidDevManager.State, cardBg: Color, cardBorder: BorderStroke, initialFramework: Framework) {
    val busy = state.busy
    val frameworks = remember(initialFramework) { mutableStateListOf(initialFramework) }
    val extras = remember { mutableStateListOf<Component>() }
    val wanted = (frameworks.flatMap { AndroidDevManager.componentsFor(it) } + extras).distinct()
    val plan = AndroidDevManager.plan(wanted)
    val readyCount = Framework.entries.count { state.ready(it) }

    StepCard(
        2, stringResource(R.string.claude_settings_screen_install),
        if (readyCount > 0) stringResource(R.string.android_dev_screen_of_ready, readyCount.toString(), Framework.entries.size.toString()) else null,
        cardBg, cardBorder,
        badgeColor = if (readyCount > 0) QuotaGreen else Amber
    ) {
        Hint(stringResource(R.string.android_dev_screen_pick_what_you_want_to_build_everything))

        Text(stringResource(R.string.android_dev_screen_what_will_you_build), fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        DsSettingsGroup(Framework.entries.size, containerColor = cardBg) { index ->
            val f = Framework.entries[index]
            FrameworkRow(f, state, f in frameworks, busy) { on ->
                if (on) frameworks.add(f) else frameworks.remove(f)
            }
        }
        Text(stringResource(R.string.android_dev_screen_extras), fontSize = 13.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 4.dp))
        DsSettingsGroup(2, containerColor = cardBg) { index ->
            val c = listOf(Component.ADB, Component.NDK)[index]
            PartRow(c, state, checked = c in extras, busy = busy) { on -> if (on) extras.add(c) else extras.remove(c) }
        }

        if (isInstallTask(state.task) || isInstallTask(state.logTask)) BatchProgress(state)
        if (!busy) {
            if (plan.isNotEmpty()) Hint("将安装 ${plan.size} 个组件：${plan.joinToString(", ") { it.label }}")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                DsButton(
                    text = if (plan.isEmpty()) stringResource(R.string.android_dev_screen_nothing_to_install) else stringResource(R.string.android_dev_screen_install_selected, plan.size.toString()),
                    enabled = plan.isNotEmpty(),
                                        onClick = { AndroidDevManager.installAll(plan) }
                )
            }
            if (!state.filesReady) Hint(stringResource(R.string.android_dev_screen_the_setup_files_are_downloaded_first))
        } else if (isInstallTask(state.task)) {
            Hint(stringResource(R.string.android_dev_screen_keep_antigem_open_the_screen_stays_on))
            DsButton(
                text = stringResource(R.string.chat_input_bar_stop),
                kind = DsButtonKind.DANGER,
                                onClick = AndroidDevManager::stop
            )
        }


    }
}

@Composable
private fun FrameworkRow(f: Framework, state: AndroidDevManager.State, checked: Boolean, busy: Boolean, onCheck: (Boolean) -> Unit) {
    val ready = state.ready(f)
    val missing = AndroidDevManager.componentsFor(f).filter { it !in state.installed }
    Column {
        DsSettingsRow(title = f.label, subtitle = if (ready) "已就绪" else f.size.toString(),
            leading = {
                if (ready) Icon(Icons.Outlined.CheckCircle, null, tint = QuotaGreen)
                else DsCheckbox(checked = checked, enabled = !busy, onCheckedChange = onCheck)
            },
            enabled = !busy || ready, onClick = if (!busy && !ready) ({ onCheck(!checked) }) else null)
        if (checked && !ready) Column(Modifier.padding(horizontal = SettingsDesign.PageGutter, vertical = 6.dp)) {
            Hint(f.description)
            if (missing.isNotEmpty()) Hint("需要：${missing.joinToString(", ") { it.label }}")
        }
    }
}

@Composable
private fun PartRow(c: Component, state: AndroidDevManager.State, checked: Boolean, busy: Boolean, onCheck: ((Boolean) -> Unit)?) {
    val installed = c in state.installed
    val running = state.installing == c
    val missing = c.needs.filter { it !in state.installed }
    DevToolPartRow(c.label, if (state.chroot && c == Component.CONTAINER) "当前运行环境" else c.size +
        when { running -> " · 安装中"; installed -> " · 已安装"; else -> "" },
        c.description, installed, running, checked, busy,
        missing.takeIf { it.isNotEmpty() && !installed }?.let { "同时安装：${it.joinToString(", ") { item -> item.label }}" },
        onCheck = onCheck, actionLabel = if (state.chroot && c == Component.CONTAINER) null else
            stringResource(if (installed) (if (c == Component.FLUTTER) R.string.claude_settings_screen_update else R.string.android_dev_screen_reinstall) else R.string.claude_settings_screen_install),
        onAction = { AndroidDevManager.install(c) })
}

@Composable
private fun TestBuildRow(f: Framework, state: AndroidDevManager.State, busy: Boolean) {
    val running = state.task == "test-${f.key}"
    val apk = state.testApks[f.key]
    val ready = state.ready(f)
    Surface(shape = RoundedCornerShape(AntiGemDesign.radii.sm), color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (running) 0.08f else 0.03f)) {
        Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(f.label, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                Text(
                    when {
                        running -> stringResource(R.string.android_dev_screen_building)
                        apk != null -> stringResource(R.string.android_dev_screen_hello_apk_built, AndroidDevManager.PROJECTS_DIR.toString(), f.key.toString())
                        !ready -> stringResource(R.string.android_dev_screen_install_it_first)
                        else -> "~/${AndroidDevManager.PROJECTS_DIR}/hello-${f.key}"
                    },
                    fontSize = 11.5.sp, color = if (apk != null && !running) QuotaGreen else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (running) {
                CircularProgressIndicator(Modifier.padding(end = 12.dp).size(18.dp), strokeWidth = 2.dp)
            } else {
                if (apk != null) {
                    DsButton(
                        text = stringResource(R.string.claude_settings_screen_install),
                        kind = DsButtonKind.TEXT,
                        minHeight = 34.dp,
                        onClick = { AndroidDevManager.installApk(apk) }
                    )
                }
                DsButton(
                    text = if (apk != null) stringResource(R.string.android_dev_screen_rebuild) else stringResource(R.string.android_dev_screen_build),
                    enabled = !busy && ready,
                    kind = DsButtonKind.TEXT,
                    minHeight = 34.dp,
                    onClick = { AndroidDevManager.testBuild(f) }
                )
            }
        }
    }
}

private fun isInstallTask(key: String?): Boolean = key == "batch" || Component.entries.any { it.step == key }

@Composable
private fun BatchProgress(state: AndroidDevManager.State) {
    if (isInstallTask(state.task)) {
        val n = state.batch.size
        val statusText = state.progress ?: state.log.lastOrNull { !it.startsWith("$") } ?: stringResource(R.string.claude_login_dialog_starting)
        if (n > 1) {
            DsProgress(progress = (state.batchIndex.toFloat() / n).coerceIn(0f, 1f), label = statusText)
        } else {
            DsLoadingRow(statusText)
        }
    }
    if (isInstallTask(state.logTask) && state.log.isNotEmpty()) DevToolLog(state.log)
}

@Composable
private fun TaskOutput(state: AndroidDevManager.State, task: String) {
    if (state.task == task) {
        val statusText = state.progress ?: state.log.lastOrNull { !it.startsWith("$") } ?: stringResource(R.string.claude_login_dialog_starting)
        DsLoadingRow(statusText)
        DsButton(text = stringResource(R.string.chat_input_bar_stop), kind = DsButtonKind.OUTLINE, onClick = AndroidDevManager::stop)
    }
    if (state.logTask == task && state.log.isNotEmpty()) DevToolLog(state.log)
}

@Composable
private fun SkillCard(state: AndroidDevManager.State, busy: Boolean, cardBg: Color, cardBorder: BorderStroke, onOpenPlugins: () -> Unit) {
    DevInfoCard(
        "给智能体的 Android 开发技能", cardBg, cardBorder,
        pill = if (state.pluginInstalled) "v${state.pluginVersion ?: "?"}" to QuotaGreen else "推荐" to MaterialTheme.colorScheme.primary
    ) {
        Hint(stringResource(R.string.android_dev_screen_a_skills_only_plugin_from_the_antigem))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DsButton(
                text = if (state.pluginInstalled) stringResource(R.string.android_dev_screen_update_skill) else stringResource(R.string.android_dev_screen_install_skill),
                enabled = !busy,
                leadingIcon = DsRoundedIcons.Extensions,
                onClick = AndroidDevManager::installSkillPlugin
            )
            DsButton(
                text = stringResource(R.string.android_dev_screen_plugins),
                kind = DsButtonKind.TEXT,
                onClick = onOpenPlugins
            )
        }
        TaskOutput(state, "plugin")
        if (state.pluginInstalled) {
            Hint(stringResource(R.string.android_dev_screen_to_give_an_agent_the_skill_type))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RemoveCard(state: AndroidDevManager.State, busy: Boolean, cardBg: Color, @Suppress("UNUSED_PARAMETER") cardBorder: BorderStroke, initiallyOpen: Boolean = false, onConfirm: (String) -> Unit) {
    if (state.installed.none { it == Component.SDK || it == Component.FLUTTER || it == Component.LAUNCHER }) return
    var open by remember { mutableStateOf(initiallyOpen) }
    DsGroupedCard(containerColor = cardBg) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            DsDisclosureHeader(
                title = stringResource(R.string.android_dev_screen_free_space_remove),
                expanded = open,
                onToggle = { open = !open }
            )
            DsExpandableContent(expanded = open) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(horizontal = 4.dp)) {
                    Hint(
                        if (state.chroot) "你的项目永远不会被删除。Ubuntu chroot 本身在它自己的页面删除（运行环境 → Ubuntu chroot）。"
                        else "你的项目永远不会被删除。Ubuntu 容器本身在 REA 页面移除（删除容器），因为两者共用它。"
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        DsButton(
                            text = stringResource(R.string.android_dev_screen_clean_gradle_cache),
                            enabled = !busy && state.filesReady,
                            kind = DsButtonKind.OUTLINE,
                            onClick = { onConfirm("clean-cache") }
                        )
                        if (Component.FLUTTER in state.installed) {
                            DsButton(
                                text = stringResource(R.string.android_dev_screen_remove_flutter),
                                enabled = !busy && state.filesReady,
                                kind = DsButtonKind.OUTLINE,
                                onClick = { onConfirm("uninstall-flutter") }
                            )
                        }
                        DsButton(
                            text = stringResource(R.string.android_dev_screen_remove_all_components),
                            enabled = !busy && state.filesReady,
                            kind = DsButtonKind.DANGER,
                            onClick = { onConfirm("uninstall") }
                        )
                    }
                    TaskOutput(state, "clean-cache")
                    TaskOutput(state, "uninstall-flutter")
                    TaskOutput(state, "uninstall")
                }
            }
        }
    }
}

@Composable
private fun DevInfoCard(
    title: String,
    cardBg: Color,
    @Suppress("UNUSED_PARAMETER") cardBorder: BorderStroke,
    pill: Pair<String, Color>? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    DsGroupedCard(containerColor = cardBg) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, fontSize = 14.5.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                pill?.let { Pill(it.first, it.second) }
            }
            content()
        }
    }
}

@Composable
private fun DevCopyLine(text: String, mono: Boolean = false) {
    val clipboard = LocalClipboardManager.current
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) {
            if (mono) Mono(text) else Text(text, fontSize = 12.5.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.85f))
        }
        DsIconButton(
            icon = DsRoundedIcons.Copy,
            label = stringResource(R.string.copy_text),
            onClick = { clipboard.setText(AnnotatedString(text)) }
        )
    }
}
