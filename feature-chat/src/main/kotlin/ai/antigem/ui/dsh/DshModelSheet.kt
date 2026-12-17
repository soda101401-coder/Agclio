package ai.antigem.ui.dsh

import ai.antigem.core.resources.R
import ai.antigem.data.agent.dsh.DshAccountManager
import ai.antigem.data.agent.dsh.DshChatBackend
import ai.antigem.ui.components.BrandLogoSizes
import ai.antigem.ui.components.BrandLogoTone
import ai.antigem.ui.components.ModelBrandLogo
import ai.antigem.ui.models.ModelChoiceAction
import ai.antigem.ui.models.ModelChoiceGroupLabel
import ai.antigem.ui.models.ModelChoiceMessage
import ai.antigem.ui.models.ModelChoiceRow
import ai.antigem.ui.models.ModelChoiceSheet
import ai.antigem.ui.models.modelMatches
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource

@Composable
fun DshModelSheet(
    backend: DshChatBackend,
    onOpenSettings: () -> Unit,
    onDismiss: () -> Unit
) {
    val models by backend.availableModels.collectAsState()
    val selected by backend.selectedModelId.collectAsState()
    val refreshing by backend.isRefreshingModels.collectAsState()
    val connected by backend.connected.collectAsState()
    val accountState by backend.accountState.collectAsState()
    val error by backend.conversationError.collectAsState()

    val groups = remember(models) {
        models.groupBy { model ->
            model.description.takeIf { it.isNotBlank() }
                ?: model.id.substringBefore(':', missingDelimiterValue = "DeepSeek")
        }
    }

    LaunchedEffect(backend) {
        if (backend.availableModels.value.isEmpty() || !backend.connected.value) {
            backend.refreshModels()
        }
    }

    ModelChoiceSheet(
        onDismiss = onDismiss,
        refreshing = refreshing,
        onRefresh = { backend.refreshModels() },
        modelCount = models.size
    ) { query, noMatches, choose ->
        if (!error.isNullOrBlank()) {
            item("error") { ModelChoiceMessage(error.orEmpty(), error = true) }
        }
        var first = true
        groups.forEach { (provider, modelsInGroup) ->
            val shown = modelsInGroup.filter {
                modelMatches(query, provider, it.displayName, it.id, it.description)
            }
            if (shown.isNotEmpty()) {
                val firstGroup = first
                first = false
                item("provider:$provider") { ModelChoiceGroupLabel(provider, shown.size, firstGroup) }
                itemsIndexed(
                    shown,
                    key = { _, model -> "model:${model.id}" },
                    contentType = { _, _ -> "model" }
                ) { index, model ->
                    val title = model.displayName.ifBlank { model.id.substringAfter(':') }
                    val rawId = model.id.substringAfter(':').takeIf {
                        it.isNotBlank() && !it.equals(title, ignoreCase = true)
                    }
                    val meta = buildList {
                        model.nativeMaxTokens?.takeIf { it > 0 }?.let { tokens ->
                            add(if (tokens >= 1000) "${tokens / 1000}K 上下文" else "$tokens 上下文")
                        }
                        if (model.supportsThinking) add("支持推理")
                        if (model.supportsImages == true) add("图像")
                        if (model.isDefault) add("默认")
                        if (rawId != null) add(rawId)
                    }.joinToString(" · ")
                    ModelChoiceRow(
                        title = title,
                        description = meta,
                        index = index,
                        count = shown.size,
                        selected = model.id == selected,
                        onSelect = {
                            choose {
                                if (model.id != selected) {
                                    backend.selectModel(model.id)
                                }
                            }
                        },
                        leading = {
                            ModelBrandLogo(
                                modelId = model.id,
                                displayName = model.displayName,
                                size = BrandLogoSizes.Menu,
                                tone = BrandLogoTone.BrandColor
                            )
                        }
                    )
                }
            }
        }
        if (first && error.isNullOrBlank()) {
            item("empty") {
                val emptyMessage = when {
                    query.isNotEmpty() -> noMatches
                    !connected -> "DSH 引擎尚未连接，请先启动本地引擎或检查连接"
                    accountState.phase == DshAccountManager.Phase.SIGNED_OUT ->
                        "尚未登录 DeepSeek 官方账号，登录后即可加载可用模型"
                    else -> stringResource(R.string.main_ui_no_models_loaded)
                }
                ModelChoiceMessage(emptyMessage)
            }
        }
        item("dsh_settings") {
            val signedOut = accountState.phase == DshAccountManager.Phase.SIGNED_OUT
            ModelChoiceAction(
                title = if (signedOut) "前往登录 DeepSeek 官方账号" else "管理账号与引擎",
                subtitle = if (signedOut) null else "DeepSeek 账号 · API Key · 运行参数",
            ) {
                onDismiss()
                onOpenSettings()
            }
        }
    }
}
