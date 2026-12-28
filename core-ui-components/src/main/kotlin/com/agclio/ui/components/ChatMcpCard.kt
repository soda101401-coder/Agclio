package com.agclio.ui.components

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.local.SharedMcpCatalogStore
import com.agclio.data.local.SharedMcpOAuthClient
import com.agclio.data.local.SharedMcpOAuthRecord
import com.agclio.data.local.SharedMcpOAuthStatus
import com.agclio.data.local.SharedMcpOAuthStore
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsButtonSize
import com.agclio.ui.designsystem.DsGroupedCard
import com.agclio.ui.designsystem.DsLoadingRow
import com.agclio.ui.designsystem.DsStatusPill
import com.agclio.ui.designsystem.DsStatusTone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.Locale
import java.util.UUID

internal data class ChatMcpCardSpec(
    val name: String,
    val url: String,
    val description: String,
    val oauth: Boolean,
    val iconUrl: String?,
)

private data class CatalogMcpMatch(
    val id: String,
    val raw: JSONObject,
    val assigned: Boolean,
)

internal fun parseChatMcpCard(rawJson: String): ChatMcpCardSpec? {
    val obj = runCatching { JSONObject(rawJson.trim()) }.getOrNull() ?: return null
    val name = obj.optString("name").trim()
    val url = obj.optString("url").trim()
    if (name.isEmpty() || url.isEmpty()) return null
    val uri = runCatching { URI(url) }.getOrNull() ?: return null
    if (!uri.scheme.equals("https", ignoreCase = true) || uri.host.isNullOrBlank() || uri.userInfo != null) {
        return null
    }
    val desc = obj.optString("description").trim()
    val oauth = if (obj.has("oauth")) obj.optBoolean("oauth", true) else true
    val iconUrl = obj.optString("iconUrl").ifBlank { obj.optString("icon") }.trim().takeIf {
        it.startsWith("https://") || it.startsWith("http://")
    }
    return ChatMcpCardSpec(name = name, url = url, description = desc, oauth = oauth, iconUrl = iconUrl)
}

private fun sanitizeMcpKeyName(displayName: String, url: String): String {
    val cleaned = displayName.trim()
        .replace(Regex("[^A-Za-z0-9_-]+"), "_")
        .trim('_')
    if (cleaned.isNotEmpty() && cleaned.first().isLetterOrDigit()) return cleaned.take(64)
    val hostPrefix = runCatching { URI(url).host?.substringBefore('.') }.getOrNull().orEmpty()
        .replace(Regex("[^A-Za-z0-9_-]+"), "_")
        .trim('_')
    return hostPrefix.takeIf { it.isNotEmpty() && it.first().isLetterOrDigit() }?.take(64) ?: "mcp_server"
}

private fun findMatchingCatalogEntry(catalogJson: String, url: String): CatalogMcpMatch? {
    val normalized = url.trim().trimEnd('/')
    val arr = runCatching { JSONArray(catalogJson) }.getOrNull() ?: return null
    for (i in 0 until arr.length()) {
        val item = arr.optJSONObject(i) ?: continue
        val itemUrl = item.optString("url").trim().trimEnd('/')
        if (itemUrl.isNotEmpty() && itemUrl.equals(normalized, ignoreCase = true)) {
            val id = item.optString("id").trim()
            if (id.isNotEmpty()) {
                val assignments = item.optJSONArray("assignments")
                return CatalogMcpMatch(id = id, raw = item, assigned = (assignments?.length() ?: 0) > 0)
            }
        }
    }
    return null
}

private suspend fun registerOrUpdateRemoteMcp(
    context: Context,
    spec: ChatMcpCardSpec,
    existingId: String?,
    authorizationValue: String?,
): String = withContext(Dispatchers.IO) {
    val snap = SharedMcpCatalogStore.read(context)
    val match = existingId?.let { id ->
        val arr = runCatching { JSONArray(snap.content) }.getOrNull()
        (0 until (arr?.length() ?: 0)).firstNotNullOfOrNull { idx ->
            arr?.optJSONObject(idx)?.takeIf { it.optString("id") == id }?.let {
                CatalogMcpMatch(id, it, (it.optJSONArray("assignments")?.length() ?: 0) > 0)
            }
        }
    } ?: findMatchingCatalogEntry(snap.content, spec.url)

    if (match != null) {
        if (authorizationValue != null) {
            val updated = JSONObject(match.raw.toString())
            val oldHeaders = linkedMapOf<String, String>()
            updated.optJSONObject("headers")?.let { h ->
                h.keys().forEach { k -> oldHeaders[k] = h.optString(k) }
            }
            val nextHeaders = SharedMcpOAuthStore.withAuthorizationHeader(oldHeaders, authorizationValue)
            val headersJson = JSONObject()
            nextHeaders.forEach { (k, v) -> headersJson.put(k, v) }
            updated.put("headers", headersJson)
            if (!match.assigned) {
                SharedMcpCatalogStore.change(context, snap, "replaceUnassigned", match.id, updated)
            } else {
                val scope = RuntimeEnvironments.current(context).id
                SharedMcpCatalogStore.native(context, snap, "replace", match.id, "agy", scope, replacement = updated)
            }
        }
        return@withContext match.id
    }

    val newId = UUID.randomUUID().toString().replace("-", "")
    val headersJson = JSONObject()
    if (!authorizationValue.isNullOrBlank()) headersJson.put("Authorization", authorizationValue)
    val payload = JSONObject()
        .put("name", sanitizeMcpKeyName(spec.name, spec.url))
        .put("url", spec.url.trim())
        .put("headers", headersJson)
        .put("command", JSONArray())
        .put("env", JSONObject())
        .put("id", newId)
        .put("assignments", JSONArray())
        .put("targetScopes", JSONArray())
    SharedMcpCatalogStore.change(context, snap, "register", newId, payload)
    newId
}

/**
 * In-chat remote MCP install / OAuth sign-in card following Agclio's borderless 26dp DsGroupedCard
 * geometry, concentric brand logo badge, single primary action, and concise non-geek copy.
 */
@Composable
fun ChatMcpCard(
    json: String,
    complete: Boolean,
    modifier: Modifier = Modifier,
) {
    if (!complete) {
        DsGroupedCard(
            modifier = modifier.fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
        ) {
            DsLoadingRow(label = if (Locale.getDefault().language == "zh") "正在加载服务…" else "Loading…")
        }
        return
    }
    val spec = remember(json) { parseChatMcpCard(json) }
    if (spec == null) {
        CodeBlock(code = json, language = "json", modifier = modifier)
        return
    }

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val zh = Locale.getDefault().language == "zh"

    var installedId by remember(spec.url) { mutableStateOf<String?>(null) }
    var oauthRecord by remember(spec.url) { mutableStateOf<SharedMcpOAuthRecord?>(null) }
    var busy by remember(spec.url) { mutableStateOf(false) }
    var authorizing by remember(spec.url) { mutableStateOf(false) }
    var errorText by remember(spec.url) { mutableStateOf<String?>(null) }
    var activeJob by remember(spec.url) { mutableStateOf<Job?>(null) }

    suspend fun syncStatus() {
        val match = runCatching {
            val snap = SharedMcpCatalogStore.read(context)
            findMatchingCatalogEntry(snap.content, spec.url)
        }.getOrNull()
        val records = runCatching { SharedMcpOAuthStore.readAll(context) }.getOrDefault(emptyMap())
        val matchedRecord = match?.id?.let { records[it] }
            ?: records.values.firstOrNull { it.serverUrl.trimEnd('/').equals(spec.url.trimEnd('/'), ignoreCase = true) }
        installedId = match?.id
        oauthRecord = matchedRecord
    }

    LaunchedEffect(spec.url) { syncStatus() }
    DisposableEffect(spec.url) {
        onDispose {
            activeJob?.cancel()
            activeJob = null
        }
    }

    val nowSec = System.currentTimeMillis() / 1000L
    val oauthStatus = oauthRecord?.statusAt(nowSec) ?: SharedMcpOAuthStatus.NONE
    val connected = if (spec.oauth) {
        installedId != null && (oauthStatus == SharedMcpOAuthStatus.AUTHORIZED || oauthStatus == SharedMcpOAuthStatus.EXPIRING_SOON)
    } else {
        installedId != null
    }
    val expired = spec.oauth && installedId != null && oauthStatus == SharedMcpOAuthStatus.EXPIRED
    val hostLabel = remember(spec.url) {
        runCatching { URI(spec.url).host?.removePrefix("mcp.")?.removePrefix("www.") }.getOrNull().orEmpty()
    }
    val logoUrls = remember(spec.name, spec.url, spec.iconUrl) {
        BrandLogoResolver.resolveUrls(
            name = spec.name,
            explicitLogoUrl = spec.iconUrl,
            extraUrl = spec.url,
        )
    }

    fun startOAuthConnect() {
        if (busy) return
        busy = true
        authorizing = true
        errorText = null
        activeJob = scope.launch {
            var sessionId: String? = null
            try {
                val session = SharedMcpOAuthClient.startAuthorization(context = context, serverUrl = spec.url)
                sessionId = session.sessionId
                SharedMcpOAuthClient.openAuthorizationInBrowser(context, session.authorizationUrl)
                val targetId = installedId ?: UUID.randomUUID().toString().replace("-", "")
                val record = SharedMcpOAuthClient.awaitAndSave(context, targetId, spec.url, session)
                sessionId = null
                val finalId = registerOrUpdateRemoteMcp(context, spec, installedId, record.authorizationHeaderValue())
                if (finalId != record.mcpId) {
                    SharedMcpOAuthStore.save(context, record.copy(mcpId = finalId))
                    SharedMcpOAuthStore.remove(context, record.mcpId)
                }
                syncStatus()
            } catch (cancelled: CancellationException) {
                sessionId?.let { id ->
                    withContext(NonCancellable) { SharedMcpOAuthClient.cancelAuthorization(context, id) }
                }
                throw cancelled
            } catch (e: Exception) {
                sessionId?.let { id ->
                    withContext(NonCancellable) { SharedMcpOAuthClient.cancelAuthorization(context, id) }
                }
                errorText = e.message?.takeIf { it.isNotBlank() }?.take(80)
                    ?: if (zh) "登录未完成" else "Sign-in failed"
            } finally {
                busy = false
                authorizing = false
            }
        }
    }

    fun startInstallOnly() {
        if (busy) return
        busy = true
        errorText = null
        activeJob = scope.launch {
            try {
                registerOrUpdateRemoteMcp(context, spec, installedId, authorizationValue = null)
                syncStatus()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                errorText = e.message?.takeIf { it.isNotBlank() }?.take(80)
                    ?: if (zh) "安装失败" else "Install failed"
            } finally {
                busy = false
            }
        }
    }

    val subtitleText = when {
        authorizing -> if (zh) "等待浏览器授权…" else "Waiting for browser…"
        !errorText.isNullOrBlank() -> errorText!!
        expired -> if (zh) "授权已过期" else "Sign-in expired"
        spec.description.isNotBlank() -> spec.description
        else -> hostLabel
    }

    DsGroupedCard(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        ) {
            BrandLogoBadge(
                displayName = spec.name,
                logoUrls = logoUrls,
                fallbackSeed = spec.url,
                size = 40.dp,
                cornerRadius = AgclioDesign.radii.concentric(AgclioDesign.radii.cardGroup, 14.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = spec.name,
                    style = AgclioDesign.typography.rowTitle,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (subtitleText.isNotBlank()) {
                    Text(
                        text = subtitleText,
                        style = AgclioDesign.typography.rowSubtitle,
                        color = if (!errorText.isNullOrBlank()) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            when {
                authorizing -> DsButton(
                    text = if (zh) "取消" else "Cancel",
                    kind = DsButtonKind.SECONDARY,
                    size = DsButtonSize.COMPACT,
                    onClick = { activeJob?.cancel(); activeJob = null },
                )
                connected -> DsStatusPill(
                    label = if (zh) (if (spec.oauth) "已连接" else "已安装") else (if (spec.oauth) "Connected" else "Installed"),
                    tone = DsStatusTone.SUCCESS,
                    lifecycleDot = true,
                )
                spec.oauth -> DsButton(
                    text = if (expired) (if (zh) "重新登录" else "Sign in") else (if (zh) "登录" else "Sign in"),
                    kind = DsButtonKind.PRIMARY,
                    size = DsButtonSize.COMPACT,
                    enabled = !busy,
                    onClick = { startOAuthConnect() },
                )
                else -> DsButton(
                    text = if (zh) "安装" else "Install",
                    kind = DsButtonKind.PRIMARY,
                    size = DsButtonSize.COMPACT,
                    enabled = !busy,
                    onClick = { startInstallOnly() },
                )
            }
        }
    }
}
