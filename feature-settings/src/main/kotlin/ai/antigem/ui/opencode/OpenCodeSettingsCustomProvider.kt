package ai.antigem.ui.opencode

import ai.antigem.core.resources.R
import ai.antigem.data.agent.opencode.OpenCodeChatBackend
import ai.antigem.data.agent.opencode.OpenCodeCustomModel
import ai.antigem.data.agent.opencode.OpenCodeCustomProvider
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.BrandLogo
import ai.antigem.ui.components.BrandLogoTone
import ai.antigem.ui.components.BrandMarks
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsCheckbox
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsPasswordField
import ai.antigem.ui.designsystem.DsPresetChip
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSearchField
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.settings.SettingsContentCard
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

/** Which of a provider's models the list shows. */
private enum class ModelFilter(val label: String) { ALL("全部"), ADDED("已添加"), IMAGES("图片"), REASONING("推理") }

/**
 * Adding or editing a custom provider. Nearly full screen: an endpoint can list hundreds of models (OpenRouter has over
 * 400), so they sit in a lazy list with search, filters and select all / none, and each added model has its chips.
 */
@Composable
internal fun CustomProviderDialog(backend: OpenCodeChatBackend, initial: OpenCodeCustomProvider, onDismiss: () -> Unit, onSaved: () -> Unit) {
    val scope = rememberCoroutineScope()
    val isNew = initial.id.isBlank()
    var name by remember { mutableStateOf(initial.name) }
    var kind by remember { mutableStateOf(initial.kind.ifBlank { "openai" }) }
    var baseUrl by remember { mutableStateOf(initial.base_url) }
    var apiKey by remember { mutableStateOf("") }
    // the models that will be saved, by id
    val models = remember { mutableStateMapOf<String, OpenCodeCustomModel>().apply { initial.models.forEach { put(it.id, it) } } }
    var fetched by remember { mutableStateOf<List<OpenCodeCustomModel>>(emptyList()) }
    var newModel by remember { mutableStateOf("") }
    var query by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf(ModelFilter.ALL) }
    var fetching by remember { mutableStateOf(false) }
    var hasFetched by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    // every model the list can show: the endpoint's, then the saved or hand-added ones it does not list
    val rows by remember {
        derivedStateOf {
            val fetchedIds = fetched.mapTo(HashSet()) { it.id }
            fetched + models.values.filter { it.id !in fetchedIds }.sortedBy { it.id.lowercase() }
        }
    }
    val shown by remember {
        derivedStateOf {
            val q = query.trim()
            rows.filter { m ->
                val cur = models[m.id] ?: m
                (q.isEmpty() || m.id.contains(q, true) || m.name?.contains(q, true) == true) && when (filter) {
                    ModelFilter.ALL -> true
                    ModelFilter.ADDED -> models.containsKey(m.id)
                    ModelFilter.IMAGES -> cur.images
                    ModelFilter.REASONING -> cur.reasoning
                }
            }
        }
    }

    fun fetch() {
        fetching = true
        error = null
        scope.launch {
            backend.client.fetchModels(kind, baseUrl.trim(), apiKey.trim(), initial.id)
                .onSuccess { list ->
                    fetched = list.distinctBy { it.id }
                    when {
                        list.isEmpty() -> error = "该端点没有列出任何模型。"
                        // nothing chosen yet (a new provider): every model the endpoint lists is on; untick the unwanted ones
                        isNew && models.isEmpty() && !hasFetched -> fetched.forEach { models[it.id] = it }
                        // Saved and manually edited capabilities remain authoritative on refresh.
                        else -> fetched.forEach { f ->
                            models[f.id]?.let { o ->
                                models[f.id] = o.copy(
                                    context_length = o.context_length?.takeIf { it > 0 } ?: f.context_length,
                                    max_output_tokens = o.max_output_tokens?.takeIf { it > 0 } ?: f.max_output_tokens,
                                    detected = f.detected ?: o.detected
                                )
                            }
                        }
                    }
                    if (list.isNotEmpty()) hasFetched = true
                }
                .onFailure { error = it.message }
            fetching = false
        }
    }

    fun save() {
        saving = true
        error = null
        scope.launch {
            backend.client.saveCustomProvider(
                initial.copy(
                    name = name.trim(), kind = kind, base_url = baseUrl.trim(), api_key = apiKey.trim().ifBlank { null },
                    models = models.values.sortedBy { it.id.lowercase() }
                )
            ).onSuccess { openCodeSettingsToast("已保存 ${it.name}"); onSaved() }
                .onFailure { error = it.message }
            saving = false
        }
    }

    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    ai.antigem.ui.settings.SettingsSubPage(
        title = if (isNew) "添加自定义服务商" else "编辑 ${initial.name}",
        onBack = { if (!saving) onDismiss() },
        onSave = { save() },
        canSave = !saving && name.isNotBlank() && baseUrl.isNotBlank() && models.isNotEmpty(),
        scrollContent = false
    ) {
                error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }

                LazyColumn(
                    Modifier.weight(1f).fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
                    contentPadding = PaddingValues(bottom = AgclioDesign.spacing.lg)
                ) {
                    item(key = "fields") {
                        val detectedMark = remember(name, baseUrl) { BrandMarks.forProvider(name, baseUrl) }
                        SettingsContentCard {
                            if (detectedMark != null) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    BrandLogo(spec = detectedMark, size = 20.dp, tone = BrandLogoTone.BrandColor)
                                    Text(
                                        text = name.ifBlank { "自定义服务商" },
                                        style = AgclioDesign.typography.rowTitle,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                            DsTextField(
                                value = name,
                                onValueChange = { name = it },
                                label = "服务商名称",
                                modifier = Modifier.fillMaxWidth(),
                                placeholder = "例如 Ollama / DeepSeek / 自建网关",
                                colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor())
                            )
                            ai.antigem.ui.designsystem.DsSlidingSelector(
                                options = remember {
                                    listOf(
                                        ai.antigem.ui.designsystem.DsSegmentOption("openai", "OpenAI 兼容"),
                                        ai.antigem.ui.designsystem.DsSegmentOption("anthropic", "Anthropic")
                                    )
                                },
                                selected = kind,
                                onSelect = { kind = it },
                                equalWidth = true,
                                contentPadding = PaddingValues(3.dp),
                                itemSpacing = 4.dp,
                                itemContentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                                minItemHeight = 36.dp,
                                textStyle = MaterialTheme.typography.labelSmall.copy(
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            )
                            DsTextField(
                                value = baseUrl,
                                onValueChange = { baseUrl = it },
                                label = stringResource(R.string.claude_providers_page_base_url),
                                placeholder = if (kind == "anthropic") "https://api.example.com/v1" else "http://localhost:11434/v1",
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                                modifier = Modifier.fillMaxWidth()
                            )
                            DsPasswordField(
                                value = apiKey,
                                onValueChange = { apiKey = it },
                                label = if (!isNew && initial.has_api_key) "API 密钥（留空保留${initial.api_key_hint ?: "已保存的密钥"}）" else "API 密钥（本地服务可留空）",
                                showDescription = "显示",
                                hideDescription = "隐藏",
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                    item(key = "models-header") {
                        SettingsContentCard {
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = if (models.isEmpty()) "模型" else "模型 · 已选 ${models.size}",
                                    style = AgclioDesign.typography.rowTitle,
                                    modifier = Modifier.weight(1f)
                                )
                                DsButton(
                                    text = if (fetching) "获取中…" else "拉取模型",
                                    onClick = { fetch() },
                                    kind = DsButtonKind.SECONDARY,
                                    enabled = baseUrl.isNotBlank() && !fetching,
                                    loading = fetching,
                                    leadingIcon = DsRoundedIcons.Refresh,
                                    minHeight = 34.dp
                                )
                            }
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                DsTextField(
                                    value = newModel,
                                    onValueChange = { newModel = it },
                                    placeholder = "手动输入模型 ID，例如 deepseek-chat",
                                    modifier = Modifier.weight(1f)
                                )
                                DsButton(
                                    text = "添加",
                                    kind = DsButtonKind.PRIMARY,
                                    enabled = newModel.trim().isNotBlank(),
                                    minHeight = 40.dp,
                                    onClick = {
                                        val id = newModel.trim()
                                        if (id.isNotBlank() && !models.containsKey(id)) models[id] = OpenCodeCustomModel(id)
                                        newModel = ""
                                    }
                                )
                            }
                            if (rows.isNotEmpty()) {
                                if (rows.size > 8) {
                                    DsSearchField(
                                        value = query,
                                        onValueChange = { query = it },
                                        placeholder = "搜索 ${rows.size} 个模型",
                                        clearDescription = "清除",
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                                Row(
                                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    ModelFilter.entries.forEach { f ->
                                        val n = when (f) {
                                            ModelFilter.ALL -> rows.size
                                            ModelFilter.ADDED -> models.size
                                            ModelFilter.IMAGES -> rows.count { (models[it.id] ?: it).images }
                                            ModelFilter.REASONING -> rows.count { (models[it.id] ?: it).reasoning }
                                        }
                                        DsPresetChip(selected = filter == f, onClick = { filter = f }, label = "${f.label} · $n")
                                    }
                                }
                                val allShownAdded = shown.isNotEmpty() && shown.all { models.containsKey(it.id) }
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        if (shown.size != rows.size) "筛选结果 ${shown.size} / ${rows.size}" else "共 ${rows.size} 个模型",
                                        style = AgclioDesign.typography.rowSubtitle, color = dim, modifier = Modifier.weight(1f)
                                    )
                                    DsButton(
                                        text = if (allShownAdded) "取消全选" else "全选当前",
                                        kind = DsButtonKind.TEXT,
                                        enabled = shown.isNotEmpty(),
                                        onClick = {
                                            if (allShownAdded) shown.forEach { models.remove(it.id) }
                                            else shown.forEach { if (!models.containsKey(it.id)) models[it.id] = it }
                                        }
                                    )
                                }
                            }
                        }
                    }
                    items(shown, key = { it.id }) { m ->
                        ProviderModelRow(
                            model = m,
                            added = models[m.id],
                            onToggle = { if (models.containsKey(m.id)) models.remove(m.id) else models[m.id] = m },
                            onChange = { models[it.id] = it }
                        )
                    }
                    if (rows.isNotEmpty() && shown.isEmpty()) item(key = "none") {
                        Text("没有匹配的模型", style = AgclioDesign.typography.rowSubtitle, color = dim, modifier = Modifier.padding(vertical = 12.dp))
                    }
                }
    }
}

/** One model of a custom provider: ticked = added; an added one shows its capability chips. */
@Composable
private fun ProviderModelRow(model: OpenCodeCustomModel, added: OpenCodeCustomModel?, onToggle: () -> Unit, onChange: (OpenCodeCustomModel) -> Unit) {
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    val cur = added ?: model
    val modelMark = remember(model.id, model.name) { BrandMarks.forModel(model.id, model.name.orEmpty()) }
    SettingsContentCard {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                .clickable(onClick = onToggle),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            DsCheckbox(checked = added != null, onCheckedChange = { onToggle() })
            if (modelMark != null) {
                BrandLogo(spec = modelMark, size = 20.dp, tone = BrandLogoTone.BrandColor)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                val title = model.name?.takeIf { it.isNotBlank() && it != model.id }
                Text(title ?: model.id, style = AgclioDesign.typography.rowTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val facts = listOfNotNull(
                    model.id.takeIf { title != null },
                    cur.context_length?.takeIf { it > 0 }?.let { "${it / 1000}K" },
                    if (added == null) "图片".takeIf { cur.images } else null,
                    if (added == null) "推理".takeIf { cur.reasoning } else null,
                    if (added == null) "无工具".takeIf { cur.no_tools } else null
                )
                if (facts.isNotEmpty()) {
                    Text(facts.joinToString(" · "), style = AgclioDesign.typography.rowSubtitle, color = dim, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        if (added != null) {
            ModelCapabilityChips(added, onChange, Modifier.padding(start = 34.dp))
        }
    }
}

/** What a custom model can do, as chips the user turns on and off; [onChange] gets the changed model. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ModelCapabilityChips(model: OpenCodeCustomModel, onChange: (OpenCodeCustomModel) -> Unit, modifier: Modifier = Modifier) {
    FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        CapabilityChip("图片", DsRoundedIcons.Image, model.images) { onChange(model.copy(images = it)) }
        CapabilityChip("推理", DsRoundedIcons.Reasoning, model.reasoning) { onChange(model.copy(reasoning = it)) }
        CapabilityChip("工具", DsRoundedIcons.Wrench, !model.no_tools) { onChange(model.copy(no_tools = !it)) }
    }
}

@Composable
private fun CapabilityChip(label: String, icon: ImageVector, on: Boolean, onToggle: (Boolean) -> Unit) {
    DsPresetChip(
        label = label,
        selected = on,
        onClick = { onToggle(!on) },
        leadingIcon = icon
    )
}
