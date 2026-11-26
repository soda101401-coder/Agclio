package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.adb.AdbConnectManager
import ai.antigem.data.rea.ReaManager
import ai.antigem.data.rea.ReaManager.Component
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
import ai.antigem.ui.designsystem.DsPresetChip
import ai.antigem.ui.designsystem.DsProgress
import ai.antigem.ui.designsystem.DsRadioButton
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsSoftSelectedFill
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Settings → REA: sets up REA (reverse engineering for agents) in a proot-distro Ubuntu container, part by part,
 * and its tool groups. REA works with any agent: it is connected in each agent's own MCP settings with the REA
 * preset ([ReaServerDialog]); this page focuses on runtime status, components, config entry points, and actions,
 * with detailed connection & terminal instructions curated in the REA Guide dialog.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ReaScreen(
    cardBg: Color,
    cardBorder: BorderStroke,
    onOpenGroups: () -> Unit,
    onOpenAdbConnect: () -> Unit,
    onOpenPlugins: () -> Unit
) {
    val context = LocalContext.current
    LaunchedEffect(Unit) {
        ReaManager.init(context)
        AdbConnectManager.init(context)
        AdbConnectManager.refresh(quiet = true)
        ReaManager.refresh()
        ReaManager.checkForUpdate()
        // The terminal and other screens change things while the user is away; keep the page live
        while (true) {
            delay(2000)
            if (!ReaManager.state.value.busy) ReaManager.refresh()
        }
    }
    val state by ReaManager.state.collectAsState()
    val adb by AdbConnectManager.state.collectAsState()
    val busy = state.busy

    // Installs take minutes: keep the screen on while one runs (the manager also holds a wake lock)
    val view = LocalView.current
    DisposableEffect(busy) {
        view.keepScreenOn = busy
        onDispose { view.keepScreenOn = false }
    }

    var confirm by remember { mutableStateOf<String?>(null) }
    val reaReady = state.usable && state.requiredDone
    var showInstallSteps by remember(reaReady) { mutableStateOf(!reaReady) }
    var showGuide by remember { mutableStateOf(false) }

    Column(
        Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        ReaIntroCard(state, cardBg)

        state.message?.let { msg ->
            DsHintBanner(
                text = msg,
                icon = if (state.isError) Icons.Outlined.ErrorOutline else Icons.Outlined.CheckCircle,
                tone = if (state.isError) DsStatusTone.DANGER else DsStatusTone.SUCCESS,
                actionLabel = stringResource(R.string.browser_screen_dismiss),
                onAction = ReaManager::clearMessage
            )
        }

        if (!state.ready) {
            DsLoadingRow(stringResource(R.string.bridge_ui_checking))
            return@Column
        }
        if (!state.bootstrapInstalled) {
            InfoCard("先安装终端", cardBg, cardBorder) {
                Hint(stringResource(R.string.rea_screen_rea_installs_into_antigem_s_terminal_install))
            }
            return@Column
        }

        if (reaReady) {
            DsGroupedCard(containerColor = cardBg) {
                Column(Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
                    DsDisclosureHeader(
                        title = "安装与组件更新",
                        summary = "${state.installed.size}/${Component.entries.size}",
                        expanded = showInstallSteps,
                        onToggle = { showInstallSteps = !showInstallSteps }
                    )
                }
            }
        }

        DsExpandableContent(expanded = !reaReady || showInstallSteps || busy || state.filesUpdate != null) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                // Step 1: setup files, downloaded on demand (nothing of REA ships in the app)
                StepCard(
                    1, stringResource(R.string.android_dev_screen_setup_files),
                    when {
                        state.filesUpdate != null -> stringResource(R.string.claude_settings_screen_update)
                        state.filesVersion != null -> "v${state.filesVersion}"
                        else -> null
                    },
                    cardBg, cardBorder,
                    badgeColor = if (state.filesUpdate != null) Amber else QuotaGreen
                ) {
                    Hint(stringResource(R.string.rea_screen_rea_s_setup_scripts_rea_setup_sh))
                    SourceRow(state.source, enabled = !busy)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        when {
                            state.filesVersion == null -> DsButton(
                                text = stringResource(R.string.android_dev_screen_get_setup_files),
                                enabled = !busy,
                                leadingIcon = Icons.Outlined.Download,
                                onClick = ReaManager::downloadSetupFiles
                            )
                            state.filesUpdate != null -> DsButton(
                                text = stringResource(R.string.android_dev_screen_update_to_v, state.filesUpdate.toString()),
                                enabled = !busy,
                                leadingIcon = Icons.Outlined.Download,
                                onClick = ReaManager::downloadSetupFiles
                            )
                            else -> DsButton(
                                text = stringResource(R.string.android_dev_screen_download_again),
                                enabled = !busy,
                                kind = DsButtonKind.OUTLINE,
                                onClick = ReaManager::downloadSetupFiles
                            )
                        }
                        if (state.filesVersion != null && state.filesUpdate == null) {
                            DsButton(
                                text = stringResource(R.string.android_dev_screen_check_for_update),
                                enabled = !busy,
                                kind = DsButtonKind.TEXT,
                                onClick = ReaManager::checkForUpdate
                            )
                        }
                    }
                    ReaTaskOutput(state, "files")
                }

                // Step 2: the parts, installed one by one or several at once
                InstallStep(state, cardBg, cardBorder)
            }
        }

        // Step 3: which tools agents see
        StepCard(
            3, stringResource(R.string.rea_groups_screen_tool_groups),
            if (state.groups.isNotEmpty()) stringResource(R.string.rea_screen_groups, state.groups.size.toString()) else null,
            cardBg, cardBorder
        ) {
            if (state.groups.isNotEmpty()) {
                val grouped = state.allToolNames.size - state.ungrouped.size
                Mono(
                    "${state.groups.size} 个分组 · ${state.allToolNames.size} 个工具中已分组 $grouped 个" +
                        (if (state.ungrouped.isNotEmpty()) "\n${state.ungrouped.size} 个工具未分组" else "") +
                        (state.toolsServer?.let { "\n工具列表来自 $it" } ?: "\n工具列表：安装 REA 后才能读取")
                )
            } else {
                Hint(stringResource(R.string.rea_screen_the_default_groups_come_with_the_setup))
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                DsButton(
                    text = stringResource(R.string.rea_screen_edit_tool_groups),
                    enabled = state.groups.isNotEmpty() || state.filesReady,
                    leadingIcon = Icons.Outlined.Category,
                    onClick = onOpenGroups
                )
                DsButton(
                    text = stringResource(R.string.rea_screen_refresh_tool_list),
                    enabled = !busy && state.usable,
                    kind = DsButtonKind.OUTLINE,
                    onClick = ReaManager::refreshTools
                )
            }
            ReaTaskOutput(state, "tools")
        }

        // Step 4: health check
        StepCard(4, stringResource(R.string.rea_screen_check_it_works), null, cardBg, cardBorder) {
            Hint("运行 rea doctor 检查 Ubuntu 中可用的分析引擎（JADX、apktool、objdump、rizin、adb 等）。")
            DsButton(
                text = stringResource(R.string.rea_screen_run_health_check),
                enabled = !busy && state.usable,
                kind = DsButtonKind.OUTLINE,
                leadingIcon = Icons.Outlined.HealthAndSafety,
                onClick = ReaManager::runDoctor
            )
            ReaTaskOutput(state, "doctor")
        }

        SkillPluginCard(state, busy, cardBg, cardBorder, onOpenPlugins)

        // Optional: adb to this phone, for REA's device tools
        InfoCard("手机访问（可选）", cardBg, cardBorder, pill = if (adb.connectedDevice != null) "已连接" to QuotaGreen else "可选" to MaterialTheme.colorScheme.primary) {
            Hint(stringResource(R.string.rea_screen_rea_s_phone_tools_installed_apps_pulling))
            val device = adb.connectedDevice
            if (device != null) Mono("adb 已连接：${device.serial}")
            else DsButton(
                text = stringResource(R.string.android_dev_screen_set_up_adb_connect),
                kind = DsButtonKind.OUTLINE,
                onClick = onOpenAdbConnect
            )
        }

        WebsitesCard(state, cardBg, cardBorder)

        FeatureGuideRow(
            title = "REA 使用指南",
            subtitle = "Agent MCP 接入方式、暴露模式 token 开销、终端命令与示例",
            onClick = { showGuide = true }
        )

        RemoveCard(state, busy, cardBg, cardBorder) { confirm = it }
    }

    confirm?.let { what ->
        val (title, text, action) = when (what) {
            "uninstall" -> Triple(
                "移除 REA？",
                "会移除 REA、JADX 和 apktool 的 jar、hermes-dec 以及 rea-mcp 启动器。" +
                    (if (state.chroot) "Java、Node.js 和你的工具分组保留在 Ubuntu chroot 中。" else "Ubuntu 容器、Java、Node.js 和你的工具分组都会保留。") +
                    " 智能体里的 REA 服务器会停止工作，直到你重新安装。",
                { ReaManager.uninstallRea() }
            )
            else -> Triple(
                "删除 Ubuntu 容器？",
                "会永久删除整个 '${ReaManager.CONTAINER}' proot-distro 容器：REA、Java、Node.js 以及你在其中安装或保存的所有数据（含 REA 之外的内容）。此操作无法撤销。",
                { ReaManager.removeContainer() }
            )
        }
        DsConfirmDialog(
            title = title,
            message = text,
            confirmLabel = if (what == "uninstall") stringResource(R.string.browser_screen_remove) else stringResource(R.string.browser_screen_delete),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onConfirm = { action(); confirm = null },
            onDismiss = { confirm = null }
        )
    }

    if (showGuide) {
        ReaFeatureGuideDialog(state = state, onDismiss = { showGuide = false })
    }
}

@Composable
private fun ReaFeatureGuideDialog(state: ReaManager.State, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val repo = runCatching { ai.antigem.ui.browser.PluginRepositories.parse(state.source) }.getOrNull()
    val raw = "https://raw.githubusercontent.com/${repo?.slug ?: "Santoshkurmi/antigem_plugins"}/${repo?.ref?.ifBlank { "main" } ?: "main"}/rea/skills/rea/scripts"
    val chrootSetup = "sudo env ANTIGEM_RUNTIME=chroot bash /opt/antigem/share/antigem-rea/rea-setup.sh"
    val steps = if (state.chroot) listOf(
        "1. 查看全部安装步骤（文件位于 /opt/antigem/share/antigem-rea）" to "$chrootSetup help",
        "2. 安装 APK 分析基础组件（base java node rea jadx apktool native launcher）" to "$chrootSetup android",
        "3. 可选附加组件（adb、hermes-dec、gdb、binwalk）" to "$chrootSetup adb hermes debug firmware",
        "4. 健康检查" to "rea-mcp --doctor",
        "5. 手动进入 REA 工具环境" to "rea-shell"
    ) else listOf(
        "1. 下载安装脚本" to
            "mkdir -p \$PREFIX/share/antigem-rea && cd \$PREFIX/share/antigem-rea && for f in files.json rea-setup.sh rea-mcp rea-shell rea-filter.mjs groups.default.json; do curl -fsSLO $raw/\$f; done",
        "2. 查看全部步骤" to "bash \$PREFIX/share/antigem-rea/rea-setup.sh help",
        "3. 安装 APK 分析基础组件" to "bash \$PREFIX/share/antigem-rea/rea-setup.sh android",
        "4. 可选附加组件" to "bash \$PREFIX/share/antigem-rea/rea-setup.sh adb hermes debug firmware",
        "5. 健康检查与进入容器 Shell" to "rea-mcp --doctor && rea-shell"
    )

    FeatureGuideDialog(title = "REA 使用指南", onDismiss = onDismiss) {
        DsGroupedCard {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(stringResource(R.string.rea_screen_connect_rea_to_your_agent), fontSize = 15.sp, fontWeight = FontWeight.Bold)
                ConnectGuide(state)
            }
        }
        DsGroupedCard {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(stringResource(R.string.android_dev_screen_set_up_in_the_terminal), fontSize = 15.sp, fontWeight = FontWeight.Bold)
                steps.forEach { (label, command) ->
                    Hint(label)
                    CopyLine(command, mono = true)
                }
                Hint(stringResource(R.string.rea_screen_each_step_can_be_run_again_to))
            }
        }
        DsGroupedCard {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.android_dev_screen_try_in_chat), fontSize = 15.sp, fontWeight = FontWeight.Bold)
                listOf(
                    "用 REA 找到已安装应用 com.example.app 的 APK，并总结它的 manifest 和权限。",
                    "用 REA 看看 com.example.app 是 Flutter、React Native 还是原生应用，给出依据。",
                    "用 REA 反编译 com.example.app 的 MainActivity，并解释它做什么。"
                ).forEach { CopyLine(it) }
                DsButton(
                    text = stringResource(R.string.rea_screen_about_rea_github_com_morluto_rea),
                    kind = DsButtonKind.TEXT,
                    onClick = { openReaUrl(context, ReaManager.REA_HOMEPAGE) }
                )
            }
        }
    }
}

@Composable
private fun ReaIntroCard(state: ReaManager.State, cardBg: Color) {
    DsGroupedCard(containerColor = cardBg) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.BugReport, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(22.dp))
                Spacer(Modifier.width(10.dp))
                Text(stringResource(R.string.rea_screen_reverse_engineering_with_rea), fontSize = 15.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                when {
                    state.usable && state.requiredDone -> Pill(stringResource(R.string.android_dev_screen_ready), QuotaGreen)
                    state.installed.isNotEmpty() -> Pill(stringResource(R.string.android_dev_screen_partly_set_up), Amber)
                    else -> Pill(stringResource(R.string.android_dev_screen_not_set_up), MaterialTheme.colorScheme.primary)
                }
            }
            Hint(
                "APK 与原生代码逆向分析 MCP 服务，运行在" +
                    if (state.chroot) "本机 Ubuntu chroot 中。" else "终端 Ubuntu 容器（proot-distro）中。APK 分析全套约 1 GB。"
            )
            val facts = listOfNotNull(
                state.containerName?.let { if (state.chroot) "Ubuntu chroot：$it" else "容器：$it" },
                state.nodeVersion?.let { "Node.js $it" },
                state.reaVersion?.let { "REA $it" }
            )
            if (facts.isNotEmpty()) Mono(facts.joinToString(" · "))
        }
    }
}

@Composable
private fun SourceRow(source: String, enabled: Boolean) {
    var editing by remember { mutableStateOf(false) }
    var text by remember(source) { mutableStateOf(source) }
    var error by remember { mutableStateOf<String?>(null) }
    if (!editing) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.android_dev_screen_from, source.toString()), fontSize = 12.sp, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
            DsButton(text = stringResource(R.string.android_dev_screen_change), enabled = enabled, kind = DsButtonKind.TEXT, minHeight = 34.dp, onClick = { editing = true })
        }
        return
    }
    DsTextField(
        value = text,
        onValueChange = { text = it; error = null },
        singleLine = true,
        label = stringResource(R.string.android_dev_screen_owner_repo_branch),
        isError = error != null,
        supportingText = error ?: stringResource(R.string.android_dev_screen_a_fork_of_the_antigem_plugins_repository),
        modifier = Modifier.fillMaxWidth()
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        DsButton(text = stringResource(R.string.claude_providers_page_save), onClick = {
            runCatching { ReaManager.setSource(text) }
                .onSuccess { editing = false; ReaManager.checkForUpdate() }
                .onFailure { error = it.message }
        })
        DsButton(text = stringResource(R.string.android_dev_screen_default), kind = DsButtonKind.TEXT, onClick = { text = ReaManager.DEFAULT_SOURCE })
        DsButton(text = stringResource(R.string.accounts_ui_cancel), kind = DsButtonKind.TEXT, onClick = { editing = false; text = source })
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun InstallStep(state: ReaManager.State, cardBg: Color, cardBorder: BorderStroke) {
    val busy = state.busy
    val installedCount = state.installed.size
    val total = Component.entries.size
    val selected = remember { mutableStateListOf<Component>() }
    var initialized by remember { mutableStateOf(false) }
    LaunchedEffect(state.ready, state.installed) {
        if (!initialized && state.ready) {
            selected.clear()
            selected.addAll(Component.entries.filter { (it.required || it == Component.NATIVE) && it !in state.installed })
            initialized = true
        } else {
            selected.removeAll { it in state.installed }
        }
    }
    val plan = ReaManager.plan(selected.toList())

    StepCard(
        2, stringResource(R.string.claude_settings_screen_install),
        when {
            state.requiredDone -> stringResource(R.string.agent_question_panel_of, installedCount.toString(), total.toString())
            installedCount > 0 -> stringResource(R.string.agent_question_panel_of, installedCount.toString(), total.toString())
            else -> null
        },
        cardBg, cardBorder,
        badgeColor = if (state.requiredDone) QuotaGreen else Amber
    ) {
        Hint(stringResource(R.string.rea_screen_pick_the_parts_you_need_and_install))

        Text(stringResource(R.string.rea_screen_needed_for_apk_analysis), fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        Component.entries.filter { it.required }.forEach { c -> ComponentRow(c, state, c in selected, busy) { on -> if (on) selected.add(c) else selected.remove(c) } }
        Text(stringResource(R.string.android_automation_screen_optional), fontSize = 13.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 4.dp))
        Component.entries.filter { !it.required }.forEach { c -> ComponentRow(c, state, c in selected, busy) { on -> if (on) selected.add(c) else selected.remove(c) } }

        if (isInstallTask(state.task) || isInstallTask(state.logTask)) BatchProgress(state)
        if (!busy) {
            if (plan.isNotEmpty()) {
                val extra = plan.filter { it !in selected }
                Hint(
                    "将安装 ${plan.size} 个部件：${plan.joinToString(", ") { it.label }}" +
                        if (extra.isNotEmpty()) "（${extra.joinToString(", ") { it.label }} 是因为其他部件需要它们而一并加入）。" else "。"
                )
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                DsButton(
                    text = if (plan.isEmpty()) stringResource(R.string.android_dev_screen_nothing_to_install) else stringResource(R.string.android_dev_screen_install_selected, plan.size.toString()),
                    enabled = plan.isNotEmpty(),
                    leadingIcon = Icons.Outlined.Download,
                    onClick = { ReaManager.installAll(plan) }
                )
                DsButton(
                    text = stringResource(R.string.claude_providers_page_select_all),
                    kind = DsButtonKind.TEXT,
                    onClick = {
                        selected.clear(); selected.addAll(Component.entries.filter { it !in state.installed })
                    }
                )
                DsButton(
                    text = stringResource(R.string.custom_system_prompt_dialog_clear),
                    kind = DsButtonKind.TEXT,
                    onClick = { selected.clear() }
                )
            }
            if (!state.filesReady) Hint(stringResource(R.string.android_dev_screen_the_setup_files_are_downloaded_first))
        } else {
            Hint(stringResource(R.string.android_dev_screen_keep_antigem_open_the_screen_stays_on))
            DsButton(
                text = stringResource(R.string.chat_input_bar_stop),
                kind = DsButtonKind.DANGER,
                leadingIcon = Icons.Outlined.StopCircle,
                onClick = ReaManager::stop
            )
        }
    }
}

@Composable
private fun ComponentRow(c: Component, state: ReaManager.State, checked: Boolean, busy: Boolean, onCheck: (Boolean) -> Unit) {
    val installed = c in state.installed
    val running = state.installing == c
    var expanded by remember { mutableStateOf(false) }
    Surface(shape = RoundedCornerShape(AntiGemDesign.radii.sm), color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (running) 0.08f else 0.03f)) {
        Column(Modifier.fillMaxWidth().clickable { expanded = !expanded }.padding(horizontal = 6.dp, vertical = 4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (installed) {
                    Icon(Icons.Outlined.CheckCircle, stringResource(R.string.claude_settings_screen_installed), tint = QuotaGreen, modifier = Modifier.padding(12.dp).size(22.dp))
                } else {
                    DsCheckbox(checked = checked, enabled = !busy, onCheckedChange = onCheck)
                }
                Column(Modifier.weight(1f)) {
                    Text(c.label, fontSize = 13.5.sp, fontWeight = FontWeight.Medium)
                    Text(
                        if (state.chroot && c == Component.CONTAINER) "这台手机的运行环境" else c.size + when {
                            running -> " · 安装中…"
                            installed -> " · 已安装"
                            else -> ""
                        },
                        fontSize = 11.5.sp,
                        color = if (running) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (running) {
                    CircularProgressIndicator(Modifier.padding(end = 12.dp).size(18.dp), strokeWidth = 2.dp)
                } else if (!(state.chroot && c == Component.CONTAINER)) {
                    DsButton(
                        text = if (installed) (if (c == Component.REA) stringResource(R.string.claude_settings_screen_update) else stringResource(R.string.android_dev_screen_reinstall)) else stringResource(R.string.claude_settings_screen_install),
                        enabled = !busy,
                        kind = DsButtonKind.TEXT,
                        minHeight = 34.dp,
                        onClick = { ReaManager.install(c) }
                    )
                }
            }
            if (expanded || running) {
                Text(c.description, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 8.dp))
                val missing = c.needs.filter { it !in state.installed }
                if (missing.isNotEmpty() && !installed) {
                    Text(stringResource(R.string.android_dev_screen_also_installs, (missing.joinToString(", ") { it.label }).toString()), fontSize = 11.5.sp, color = Amber, modifier = Modifier.padding(start = 12.dp, bottom = 8.dp))
                }
            }
        }
    }
}

private fun isInstallTask(key: String?): Boolean = key == "batch" || Component.entries.any { it.step == key }

@Composable
private fun BatchProgress(state: ReaManager.State) {
    if (isInstallTask(state.task)) {
        val n = state.batch.size
        val statusText = state.progress ?: state.log.lastOrNull { !it.startsWith("$") } ?: stringResource(R.string.claude_login_dialog_starting)
        if (n > 1) {
            DsProgress(progress = (state.batchIndex.toFloat() / n).coerceIn(0f, 1f), label = statusText)
        } else {
            DsLoadingRow(statusText)
        }
    }
    if (isInstallTask(state.logTask) && state.log.isNotEmpty()) LogBox(state.log)
}

/** Progress and the log of [task], shown in its own card while it runs and after it finishes. */
@Composable
private fun ReaTaskOutput(state: ReaManager.State, task: String) {
    if (state.task == task) {
        val statusText = state.progress ?: state.log.lastOrNull { !it.startsWith("$") } ?: stringResource(R.string.claude_login_dialog_starting)
        DsLoadingRow(statusText)
        DsButton(text = stringResource(R.string.chat_input_bar_stop), kind = DsButtonKind.OUTLINE, onClick = ReaManager::stop)
    }
    if (state.logTask == task && state.log.isNotEmpty()) LogBox(state.log)
}

/** Where REA is connected (each agent's own MCP settings), what the two ways of offering its tools cost, and the plain command. */
@Composable
private fun ConnectGuide(state: ReaManager.State) {
    val onDemand = state.serverTokens(ReaManager.Mode.ON_DEMAND, listOf("all"), emptyList(), false)
    val directDefault = state.serverTokens(ReaManager.Mode.DIRECT, state.defaultSelection.ifEmpty { listOf("all") }, emptyList(), false)
    val directAll = state.serverTokens(ReaManager.Mode.DIRECT, listOf("all"), emptyList(), false)
    Hint(stringResource(R.string.rea_screen_rea_is_not_tied_to_an_agent))
    Mono(stringResource(R.string.rea_screen_antigravity_mcp_servers_rea_claude_code_mcp))
    if (!state.usable) Hint(stringResource(R.string.rea_screen_install_rea_and_the_mcp_launcher_above))
    Text(stringResource(R.string.rea_screen_the_preset_asks_how_the_agent_should), fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
    Text(
        "按需（推荐）：智能体获得 4 个小工具。它会按名称列出 REA 的工具，读取需要的那些再运行；会改动内容的工具通过各自的专用工具执行。" +
            "无论你允许多少工具，每个请求约 ${formatTokens(onDemand ?: 700)} 个 token。",
        fontSize = 12.sp
    )
    Text(
        "直接：每个允许的工具都是普通 MCP 工具，无需查找步骤，但每个请求都会携带全部工具：" +
            (directDefault?.let { "默认分组 ≈${formatTokens(it)} token" } ?: "默认分组 ≈24k token") +
            (directAll?.let { "，REA 全部 ≈${formatTokens(it)}。" } ?: "，REA 全部 ≈75k。"),
        fontSize = 12.sp
    )
    Hint(stringResource(R.string.rea_screen_it_also_asks_which_tool_groups_the))
    Text(stringResource(R.string.rea_screen_another_agent_or_by_hand), fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
    Hint(stringResource(R.string.rea_screen_add_a_stdio_local_command_mcp_server))
    CopyLine(if (state.chroot) ReaManager.CHROOT_LAUNCHER else ReaManager.LAUNCHER, mono = true)
    CopyLine("REA_MODE=lazy\nREA_GROUPS=all", mono = true)
}

@Composable
private fun SkillPluginCard(
    state: ReaManager.State,
    busy: Boolean,
    cardBg: Color,
    cardBorder: BorderStroke,
    onOpenPlugins: () -> Unit
) {
    InfoCard(
        "供智能体使用的 REA 技能（可选）", cardBg, cardBorder,
        pill = if (state.pluginInstalled) "v${state.pluginVersion ?: "?"}" to QuotaGreen else "可选" to MaterialTheme.colorScheme.primary
    ) {
        Hint(stringResource(R.string.rea_screen_a_skills_only_plugin_from_the_antigem))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DsButton(
                text = if (state.pluginInstalled) stringResource(R.string.android_dev_screen_update_skill) else stringResource(R.string.android_dev_screen_install_skill),
                enabled = !busy,
                leadingIcon = Icons.Outlined.Extension,
                onClick = ReaManager::installSkillPlugin
            )
            DsButton(
                text = stringResource(R.string.android_dev_screen_plugins),
                kind = DsButtonKind.TEXT,
                onClick = onOpenPlugins
            )
        }
        ReaTaskOutput(state, "plugin")
        if (state.pluginInstalled) {
            Hint(stringResource(R.string.rea_screen_to_give_an_agent_the_skill_type))
        }
    }
}

@Composable
private fun WebsitesCard(state: ReaManager.State, cardBg: Color, cardBorder: BorderStroke) {
    val context = LocalContext.current
    val bridge by ai.antigem.data.rea.ReaWebBridge.state.collectAsState()
    InfoCard(
        "网站分析（可选）", cardBg, cardBorder,
        pill = when {
            bridge.running -> "监听中" to Amber
            state.webEnabled -> "已开启" to QuotaGreen
            else -> "已关闭" to MaterialTheme.colorScheme.primary
        }
    ) {
        SwitchRow(
            "网站分析",
            "添加「网站」工具组，支持分析网页结构、脚本与接口。",
            state.webEnabled, enabled = state.ready
        ) { ReaManager.setWebEnabled(it) }
        if (!state.webEnabled) return@InfoCard
        if (!state.usable) Hint(stringResource(R.string.rea_screen_install_rea_and_the_mcp_launcher_above))

        SwitchRow(
            "本地 DevTools 桥接（端口 ${bridge.port}）",
            "在 ${bridge.endpoint} 开放本地回环接口供 REA 连接。",
            bridge.running
        ) { ReaManager.setBrowserConnection(context, it) }
        DsHintBanner(
            text = stringResource(R.string.rea_screen_while_this_is_on_any_app_on, bridge.port.toString()),
            icon = Icons.Outlined.WarningAmber,
            tone = DsStatusTone.WARNING
        )
        bridge.error?.let { DsHintBanner(text = it, icon = Icons.Outlined.ErrorOutline, tone = DsStatusTone.DANGER) }
        if (bridge.running) {
            CopyLine(bridge.endpoint, mono = true)
            Mono(
                "${bridge.connections} 个 REA 连接已打开 · ${bridge.requests} 个请求" +
                    (bridge.lastActivity?.let { "\n最近：$it" } ?: "")
            )
        }
    }
}

@Composable
private fun SwitchRow(title: String, text: String, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().clickable(enabled = enabled) { onChange(!checked) }
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, fontSize = 13.5.sp, fontWeight = FontWeight.Medium)
            Text(text, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        DsSwitch(checked = checked, enabled = enabled, onCheckedChange = onChange)
    }
}

@Composable
private fun RemoveCard(state: ReaManager.State, busy: Boolean, cardBg: Color, @Suppress("UNUSED_PARAMETER") cardBorder: BorderStroke, onConfirm: (String) -> Unit) {
    if (state.installed.isEmpty()) return
    var open by remember { mutableStateOf(false) }
    DsGroupedCard(containerColor = cardBg) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            DsDisclosureHeader(
                title = stringResource(R.string.browser_screen_remove),
                expanded = open,
                onToggle = { open = !open }
            )
            DsExpandableContent(expanded = open) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(horizontal = 4.dp)) {
                    Hint(
                        if (state.chroot) "移除 REA 会在 Ubuntu chroot 中保留 Java 和 Node.js 供其他用途。chroot 本身在它自己的页面删除（智能体运行位置 → Ubuntu chroot）。"
                        else "移除 REA 会保留 Ubuntu 容器（以及其中的 Java 和 Node.js）供其他用途。删除容器可以释放全部空间。"
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        DsButton(
                            text = stringResource(R.string.rea_screen_remove_rea),
                            enabled = !busy && state.filesReady && (Component.REA in state.installed || Component.LAUNCHER in state.installed),
                            kind = DsButtonKind.OUTLINE,
                            onClick = { onConfirm("uninstall") }
                        )
                        if (!state.chroot) {
                            DsButton(
                                text = stringResource(R.string.rea_screen_delete_container),
                                enabled = !busy && state.filesReady && Component.CONTAINER in state.installed,
                                kind = DsButtonKind.DANGER,
                                onClick = { onConfirm("remove-container") }
                            )
                        }
                    }
                    ReaTaskOutput(state, "uninstall")
                    ReaTaskOutput(state, "remove-container")
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ReaServerDialog(
    agent: String,
    existing: Map<String, Map<String, String>>,
    takenNames: Set<String>,
    canReplace: Boolean,
    onDismiss: () -> Unit,
    onSave: (name: String, env: Map<String, String>) -> Unit,
    onOpenRea: (() -> Unit)? = null,
    onOpenGroups: (() -> Unit)? = null
) {
    val context = LocalContext.current
    LaunchedEffect(Unit) {
        ReaManager.init(context)
        ReaManager.refresh()
    }
    val state by ReaManager.state.collectAsState()
    var name by remember { mutableStateOf(existing.keys.firstOrNull() ?: generateSequence(1) { it + 1 }.map { if (it == 1) "rea" else "rea-$it" }.first { it !in takenNames }) }
    val current = existing[name]
    var mode by remember { mutableStateOf(ReaManager.Mode.ON_DEMAND) }
    var allTools by remember { mutableStateOf(false) }
    val chosen = remember { mutableStateListOf<String>() }
    val direct = remember { mutableStateListOf<String>() }
    var fullSchemas by remember { mutableStateOf(false) }
    var loadedFor by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(name, state.ready, state.groups) {
        if (!state.ready || loadedFor == name) return@LaunchedEffect
        val env = existing[name]
        if (env == null && loadedFor != null) return@LaunchedEffect
        chosen.clear(); direct.clear()
        if (env != null) {
            mode = ReaManager.modeOf(env)
            val groups = ReaManager.groupsOf(env)
            allTools = groups.isEmpty()
            chosen.addAll(groups)
            direct.addAll(ReaManager.directGroupsOf(env))
            fullSchemas = ReaManager.fullOutputSchemas(env)
        } else {
            mode = ReaManager.Mode.ON_DEMAND
            allTools = false
            chosen.addAll(state.groups.map { it.id }.filter { it != "decompiler" })
            fullSchemas = false
        }
        loadedFor = name
    }
    val initialGroups = current?.let { ReaManager.groupsOf(it) }
    val nameError = when {
        name.isBlank() -> "请输入名称"
        !Regex("[A-Za-z0-9_-]+").matches(name) -> "只能包含字母、数字、- 和 _"
        current == null && name in takenNames -> "已有其他服务器用这个名字"
        current != null && !canReplace -> "已经添加过了。要修改请先在列表里移除，或换一个名字。"
        else -> null
    }
    val scope = if (allTools) listOf("all") else chosen.toList()
    val directIds = direct.filter { allTools || it in chosen }
    val usable = state.toolsFor(scope).size
    val directCount = state.toolsFor(scope).intersect(if (directIds.isEmpty()) emptySet() else state.toolsFor(directIds)).size
    val onDemandTokens = state.serverTokens(ReaManager.Mode.ON_DEMAND, scope, directIds, fullSchemas)
    val directTokens = state.serverTokens(ReaManager.Mode.DIRECT, scope, emptyList(), fullSchemas)
    val tokens = if (mode == ReaManager.Mode.ON_DEMAND) onDemandTokens else directTokens
    fun tk(t: Int?) = t?.let { "≈${formatTokens(it)} token" } ?: "安装 REA 前无法确定大小"
    val dialogScroll = rememberScrollState()
    val scrollScope = rememberCoroutineScope()

    DsConfirmDialog(
        title = if (current != null && canReplace) stringResource(R.string.rea_screen_rea_server, name.toString(), agent.toString()) else stringResource(R.string.rea_screen_add_rea_to, agent.toString()),
        confirmLabel = stringResource(R.string.claude_providers_page_save),
        dismissLabel = stringResource(R.string.accounts_ui_cancel),
        confirmEnabled = nameError == null && (allTools || chosen.isNotEmpty()),
        onConfirm = {
            onSave(
                name,
                ReaManager.serverEnv(
                    if (allTools) emptyList() else chosen.toList(), fullSchemas, mode,
                    directGroups = if (mode == ReaManager.Mode.ON_DEMAND) directIds else emptyList(),
                    base = current.orEmpty()
                )
            )
        },
        onDismiss = onDismiss
    ) {
        Box(Modifier.weight(1f, fill = false).scrollIndicator(dialogScroll, dsGroupedCardColor())) {
            Column(
                Modifier.bouncyVerticalScroll(dialogScroll).padding(end = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (!state.usable) {
                    DsHintBanner(
                        text = stringResource(R.string.rea_screen_rea_is_not_installed_yet_set_it),
                        icon = Icons.Outlined.WarningAmber,
                        tone = DsStatusTone.WARNING,
                        actionLabel = if (onOpenRea != null) stringResource(R.string.rea_groups_screen_open_rea_setup) else null,
                        onAction = onOpenRea
                    )
                }
                if (ai.antigem.data.preferences.AuthPreferences.currentRemoteMode) {
                    DsHintBanner(
                        text = stringResource(R.string.rea_screen_server_mode_is_on_agents_start_mcp),
                        icon = Icons.Outlined.WarningAmber,
                        tone = DsStatusTone.WARNING
                    )
                }
                DsTextField(
                    value = name,
                    onValueChange = { name = it.trim() },
                    singleLine = true,
                    label = stringResource(R.string.rea_screen_server_name),
                    isError = nameError != null,
                    supportingText = nameError ?: if (current != null) stringResource(R.string.rea_screen_changes_the_existing_rea_server, name.toString()) else if (existing.isNotEmpty()) stringResource(R.string.rea_screen_a_new_rea_server_type_an_existing, (existing.keys.joinToString()).toString()) else stringResource(R.string.rea_screen_a_new_rea_server),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                    modifier = Modifier.fillMaxWidth()
                )

                Text(stringResource(R.string.rea_screen_how_the_agent_sees_rea_s_tools), fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                ModeCard(
                    selected = mode == ReaManager.Mode.ON_DEMAND,
                    title = stringResource(R.string.rea_screen_on_demand),
                    badge = "推荐",
                    cost = tk(onDemandTokens),
                    text = "智能体获得 4 个小工具：按名称列出 REA 的工具，读取需要的详情，然后运行。" +
                        "无论允许多少工具，上下文都很小。首次使用某个工具会多花 1–2 步。" +
                        "会改动内容的工具（安装应用、调试器、Frida……）通过各自的专用工具执行，因此可以单独审批。"
                ) { mode = ReaManager.Mode.ON_DEMAND }
                ModeCard(
                    selected = mode == ReaManager.Mode.DIRECT,
                    title = stringResource(R.string.rea_screen_directly),
                    badge = null,
                    cost = tk(directTokens),
                    text = "每个允许的工具都是普通 MCP 工具，智能体可直接使用。但每个请求都会携带所有工具的描述：" +
                        "建议只允许少数几个组（默认五组约 24k token；REA 全部约 75k）。"
                ) { mode = ReaManager.Mode.DIRECT }

                Text(stringResource(R.string.rea_screen_tools_the_agent_may_use), fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { allTools = false }) {
                    DsRadioButton(selected = !allTools, onClick = { allTools = false }); Text(stringResource(R.string.rea_screen_chosen_tool_groups), fontSize = 13.sp)
                }
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { allTools = true }) {
                    DsRadioButton(selected = allTools, onClick = { allTools = true }); Text(stringResource(R.string.rea_screen_all_rea_tools, state.allToolNames.size.toString()), fontSize = 13.sp)
                }
                if (!allTools) {
                    if (state.groups.isEmpty()) {
                        Hint(stringResource(R.string.rea_screen_no_tool_groups_yet_download_the_setup))
                    } else {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            state.groups.forEach { g ->
                                val cost = if (mode == ReaManager.Mode.DIRECT) state.tokensFor(listOf(g.id))?.let { " · ${formatTokens(it)}" }.orEmpty() else ""
                                DsPresetChip(
                                    label = "${g.name} · ${g.tools.size}$cost",
                                    selected = g.id in chosen,
                                    onClick = { if (g.id in chosen) chosen.remove(g.id) else chosen.add(g.id) }
                                )
                            }
                        }
                        Hint(
                            if (mode == ReaManager.Mode.ON_DEMAND) stringResource(R.string.rea_screen_on_demand_allowing_more_groups_costs_nothing)
                            else stringResource(R.string.rea_screen_directly_each_group_adds_its_size_tokens)
                        )
                        val missing = initialGroups.orEmpty().filter { id -> state.groups.none { it.id == id } }
                        if (missing.isNotEmpty()) Text(stringResource(R.string.rea_screen_removed_groups_still_named_here_saving_drops, (missing.joinToString()).toString()), fontSize = 11.5.sp, color = Amber)
                        if (onOpenGroups != null) {
                            DsButton(text = stringResource(R.string.rea_screen_edit_tool_groups), kind = DsButtonKind.TEXT, minHeight = 34.dp, onClick = onOpenGroups)
                        }
                    }
                }

                if (mode == ReaManager.Mode.ON_DEMAND) {
                    Text(stringResource(R.string.rea_screen_also_offer_directly_optional), fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    Hint(stringResource(R.string.rea_screen_for_groups_the_agent_uses_all_the))
                    val offerable = state.groups.filter { allTools || it.id in chosen }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        offerable.forEach { g ->
                            val cost = state.tokensFor(listOf(g.id))?.let { " +${formatTokens(it)}" }.orEmpty()
                            DsPresetChip(
                                label = "${g.name}$cost",
                                selected = g.id in direct,
                                onClick = { if (g.id in direct) direct.remove(g.id) else direct.add(g.id) }
                            )
                        }
                    }
                }

                Surface(shape = RoundedCornerShape(AntiGemDesign.radii.sm), color = dsSoftSelectedFill()) {
                    Column(Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(stringResource(R.string.rea_screen_of_context_per_request, (tk(tokens).replaceFirstChar { it.uppercase() }).toString()), fontSize = 12.5.sp, fontWeight = FontWeight.Medium)
                        Text(
                            if (mode == ReaManager.Mode.ON_DEMAND) "$usable 个工具可用" + if (directCount > 0) "，其中 $directCount 个直接提供" else "，全部通过 4 个网关工具"
                            else stringResource(R.string.rea_screen_tools_each_one_an_mcp_tool, usable.toString()),
                            fontSize = 12.sp
                        )
                        if (mode == ReaManager.Mode.ON_DEMAND && directTokens != null) {
                            Text(stringResource(R.string.rea_screen_directly_the_same_tools_would_cost, (tk(directTokens)).toString()), fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (tokens != null && tokens > 40_000) Text(stringResource(R.string.rea_screen_that_is_a_lot_agents_get_slower), fontSize = 11.5.sp, color = Amber)
                    }
                }
                Row(verticalAlignment = Alignment.Top, modifier = Modifier.clickable { fullSchemas = !fullSchemas }) {
                    DsCheckbox(checked = fullSchemas, onCheckedChange = { fullSchemas = it })
                    Column(Modifier.padding(top = 12.dp)) {
                        Text(stringResource(R.string.rea_screen_full_output_schemas), fontSize = 13.sp)
                        Text(
                            stringResource(R.string.rea_screen_describes_the_shape_of_every_rea_result, ReaManager.FULL_SCHEMA_FACTOR.toString()),
                            fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                Hint(stringResource(R.string.rea_screen_changes_apply_when_the_server_restarts))
            }
        }
        if (dialogScroll.canScrollForward) {
            DsButton(
                text = stringResource(R.string.rea_screen_more_options_below),
                kind = DsButtonKind.TEXT,
                leadingIcon = Icons.Outlined.KeyboardDoubleArrowDown,
                minHeight = 34.dp,
                onClick = { scrollScope.launch { dialogScroll.animateScrollTo(dialogScroll.maxValue) } }
            )
        }
    }
}

@Composable
private fun ModeCard(selected: Boolean, title: String, badge: String?, cost: String, text: String, onClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(AntiGemDesign.radii.md),
        color = if (selected) dsSoftSelectedFill() else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.04f),
        border = if (selected) BorderStroke(1.5.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.35f)) else null,
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick)
    ) {
        Row(Modifier.padding(end = 10.dp, top = 6.dp, bottom = 10.dp), verticalAlignment = Alignment.Top) {
            DsRadioButton(selected = selected, onClick = onClick)
            Column(Modifier.padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(title, fontSize = 13.5.sp, fontWeight = FontWeight.Bold)
                    badge?.let { Pill(it, QuotaGreen) }
                }
                Text(stringResource(R.string.rea_screen_per_request, cost), fontSize = 12.sp, fontWeight = FontWeight.Medium, color = MaterialTheme.colorScheme.primary)
                Text(text, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

internal fun Modifier.scrollIndicator(state: ScrollState, background: Color): Modifier = drawWithContent {
    drawContent()
    val max = state.maxValue
    if (max <= 0 || max == Int.MAX_VALUE) return@drawWithContent
    if (state.canScrollForward) {
        val fade = 36.dp.toPx()
        drawRect(
            brush = Brush.verticalGradient(listOf(background.copy(alpha = 0f), background), startY = size.height - fade, endY = size.height),
            topLeft = Offset(0f, size.height - fade),
            size = Size(size.width, fade)
        )
    }
    val track = size.height - 8.dp.toPx()
    val thumbH = (track * size.height / (size.height + max)).coerceAtLeast(24.dp.toPx())
    val thumbY = 4.dp.toPx() + (track - thumbH) * state.value / max
    val thumbW = 4.dp.toPx()
    drawRoundRect(
        color = Color.Gray.copy(alpha = 0.55f),
        topLeft = Offset(size.width - thumbW, thumbY),
        size = Size(thumbW, thumbH),
        cornerRadius = CornerRadius(thumbW / 2)
    )
}

@Composable
private fun InfoCard(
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
private fun CopyLine(text: String, mono: Boolean = false) {
    val clipboard = LocalClipboardManager.current
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) {
            if (mono) Mono(text) else Text(text, fontSize = 12.5.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.85f))
        }
        DsIconButton(
            icon = Icons.Outlined.ContentCopy,
            label = stringResource(R.string.copy_text),
            onClick = { clipboard.setText(AnnotatedString(text)) }
        )
    }
}

internal fun formatTokens(tokens: Int): String = if (tokens >= 1000) "${(tokens + 500) / 1000}k" else "$tokens"

private fun openReaUrl(context: android.content.Context, url: String) {
    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
}
