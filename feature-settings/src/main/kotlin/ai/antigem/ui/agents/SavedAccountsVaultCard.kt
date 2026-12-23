package ai.antigem.ui.agents

import ai.antigem.data.local.AgentAccountVault
import ai.antigem.data.local.AgentAccountVault.SavedSlot
import ai.antigem.data.local.AgentAccountVault.VaultProvider
import ai.antigem.data.local.AgentAccountVault.VaultState
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsRefreshStatusBanner
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.dsSoftSelectedFill
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.launch

/**
 * Reusable local credential cache & multi-account switcher card for Codex, Claude Code, DSH,
 * and OpenCode settings pages.
 *
 * - Auto-caches signed-in credentials and writes back rotated OAuth refresh tokens.
 * - Surfaces a one-tap recovery banner when live credentials drop while a cached snapshot exists.
 * - Switches accounts atomically on disk without invoking `/logout`.
 */
@Composable
fun SavedAccountsVaultCard(
    provider: VaultProvider,
    isSignedIn: Boolean,
    currentLabel: String = "",
    currentEmail: String = "",
    currentPlan: String = "",
    refreshKey: Any? = null,
    onAfterSwitch: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val subtle = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)

    var state by remember(provider) { mutableStateOf<VaultState?>(null) }
    var busy by remember(provider) { mutableStateOf(false) }
    var expanded by remember(provider) { mutableStateOf(false) }
    var deleteTarget by remember(provider) { mutableStateOf<SavedSlot?>(null) }

    LaunchedEffect(provider, isSignedIn, currentEmail, currentLabel, currentPlan, refreshKey) {
        val updated = if (isSignedIn) {
            AgentAccountVault.autoSyncCurrentIfSignedIn(
                context = context,
                provider = provider,
                label = currentLabel,
                email = currentEmail,
                plan = currentPlan,
            )
        } else {
            AgentAccountVault.loadState(context, provider)
        }
        state = updated
        if (!isSignedIn && updated.slots.isNotEmpty()) {
            expanded = true
        }
    }

    fun reloadVault() {
        scope.launch {
            state = AgentAccountVault.loadState(context, provider)
        }
    }

    fun handleSaveCurrent() {
        if (busy) return
        busy = true
        scope.launch {
            val res = AgentAccountVault.saveCurrent(
                context = context,
                provider = provider,
                label = currentLabel,
                email = currentEmail,
                plan = currentPlan,
            )
            busy = false
            res.onSuccess {
                state = it
                AppToastHelper.showToast("已缓存当前 ${provider.displayName} 账号", ChatToastType.SUCCESS)
            }.onFailure { err ->
                AppToastHelper.showToast(err.message ?: "缓存账号失败", ChatToastType.ERROR)
            }
        }
    }

    fun handleSwitch(slot: SavedSlot) {
        if (busy) return
        busy = true
        scope.launch {
            val res = AgentAccountVault.switchTo(
                context = context,
                provider = provider,
                slotId = slot.id,
                currentLabel = currentLabel,
                currentEmail = currentEmail,
                currentPlan = currentPlan,
            )
            busy = false
            res.onSuccess {
                state = it
                AppToastHelper.showToast("已切换到 ${slot.label}", ChatToastType.SUCCESS)
                onAfterSwitch()
            }.onFailure { err ->
                AppToastHelper.showToast(err.message ?: "切换账号失败", ChatToastType.ERROR)
            }
        }
    }

    fun handleRestoreLatest() {
        if (busy) return
        busy = true
        scope.launch {
            val res = AgentAccountVault.restoreLatest(context, provider)
            busy = false
            res.onSuccess {
                state = it
                val restored = it.slots.firstOrNull { s -> s.active }?.label ?: provider.displayName
                AppToastHelper.showToast("已从本地缓存恢复 $restored", ChatToastType.SUCCESS)
                onAfterSwitch()
            }.onFailure { err ->
                AppToastHelper.showToast(err.message ?: "恢复账号失败", ChatToastType.ERROR)
            }
        }
    }

    fun handleDelete(slot: SavedSlot) {
        if (busy) return
        busy = true
        scope.launch {
            val res = AgentAccountVault.deleteSlot(context, provider, slot.id)
            busy = false
            res.onSuccess {
                state = it
                AppToastHelper.showToast("已删除缓存账号 ${slot.label}", ChatToastType.INFO)
            }.onFailure { err ->
                AppToastHelper.showToast(err.message ?: "删除失败", ChatToastType.ERROR)
            }
        }
    }

    val st = state
    DsGroupedCard(modifier = modifier.fillMaxWidth()) {
        DsSettingsRow(
            title = "已保存账号",
            subtitle = when {
                st == null -> null
                !isSignedIn && st.slots.isNotEmpty() -> "检测到掉线，可一键从本地缓存恢复"
                st.slots.isNotEmpty() -> "已自动缓存本地凭证，支持无感切换"
                else -> "登录后自动缓存本地凭证，防掉线重登"
            },
            icon = DsRoundedIcons.Account,
            trailingText = st?.slots?.size?.toString(),
            expanded = expanded,
            onClick = {
                expanded = !expanded
                if (expanded) reloadVault()
            },
        )
        DsExpandableContent(expanded = expanded) {
            Column {
                DsHairlineDivider()
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                ) {
                    DsRefreshStatusBanner(
                        visible = busy,
                        label = "正在处理账号缓存…",
                    )

                    if (st != null && !isSignedIn && st.slots.isNotEmpty()) {
                        DsHintBanner(
                            text = "当前未检测到登录状态，可直接从本地缓存一键恢复，无需重新走浏览器登录。",
                            tone = DsStatusTone.WARNING,
                        )
                        DsButton(
                            text = "一键恢复最近账号",
                            kind = DsButtonKind.PRIMARY,
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = { handleRestoreLatest() },
                        )
                    }

                    if (st != null && isSignedIn && st.hasLiveCredentials && !st.currentSaved) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    text = currentLabel.ifBlank { currentEmail }.ifBlank { "${provider.displayName} 当前账号" },
                                    style = AgclioDesign.typography.rowTitle,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = "已登录，尚未写入本地快照",
                                    style = AgclioDesign.typography.rowSubtitle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            DsButton(
                                text = "保存",
                                enabled = !busy,
                                kind = DsButtonKind.TEXT,
                                onClick = { handleSaveCurrent() },
                            )
                        }
                    }

                    st?.slots?.forEach { slot ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .size(30.dp)
                                    .background(dsSoftSelectedFill(), CircleShape),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = slot.label.trim().take(1).uppercase().ifBlank { "?" },
                                    style = AgclioDesign.typography.rowTitle,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                            }
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    text = slot.label,
                                    style = AgclioDesign.typography.rowTitle,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                val sub = buildList {
                                    if (slot.plan.isNotBlank()) add(slot.plan)
                                    if (slot.active && isSignedIn) {
                                        add("当前使用中")
                                    } else {
                                        add("上次使用 ${formatVaultTime(slot.usedAt.takeIf { it > 0 } ?: slot.savedAt)}")
                                    }
                                }.joinToString(" · ")
                                Text(
                                    text = sub,
                                    style = AgclioDesign.typography.rowSubtitle,
                                    color = subtle,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (slot.active && isSignedIn) {
                                DsStatusPill(label = "当前", tone = DsStatusTone.SUCCESS)
                            } else {
                                DsButton(
                                    text = if (!isSignedIn) "恢复" else "切换",
                                    enabled = !busy,
                                    kind = DsButtonKind.TEXT,
                                    onClick = { handleSwitch(slot) },
                                )
                            }
                            DsIconButton(
                                icon = DsRoundedIcons.Delete,
                                label = "删除已保存账号",
                                enabled = !busy,
                                tint = subtle,
                                iconSize = 18.dp,
                                onClick = { deleteTarget = slot },
                            )
                        }
                    }

                    if (st != null && st.slots.isEmpty() && !(isSignedIn && st.hasLiveCredentials && !st.currentSaved)) {
                        Text(
                            text = "暂无已保存账号。完成一次登录后会自动缓存凭证到本地安全目录。",
                            style = AgclioDesign.typography.rowSubtitle,
                            color = subtle,
                        )
                    }
                }
            }
        }
    }

    deleteTarget?.let { target ->
        DsConfirmDialog(
            title = "移除已保存账号「${target.label}」？",
            message = if (target.active && isSignedIn) {
                "仅删除本地缓存副本，当前已登录会话不会立即退出。"
            } else {
                "删除后若需再次使用该账号，需要重新登录。"
            },
            confirmLabel = "移除",
            dismissLabel = "取消",
            destructive = true,
            onConfirm = {
                deleteTarget = null
                handleDelete(target)
            },
            onDismiss = { deleteTarget = null },
        )
    }
}

private fun formatVaultTime(ms: Long): String =
    if (ms <= 0L) "—" else SimpleDateFormat("M/d HH:mm", Locale.getDefault()).format(Date(ms))
