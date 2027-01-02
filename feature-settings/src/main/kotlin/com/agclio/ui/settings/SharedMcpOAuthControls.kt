package com.agclio.ui.settings

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.agclio.data.agent.extensions.SharedMcpDefinition
import com.agclio.data.agent.extensions.SharedMcpManager
import com.agclio.data.agent.extensions.SharedMcpReadOwner
import com.agclio.data.local.SharedMcpOAuthClient
import com.agclio.data.local.SharedMcpOAuthRecord
import com.agclio.data.local.SharedMcpOAuthStatus
import com.agclio.data.local.SharedMcpOAuthStore
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsTextField
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun SharedMcpDefinition.isOAuthRemoteCandidate(): Boolean =
    remote && url.isNotBlank() &&
        !isAppManagedBuiltin

// This is the existing shared-header edit capability, not OAuth eligibility
// in general. Native providers retain their own authorization.
internal fun canApplySharedOAuthHeader(canEdit: Boolean, busy: Boolean, oauthBusy: Boolean): Boolean =
    canEdit && !busy && !oauthBusy

internal const val SHARED_OAUTH_APPLY_UNAVAILABLE =
    "当前原生分配不支持此共享授权同步；不是服务拒绝授权。"

internal fun sharedMcpOAuthStatusLabel(status: SharedMcpOAuthStatus, hasAssignments: Boolean): String {
    val local = when (status) {
        SharedMcpOAuthStatus.AUTHORIZED -> "App 已授权"
        SharedMcpOAuthStatus.EXPIRING_SOON -> "App 授权即将过期"
        SharedMcpOAuthStatus.EXPIRED -> "App 授权已过期"
        SharedMcpOAuthStatus.NONE -> "App 未授权"
    }
    return if (hasAssignments) "$local · 原生授权未确认" else local
}

internal fun sharedMcpOAuthStatusLabel(record: SharedMcpOAuthRecord?, hasAssignments: Boolean): String =
    sharedMcpOAuthStatusLabel(record?.statusAt(System.currentTimeMillis() / 1000L) ?: SharedMcpOAuthStatus.NONE, hasAssignments)

internal fun sharedOAuthFailure(localChanged: Boolean, disconnect: Boolean = false): String =
    if (disconnect) {
        if (localChanged) "App 授权记录已移除，原生配置清理未确认" else "App 授权断开未完成"
    } else {
        if (localChanged) "App 授权记录已保存，原生配置同步未确认" else "App OAuth 授权或刷新未完成"
    }

@Composable
internal fun SharedMcpOAuthAdvancedFields(
    clientId: String,
    onClientIdChange: (String) -> Unit,
    clientSecret: String,
    onClientSecretChange: (String) -> Unit,
    scopeValue: String,
    onScopeChange: (String) -> Unit,
    enabled: Boolean
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        DsTextField(
            value = clientId,
            onValueChange = onClientIdChange,
            modifier = Modifier.fillMaxWidth(),
            label = "Client ID（可选）",
            placeholder = "不支持自动注册时填写预注册 Client ID",
            enabled = enabled,
            singleLine = true
        )
        DsTextField(
            value = clientSecret,
            onValueChange = onClientSecretChange,
            modifier = Modifier.fillMaxWidth(),
            label = "Client Secret（可选）",
            placeholder = "机密客户端密钥，可留空",
            enabled = enabled,
            singleLine = true,
            visualTransformation = PasswordVisualTransformation()
        )
        DsTextField(
            value = scopeValue,
            onValueChange = onScopeChange,
            modifier = Modifier.fillMaxWidth(),
            label = "Scope（可选）",
            placeholder = "留空则使用服务端默认权限范围",
            enabled = enabled,
            singleLine = true
        )
    }
}

internal fun MutableList<@Composable () -> Unit>.addSharedMcpOAuthActionRows(
    context: Context,
    scope: CoroutineScope,
    manager: SharedMcpManager,
    activeDef: SharedMcpDefinition,
    owner: SharedMcpReadOwner,
    canApplyHeader: Boolean,
    oauthRecord: SharedMcpOAuthRecord?,
    busy: Boolean,
    oauthBusy: Boolean,
    showOAuthAdvanced: Boolean,
    clientIdOverride: String,
    clientSecretOverride: String,
    scopeOverride: String,
    onToggleAdvanced: () -> Unit,
    onStartJob: (Job) -> Unit,
    onCancelJob: () -> Unit,
    onBusyChanged: (Boolean) -> Unit,
    onErrorChanged: (String?) -> Unit,
    onRecordsUpdated: (Map<String, SharedMcpOAuthRecord>) -> Unit,
    onRefreshCatalog: suspend () -> Unit
) {
    if (oauthBusy) {
        add {
            DsSettingsRow(
                title = "取消 OAuth 授权",
                subtitle = "正在等待浏览器回环回调…",
                icon = DsRoundedIcons.Close,
                destructive = true,
                onClick = onCancelJob
            )
        }
    } else {
        add {
            DsSettingsRow(
                title = if (oauthRecord == null) "OAuth 授权" else "重新授权 OAuth",
                icon = DsRoundedIcons.Key,
                showChevron = true,
                subtitle = if (!canApplyHeader) SHARED_OAUTH_APPLY_UNAVAILABLE else null,
                enabled = canApplySharedOAuthHeader(canApplyHeader, busy, oauthBusy),
                onClick = {
                    if (!canApplySharedOAuthHeader(canApplyHeader, busy, oauthBusy)) return@DsSettingsRow
                    onBusyChanged(true)
                    onErrorChanged(null)
                    val job = scope.launch {
                        var activeSessionId: String? = null
                        var recordSaved = false
                        try {
                            check(manager.readOwner(owner.workspace) == owner)
                            val session = SharedMcpOAuthClient.startAuthorization(
                                context = context,
                                serverUrl = activeDef.url,
                                clientId = clientIdOverride.takeIf { it.isNotBlank() },
                                clientSecret = clientSecretOverride.takeIf { it.isNotBlank() },
                                scope = scopeOverride.takeIf { it.isNotBlank() }
                            )
                            activeSessionId = session.sessionId
                            SharedMcpOAuthClient.openAuthorizationInBrowser(context, session.authorizationUrl)
                            val record = SharedMcpOAuthClient.awaitAndSave(context, activeDef.id, activeDef.url, session)
                            activeSessionId = null
                            recordSaved = true
                            onRecordsUpdated(SharedMcpOAuthStore.readAll(context))
                            check(manager.readOwner(owner.workspace) == owner)
                            manager.updateAuthorizationHeader(activeDef.id, record.authorizationHeaderValue())
                            onRefreshCatalog()
                        } catch (cancelled: CancellationException) {
                            activeSessionId?.let { id ->
                                withContext(NonCancellable) { SharedMcpOAuthClient.cancelAuthorization(context, id) }
                            }
                            throw cancelled
                        } catch (_: Exception) {
                            activeSessionId?.let { id ->
                                withContext(NonCancellable) { SharedMcpOAuthClient.cancelAuthorization(context, id) }
                            }
                            onErrorChanged(sharedOAuthFailure(recordSaved))
                        } finally {
                            onBusyChanged(false)
                        }
                    }
                    onStartJob(job)
                }
            )
        }
    }

    add {
        DsSettingsRow(
            title = "高级 OAuth 选项",
            subtitle = if (clientIdOverride.isNotBlank()) "已设置自定义 Client ID" else "自定义 Client ID / Secret / Scope",
            icon = DsRoundedIcons.Lock,
            expanded = showOAuthAdvanced,
            enabled = canApplySharedOAuthHeader(canApplyHeader, busy, oauthBusy),
            onClick = onToggleAdvanced
        )
    }

    if (oauthRecord?.refreshToken != null) {
        add {
            DsSettingsRow(
                title = "刷新 OAuth Token",
                subtitle = if (!canApplyHeader) SHARED_OAUTH_APPLY_UNAVAILABLE else null,
                icon = DsRoundedIcons.Refresh,
                enabled = canApplySharedOAuthHeader(canApplyHeader, busy, oauthBusy),
                onClick = {
                    if (!canApplySharedOAuthHeader(canApplyHeader, busy, oauthBusy)) return@DsSettingsRow
                    onBusyChanged(true)
                    onErrorChanged(null)
                    scope.launch {
                        var recordSaved = false
                        try {
                            check(manager.readOwner(owner.workspace) == owner)
                            val refreshed = SharedMcpOAuthClient.refreshAndSave(context, activeDef.id, activeDef.url)
                            recordSaved = true
                            onRecordsUpdated(SharedMcpOAuthStore.readAll(context))
                            check(manager.readOwner(owner.workspace) == owner)
                            manager.updateAuthorizationHeader(activeDef.id, refreshed.authorizationHeaderValue())
                            onRefreshCatalog()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            onErrorChanged(sharedOAuthFailure(recordSaved))
                        } finally {
                            onBusyChanged(false)
                        }
                    }
                }
            )
        }
    }

    if (oauthRecord != null) {
        add {
            DsSettingsRow(
                title = "断开 App OAuth 授权",
                subtitle = if (!canApplyHeader) "原生配置清理不能确认" else null,
                icon = DsRoundedIcons.Logout,
                destructive = true,
                enabled = !busy && !oauthBusy,
                onClick = {
                    onBusyChanged(true)
                    onErrorChanged(null)
                    scope.launch {
                        var recordRemoved = false
                        try {
                            check(manager.readOwner(owner.workspace) == owner)
                            SharedMcpOAuthClient.revokeBestEffort(context, oauthRecord)
                            SharedMcpOAuthStore.remove(context, activeDef.id)
                            recordRemoved = true
                            onRecordsUpdated(SharedMcpOAuthStore.readAll(context))
                            check(manager.readOwner(owner.workspace) == owner)
                            if (canApplyHeader) manager.updateAuthorizationHeader(activeDef.id, null)
                            else onErrorChanged(sharedOAuthFailure(localChanged = true, disconnect = true))
                            onRefreshCatalog()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            onErrorChanged(sharedOAuthFailure(recordRemoved, disconnect = true))
                        } finally {
                            onBusyChanged(false)
                        }
                    }
                }
            )
        }
    }
}
