package ai.antigem.ui.dsh

import ai.antigem.protocol.dsh.DshSettingsNamespace
import ai.antigem.protocol.dsh.DshSettingsOp
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSlidingSelector
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.settings.SettingsContentCard
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.JsonPrimitive
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsMorphingContent
import androidx.compose.foundation.layout.fillMaxWidth

private const val PROVIDER_API_SEARCH = "deepseek-search-api"
private const val PROVIDER_LOCAL_FETCH = "http"
private const val PROVIDER_API_FETCH = "deepseek-fetch-api"

// ── 1. Web Search & Fetch ───────────────────────────────────────────────────

@Composable
internal fun WebSearchSettingsCard(
    webNs: DshSettingsNamespace?,
    apiNs: DshSettingsNamespace?,
    saving: Boolean,
    anySaving: Boolean,
    onSave: (apiOps: List<DshSettingsOp>, webOps: List<DshSettingsOp>) -> Unit
) {
    val available = webNs != null
    val writable = listOfNotNull(webNs, apiNs).all { it.writable }
    val disabled = !available || !writable || anySaving

    val savedSearchProvider = webNs?.value.stringField("searchProvider").orEmpty()
    val savedFetchProvider = webNs?.value.stringField("fetchProvider").orEmpty()
    val baseSearchProvider = webNs?.base.stringField("searchProvider")
    val baseFetchProvider = webNs?.base.stringField("fetchProvider")

    val savedCount = apiNs?.value.intField("count")?.toString().orEmpty()
    val savedSearchBilling = apiNs?.value.stringField("searchBilling")?.takeIf { it in BILLING_VALUES } ?: "auto"
    val savedFetchBilling = apiNs?.value.stringField("fetchBilling")?.takeIf { it in BILLING_VALUES } ?: "auto"
    val baseSearchBilling = apiNs?.base.stringField("searchBilling")?.takeIf { it in BILLING_VALUES } ?: "auto"
    val baseFetchBilling = apiNs?.base.stringField("fetchBilling")?.takeIf { it in BILLING_VALUES } ?: "auto"

    val searchAdvancedOverrides = remember(apiNs) {
        listOf("searchBaseURL", "searchApiKeyEnv").filter { !apiNs?.value.stringField(it).isNullOrEmpty() }
    }
    val fetchAdvancedOverrides = remember(apiNs) {
        listOf("fetchBaseURL", "fetchApiKeyEnv").filter { !apiNs?.value.stringField(it).isNullOrEmpty() }
    }

    var searchProvider by remember(webNs?.revision, savedSearchProvider) { mutableStateOf(savedSearchProvider) }
    var fetchProvider by remember(webNs?.revision, savedFetchProvider) { mutableStateOf(savedFetchProvider) }
    var countText by remember(apiNs?.revision, savedCount) { mutableStateOf(savedCount) }
    var searchBilling by remember(apiNs?.revision, savedSearchBilling) { mutableStateOf(savedSearchBilling) }
    var fetchBilling by remember(apiNs?.revision, savedFetchBilling) { mutableStateOf(savedFetchBilling) }

    val countTrimmed = countText.trim()
    val parsedCount = countTrimmed.toIntOrNull()
    val countInvalid = countTrimmed.isNotEmpty() && (parsedCount == null || parsedCount !in 1..50)

    val isDirty = searchProvider != savedSearchProvider ||
        fetchProvider != savedFetchProvider ||
        countTrimmed != savedCount ||
        searchBilling != savedSearchBilling ||
        fetchBilling != savedFetchBilling

    val isInvalid = countInvalid

    SettingsContentCard {
        SectionHeader(
            icon = DsRoundedIcons.Search,
            title = "联网搜索与网页抓取",
            subtitle = "选择网页搜索与网页获取的提供方，并配置 DeepSeek 提供方的计费方式、结果数与上限。",
            badge = when {
                !available -> "未加载" to DsStatusTone.NEUTRAL
                !writable -> "只读" to DsStatusTone.WARNING
                isDirty -> "未保存" to DsStatusTone.WARNING
                else -> null
            }
        )

        if (!available) {
            Text(
                "当前引擎未加载 `web` 命名空间，暂时无法配置。",
                style = AgclioDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            return@SettingsContentCard
        }

        DsHairlineDivider()

        // Search provider
        Text("网页搜索提供方", style = MaterialTheme.typography.labelLarge)
        val searchOptions = remember(searchProvider) {
            buildList {
                add(DsSegmentOption("", "自动选择"))
                add(DsSegmentOption(PROVIDER_API_SEARCH, "Search API"))
                if (searchProvider.isNotEmpty() &&
                    searchProvider != PROVIDER_API_SEARCH
                ) {
                    add(DsSegmentOption(searchProvider, searchProvider))
                }
            }
        }
        DsSlidingSelector(
            options = searchOptions,
            selected = searchProvider,
            onSelect = { if (!disabled) searchProvider = it },
            equalWidth = true,
            style = DsSlidingSelectorStyle.HighContrast
        )
        DsMorphingContent(
            targetState = searchProvider,
            modifier = Modifier.fillMaxWidth(),
            direction = { from, to ->
                searchOptions.indexOfFirst { it.value == to }
                    .compareTo(searchOptions.indexOfFirst { it.value == from })
            },
            label = "dsh_web_search_provider_desc"
        ) { currentProvider ->
            Text(
                text = when (currentProvider) {
                    "" -> "跟随当前会话的模型：DeepSeek 模型使用 DeepSeek 服务端搜索（不按次收费）；其他模型使用 DeepSeek Search API。"
                    PROVIDER_API_SEARCH -> "使用 DeepSeek Search API 执行独立网页搜索。"
                    else -> "当前使用第三方插件提供方：$currentProvider。"
                },
                style = AgclioDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        // DeepSeek Search API sub-panel
        DsExpandableContent(expanded = searchProvider == PROVIDER_API_SEARCH && apiNs != null) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                DsTextField(
                    value = countText,
                    onValueChange = { countText = it },
                    label = "每次搜索结果数（count）",
                    placeholder = "留空使用默认（10）",
                    supportingText = if (countInvalid) "请填 1–50 的整数；留空表示使用默认值。" else "每次搜索返回的结果条数，范围 1–50，默认 10。",
                    isError = countInvalid,
                    enabled = !disabled,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                )

                BillingSelector(
                    label = "搜索计费方式（searchBilling）",
                    selected = searchBilling,
                    advancedOverrides = searchAdvancedOverrides,
                    enabled = !disabled && searchAdvancedOverrides.isEmpty(),
                    onSelect = { searchBilling = it }
                )
            }
        }

        DsHairlineDivider()

        // Fetch provider
        Text("网页获取提供方", style = MaterialTheme.typography.labelLarge)
        val fetchOptions = remember(fetchProvider) {
            buildList {
                add(DsSegmentOption("", "自动选择"))
                add(DsSegmentOption(PROVIDER_LOCAL_FETCH, "本机直连"))
                add(DsSegmentOption(PROVIDER_API_FETCH, "Fetch API"))
                if (fetchProvider.isNotEmpty() &&
                    fetchProvider != PROVIDER_LOCAL_FETCH &&
                    fetchProvider != PROVIDER_API_FETCH
                ) {
                    add(DsSegmentOption(fetchProvider, fetchProvider))
                }
            }
        }
        DsSlidingSelector(
            options = fetchOptions,
            selected = fetchProvider,
            onSelect = { if (!disabled) fetchProvider = it },
            equalWidth = true,
            style = DsSlidingSelectorStyle.HighContrast
        )
        DsMorphingContent(
            targetState = fetchProvider,
            modifier = Modifier.fillMaxWidth(),
            direction = { from, to ->
                fetchOptions.indexOfFirst { it.value == to }
                    .compareTo(fetchOptions.indexOfFirst { it.value == from })
            },
            label = "dsh_web_fetch_provider_desc"
        ) { currentProvider ->
            Text(
                text = when (currentProvider) {
                    "" -> "由引擎自动选择网页抓取提供方。"
                    PROVIDER_LOCAL_FETCH -> "由本机直接发起 HTTP 请求抓取网页内容。"
                    PROVIDER_API_FETCH -> "通过 DeepSeek Fetch API 抓取并提取网页内容。"
                    else -> "当前使用第三方插件提供方：$currentProvider。"
                },
                style = AgclioDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        DsExpandableContent(expanded = fetchProvider == PROVIDER_API_FETCH && apiNs != null) {
            BillingSelector(
                label = "获取计费方式（fetchBilling）",
                selected = fetchBilling,
                advancedOverrides = fetchAdvancedOverrides,
                enabled = !disabled && fetchAdvancedOverrides.isEmpty(),
                onSelect = { fetchBilling = it }
            )
        }

        SectionActionRow(
            saving = saving,
            canSave = !disabled && isDirty && !isInvalid,
            canDiscard = !anySaving && isDirty,
            onDiscard = {
                searchProvider = savedSearchProvider
                fetchProvider = savedFetchProvider
                countText = savedCount
                searchBilling = savedSearchBilling
                fetchBilling = savedFetchBilling
            },
            onSave = {
                val webOps = buildList {
                    if (searchProvider != savedSearchProvider) {
                        if (searchProvider.isEmpty() || searchProvider == baseSearchProvider) {
                            add(DshSettingsOp.Unset(listOf("searchProvider")))
                        } else {
                            add(DshSettingsOp.Set(listOf("searchProvider"), JsonPrimitive(searchProvider)))
                        }
                    }
                    if (fetchProvider != savedFetchProvider) {
                        if (fetchProvider.isEmpty() || fetchProvider == baseFetchProvider) {
                            add(DshSettingsOp.Unset(listOf("fetchProvider")))
                        } else {
                            add(DshSettingsOp.Set(listOf("fetchProvider"), JsonPrimitive(fetchProvider)))
                        }
                    }
                }
                val apiOps = buildList {
                    if (apiNs != null) {
                        if (countTrimmed != savedCount) {
                            if (countTrimmed.isEmpty()) add(DshSettingsOp.Unset(listOf("count")))
                            else parsedCount?.let { add(DshSettingsOp.Set(listOf("count"), JsonPrimitive(it))) }
                        }
                        if (searchBilling != savedSearchBilling) {
                            if (searchBilling == baseSearchBilling) add(DshSettingsOp.Unset(listOf("searchBilling")))
                            else add(DshSettingsOp.Set(listOf("searchBilling"), JsonPrimitive(searchBilling)))
                        }
                        if (fetchBilling != savedFetchBilling) {
                            if (fetchBilling == baseFetchBilling) add(DshSettingsOp.Unset(listOf("fetchBilling")))
                            else add(DshSettingsOp.Set(listOf("fetchBilling"), JsonPrimitive(fetchBilling)))
                        }
                    }
                }
                onSave(apiOps, webOps)
            }
        )
    }
}

private val BILLING_VALUES = setOf("auto", "account", "api-key")

@Composable
private fun BillingSelector(
    label: String,
    selected: String,
    advancedOverrides: List<String>,
    enabled: Boolean,
    onSelect: (String) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(label, style = MaterialTheme.typography.labelLarge)
            if (advancedOverrides.isNotEmpty()) {
                DsStatusPill(
                    label = "已被 ${advancedOverrides.joinToString("、")} 覆盖",
                    tone = DsStatusTone.NEUTRAL
                )
            }
        }
        DsSlidingSelector(
            options = listOf(
                DsSegmentOption("auto", "自动"),
                DsSegmentOption("account", "DeepSeek 账号"),
                DsSegmentOption("api-key", "API Key")
            ),
            selected = selected,
            onSelect = { if (enabled) onSelect(it) },
            equalWidth = true,
            style = DsSlidingSelectorStyle.HighContrast
        )
        Text(
            text = when (selected) {
                "account" -> "使用已登录的 DeepSeek 账号计费（需先登录）。"
                "api-key" -> "使用配置的 DeepSeek API Key 计费。"
                else -> "跟随当前会话的 DeepSeek 账号或 API Key；使用其他模型时优先 API Key，其次已登录账号。"
            },
            style = AgclioDesign.typography.rowSubtitle,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
