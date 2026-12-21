@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package ai.antigem.ui.settings

import ai.antigem.ui.designsystem.LocalPageHeaderHeight
import ai.antigem.ui.designsystem.DsPageFrame
import ai.antigem.core.resources.R
import ai.antigem.data.daemon.IdeDaemonManager
import ai.antigem.data.daemon.ProjectItem
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.components.bouncyVerticalScroll
import ai.antigem.ui.designsystem.DsAction
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsRollingText
import ai.antigem.ui.designsystem.DsCheckbox
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsJoinedActionPair
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsFullScreenDialog
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsOptionRow
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsAdaptiveSlidingSelector
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.DsTopBar
import ai.antigem.ui.designsystem.dsGroupedCanvasColor
import android.net.Uri
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File
import java.io.IOException
import java.util.zip.ZipFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsSegmentedContent
import ai.antigem.ui.designsystem.DsSpacedColumn

data class ProjectBackupManifestItem(
    val name: String,
    val originalPath: String,
    val backupSubpath: String
)

private data class ProjectBackupPreview(
    val projects: List<ProjectBackupManifestItem> = emptyList(),
    val mode: String? = null,
    val loading: Boolean = false,
    val error: String? = null,
)

/** Path segment containment, not raw prefix matching (foo must not include foobar). */
internal fun backupPathIncludes(parent: String, path: String): Boolean =
    parent == path || path.startsWith("$parent/")

internal fun backupSelectionRoots(selected: Set<String>): Set<String> =
    selected.filterTo(mutableSetOf()) { key ->
        selected.none { other -> other != key && backupPathIncludes(other, key) }
    }

/** Unchecking a child clears covering ancestors, but keeps other selected branches. */
internal fun toggleBackupSelection(available: Set<String>, selected: Set<String>, key: String): Set<String> {
    if (key !in available) return selected
    return if (key in selected) {
        selected.filterTo(mutableSetOf()) { path ->
            !backupPathIncludes(key, path) && !backupPathIncludes(path, key)
        }
    } else {
        selected + available.filter { path -> backupPathIncludes(key, path) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ProjectsBackupRestorePage(
    onDismiss: () -> Unit,
    onRequestStoragePermission: (() -> Unit) -> Unit,
    onExecuteScript: (ScriptExecutionInfo) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var selectedTab by remember { mutableIntStateOf(0) } // 0 = Backup, 1 = Restore
    // Projects list from IdeDaemonManager
    val allProjects by IdeDaemonManager.projects.collectAsState()
    var loadingProjects by remember { mutableStateOf(true) }
    val homeDir = remember { File(context.filesDir, "home").absolutePath.trimEnd('/') }

    fun normalizeProjectPath(p: String, home: String): String {
        var clean = p.trim().removePrefix("file://").trim()
        if (clean.startsWith("~/")) {
            clean = home + clean.removePrefix("~")
        } else if (clean == "~") {
            clean = home
        }
        if (clean.startsWith("/data/user/0/")) {
            clean = "/data/data/" + clean.removePrefix("/data/user/0/")
        }
        clean = clean.replace(Regex("/+"), "/")
        return clean.trimEnd('/')
    }

    // Filter out root $HOME, root filesystem paths, and duplicates
    val validProjects = remember(allProjects, homeDir) {
        val normHome = normalizeProjectPath(homeDir, homeDir)
        allProjects.filter { proj ->
            val p = normalizeProjectPath(proj.path, normHome)
            p.isNotBlank() && p != normHome && p != "/" && p != "/data/data/${ai.antigem.data.preferences.AppBuildConfig.applicationId}/files" && p != "/data/data/${ai.antigem.data.preferences.AppBuildConfig.applicationId}"
        }.distinctBy { normalizeProjectPath(it.path, normHome) }
    }

    LaunchedEffect(Unit) {
        try {
            IdeDaemonManager.loadProjects()
        } finally {
            loadingProjects = false
        }
    }

    // --- Backup Tab State ---
    val normalizedHome = remember(homeDir) { normalizeProjectPath(homeDir, homeDir) }
    val projectKeys = remember(validProjects, normalizedHome) {
        validProjects.associate { it.path to normalizeProjectPath(it.path, normalizedHome) }
    }
    val availableKeys = remember(projectKeys) { projectKeys.values.toSet() }
    var selectedProjectKeys by remember { mutableStateOf(emptySet<String>()) }
    var hasAutoSelected by remember { mutableStateOf(false) }
    var backupMode by remember { mutableStateOf("git") } // "git" or "full"
    var searchQuery by remember { mutableStateOf("") }

    // Default to all projects once; retain normalized selection across refreshes.
    LaunchedEffect(availableKeys) {
        if (!hasAutoSelected && availableKeys.isNotEmpty()) {
            selectedProjectKeys = availableKeys
            hasAutoSelected = true
        } else if (hasAutoSelected) {
            selectedProjectKeys = availableKeys.filterTo(mutableSetOf()) { key ->
                selectedProjectKeys.any { parent -> backupPathIncludes(parent, key) }
            }
        }
    }

    val filteredProjects = remember(validProjects, searchQuery) {
        if (searchQuery.isBlank()) validProjects
        else validProjects.filter { it.name.contains(searchQuery, ignoreCase = true) || it.path.contains(searchQuery, ignoreCase = true) }
    }

    val selectedKeys = remember(selectedProjectKeys, availableKeys) {
        availableKeys.filterTo(mutableSetOf()) { key ->
            selectedProjectKeys.any { parent -> backupPathIncludes(parent, key) }
        }
    }
    val selectedCount = selectedKeys.size

    // Build nested tree list with path normalization
    val flattenedTree = remember(filteredProjects, homeDir) {
        val normHome = normalizeProjectPath(homeDir, homeDir)
        val normMap = filteredProjects.associateWith { normalizeProjectPath(it.path, normHome) }
        val sorted = filteredProjects.sortedBy { normMap[it]?.length ?: 0 }

        fun findParent(proj: ProjectItem): ProjectItem? {
            val childNorm = normMap[proj] ?: return null
            return sorted.filter { parent ->
                val parentNorm = normMap[parent] ?: ""
                parentNorm.isNotBlank() && parentNorm != childNorm && childNorm.startsWith("$parentNorm/")
            }.maxByOrNull { normMap[it]?.length ?: 0 }
        }

        val parentMap = mutableMapOf<String, ProjectItem?>()
        filteredProjects.forEach { proj ->
            parentMap[proj.path] = findParent(proj)
        }

        val result = mutableListOf<Triple<ProjectItem, Int, ProjectItem?>>() // item, level, parent
        fun addNodeAndChildren(proj: ProjectItem, level: Int) {
            result.add(Triple(proj, level, parentMap[proj.path]))
            val children = filteredProjects.filter { parentMap[it.path]?.path == proj.path }
            children.forEach { child ->
                addNodeAndChildren(child, level + 1)
            }
        }

        val roots = filteredProjects.filter { parentMap[it.path] == null }
        roots.forEach { root ->
            addNodeAndChildren(root, 0)
        }
        result
    }

    val effectiveBackupPaths = remember(selectedKeys, projectKeys) {
        val roots = backupSelectionRoots(selectedKeys)
        validProjects.filter { projectKeys[it.path] in roots }.map { it.path }
    }

    // --- Restore Tab State ---
    var restoreZipPath by …32073 tokens truncated…u914d置文件"</string>
    <string name="servers_settings_screen_profile_name">"个人资料名称"</string>
    <string name="servers_settings_screen_include_ssh_password_and_key">"包括 SSH 密码和密钥"</string>
    <string name="servers_settings_screen_off_by_default_anyone_using_this_phone">"默认关闭：任何使用此手机的人都可以阅读它们。"</string>
    <string name="servers_settings_screen_a_profile_with_this_name_will_be">"具有此名称的配置文件将被替换。"</string>
    <string name="servers_settings_screen_update_profile">"更新个人资料？"</string>
    <string name="servers_settings_screen_delete_profile">"删除个人资料？"</string>
    <string name="servers_settings_screen_will_be_removed_from_this_phone">"将从本手机移除“%1$s”（%2$s）。"</string>
    <string name="servers_settings_screen_save_as_profile">"另存为配置文件"</string>
    <string name="servers_settings_screen_ide_bridge_address">IDE Bridge 地址</string>
    <string name="servers_settings_screen_agy_hub_address">Antigravity Hub 地址</string>
    <string name="servers_settings_screen_ports_on_the_server">"服务器上的端口"</string>
    <string name="servers_settings_screen_bridge_listens_on">"桥接听"</string>
    <string name="servers_settings_screen_hub_listens_on">"集线器监听"</string>
    <string name="servers_settings_screen_bridge_bind_address">"Bridge 绑定地址"</string>
    <string name="servers_settings_screen_test_hub">测试 Hub</string>
    <string name="servers_settings_screen_test_bridge">测试 Bridge</string>
    <string name="servers_settings_screen_proxy_access_header_second_layer">"代理访问标头（第二层）"</string>
    <string name="servers_settings_screen_header_name">"标头名称"</string>
    <string name="servers_settings_screen_header_value_secret">"请求头值（机密）"</string>
    <string name="servers_settings_screen_empty_off">"空 = 关闭"</string>
    <string name="servers_settings_screen_generate">"生成"</string>
    <string name="servers_settings_screen_copy_nginx_rule">"复制 nginx 规则"</string>
    <string name="servers_settings_screen_ssh_access">"SSH 接入"</string>
    <string name="servers_settings_screen_ssh_host">"SSH 主机"</string>
    <string name="servers_settings_screen_server_host_or_ip">"服务器主机或 IP"</string>
    <string name="servers_settings_screen_user">"用户"</string>
    <string name="servers_settings_screen_not_root_if_you_can_avoid_it">"尽量避免使用 root 账号"</string>
    <string name="servers_settings_screen_password_optional_when_a_key_is_set">"密码（设置密钥时可选）"</string>
    <string name="servers_settings_screen_private_key_recommended">"私钥（推荐）"</string>
    <string name="servers_settings_screen_choose_key_file">"选择密钥文件"</string>
    <string name="servers_settings_screen_paste_key">"粘贴键"</string>
    <string name="servers_settings_screen_key_passphrase_if_it_has_one">"私钥口令（如有）"</string>
    <string name="servers_settings_screen_test_ssh">"测试 SSH"</string>
    <string name="servers_settings_screen_forget_host_key">"忘记主机密钥"</string>
    <string name="servers_settings_screen_bridge_folder_in_the_server_home">"Bridge 文件夹（在服务器主目录中）"</string>
    <string name="servers_settings_screen_server_control">"服务器控制"</string>
    <string name="servers_settings_screen_ssh_tunnels">"SSH 隧道："</string>
    <string name="servers_settings_screen_start">"启动"</string>
    <string name="servers_settings_screen_connection_status">%1$s：%2$s</string>
    <string name="servers_settings_screen_connection_online">已连接</string>
    <string name="servers_settings_screen_address_invalid">地址无效</string>
    <string name="servers_settings_screen_address_not_applied">地址未应用</string>
    <string name="servers_settings_screen_probe_testing">正在测试地址…</string>
    <string name="servers_settings_screen_bridge_probe_responded">桥接地址测试通过：%1$s</string>
    <string name="servers_settings_screen_probe_failed">地址测试失败：%1$s</string>
    <string name="servers_settings_screen_hub_probe_responded">HTTP 已响应（%1$s），不代表 Hub 已连接。</string>
    <string name="servers_settings_screen_server_log_empty">尚未读到服务器输出。</string>
    <string name="servers_settings_screen_server_log_cached">SSH 未连接，仅显示上次读取的输出。</string>
    <string name="servers_settings_screen_server_log">"服务器日志"</string>
    <string name="settings_dialog_live_preview">"实时预览"</string>
    <string name="settings_dialog_how_does_agclio_connect_to_agy_hub">检查项目结构。</string>
    <string name="settings_dialog_agclio_connects_via_grpc_web_to_stream">项目包含公共设计系统及独立的功能模块。</string>
    <string name="settings_dialog_test_refresh">"测试&amp;刷新"</string>
    <string name="settings_dialog_add_server">"添加服务器"</string>
    <string name="settings_dialog_configured_servers">"配置的服务器（%1$s）"</string>
    <string name="settings_dialog_loading_mcp_servers">"正在加载 MCP 服务器…"</string>
    <string name="settings_dialog_unable_to_load_mcp_servers">"无法加载 MCP 服务器"</string>
    <string name="settings_dialog_retry_connection">"重试连接"</string>
    <string name="settings_dialog_no_mcp_servers_configured">"未配置 MCP 服务器"</string>
    <string name="settings_dialog_connection_issue">"连接问题"</string>
    <string name="settings_dialog_discovered_tool">"%1$s 发现工具 %2$s"</string>
    <string name="settings_dialog_testing">"测试…"</string>
    <string name="settings_dialog_remove_mcp_server">"删除 MCP 服务器？"</string>
    <string name="settings_dialog_are_you_sure_you_want_to_remove">"你确定要从全局 mcp_config.json 中删除“%1$s”吗？服务器及其工具将断开连接。"</string>
    <string name="settings_dialog_edit_mcp_server">"编辑 MCP 服务器"</string>
    <string name="settings_dialog_add_mcp_server">"添加 MCP 服务器"</string>
    <string name="settings_dialog_server_name">"服务器名称 *"</string>
    <string name="settings_dialog_server_configuration_json">"服务器配置 JSON"</string>
    <string name="settings_dialog_format">"格式"</string>
    <string name="settings_dialog_command">"命令*"</string>
    <string name="settings_dialog_arguments_space_separated">"参数（空格分隔）"</string>
    <string name="settings_dialog_e_g_y_modelcontextprotocol_server_filesystem">"例如 -y @modelcontextprotocol/server-filesystem ."</string>
    <string name="settings_dialog_working_directory_optional">"工作目录（可选）"</string>
    <string name="settings_dialog_e_g_projects_my_app">"例如 ~/projects/my-app"</string>
    <string name="settings_dialog_environment_variables_key_value_per_line">"环境变量（每行 KEY=VALUE）"</string>
    <string name="settings_dialog_api_key_xyz_debug_true">"API_KEY=xyz\nDEBUG=true"</string>
    <string name="settings_dialog_sse_endpoint_url">"SSE 端点 URL *"</string>
    <string name="settings_dialog_e_g_https_stitch_googleapis_com_mcp">"例如 https://stitch.googleapis.com/mcp 或 http://127.0.0.1:8000/sse"</string>
    <string name="settings_dialog_http_headers_header_value_per_line">"HTTP 标头（标头：每行值）"</string>
    <string name="settings_dialog_x_goog_api_key_aq_ab8rn6_authorization">X-Goog-Api-Key: AQ.Ab8RN6...\nAuthorization: Bearer token</string>
    <string name="settings_dialog_set_custom_headers_like_api_keys_or">"设置远程端点所需的自定义标头，例如 API 密钥或令牌。"</string>
    <string name="settings_dialog_test_ssh_connection">"测试 SSH 连接"</string>
    <string name="settings_dialog_font_size">"字体大小"</string>
    <string name="settings_dialog_cursor_style">"光标样式"</string>
    <string name="settings_dialog_scrollback_buffer">"回滚缓冲区"</string>
    <string name="settings_dialog_stop_server">"停止服务器"</string>
    <string name="settings_dialog_stop_the_server_first">"首先停止服务器"</string>
    <string name="settings_dialog_the_agy_ide_bridge_and_hub_server">"执行“%1$s”前需停止正在运行的服务，避免归档期间写入数据库。现在停止服务？"</string>
    <string name="settings_dialog_encryption_password_optional">"加密密码（可选）"</string>
    <string name="settings_dialog_start_backup">"开始备份"</string>
    <string name="settings_dialog_backup_archive_path">"备份存档路径"</string>
    <string name="agclio_ui_backup_archive_read_failed">无法读取所选备份，请重新选择文件。</string>
    <string name="agclio_ui_backup_archive_not_found">找不到备份压缩包：%1$s</string>
    <string name="agclio_ui_backup_archive_preview_error">读取备份压缩包失败：%1$s</string>
    <string name="settings_dialog_choose_file">"选择文件"</string>
    <string name="settings_dialog_archive_password_if_encrypted">"存档密码（如果已加密）"</string>
    <string name="settings_projects_overwrite_warning_title">覆盖现有项目文件？</string>
    <string name="settings_projects_overwrite_warning_body">当前冲突策略为「覆盖」，恢复过程将直接替换目标目录中的同名文件且无法撤销。</string>
    <string name="settings_dialog_start_restore">"开始恢复"</string>
    <string name="settings_dialog_select_projects">"已选项目（%1$s / %2$s）"</string>
    <string name="settings_dialog_deselect_all">"取消全选"</string>
    <string name="settings_dialog_no_open_projects_or_workspaces_detected_in">"IDE 中未检测到打开的项目或工作区。"</string>
    <string name="settings_dialog_backup_selected_projects">"备份 %1$s 个项目"</string>
    <string name="settings_dialog_backup_selected_projects_workspace_roots">"备份 %2$s 个目录（覆盖 %1$s 项）"</string>
    <string name="settings_dialog_projects_archive_file_path">"项目存档文件路径"</string>
    <string name="settings_dialog_inspecting_archive_contents_manifest">"检查存档内容和清单…"</string>
    <string name="settings_dialog_projects_in_archive">"存档中的项目（%1$s）:"</string>
    <string name="settings_dialog_mode">"模式：%1$s"</string>
    <string name="settings_dialog_target">"目标：%1$s"</string>
    <string name="settings_dialog_overwrites_matching_files_directly_inside_target_direc">"直接覆盖目标目录内的匹配文件"</string>
    <string name="settings_dialog_restore_to_custom_parent_directory">"恢复到自定义父目录"</string>
    <string name="settings_dialog_custom_restore_directory">"自定义恢复目录"</string>
    <string name="settings_dialog_start_restore_restore_projects">开始恢复（restore_projects）</string>
    <string name="settings_dialog_executing_in_rootfs_environment">"在 rootfs 环境中执行…"</string>
    <string name="settings_dialog_completed_in_s_exit_0">"在 %1$s 秒内完成（退出：0）"</string>
    <string name="settings_dialog_finished_with_error_exit">"已完成但出现错误（退出：%1$s）"</string>
    <string name="settings_dialog_stop_execution">"停止执行"</string>
    <string name="settings_dialog_accidental_uninstall_protection">"卸载保护"</string>
    <string name="settings_dialog_status_protected_device_admin_active">"已启用"</string>
    <string name="settings_dialog_status_inactive_optional">"未启用"</string>
    <string name="settings_dialog_why_enable_this_agclio_hosts_a_full">"启用后，Android 设备管理员会限制直接卸载 Agclio，保护本地运行环境和项目文件。关闭保护后即可正常卸载。"</string>
    <string name="settings_dialog_deactivate_uninstall_protection">"关闭保护"</string>
    <string name="settings_dialog_activate_uninstall_protection">"启用保护"</string>
    <string name="settings_dialog_sideloaded_app_tip_android_13_if_your">"Android 13 及以上：如果系统提示受限设置，请打开应用信息，在右上角菜单中查找允许受限设置选项。部分设备可能不提供该选项。"</string>
    <string name="settings_dialog_open_app_info">"应用信息"</string>
    <string name="settings_dialog_app_info_clear_data_shield">"清除数据保护"</string>
    <string name="settings_dialog_when_enabled_default_tapping_clear_data_in">"启用后，系统应用信息中的清除数据入口会打开 Agclio 的空间管理器，可单独清理缓存。关闭后恢复系统默认清除数据操作。"</string>
    <string name="settings_dialog_open_space_manager_preview">"空间管理"</string>
    <string name="settings_dialog_disable_uninstall_protection">"关闭卸载保护？"</string>
    <string name="settings_dialog_this_will_remove_agclio_s_device_admin">"关闭后，系统将允许直接卸载 Agclio。卸载可能删除本地环境和项目文件。"</string>
    <string name="settings_dialog_deactivate">"停用"</string>
    <string name="settings_dialog_connecting_to_agy_hub_loading_permissions">"正在连接 Antigravity Hub 并加载权限…"</string>
    <string name="settings_dialog_unable_to_load_permissions_from_agy_hub">"无法从 Antigravity 集线器加载权限"</string>
    <string name="settings_dialog_artifact_review_policy">"产物审查政策"</string>
    <string name="settings_dialog_edits_and_creates_documents_immediately_without_asking">"无需询问即可立即编辑和创建文档。"</string>
    <string name="settings_dialog_always_ask">"总是问"</string>
    <string name="settings_dialog_suspends_and_requests_your_approval_before_saving">"在保存文档编辑之前暂停并请求你的批准。"</string>
    <string name="settings_dialog_security_presets">"安全预设"</string>
    <string name="settings_dialog_terminal_command_execution">"终端命令执行："</string>
    <string name="settings_dialog_ask_every_time">"每次都询问"</string>
    <string name="settings_dialog_auto_run_eager">"自动运行（渴望）"</string>
    <string name="settings_dialog_files_outside_workspace">"工作区之外的文件："</string>
    <string name="settings_dialog_ask">"询问"</string>
    <string name="settings_dialog_allow">"允许"</string>
    <string name="settings_dialog_deny">"拒绝"</string>
    <string name="settings_dialog_terminal_sandbox_isolation">"终端沙箱隔离"</string>
    <string name="settings_dialog_add_rule">"添加规则"</string>
    <string name="settings_dialog_delete_rule">"删除规则"</string>
    <string name="settings_dialog_inherits_global">"继承全局"</string>
    <string name="settings_dialog_custom_override">"自定义覆盖"</string>
    <string name="settings_dialog_set_to_inherit_global_settings">"设置继承全局设置"</string>
    <string name="settings_dialog_default">"默认"</string>
    <string name="settings_dialog_machine">"机器"</string>
    <string name="settings_dialog_turbo">"涡轮"</string>
    <string name="settings_dialog_default_approval_scope">"默认审批范围"</string>
    <string name="settings_dialog_add_permission_grant_rule">"添加权限授予规则"</string>
    <string name="settings_dialog_1_operation_type">"1. 操作类型"</string>
    <string name="settings_dialog_2_target_pattern">"2. 目标模式"</string>
    <string name="settings_dialog_e_g_npm_git">"例如 npm*、git*、*"</string>
    <string name="settings_dialog_e_g_local_tools">例如 *、local_tools/*</string>
    <string name="settings_dialog_e_g_home_cat_gemini">"例如 /home/cat/.gemini, *"</string>
    <string name="settings_dialog_e_g_home_cat_extra">"例如 /home/cat/extra/*, *"</string>
    <string name="settings_dialog_e_g">"例如*"</string>
    <string name="settings_dialog_3_policy_decision">"3. 政策决定"</string>
    <string name="settings_dialog_rule">"规则：%1$s （%2$s） → %3$s"</string>
    <string name="settings_dialog_save_rule">"保存规则"</string>
    <string name="settings_dialog_antigravity_mobile_hub_ai_pair_programmer">本地 Agent 工作台</string>
    <string name="settings_dialog_ide_bridge_connected">IDE 桥</string>
    <string name="settings_dialog_not_connected">"未连接"</string>
    <string name="settings_dialog_v_app_is_v">"v %1$s （应用程序是 v %2$s）"</string>
    <string name="settings_dialog_application_id">"应用程序 ID"</string>
    <string name="settings_dialog_build_type">"构建类型"</string>
    <string name="settings_dialog_native_architecture">"原生架构"</string>
    <string name="settings_dialog_software_updates">"软件更新"</string>
    <string name="settings_dialog_checking_github">"正在检查 GitHub …"</string>
    <string name="settings_dialog_check_for_updates">"检查更新"</string>
    <string name="settings_dialog_github_repository">"GitHub 仓库"</string>
    <string name="settings_dialog_release_changelogs">"发布变更日志"</string>
    <string name="setup_with_ai_dialog_set_up_with_ai">"使用 AI 设置"</string>
    <string name="setup_with_ai_dialog_install_it_for">"安装它用于"</string>
    <string name="setup_with_ai_dialog_what_to_install">"要安装什么"</string>
    <string name="setup_with_ai_dialog_copy_this_and_paste_it_into_the">"复制此内容并将其粘贴到你想要安装它的 AI 聊天中（任何智能体都可以做到；它是为 %1$s 编写的）。"</string>
    <string name="setup_with_ai_dialog_copy_prompt">"复制提示"</string>
    <string name="skills_and_plugins_sub_screen_skills">"技能（%1$s）"</string>
    <string name="skills_and_plugins_sub_screen_plugins">"插件（%1$s）"</string>
    <string name="skills_and_plugins_sub_screen_store">"商店"</string>
    <string name="skills_and_plugins_sub_screen_global_default">"全局（默认）"</string>
    <string name="skills_and_plugins_sub_screen_project_workspace">"项目 /工作区"</string>
    <string name="skills_and_plugins_sub_screen_all">"全部"</string>
    <string name="skills_and_plugins_sub_screen_no_workspace_scoped_skills_agents_skills_found">未找到活动项目的工作区级技能（.agents/skills/）。</string>
    <string name="skills_and_plugins_sub_screen_no_skills_discovered">"没有发现技能。"</string>
    <string name="skills_and_plugins_sub_screen_installed_bundles_extensions">"安装的捆绑包和扩展"</string>
    <string name="skills_and_plugins_sub_screen_no_plugin_bundles_installed_in_gemini_config">"插件目录中尚未安装插件包"</string>
    <string name="skills_and_plugins_sub_screen_delete_plugin">"删除插件？"</string>
    <string name="skills_and_plugins_sub_screen_are_you_sure_you_want_to_delete">"确定删除“%1$s”（%2$s）吗？这会同时移除它自带的技能文件。"</string>
    <string name="skills_and_plugins_sub_screen_global">"全球"</string>
    <string name="skills_and_plugins_sub_screen_delete_plugin_2">"删除插件"</string>
    <string name="skills_and_plugins_sub_screen_bundled_skills">"捆绑技能（%1$s）："</string>
    <string name="skills_and_plugins_sub_screen_official_build_with_google_plugins">"官方“使用 Google 构建”插件"</string>
    <string name="skills_and_plugins_sub_screen_no_official_google_plugins_catalog_available">"没有可用的官方 Google 插件目录。"</string>
    <string name="skills_and_plugins_sub_screen_versions">"版本："</string>
    <string name="skills_and_plugins_sub_screen_no_markdown_content_found_in_skill_md">"SKILL.md 中未找到 Markdown 内容"</string>
    <string name="github_screen_git_not_installed_remote">"服务器上未安装 git。"</string>
    <string name="github_screen_git_not_installed_local">"未安装 git。请在终端运行 \"apt install git\"（Termux 环境请运行 \"pkg install git\"）。"</string>
    <string name="github_screen_account_and_git">"账号与配置"</string>
    <string name="github_screen_repositories">"仓库"</string>
    <string name="github_screen_repositories_count">"仓库（%1$d）"</string>
    <string name="servers_settings_bind_placeholder">"代理后填 127.0.0.1，直连填 0.0.0.0"</string>
    <string name="adb_connect_screen_pair">"配对"</string>
    <string name="git_hub_screen_this_phone">"这台手机"</string>
    <string name="agclio_ui_general">常规</string>
    <string name="agclio_ui_chat">聊天</string>
    <string name="agclio_ui_message_display">执行过程显示</string>
    <string name="agclio_ui_display_concise">精简</string>
    <string name="agclio_ui_display_standard">标准</string>
    <string name="agclio_ui_display_detailed">详细</string>
    <string name="agclio_ui_chat_font">聊天字号</string>
    <string name="agclio_ui_reset">重置</string>
    <string name="agclio_ui_fold_tool_steps">折叠工具步骤</string>
    <string name="agclio_ui_off">关闭</string>
    <string name="agclio_ui_fold_from_steps">%1$d 步起</string>
    <string name="agclio_ui_running_glow">运行流光</string>
    <string name="agclio_ui_custom">自定义</string>
    <string name="agclio_ui_glow_preview">运行预览</string>
    <string name="agclio_ui_glow_preview_off">流光关闭</string>
    <string name="agclio_ui_restricted_settings">Android 13+：若开关不可用，请在应用信息中允许受限设置。</string>
    <string name="agclio_ui_accessibility_risk">连接自动化 MCP 的 Agent 可读取屏幕内容（含消息、密码）、点击、输入、打开或卸载应用。请仅向信任的 Agent 授权。</string>
    <string name="agclio_ui_accessibility_enabled">无障碍已启用</string>
    <string name="agclio_ui_accessibility_not_running">服务未运行</string>
    <string name="agclio_ui_accessibility_not_granted">未授权</string>
    <string name="agclio_ui_screenshot_protected">受保护页面无法截图。</string>
    <string name="agclio_ui_available">可用</string>
    <string name="agclio_ui_unavailable">不可用</string>
    <string name="agclio_ui_glow_yellow">黄色</string>
    <string name="agclio_ui_glow_blue">蓝色</string>
    <string name="agclio_ui_glow_green">绿色</string>
    <string name="agclio_ui_glow_purple">紫色</string>
    <string name="agclio_ui_glow_pink">粉色</string>
    <string name="agclio_ui_glow_orange">橙色</string>
    <string name="agclio_ui_glow_cyan">青色</string>
    <string name="agclio_ui_glow_multi">彩色</string>
    <string name="agclio_ui_runtime_profiles">配置文件</string>
    <string name="runtime_remote_services">远程连接与服务</string>
    <string name="runtime_local_services">本地环境与服务</string>
    <string name="runtime_profiles_empty">暂无配置</string>
    <string name="agclio_ui_saved_profiles">已保存配置</string>
    <string name="agclio_ui_runtime_server">服务器</string>
    <string name="agclio_ui_runtime_server_detail">直接连接</string>
    <string name="agclio_ui_runtime_tunnel">SSH 隧道</string>
    <string name="agclio_ui_runtime_tunnel_detail">加密端口转发</string>
    <string name="agclio_ui_runtime_installed">已安装</string>
    <string name="agclio_ui_runtime_guide">运行环境指南</string>
    <string name="agclio_ui_backup_server_running">运行中</string>
    <string name="agclio_ui_backup_server_stopped">已停止</string>
    <string name="agclio_ui_backup_stop">停止</string>
    <string name="agclio_ui_backup_agy_summary">Antigravity 聊天记录、技能及登录信息。</string>
    <string name="agclio_ui_backup_projects">项目备份与恢复</string>
    <string name="agclio_ui_backup_credential_warning">备份包含登录令牌。能够访问解密后存档的人可能以你的身份登录，请妥善保管。</string>
    <string name="agclio_ui_backup_server">服务器</string>
    <string name="agclio_ui_backup_stop_message">停止服务器，避免备份或恢复时写入数据。</string>
    <string name="agclio_ui_backup_chats_title">备份聊天与凭据</string>
    <string name="agclio_ui_backup_restore_chats_title">恢复聊天与凭据</string>
    <string name="agclio_ui_backup_restore_summary">恢复 Antigravity 数据，原 ~/.gemini 目录将改名为 ~/.gemini.bak。</string>
    <string name="agclio_ui_backup_projects_summary">工作区及项目文件。</string>
    <string name="agclio_ui_backup_packaging">打包方式</string>
    <string name="agclio_ui_backup_clean">精简备份</string>
    <string name="agclio_ui_backup_full">完整备份</string>
    <string name="agclio_ui_backup_conflict">文件冲突</string>
    <string name="agclio_ui_backup_keep">保留旧文件夹</string>
    <string name="agclio_ui_backup_overwrite">覆盖文件</string>
    <string name="agclio_ui_backup_logs">运行日志</string>
    <string name="agclio_chat_display">显示</string>
    <string name="agclio_chat_show_quota">显示模型额度</string>
    <string name="agclio_chat_quota_window">额度周期</string>
    <string name="agclio_chat_quota_5h">5 小时</string>
    <string name="agclio_chat_quota_7d">7 天</string>
    <string name="agclio_chat_show_context_usage">显示上下文用量</string>
    <string name="agclio_chat_history">历史记录</string>
    <string name="agclio_chat_group_workspace">按工作区分组</string>
    <string name="agclio_chat_view_prompt">查看发送内容</string>
    <string name="agclio_chat_custom_context">自定义上下文</string>
    <string name="agclio_chat_no_context">暂无自定义上下文</string>
    <string name="agclio_chat_untitled">未命名</string>
    <string name="agclio_chat_every_message">每条消息</string>
    <string name="agclio_chat_first_message">首条消息</string>
    <string name="agclio_chat_no_memories">暂无记忆</string>
    <string name="agclio_chat_memory_always">始终</string>
    <string name="agclio_chat_commands">命令</string>
    <string name="agclio_chat_restore_commands_scope">重置内置命令，保留自定义命令。</string>
    <string name="agclio_chat_render_prompt">向智能体提供渲染规则</string>
    <string name="agclio_chat_render_scope">前三项仅影响新对话的回复格式，不影响已有消息的显示；化学方程式同时控制本地渲染。</string>
    <string name="agclio_chat_no_prompt">未发送任何内容。</string>
    <string name="agclio_agent_enabled">已启用</string>
    <string name="agclio_agent_disabled">未启用</string>
    <string name="agclio_notify_vibrate">任务结束时振动</string>
    <string name="agclio_notify_permission">系统通知权限</string>
    <string name="agclio_agent_cli_details">CLI 详情</string>
    <string name="agclio_agent_cloud_scope">在 Google 云端运行 Antigravity 任务，手机离线后仍可继续执行。需要 Google AI Pro 或 Ultra。</string>
    <string name="agclio_agent_mcp_presets">内置预设</string>
    <string name="agclio_agent_mcp_market">MCP 商店</string>
    <string name="agclio_agent_github_skills">从 GitHub 添加技能</string>
    <string name="agclio_agent_github_plugins">从 GitHub 安装插件</string>
    <string name="agclio_agent_skill_builtin">内置</string>
    <string name="agclio_agent_skill_installed">插件</string>
    <string name="agclio_agent_skill_workspace">工作区</string>
    <string name="agclio_agent_skill_global">全局</string>
    <string name="agclio_composer_on">开启</string>
    <string name="agclio_terminal_connection_mode">连接方式</string>
    <string name="agclio_terminal_local">本地</string>
    <string name="agclio_terminal_remote_inherited">使用运行环境中的 SSH 配置。</string>
    <string name="agclio_terminal_session_section">会话与连接</string>
    <string name="agclio_terminal_ssh_configuration">SSH 连接配置</string>
    <string name="agclio_terminal_appearance_section">外观与缓冲</string>
    <string name="agclio_terminal_ssh_failure_detail">SSH 连接失败：%1$s</string>
    <string name="agclio_protection_guide">"使用指南"</string>
    <string name="agclio_protection_clear_summary">"防止误清除本地数据"</string>
    <string name="agclio_protection_admin_required">"需要设备管理员授权"</string>
    <string name="agclio_protection_help">"授权遇到问题"</string>
    <string name="agclio_protection_backup_note">"数据保护可减少误操作风险。重要文件和运行环境仍需定期备份。"</string>
    <string name="agclio_about_build">"构建信息"</string>
    <string name="agclio_about_license">"开源许可"</string>
    <string name="agclio_about_project">"项目信息"</string>
    <string name="agclio_about_auto_check">"自动检查"</string>
    <string name="agclio_about_off">"关闭"</string>
    <string name="agclio_about_hours">"每 %1$d 小时"</string>
    <string name="agclio_about_version">"应用版本"</string>
    <string name="agclio_about_build_number">"构建编号"</string>
    <string name="agclio_about_third_party">"第三方许可"</string>
    <string name="agclio_cli_update">更新</string>
    <string name="agclio_cli_install">安装</string>
    <string name="agclio_cli_running">%1$s中…</string>
    <string name="agclio_cli_complete">%1$s完成</string>
    <string name="agclio_cli_finished">%1$s已结束</string>
    <string name="agclio_cli_log">日志</string>
    <string name="agclio_context_first">首次</string>
    <string name="agclio_context_every">每次</string>
    <string name="agclio_context_first_desc">每个对话首次发送，修改后重新发送。</string>
    <string name="agclio_context_every_desc">每条消息均发送，会额外消耗上下文额度。</string>
    <string name="agclio_memory_always">始终</string>
    <string name="agclio_memory_passive">按需</string>
    <string name="agclio_memory_always_desc">每个对话都完整注入。</string>
    <string name="agclio_memory_passive_desc">列出相关记忆，由 Agent 按需读取。</string>
    <string name="agclio_memory_all">全部</string>
    <string name="agclio_memory_project">单项</string>
    <string name="agclio_memory_all_desc">适用于所有对话。</string>
    <string name="agclio_memory_project_desc">仅适用于指定项目文件夹。</string>
    <string name="runtime_all_files_access">所有文件访问权限</string>
    <string name="agent_working_directory">工作目录</string>
    <string name="agent_working_directory_path">绝对路径（留空使用 Home）</string>
    <string name="agent_working_directory_unavailable">工作目录不可用，请选择可访问的目录或 Home。</string>
    <string name="agent_working_directory_busy">请等待当前轮次完成，或停止后再切换目录。</string>
    <string name="permission_rule_filter_all">全部</string>
    <string name="permission_rule_filter_count">%1$s (%2$d)</string>
    <string name="workspace_picker_title">工作区</string>
    <string name="workspace_picker_open_folder">打开文件夹</string>
    <string name="workspace_picker_git_repo">Git 仓库</string>
    <string name="workspace_picker_create_cloud">新建云项目</string>
    <string name="workspace_picker_manage">管理工作区</string>
    <string name="workspace_picker_bound">当前会话已绑定工作区，选择其他目录将新建会话</string>
    <string name="workspace_picker_none">无工作区</string>
    <string name="workspace_picker_local">本地工作区</string>
    <string name="workspace_picker_folder_read_error">无法读取目录。请确认 IDE 桥接服务正在运行。</string>
    <string name="workspace_picker_folder_name">文件夹名</string>
    <string name="agclio_mcp_catalog_title">MCP 商店</string>
    <string name="agclio_mcp_catalog_search">搜索 MCP</string>
    <string name="agclio_mcp_catalog_empty">没有找到 MCP</string>
    <string name="agclio_mcp_catalog_install">安装</string>
    <string name="agclio_mcp_catalog_trust">目录信任标记：%1$s</string>
    <string name="agclio_mcp_catalog_readme_loading">正在加载 README…</string>
    <string name="agclio_mcp_catalog_readme_empty">暂无 README 内容</string>
    <string name="agclio_mcp_catalog_remote">远程</string>
    <string name="agclio_mcp_catalog_readme_error">无法加载 README：%1$s</string>
    <string name="agclio_paseo_connection">连接</string>
    <string name="agclio_paseo_defaults">默认配置</string>
    <string name="agclio_paseo_diagnostics">诊断</string>
    <string name="agclio_paseo_idle">未连接</string>
    <string name="agclio_paseo_starting">启动中</string>
    <string name="agclio_paseo_connecting">连接中</string>
    <string name="agclio_paseo_initializing">初始化中</string>
    <string name="agclio_paseo_no_provider">无可用 Provider</string>
    <string name="agclio_paseo_tools_disabled">协作工具未启用</string>
    <string name="agclio_paseo_tools_unknown">工具状态未确认</string>
    <string name="agclio_paseo_ready">已就绪</string>
    <string name="agclio_paseo_startup_failed">初始化失败</string>
    <string name="agclio_paseo_guide">Paseo 使用指南</string>
    <string name="agclio_paseo_guide_subtitle">连接、启动与工具委派</string>
    <string name="agclio_paseo_ui_enable">启用 Paseo</string>
    <string name="agclio_paseo_ui_enable_hint">关闭后不启动本机服务，并从聊天入口隐藏。</string>
    <string name="agclio_paseo_ui_disabled">Paseo 已关闭。</string>
    <string name="agclio_paseo_ui_open_web">打开 Paseo 网页控制台</string>
    <string name="agclio_paseo_ui_disconnected">请先连接 Paseo 服务</string>
    <string name="agclio_paseo_ui_sandbox">本地终端沙箱</string>
    <string name="agclio_paseo_ui_sandbox_hint">默认关闭，以避免 PRoot 中的 bubblewrap 错误。更改对新会话生效。</string>
    <string name="agclio_paseo_ui_hosts">连接与远程主机</string>
    <string name="agclio_paseo_ui_models_disconnected">连接 Paseo 服务后才能读取模型列表。</string>
    <string name="agclio_paseo_ui_models_empty">未发现可用的模型 CLI。可以刷新列表，或在网页控制台管理提供方。</string>
    <string name="agclio_paseo_ui_connect">连接 Paseo 服务</string>
    <string name="agclio_paseo_ui_refresh_models">刷新模型列表</string>
    <string name="agclio_paseo_ui_data_dir_example">例如 ~/.paseo</string>
    <string name="agclio_paseo_ui_host_name_example">例如 工作室 Linux</string>
    <string name="agclio_paseo_ui_host_address_example">例如 192.168.1.10:8787 或 https://…</string>
    <string name="agclio_paseo_ui_loading_options">正在读取原生选项…</string>
    <plurals name="agclio_paseo_ui_host_count">
        <item quantity="other">%1$d 台主机</item>
    </plurals>
    <string name="agclio_paseo_daemon_connection">Daemon 连接</string>
    <string name="agclio_paseo_auto_discovery">本机自动发现</string>
    <string name="agclio_paseo_edit_connection">编辑连接</string>
    <string name="agclio_paseo_test_connection">测试连接</string>
    <string name="agclio_paseo_reconnect">重新连接</string>
    <string name="agclio_paseo_remote_hosts">远程 Hosts</string>
    <string name="agclio_paseo_no_hosts">暂无远程 Host</string>
    <string name="agclio_paseo_current_host">当前 Host</string>
    <string name="agclio_paseo_switch_host">切换 Host</string>
    <string name="agclio_paseo_add_host">添加 Host</string>
    <string name="agclio_paseo_startup_policy">启动策略</string>
    <string name="agclio_paseo_on_demand">按需</string>
    <string name="agclio_paseo_managed">随应用</string>
    <string name="agclio_paseo_startup_managed">打开应用时启动或连接 Daemon，并提前初始化 Provider 与协作工具。</string>
    <string name="agclio_paseo_startup_demand">首次使用 Paseo 时启动或连接服务；已有本机实例可直接复用。</string>
    <string name="agclio_paseo_no_diagnostics">暂无诊断信息</string>
    <string name="agclio_paseo_new_agent_defaults">新 Agent 默认配置</string>
    <string name="agclio_paseo_model">模型</string>
    <string name="agclio_paseo_connection_mode">连接模式</string>
    <string name="agclio_paseo_auto">自动</string>
    <string name="agclio_paseo_manual">手动</string>
    <string name="agclio_paseo_endpoint">Daemon WebSocket 地址</string>
    <string name="agclio_paseo_auth_mode">认证方式</string>
    <string name="agclio_paseo_local_credential">本地凭据</string>
    <string name="agclio_paseo_password">密码</string>
    <string name="agclio_paseo_no_auth">无认证</string>
    <string name="agclio_paseo_daemon_password">Daemon 密码</string>
    <string name="agclio_paseo_show_password">显示密码</string>
    <string name="agclio_paseo_hide_password">隐藏密码</string>
    <string name="agclio_paseo_data_directory">Paseo 数据目录</string>
    <string name="agclio_paseo_add_host_title">添加 Paseo Host</string>
    <string name="agclio_paseo_edit_host_title">编辑 Paseo Host</string>
    <string name="agclio_paseo_host_name">名称（可选）</string>
    <string name="agclio_paseo_host_address">连接字符串 / 地址</string>
    <string name="agclio_paseo_delete_host">删除 Paseo Host？</string>
    <string name="agclio_paseo_guide_connection">连接与认证</string>
    <string name="agclio_paseo_guide_auto">本机自动发现会读取 Paseo 数据目录中的本地凭据并连接本机 Daemon。</string>
    <string name="agclio_paseo_guide_manual">手动地址支持 ws:// 或 wss://，可配合 Daemon 密码连接远程主机，也可在 Hosts 列表中保存多个目标。</string>
    <string name="agclio_paseo_guide_startup">启动策略差异</string>
    <string name="agclio_paseo_guide_demand">按需：应用启动时可复用已有本机实例；首次使用 Paseo 时按需启动或连接。</string>
    <string name="agclio_paseo_guide_managed">随应用：打开应用时自动启动或连接 Daemon，并提前初始化 Provider 与协作工具。</string>
    <string name="agclio_paseo_guide_test">测试连接只验证现有服务的握手，不会主动启动本机 Daemon。</string>
    <string name="agclio_paseo_guide_tools">Paseo 工具委派</string>
    <string name="agclio_paseo_guide_tools_desc">开启「注入 Paseo 工具」后，Agent 可以跨 Provider 委派任务。修改将在下次新建、恢复或重载会话时生效。</string>
    <string name="agclio_paseo_inject_tools">注入 Paseo 工具</string>
    <string name="agclio_paseo_connect_first">请先连接 Daemon</string>
    <string name="agclio_paseo_tools_busy">正在读取或保存</string>
    <string name="agclio_paseo_tools_description">跨 Provider 委派，下次创建、恢复或重载会话生效</string>
    <string name="agclio_paseo_retry_read">重新读取</string>
    <string name="agclio_paseo_invalid_endpoint">地址必须是有效的 ws:// 或 wss:// 地址</string>
    <string name="agclio_paseo_missing_address">请输入连接地址</string>
    <string name="agclio_paseo_edit">编辑</string>
    <string name="agclio_paseo_remove_host_message">将从本机移除「%1$s」。此操作不会停止远程 Daemon。</string>
    <string name="agclio_paseo_diag_address">模式：%1$s · 地址：%2$s</string>
    <string name="agclio_paseo_diag_connection">Daemon：%1$s · 握手：%2$s · 认证：%3$s</string>
    <string name="agclio_paseo_online">在线</string>
    <string name="agclio_paseo_offline">离线</string>
    <string name="agclio_paseo_success">成功</string>
    <string name="agclio_paseo_not_success">未成功</string>
    <string name="agclio_paseo_unconfirmed">未确认</string>
    <string name="agclio_paseo_diag_counts">工作区：%1$d · Agent：%2$d · Provider：%3$d</string>
    <string name="agclio_paseo_diag_version">服务端版本：%1$s · 协议：v%2$s</string>
    <string name="agclio_paseo_diag_error">原因：%1$s</string>
    <string name="agclio_paseo_tools_timeout">读取或保存 Paseo 工具设置超时。</string>
    <string name="agclio_paseo_tools_error">无法读取或保存 Paseo 工具设置。</string>
    <string name="agclio_chat_style">最终回复样式</string>
    <string name="agclio_chat_style_minimal">极简</string>
    <string name="agclio_chat_style_standard">阅读</string>
    <string name="agclio_chat_style_engineering">工程</string>
    <string name="agclio_chat_style_preview">## 构建摘要\n本地检查已通过。\n\n合并前请查看文件变更。\n\n&gt; 优先复用公共组件。\n\n| 检查 | 结果 |\n|---|---|\n| 构建 | 通过 |\n| 测试 | 通过 |\n\n```bash\ncargo check\ncargo test\n```</string>
    <string name="agclio_component_check_failed">检查更新失败：%1$s</string>
    <string name="agclio_component_up_to_date">已是最新版（%1$s）</string>
    <string name="agclio_component_current_newer">当前版本比 %1$s 更新</string>
    <string name="agclio_component_version_unknown">当前版本无法比较；可用发行版本：%1$s</string>
    <string name="manage_space_activity_scanning">正在扫描应用目录中的旧版 CLI 与工具残留…</string>
    <string name="manage_space_activity_clean_item">清理</string>
    <string name="manage_space_activity_clean_all">全部清理</string>
    <string name="manage_space_activity_reset_countdown">%1$s（%2$d 秒）</string>
    <string name="manage_space_activity_agent_persistent_data">Agent 持久化数据</string>
    <string name="manage_space_activity_agent_persistent_data_sub">历史对话、登录态与个人配置 · 受保护</string>
    <string name="manage_space_activity_orphan_files">孤立附件文件</string>
    <string name="manage_space_activity_orphan_files_sub">%1$d 个无引用文件 · %2$s</string>
    <string name="manage_space_activity_confirm_orphans">清理孤立附件文件？</string>
    <string name="manage_space_activity_confirm_orphans_body">将清理 %1$d 个来自异常中断或已删除对话的无引用文件，释放约 %2$s 空间，不会影响任何有效对话附件。</string>
    <string name="project_context_title">项目指令</string>
    <string name="project_context_configured_lines">已配置 · %1$d 行</string>
    <string name="project_context_not_created">未创建</string>
    <string name="project_context_copy_path">复制路径</string>
    <string name="project_context_path_copied">已复制</string>
    <string name="workspace_folder_create_agents_md">同时创建项目指令（AGENTS.md）</string>
    <string name="workspace_folder_agents_md_placeholder">可选：输入该项目的初始指令（留空生成基础模板）…</string>
    <string name="workspace_picker_add">添加工作区</string>
    <string name="servers_settings_screen_connection_incomplete">未完全连接</string>
    <string name="servers_settings_screen_ssh_tunnel_address_hint">SSH 隧道使用 127.0.0.1 与服务端监听端口。</string>
    <string name="ssh_test_missing_host_user">请先填写主机和用户名</string>
    <string name="ssh_test_connecting">正在连接 %1$s…</string>
    <string name="ssh_test_success">SSH 可用：%1$s</string>
    <string name="ssh_test_failure">SSH 连接失败</string>
    <string name="agent_dsh_native_skills_title">DSH 原生技能</string>
    <string name="agent_dsh_native_skills_footer">由所连接的 DSH 引擎提供。</string>
    <string name="agent_dsh_native_skills_empty">暂无可显示的技能</string>
    <string name="agent_dsh_native_skills_disconnected">连接 DSH 引擎后可查看原生技能</string>
    <string name="agent_dsh_extensions_connect_hint">连接本地或远程 DSH 引擎后，即可管理插件、MCP 服务器并浏览插件市场。</string>
    <string name="agent_dsh_engine_installing_title">正在安装本地 DSH 引擎</string>
    <string name="agent_dsh_engine_starting_title">正在启动本地 DSH 引擎</string>
    <string name="agent_dsh_engine_disconnected_title">DSH 引擎尚未连接</string>
    <string name="agent_dsh_engine_installing_hint">正在本地运行环境中安装 @deepseek-ai/dsh，完成后将自动连接。</string>
    <string name="agent_dsh_engine_starting_hint">本地 DSH 引擎正在后台启动，连接后会刷新此页面。</string>
    <string name="agent_dsh_engine_recent_error">%1$s\n最近错误：%2$s</string>
    <string name="agent_dsh_engine_installing_button">正在安装…</string>
    <string name="agent_dsh_engine_starting_button">正在启动…</string>
    <string name="agent_dsh_engine_connect_button">连接本地 DSH 引擎</string>
    <string name="agclio_dsh_ui_open_web">打开 DSH 网页控制台</string>
    <string name="agclio_dsh_ui_web_console_title">DSH 网页控制台</string>
    <string name="agclio_dsh_ui_web_console_back">返回上一页</string>
    <string name="agclio_dsh_ui_web_console_external">在外部浏览器打开</string>
    <string name="agclio_dsh_ui_web_console_load_failed">DSH 网页控制台加载失败</string>
    <string name="agclio_dsh_ui_web_console_restarting">正在开启完整前端并重启 DSH…</string>
    <string name="agclio_dsh_ui_web_console_headless_hint">已开启无头极速启动（点击切换并打开）</string>
    <string name="agclio_dsh_ui_web_console_headless_title">需要关闭无头极速启动</string>
    <string name="agclio_dsh_ui_web_console_headless_message">当前已开启无头极速启动，官方 Web 前端插件被裁剪以提速省电。是否关闭无头模式并重启本地 DSH 引擎，就绪后自动打开网页控制台？</string>
    <string name="agclio_dsh_ui_web_console_headless_confirm">关闭并重启打开</string>
    <string name="agclio_dsh_ui_web_console_private">独立网页会话，可能需要重新登录。</string>
    <string name="agclio_dsh_ui_web_console_unavailable">无法打开独立控制台，请检查当前连接和系统 WebView 支持。</string>
    <string name="agent_permission_opencode_auto_tools">工具自动批准</string>
    <string name="agent_permission_opencode_auto_tools_detail">工具规则自动批准，不改变系统隔离；计划模式仍禁止编辑。</string>
    <string name="agent_permission_opencode_default_detail">沿用 OpenCode 配置中的工具规则。</string>
    <string name="agent_permission_opencode_ask_tools_detail">命令、编辑、网页及工作区外访问按工具规则询问，不限制进程只能访问工作区。</string>
    <string name="settings_section_web_preview_title">网页开发</string>
    <string name="settings_section_web_preview_subtitle">交互浮层、热更新反馈与诊断开关</string>
    <string name="web_preview_settings_section_master">模型网页开发总开关</string>
    <string name="web_preview_setting_agent_mcp_title">为模型启用网页开发工具</string>
    <string name="web_preview_setting_agent_mcp_subtitle">开启后自动为本地 Agent 挂载网页预览、布局审计与截图 MCP</string>
    <string name="web_preview_settings_section_visual">视觉检查与诊断</string>
    <string name="web_preview_settings_section_agent">AI 自动化与热更新反馈</string>
    <string name="web_preview_setting_box_model_title">盒模型间距标尺</string>
    <string name="web_preview_setting_box_model_subtitle">点选元素时显示 Margin / Padding 色带与像素尺寸</string>
    <string name="web_preview_setting_diagnostic_badge_title">右下角诊断健康徽章</string>
    <string name="web_preview_setting_diagnostic_badge_subtitle">显示异常计数，点击打开原生布局/控制台/网络诊断面板</string>
    <string name="web_preview_setting_before_after_title">修改前后长按对比</string>
    <string name="web_preview_setting_before_after_subtitle">AI 操作前自动保存快照，长按对比按钮即可查看修改前画面</string>
    <string name="web_preview_setting_agent_overlay_title">AI 操作高亮与一键暂停</string>
    <string name="web_preview_setting_agent_overlay_subtitle">AI 点击或输入时显示目标光圈、涟漪和顶部暂停胶囊</string>
    <string name="web_preview_setting_hmr_pulse_title">HMR 热更新脉冲与变动闪烁</string>
    <string name="web_preview_setting_hmr_pulse_subtitle">Vite / Next.js 热更新时提示状态并短暂高亮变动区域</string>
    <string name="web_preview_setting_error_banner_title">自动捕获编译错误横幅</string>
    <string name="web_preview_setting_error_banner_subtitle">自动识别 Vite 与 Next.js 错误遮罩并提供一键发给聊天修复</string>
    <string name="web_preview_setting_auto_detect_title">自动探测本地开发端口</string>
    <string name="web_preview_setting_auto_detect_subtitle">扫描运行中的开发服务器日志并显示快捷预览地址</string>
</resources>
