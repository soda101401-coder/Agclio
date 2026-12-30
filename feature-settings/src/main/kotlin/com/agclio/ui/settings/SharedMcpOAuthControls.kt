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
import com.agclio.data.local.SharedMcpOAuthClient
import com.agclio.data.local.SharedMcpOAuthRecord
import com.agclio.data.local.SharedMcpOAuthStatus
import com.agclio.data.local.SharedMcpOAuthStore
import com.agclio.data.remote.AndroidAutomationMcpPreset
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
        !isAppManagedBuiltin &&
        !AndroidAutomationMcpPreset.isAppPreset(url, headers)

internal fun sharedMcpOAuthStatusLabel(record: SharedMcpOAuthRecord?): String {
    val status = record?.statusAt(System.currentTimeMillis() / 1000L) ?: SharedMcpOAuthStatus.NONE
    return when (status) {
        SharedMcpOAuthStatus.AUTHORIZED -> "已授权"
        SharedMcpOAuthStatus.EXPIRING_SOON -> "即将过期"
        SharedMcpOAuthStatus.EXPIRED -> "已过期"
        SharedMcpOAuthStatus.NONE -> "未授权"
    }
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
                enabled = !busy,
                onClick = {
                    onBusyChanged(true)
                    onErrorChanged(null)
                    val job = scope.launch {
                        var activeSessionId: String? = null
                        try {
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
                            manager.updateAuthorizationHeader(activeDef.id, record.authorizationHeaderValue())
                            onRecordsUpdated(runCatching { SharedMcpOAuthStore.readAll(context) }.getOrDefault(emptyMap()))
                            onRefreshCatalog()
                        } catch (cancelled: CancellationException) {
                            activeSessionId?.let { id ->
                                withContext(NonCancellable) { SharedMcpOAuthClient.cancelAuthorization(context, id) }
                            }
                            throw cancelled
                        } catch (e: Exception) {
                            activeSessionId?.let { id ->
                                withContext(NonCancellable) { SharedMcpOAuthClient.cancelAuthorization(context, id) }
                            }
                            onErrorChanged(e.message?.takeIf { it.isNotBlank() } ?: "OAuth 授权失败")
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
            enabled = !busy && !oauthBusy,
            onClick = onToggleAdvanced
        )
    }

    if (oauthRecord?.refreshToken != null) {
        add {
            DsSettingsRow(
                title = "刷新 OAuth Token",
                icon = DsRoundedIcons.Refresh,
                enabled = !busy && !oauthBusy,
                onClick = {
                    onBusyChanged(true)
                    onErrorChanged(null)
                    scope.launch {
                        try {
                            val refreshed = SharedMcpOAuthClient.refreshAndSave(context, activeDef.id, activeDef.url)
                            manager.updateAuthorizationHeader(activeDef.id, refreshed.authorizationHeaderValue())
                            onRecordsUpdated(runCatching { SharedMcpOAuthStore.readAll(context) }.getOrDefault(emptyMap()))
                            onRefreshCatalog()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (e: Exception) {
                            onErrorChanged(e.message?.takeIf { it.isNotBlank() } ?: "刷新 Token 失败")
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
                title = "断开 OAuth 授权",
                icon = DsRoundedIcons.Logout,
                destructive = true,
                enabled = !busy && !oauthBusy,
                onClick = {
                    onBusyChanged(true)
                    onErrorChanged(null)
                    scope.launch {
                        try {
                            SharedMcpOAuthClient.revokeBestEffort(context, oauthRecord)
                            SharedMcpOAuthStore.remove(context, activeDef.id)
                            manager.updateAuthorizationHeader(activeDef.id, null)
                            onRecordsUpdated(runCatching { SharedMcpOAuthStore.readAll(context) }.getOrDefault(emptyMap()))
                            onRefreshCatalog()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (e: Exception) {
                            onErrorChanged(e.message?.takeIf { it.isNotBlank() } ?: "清除 OAuth 授权失败")
                        } finally {
                            onBusyChanged(false)
                        }
                    }
                }
            )
        }
    }
}
