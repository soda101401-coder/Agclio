package ai.antigem.ui.settings.chroot

import androidx.compose.material3.MaterialTheme

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.theme.AntiGemDesign

import ai.antigem.data.updater.AppUpdateManager
import ai.antigem.theme.AppColors
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconKind
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsPageFrame
import ai.antigem.ui.designsystem.DsProgress
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTopBar
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

private sealed class ChrootBuildStep {
    object Idle : ChrootBuildStep()
    object Looking : ChrootBuildStep()
    data class Downloading(val progress: Float, val done: Long, val total: Long) : ChrootBuildStep()
    /** Downloaded; [opened] is false when Android first asked to allow installing apps from AntiGem. */
    data class Downloaded(val file: File, val opened: Boolean) : ChrootBuildStep()
    data class Failed(val message: String) : ChrootBuildStep()
}

private const val RELEASES_PAGE = "https://github.com/Soda14615/Agclio/releases"

/**
 * The normal build has no Linux bridge, which the Ubuntu chroot runs: instead of the chroot setup, this page downloads
 * the chroot build (AntiGem-v<version>-chroot.apk) and opens Android's installer for it. Same app and signing key, so
 * it installs over this one and keeps everything; its updates are chroot builds too.
 */
@Composable
fun ChrootBuildScreen(onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val manager = remember { AppUpdateManager(context) }
    var step by remember { mutableStateOf<ChrootBuildStep>(ChrootBuildStep.Idle) }
    val busy = step is ChrootBuildStep.Looking || step is ChrootBuildStep.Downloading

    fun install(file: File) {
        step = ChrootBuildStep.Downloaded(file, opened = manager.installApk(file))
    }

    fun start() {
        if (busy) return
        scope.launch {
            step = ChrootBuildStep.Looking
            val url = manager.findChrootBuild().getOrElse {
                step = ChrootBuildStep.Failed(it.message ?: "无法连接 GitHub。")
                return@launch
            }
            step = ChrootBuildStep.Downloading(0f, 0L, 0L)
            val file = manager.downloadApk(url) { progress, done, total ->
                step = ChrootBuildStep.Downloading(progress, done, total)
            }.getOrElse {
                step = ChrootBuildStep.Failed("下载失败：${it.message ?: "网络错误"}")
                return@launch
            }
            install(file)
        }
    }

    // a download in progress is not left by Back (it would stop it)
    BackHandler { if (!busy) onClose() }

    val scrollState = rememberScrollState()
    DsPageFrame(
        insets = WindowInsets(0, 0, 0, 0),
        header = {
            DsTopBar(
                title = "Ubuntu chroot（root）",
                navigationIcon = DsIconKind.Back.vector,
                navigationDescription = "返回",
                onNavigateBack = { if (!busy) onClose() },
                scrolled = scrollState.value > 0
            )
        },
        footer = {
            Column(Modifier.fillMaxWidth()) {
                DsHairlineDivider()
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
                    val s = step
                    DsButton(
                        text = when (s) {
                            is ChrootBuildStep.Downloaded -> "安装"
                            is ChrootBuildStep.Failed -> "重试"
                            else -> "下载并安装 chroot 版本"
                        },
                        enabled = !busy,
                        loading = busy,
                        modifier = Modifier.fillMaxWidth(),
                        minHeight = 48.dp,
                        onClick = { if (s is ChrootBuildStep.Downloaded) install(s.file) else start() }
                    )
                    DsButton(
                        text = "打开发布页面（AntiGem-v…-chroot.apk）",
                        kind = DsButtonKind.OUTLINE,
                        modifier = Modifier.fillMaxWidth(),
                        minHeight = 46.dp,
                        onClick = { runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(RELEASES_PAGE)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } }
                    )
                }
            }
        }
    ) {
        Column(
            Modifier.fillMaxSize().verticalScroll(scrollState).padding(16.dp),
            verticalArrangement = chrootColumnSpacing
        ) {
            ChrootSection("chroot 版本", "当前是 Agclio 的普通版本，需要 chroot 版本", DsRoundedIcons.Runtime, AppColors.success) {
                Text(
                    "在已 root 的手机上，智能体可以通过 chroot 在真正的 Ubuntu（apt、glibc、sudo）中运行。它使用 Agclio " +
                        "桥接的 Linux 版本，该版本只有 chroot 版才包含（大约多 4 MB），因此其他手机不会下载它。",
                    style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(Modifier.height(8.dp))
                ChrootNote("• 同一个应用、同一个签名：会覆盖安装当前版本，并保留你的对话、设置和环境。")
                ChrootNote("• 它的更新也是 chroot 版本。")
                ChrootNote("• 之后搭建 chroot 需要 root（Magisk、KernelSU 或 APatch）。")
            }

            when (val s = step) {
                ChrootBuildStep.Idle -> Unit
                ChrootBuildStep.Looking -> DsLoadingRow("正在 GitHub 上查找 chroot 版本…")
                is ChrootBuildStep.Downloading -> if (s.total > 0) {
                    DsProgress(progress = s.progress, label = "正在下载 chroot 版本：${mb(s.done)} / ${mb(s.total)}")
                } else {
                    DsLoadingRow("正在下载 chroot 版本：${mb(s.done)}")
                }
                is ChrootBuildStep.Downloaded -> DsHintBanner(
                    text = if (s.opened) "已下载。请在 Android 安装器中确认更新：Agclio 将以 chroot 版本重启。"
                    else "已下载。请允许 Agclio 安装应用（Android 已打开该设置），然后返回并点击安装。",
                    icon = if (s.opened) Icons.Outlined.CheckCircle else Icons.Outlined.WarningAmber,
                    tone = if (s.opened) DsStatusTone.SUCCESS else DsStatusTone.WARNING
                )
                is ChrootBuildStep.Failed -> DsHintBanner(
                    text = s.message,
                    icon = Icons.Outlined.ErrorOutline,
                    tone = DsStatusTone.DANGER
                )
            }
        }
    }
}

private fun mb(bytes: Long): String = String.format(Locale.US, "%.1f MB", bytes / 1_048_576.0)
