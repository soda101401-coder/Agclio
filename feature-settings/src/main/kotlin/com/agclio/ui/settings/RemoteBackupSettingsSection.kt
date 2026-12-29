@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.agclio.ui.settings

import android.net.Uri
import android.os.Environment
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.agclio.data.backup.remote.GoogleDriveOAuth
import com.agclio.data.backup.remote.RemoteBackupFiles
import com.agclio.data.backup.remote.RemoteBackupItem
import com.agclio.data.backup.remote.RemoteBackupProfile
import com.agclio.data.backup.remote.RemoteBackupProvider
import com.agclio.data.backup.remote.RemoteBackupStore
import com.agclio.theme.AgclioDesign
import com.agclio.ui.components.AppToastHelper
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsConfirmDialog
import com.agclio.ui.designsystem.DsFormFieldRow
import com.agclio.ui.designsystem.DsHintBanner
import com.agclio.ui.designsystem.DsIconButton
import com.agclio.ui.designsystem.DsInputDialog
import com.agclio.ui.designsystem.DsLoadingRow
import com.agclio.ui.designsystem.DsPasswordFormFieldRow
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSegmentOption
import com.agclio.ui.designsystem.DsSettingsGroup
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsSlidingSelector
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.designsystem.DsSwitch
import com.agclio.ui.designsystem.DsTopBarIconButton
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun RemoteBackupSettingsSection(cardBg: Color) {
    val context = LocalContext.current
    var profile by remember { mutableStateOf<RemoteBackupProfile?>(null) }
    var showConfigSheet by remember { mutableStateOf(false) }
    var showArchivesSheet by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        profile = withContext(Dispatchers.IO) { RemoteBackupStore.load(context) }
    }

    val configured = profile?.isConfigured() == true
    val targetSubtitle = when {
        !configured -> "未配置"
        profile?.provider == RemoteBackupProvider.S3 -> "S3 · ${profile?.bucket}"
        profile?.provider == RemoteBackupProvider.GOOGLE_DRIVE -> "Google Drive · ${profile?.directory?.ifBlank { "Agclio" }}"
        else -> "WebDAV · ${profile?.directory?.ifBlank { "/" }}"
    }

    SettingsSection(footer = "备份在本地以 AES-256-GCM 分块加密后上传，加密口令不会被保存。") {
        DsSettingsGroup(if (configured) 2 else 1, containerColor = cardBg, dividerStartIndent = 54.dp) { index ->
            if (index == 0) {
                DsSettingsRow(
                    title = "云端加密备份",
                    subtitle = targetSubtitle,
                    icon = DsRoundedIcons.Cloud,
                    showChevron = true,
                    onClick = { showConfigSheet = true },
                )
            } else {
                DsSettingsRow(
                    title = "上传与管理云端备份",
                    icon = DsRoundedIcons.Upload,
                    showChevron = true,
                    onClick = { showArchivesSheet = true },
                )
            }
        }
    }

    if (showConfigSheet) {
        RemoteBackupConfigSheet(
            initial = profile ?: RemoteBackupProfile(),
            onDismiss = { showConfigSheet = false },
            onSaved = { updated ->
                profile = updated
                showConfigSheet = false
            },
            onCleared = {
                profile = null
                showConfigSheet = false
            },
        )
    }

    val activeProfile = profile
    if (showArchivesSheet && activeProfile != null && activeProfile.isConfigured()) {
        RemoteBackupArchivesSheet(
            profile = activeProfile,
            onDismiss = { showArchivesSheet = false },
        )
    }
}

@Composable
private fun RemoteBackupConfigSheet(
    initial: RemoteBackupProfile,
    onDismiss: () -> Unit,
    onSaved: (RemoteBackupProfile) -> Unit,
    onCleared: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var provider by remember { mutableStateOf(initial.provider) }
    var endpoint by remember { mutableStateOf(initial.endpoint) }
    var bucket by remember { mutableStateOf(initial.bucket) }
    var region by remember { mutableStateOf(initial.region.ifBlank { "auto" }) }
    var directory by remember { mutableStateOf(initial.directory) }
    var usernameOrKey by remember { mutableStateOf(initial.usernameOrAccessKey) }
    var passwordOrSecret by remember { mutableStateOf(initial.passwordOrSecretKey) }
    var sessionToken by remember { mutableStateOf(initial.sessionToken) }
    var pathStyle by remember { mutableStateOf(initial.pathStyle) }
    var testing by remember { mutableStateOf(false) }
    var authorizingGoogle by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    var showClearConfirm by remember { mutableStateOf(false) }

    fun currentDraft() = RemoteBackupProfile(
        provider = provider,
        endpoint = endpoint.trim(),
        bucket = bucket.trim(),
        region = region.trim().ifBlank { "auto" },
        directory = directory.trim(),
        usernameOrAccessKey = usernameOrKey.trim(),
        passwordOrSecretKey = passwordOrSecret.trim(),
        sessionToken = sessionToken.trim(),
        pathStyle = pathStyle,
    )

    SettingsSheet(
        title = "云端备份配置",
        onDismiss = onDismiss,
        leading = {
            DsTopBarIconButton(
                icon = DsRoundedIcons.Close,
                contentDescription = "取消",
                onClick = onDismiss,
            )
        },
        headerActions = {
            DsTopBarIconButton(
                icon = DsRoundedIcons.Check,
                contentDescription = "保存",
                enabled = currentDraft().isConfigured() && !testing,
                onClick = {
                    val draft = currentDraft()
                    scope.launch {
                        withContext(Dispatchers.IO) { RemoteBackupStore.save(context, draft) }
                        AppToastHelper.showToast("已加密保存云端配置")
                        onSaved(draft)
                    }
                },
            )
        },
    ) {
        DsSlidingSelector(
            options = listOf(
                DsSegmentOption(RemoteBackupProvider.S3, "S3 / R2"),
                DsSegmentOption(RemoteBackupProvider.WEBDAV, "WebDAV"),
                DsSegmentOption(RemoteBackupProvider.GOOGLE_DRIVE, "Google Drive"),
            ),
            selected = provider,
            onSelect = {
                provider = it
                testResult = null
            },
            equalWidth = true,
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = AgclioDesign.spacing.sm),
        )

        testResult?.let { (ok, message) ->
            DsHintBanner(
                text = message,
                tone = if (ok) DsStatusTone.SUCCESS else DsStatusTone.DANGER,
            )
        }
        if (testing || authorizingGoogle) {
            DsLoadingRow(if (authorizingGoogle) "等待浏览器完成 Google 授权…" else "正在测试连接…")
        }

        if (provider == RemoteBackupProvider.GOOGLE_DRIVE) {
            DsFormFieldRow(
                label = "云盘目录",
                value = directory,
                onValueChange = { directory = it; testResult = null },
                placeholder = "Agclio",
                imeAction = ImeAction.Next,
            )
            DsFormFieldRow(
                label = "OAuth Client ID",
                value = usernameOrKey,
                onValueChange = { usernameOrKey = it; testResult = null },
                placeholder = "xxx.apps.googleusercontent.com",
                imeAction = ImeAction.Next,
            )
            DsPasswordFormFieldRow(
                label = "Client Secret（桌面端凭证填）",
                value = passwordOrSecret,
                onValueChange = { passwordOrSecret = it; testResult = null },
                showDescription = "显示密钥",
                hideDescription = "隐藏密钥",
                showDivider = true,
                imeAction = ImeAction.Done,
            )
            DsSettingsRow(
                title = "授权状态",
                subtitle = if (sessionToken.isNotBlank()) "已获取离线同步令牌（仅 drive.file 目录）" else "尚未授权，点击下方按钮在浏览器完成登录",
            )
            DsButton(
                text = if (sessionToken.isNotBlank()) "重新授权 Google Drive" else "打开浏览器授权 Google Drive",
                onClick = {
                    authorizingGoogle = true
                    testResult = null
                    scope.launch {
                        val res = GoogleDriveOAuth.authorizeInBrowser(
                            context = context,
                            clientId = usernameOrKey.trim(),
                            clientSecret = passwordOrSecret.trim(),
                        )
                        authorizingGoogle = false
                        res.onSuccess { token ->
                            sessionToken = token.refreshToken
                            if (directory.isBlank()) directory = "Agclio"
                            testResult = true to "Google Drive 授权成功，请点右上角保存"
                        }.onFailure { err ->
                            testResult = false to (err.message ?: "Google Drive 授权失败")
                        }
                    }
                },
                kind = DsButtonKind.PRIMARY,
                enabled = usernameOrKey.isNotBlank() && !authorizingGoogle && !testing,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = AgclioDesign.spacing.xs),
            )
        } else {
            DsFormFieldRow(
                label = if (provider == RemoteBackupProvider.S3) "Endpoint URL" else "WebDAV 地址",
                value = endpoint,
                onValueChange = { endpoint = it; testResult = null },
                placeholder = if (provider == RemoteBackupProvider.S3) "https://s3.amazonaws.com" else "https://dav.example.com/dav",
                imeAction = ImeAction.Next,
            )
            if (provider == RemoteBackupProvider.S3) {
                DsFormFieldRow(
                    label = "Bucket",
                    value = bucket,
                    onValueChange = { bucket = it; testResult = null },
                    placeholder = "my-backups",
                    imeAction = ImeAction.Next,
                )
                DsFormFieldRow(
                    label = "Region",
                    value = region,
                    onValueChange = { region = it; testResult = null },
                    placeholder = "auto",
                    imeAction = ImeAction.Next,
                )
            }
            DsFormFieldRow(
                label = if (provider == RemoteBackupProvider.S3) "前缀目录" else "远程目录",
                value = directory,
                onValueChange = { directory = it; testResult = null },
                placeholder = "agclio-backups",
                imeAction = ImeAction.Next,
            )
            DsFormFieldRow(
                label = if (provider == RemoteBackupProvider.S3) "Access Key" else "用户名",
                value = usernameOrKey,
                onValueChange = { usernameOrKey = it; testResult = null },
                imeAction = ImeAction.Next,
            )
            DsPasswordFormFieldRow(
                label = if (provider == RemoteBackupProvider.S3) "Secret Key" else "密码",
                value = passwordOrSecret,
                onValueChange = { passwordOrSecret = it; testResult = null },
                showDescription = "显示密钥",
                hideDescription = "隐藏密钥",
                showDivider = provider == RemoteBackupProvider.S3,
                imeAction = if (provider == RemoteBackupProvider.S3) ImeAction.Next else ImeAction.Done,
            )
            if (provider == RemoteBackupProvider.S3) {
                DsPasswordFormFieldRow(
                    label = "Session Token（可选）",
                    value = sessionToken,
                    onValueChange = { sessionToken = it },
                    showDescription = "显示令牌",
                    hideDescription = "隐藏令牌",
                    showDivider = false,
                    imeAction = ImeAction.Done,
                )
                DsSettingsRow(
                    title = "Path-Style 访问",
                    subtitle = "MinIO、Ceph RGW 或自建 S3 建议开启",
                    trailing = { DsSwitch(checked = pathStyle, onCheckedChange = { pathStyle = it }) },
                )
            }
        }

        DsSettingsRow(
            title = "测试连接",
            icon = DsRoundedIcons.Refresh,
            showChevron = true,
            onClick = if (currentDraft().isConfigured() && !testing) {
                {
                    val draft = currentDraft()
                    testing = true
                    testResult = null
                    scope.launch {
                        val res = withContext(Dispatchers.IO) { draft.toStorage().testConnection() }
                        testing = false
                        testResult = if (res.isSuccess) {
                            true to "连接正常"
                        } else {
                            false to (res.exceptionOrNull()?.message ?: "连接失败")
                        }
                    }
                }
            } else null,
        )

        if (initial.isConfigured()) {
            DsSettingsRow(
                title = "清除已保存凭据",
                icon = DsRoundedIcons.Delete,
                destructive = true,
                onClick = { showClearConfirm = true },
            )
        }
    }

    if (showClearConfirm) {
        DsConfirmDialog(
            title = "清除云端配置",
            message = "仅移除本地保存的服务器凭据，不会删除远端已有备份。",
            confirmLabel = "清除",
            dismissLabel = "取消",
            destructive = true,
            onConfirm = {
                showClearConfirm = false
                scope.launch {
                    withContext(Dispatchers.IO) { RemoteBackupStore.clear(context) }
                    AppToastHelper.showToast("已清除云端配置")
                    onCleared()
                }
            },
            onDismiss = { showClearConfirm = false },
        )
    }
}

@Composable
private fun RemoteBackupArchivesSheet(
    profile: RemoteBackupProfile,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val storage = remember(profile) { profile.toStorage() }
    var items by remember { mutableStateOf<List<RemoteBackupItem>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var busyMessage by remember { mutableStateOf<String?>(null) }
    var errorText by remember { mutableStateOf<String?>(null) }
    var pendingUploadUri by remember { mutableStateOf<Uri?>(null) }
    var pendingDownloadItem by remember { mutableStateOf<RemoteBackupItem?>(null) }
    var pendingDeleteItem by remember { mutableStateOf<RemoteBackupItem?>(null) }

    fun download(item: RemoteBackupItem, passphrase: CharArray) {
        val encrypted = RemoteBackupFiles.expectsEncryption(item.name)
        busyMessage = if (encrypted) "正在下载并解密…" else "正在下载原始文件…"
        errorText = null
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val outDir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                        ?: File(context.cacheDir, "remote-backup-out")
                    val target = RemoteBackupFiles.restoreTarget(outDir, item.name)
                    RemoteBackupStore.downloadAndDecrypt(
                        storage = storage,
                        remoteName = item.name,
                        targetArchive = target,
                        passphrase = passphrase,
                        scratchDir = File(context.cacheDir, "remote-backup"),
                    ).getOrThrow()
                }.also { passphrase.fill('\u0000') }
            }
            busyMessage = null
            result.onSuccess { file ->
                AppToastHelper.showToast(if (encrypted) "已解密至：${file.name}" else "已下载原始文件：${file.name}")
            }.onFailure {
                errorText = it.message ?: if (encrypted) "下载或解密失败（请检查口令）" else "下载失败"
            }
        }
    }

    fun reload() {
        loading = true
        errorText = null
        scope.launch {
            val res = withContext(Dispatchers.IO) { storage.list() }
            loading = false
            res.onSuccess { items = it.filter { item -> RemoteBackupFiles.isBasename(item.name) } }.onFailure { errorText = it.message ?: "读取远端列表失败" }
        }
    }

    LaunchedEffect(profile) { reload() }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) pendingUploadUri = uri
    }

    SettingsSheet(
        title = "云端备份",
        onDismiss = onDismiss,
        leading = {
            DsTopBarIconButton(icon = DsRoundedIcons.Close, contentDescription = "关闭", onClick = onDismiss)
        },
        headerActions = {
            DsTopBarIconButton(
                icon = DsRoundedIcons.Upload,
                contentDescription = "加密上传",
                enabled = busyMessage == null,
                onClick = { picker.launch("*/*") },
            )
            DsTopBarIconButton(
                icon = DsRoundedIcons.Refresh,
                contentDescription = "刷新",
                enabled = !loading && busyMessage == null,
                onClick = { reload() },
            )
        },
    ) {
        errorText?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
        busyMessage?.let { DsLoadingRow(it) }
        if (loading && busyMessage == null) {
            DsLoadingRow("正在获取云端备份列表…")
        } else if (items.isEmpty() && errorText == null) {
            DsHintBanner(text = "远端暂无备份文件，点击右上角上传按钮即可加密上传。", tone = DsStatusTone.NEUTRAL)
        } else {
            items.forEach { item ->
                val encrypted = RemoteBackupFiles.expectsEncryption(item.name)
                DsSettingsRow(
                    title = item.name,
                    subtitle = listOf(if (encrypted) "加密格式（下载后验证）" else "原始文件（不会解密）", formatBackupMeta(item)).filter { it.isNotEmpty() }.joinToString(" · "),
                    icon = if (encrypted) DsRoundedIcons.Lock else DsRoundedIcons.Download,
                    trailing = {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                        ) {
                            DsIconButton(
                                icon = DsRoundedIcons.Download,
                                label = if (encrypted) "下载解密" else "下载原文件",
                                enabled = busyMessage == null,
                                onClick = { if (encrypted) pendingDownloadItem = item else download(item, charArrayOf()) },
                            )
                            DsIconButton(
                                icon = DsRoundedIcons.Delete,
                                label = "删除",
                                enabled = busyMessage == null,
                                onClick = { pendingDeleteItem = item },
                            )
                        }
                    },
                )
            }
        }
    }

    pendingUploadUri?.let { uri ->
        DsInputDialog(
            title = "设置加密口令",
            label = "备份口令（至少 8 位）",
            supportingText = "口令仅用于本次加密，不会被保存到设备。",
            initialValue = "",
            secret = true,
            showPasswordDescription = "显示口令",
            hidePasswordDescription = "隐藏口令",
            confirmLabel = "加密并上传",
            dismissLabel = "取消",
            onDismiss = { pendingUploadUri = null },
            onConfirm = { pass ->
                val trimmed = pass.trim()
                if (trimmed.length < 8) {
                    AppToastHelper.showToast("口令至少需要 8 位字符")
                    return@DsInputDialog
                }
                pendingUploadUri = null
                busyMessage = "正在分块加密并上传…"
                errorText = null
                scope.launch {
                    val result = withContext(Dispatchers.IO) {
                        val scratch = File(context.cacheDir, "remote-backup")
                        scratch.mkdirs()
                        val tempIn = File(scratch, "src-${System.currentTimeMillis()}.bin")
                        val chars = trimmed.toCharArray()
                        try {
                            context.contentResolver.openInputStream(uri)?.use { input ->
                                tempIn.outputStream().use { out -> input.copyTo(out) }
                            } ?: error("无法读取所选文件")
                            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                            RemoteBackupStore.uploadEncrypted(
                                storage = storage,
                                sourceArchive = tempIn,
                                remoteName = "agclio-$stamp.tar.gz.agclbk",
                                passphrase = chars,
                                scratchDir = scratch,
                            )
                        } finally {
                            chars.fill('\u0000')
                            tempIn.delete()
                        }
                    }
                    busyMessage = null
                    result.onSuccess {
                        AppToastHelper.showToast("上传完成：$it")
                        reload()
                    }.onFailure {
                        errorText = it.message ?: "上传失败"
                    }
                }
            },
        )
    }

    pendingDownloadItem?.let { item ->
        DsInputDialog(
            title = "输入解密口令",
            label = "备份口令",
            supportingText = "解密后的文件将保存到应用下载目录。",
            initialValue = "",
            secret = true,
            showPasswordDescription = "显示口令",
            hidePasswordDescription = "隐藏口令",
            confirmLabel = "下载并解密",
            dismissLabel = "取消",
            onDismiss = { pendingDownloadItem = null },
            onConfirm = { pass ->
                pendingDownloadItem = null
                download(item, pass.trim().toCharArray())
            },
        )
    }

    pendingDeleteItem?.let { item ->
        DsConfirmDialog(
            title = "删除云端备份",
            message = "确认永久删除远端文件 ${item.name}？",
            confirmLabel = "删除",
            dismissLabel = "取消",
            destructive = true,
            onConfirm = {
                pendingDeleteItem = null
                busyMessage = "正在删除…"
                scope.launch {
                    val res = withContext(Dispatchers.IO) { storage.delete(item.name) }
                    busyMessage = null
                    res.onSuccess {
                        AppToastHelper.showToast("已删除 ${item.name}")
                        reload()
                    }.onFailure {
                        errorText = it.message ?: "删除失败"
                    }
                }
            },
            onDismiss = { pendingDeleteItem = null },
        )
    }
}

private fun formatBackupMeta(item: RemoteBackupItem): String {
    val sizeText = when {
        item.sizeBytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", item.sizeBytes / (1024.0 * 1024.0))
        item.sizeBytes >= 1024L -> String.format(Locale.US, "%.1f KB", item.sizeBytes / 1024.0)
        item.sizeBytes > 0L -> "${item.sizeBytes} B"
        else -> ""
    }
    val dateText = if (item.lastModifiedMs > 0L) {
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(item.lastModifiedMs))
    } else ""
    return listOf(sizeText, dateText).filter { it.isNotEmpty() }.joinToString(" · ")
}
