package ai.antigem.ui.settings.chroot

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.data.local.LocalEnvironmentManager
import ai.antigem.data.local.chroot.ChrootBind
import ai.antigem.data.local.chroot.ChrootManager
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsCheckbox
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsPresetChip
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * The folders of the phone shared into the chroot: as many as the user likes, each with the path it gets inside
 * Ubuntu and optionally read-only. Used by the setup page and by the chroot's settings.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ChrootFoldersEditor(user: String, binds: List<ChrootBind>, onChange: (List<ChrootBind>) -> Unit) {
    val context = LocalContext.current
    var adding by remember { mutableStateOf(false) }
    var source by remember { mutableStateOf("") }
    var target by remember { mutableStateOf("") }
    var targetEdited by remember { mutableStateOf(false) }
    var readOnly by remember { mutableStateOf(false) }
    var pickError by remember { mutableStateOf<String?>(null) }

    fun choose(path: String, inside: String? = null, readOnlyDefault: Boolean? = null) {
        source = path
        pickError = null
        if (inside != null || !targetEdited) {
            target = inside ?: suggestTarget(path, user, binds)
            targetEdited = inside != null
        }
        if (readOnlyDefault != null) readOnly = readOnlyDefault
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val path = treeUriToPath(uri)
        if (path != null) choose(path)
        else pickError = "该文件夹不在手机存储中：请直接输入它的路径（root 可以共享任何文件夹）。"
    }

    Text("共享文件夹", fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, color = AppColors.onBackground)
    ChrootNote("手机文件夹在 Ubuntu 中是真实挂载目录：修改或删除会影响原文件（建议勾选只读避免误删）。删除 Ubuntu 实例不会影响原文件夹。")
    Spacer(Modifier.height(4.dp))
    if (binds.isEmpty()) Text("暂无", fontSize = 12.sp, color = AppColors.textSecondary)
    binds.forEach { b ->
        Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(b.target, fontSize = 12.5.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold, color = AppColors.onBackground)
                    if (b.readOnly) { Spacer(Modifier.width(6.dp)); ChrootTag("只读", AppColors.info) }
                }
                Text("← ${b.source}", fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = AppColors.textSecondary)
            }
            DsButton(
                text = "移除",
                kind = DsButtonKind.TEXT,
                contentColor = AppColors.danger,
                minHeight = 34.dp,
                onClick = { onChange(binds - b) }
            )
        }
    }

    if (!adding) {
        DsButton(
            text = "添加文件夹",
            kind = DsButtonKind.OUTLINE,
            leadingIcon = DsRoundedIcons.Add,
            minHeight = 38.dp,
            modifier = Modifier.padding(top = 6.dp),
            onClick = { adding = true; source = ""; target = ""; targetEdited = false; readOnly = false; pickError = null }
        )
        return
    }

    val home = LocalEnvironmentManager.getHomeDir(context).absolutePath
    Surface(
        shape = RoundedCornerShape(AntiGemDesign.radii.md),
        color = AppColors.surface,
        border = BorderStroke(1.dp, AppColors.border.copy(alpha = 0.5f)),
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("1. 手机上的文件夹", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = AppColors.onBackground)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                DsPresetChip("Agclio 主目录", source == home, onClick = { choose(home, "/home/$user/antigem_home") })
                DsPresetChip("下载", source == "/storage/emulated/0/Download", onClick = { choose("/storage/emulated/0/Download") })
                DsPresetChip("文档", source == "/storage/emulated/0/Documents", onClick = { choose("/storage/emulated/0/Documents") })
                DsPresetChip("DCIM", source == "/storage/emulated/0/DCIM", onClick = { choose("/storage/emulated/0/DCIM") })
                DsPresetChip("图片", source == "/storage/emulated/0/Pictures", onClick = { choose("/storage/emulated/0/Pictures") })
                DsButton(
                    text = "浏览…",
                    kind = DsButtonKind.OUTLINE,
                    leadingIcon = DsRoundedIcons.FolderOpen,
                    minHeight = 36.dp,
                    onClick = { picker.launch(null) }
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Android：", fontSize = 11.5.sp, color = AppColors.textSecondary, modifier = Modifier.padding(end = 6.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("/system" to true, "/vendor" to true, "/apex" to true, "/product" to true, "/data/local/tmp" to false).forEach { (p, ro) ->
                        DsPresetChip(p, source == p, onClick = { choose(p, readOnlyDefault = ro) })
                    }
                }
            }
            DsTextField(
                value = source,
                onValueChange = { choose(it) },
                label = "手机文件夹（任意路径）",
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            pickError?.let { DsHintBanner(text = it, icon = Icons.Outlined.WarningAmber, tone = DsStatusTone.WARNING) }
            Text("2. 它在 Ubuntu 中的位置", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = AppColors.onBackground)
            DsTextField(
                value = target,
                onValueChange = { target = it.trim(); targetEdited = true },
                label = "Ubuntu 中的路径",
                placeholder = "/home/$user/photos 或 /mnt/photos",
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().clickable { readOnly = !readOnly }) {
                DsCheckbox(checked = readOnly, onCheckedChange = { readOnly = it })
                Text("只读（Ubuntu 可读取，但无法修改或删除）", fontSize = 12.sp, color = AppColors.onBackground)
            }
            val src = source.trim().trimEnd('/')
            val dst = target.trim().trimEnd('/')
            val problem = when {
                src.isEmpty() -> "请选择或输入手机文件夹。"
                !ChrootManager.isBindSource(src) -> "请使用文件夹的完整路径（以 / 开头），且不含 | 或 ;。"
                dst.isEmpty() -> "请输入它在 Ubuntu 中的位置。"
                else -> ChrootManager.bindTargetProblem(dst, user)
                    ?: if (binds.any { it.target.trimEnd('/') == dst }) "$dst 已被共享。" else null
            }
            if (problem != null) ChrootNote(problem, AppColors.warning)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DsButton(
                    text = "添加",
                    enabled = problem == null,
                    onClick = { onChange(binds + ChrootBind(src, dst, readOnly)); adding = false }
                )
                DsButton(
                    text = "取消",
                    kind = DsButtonKind.TEXT,
                    onClick = { adding = false }
                )
            }
        }
    }
}

private val ANDROID_TOPS = setOf("system", "vendor", "apex", "product", "odm", "system_ext", "data", "linkerconfig", "metadata",
    "oem", "efs", "persist", "cache", "acct", "config", "debug_ramdisk", "odm_dlkm", "vendor_dlkm", "system_dlkm")

private fun suggestTarget(path: String, user: String, binds: List<ChrootBind>): String {
    val clean = path.trimEnd('/')
    val top = clean.removePrefix("/").substringBefore('/')
    if (top in ANDROID_TOPS && ChrootManager.isPlainPath(clean) && ChrootManager.bindTargetProblem(clean, user) == null &&
        binds.none { it.target == clean }) return clean
    val base = clean.substringAfterLast('/').replace(Regex("[^A-Za-z0-9._-]+"), "_").trim('_', '.').ifBlank { "folder" }
    var candidate = "/home/$user/$base"
    var n = 2
    while (binds.any { it.target == candidate }) candidate = "/home/$user/$base-${n++}"
    return candidate
}

private fun treeUriToPath(uri: Uri): String? {
    val id = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull() ?: return null
    return when (uri.authority) {
        "com.android.externalstorage.documents" -> {
            val volume = id.substringBefore(':')
            val rel = id.substringAfter(':', "").trim('/')
            val root = when (volume) {
                "primary" -> "/storage/emulated/0"
                "home" -> "/storage/emulated/0/Documents"
                else -> "/storage/$volume"
            }
            if (rel.isEmpty()) root else "$root/$rel"
        }
        "com.android.providers.downloads.documents" -> when {
            id.startsWith("raw:") -> id.removePrefix("raw:")
            id == "downloads" -> "/storage/emulated/0/Download"
            else -> null
        }
        else -> null
    }
}
