package ai.antigem.ui.dsh

import ai.antigem.core.resources.R
import ai.antigem.protocol.dsh.DshSettingsNamespace
import ai.antigem.protocol.dsh.DshSettingsOp
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsFormFieldRow
import ai.antigem.ui.designsystem.DsFormGroup
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsOptionRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSheetHeader
import ai.antigem.ui.designsystem.DsSheetScrollColumn
import ai.antigem.ui.designsystem.DsSpacedColumn
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.dsSheetHeightCap
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.JsonPrimitive

private const val PROVIDER_API_SEARCH = "deepseek-search-api"
private const val PROVIDER_LOCAL_FETCH = "http"
private const val PROVIDER_API_FETCH = "deepseek-fetch-api"

// ── 1. Web Search & Fetch (Modal Bottom Sheet) ──────────────────────────────

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WebSearchSettingsSheet(
    webNs: DshSettingsNamespace?,
    apiNs: DshSettingsNamespace?,
    saving: Boolean,
    anySaving: Boolean,
    saveError: String?,
    onDismissSaveError: () -> Unit,
    onDismiss: () -> Unit,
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

    val statusBadge: Pair<String, DsStatusTone>? = when {
        !available -> stringResource(R.string.agclio_dsh_engine_not_loaded) to DsStatusTone.NEUTRAL
        !writable -> stringResource(R.string.agclio_dsh_engine_read_only) to DsStatusTone.WARNING
        else -> null
    }

    DsBottomSheet(
        onDismiss = { if (!saving) onDismiss() },
        skipPartiallyExpanded = true,
        dismissible = !saving
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .dsSheetHeightCap(0.88f)
                .padding(horizontal = AgclioDesign.spacing.screenHorizontal)
                .padding(bottom = AgclioDesign.spacing.lg),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
        ) {
            DsSheetHeader(
                title = stringResource(R.string.agclio_dsh_engine_web),
                subtitle = stringResource(R.string.agclio_dsh_engine_web_desc),
                actions = statusBadge?.let { (label, tone) ->
                    { DsStatusPill(label = label, tone = tone) }
                }
            )

            saveError?.let { message ->
                DsHintBanner(
                    text = message,
                    icon = DsRoundedIcons.Warning,
                    tone = DsStatusTone.DANGER,
                    actionLabel = stringResource(R.string.dsh_preset_dismiss),
                    onAction = onDismissSaveError
                )
            }

            DsSheetScrollColumn(
                modifier = Modifier.weight(1f, fill = false),
                contentPadding = PaddingValues(vertical = AgclioDesign.spacing.xs)
            ) {
                // Keep section spacing in the same layout as the expanding API form.
                DsSpacedColumn(
                    modifier = Modifier.fillMaxWidth(),
                    verticalSpacing = AgclioDesign.spacing.md
                ) {
                    if (!available) {
                        Text(
                            stringResource(R.string.agclio_dsh_engine_web_unavailable),
                            style = AgclioDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        // Search provider
                        val automatic = stringResource(R.string.agclio_dsh_engine_automatic)
                        val searchOptions = remember(searchProvider, automatic) {
                            buildList {
                                add(DsSegmentOption("", automatic))
                                add(DsSegmentOption(PROVIDER_API_SEARCH, "Search API"))
                                if (searchProvider.isNotEmpty() && searchProvider != PROVIDER_API_SEARCH) {
                                    add(DsSegmentOption(searchProvider, searchProvider))
                                }
                            }
                        }
                        DsSettingsGroup(1) {
                            DsOptionRow(
                                title = stringResource(R.string.agclio_dsh_engine_search_provider),
                                options = searchOptions,
                                selected = searchProvider,
                                enabled = !disabled,
                                onSelect = { if (!disabled) searchProvider = it }
                            )
                        }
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
                                    "" -> stringResource(R.string.agclio_dsh_engine_search_auto_help)
                                    PROVIDER_API_SEARCH -> stringResource(R.string.agclio_dsh_engine_search_api_help)
                                    else -> stringResource(R.string.agclio_dsh_engine_third_party, currentProvider)
                                },
                                style = AgclioDesign.typography.rowSubtitle,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        // DeepSeek Search API sub-panel
                        DsExpandableContent(expanded = searchProvider == PROVIDER_API_SEARCH && apiNs != null) {
                            Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)) {
                                DsFormGroup {
                                    DsFormFieldRow(
                                        label = stringResource(R.string.agclio_dsh_engine_search_count),
                                        value = countText,
                                        onValueChange = { countText = it },
                                        placeholder = stringResource(R.string.agclio_dsh_engine_search_default),
                                        supportingText = if (countInvalid) stringResource(R.string.agclio_dsh_engine_search_invalid) else stringResource(R.string.agclio_dsh_engine_search_count_help),
                                        isError = countInvalid,
                                        enabled = !disabled,
                                        showDivider = false,
                                        digitsOnly = true,
                                        maxLength = 2,
                                        imeAction = ImeAction.Done
                                    )
                                }

                                BillingSelector(
                                    label = stringResource(R.string.agclio_dsh_engine_search_billing),
                                    selected = searchBilling,
                                    advancedOverrides = searchAdvancedOverrides,
                                    enabled = !disabled && searchAdvancedOverrides.isEmpty(),
                                    onSelect = { searchBilling = it }
                                )
                            }
                        }

                        DsHairlineDivider()

                        // Fetch provider
                        val localFetch = stringResource(R.string.agclio_dsh_engine_local_fetch)
                        val fetchOptions = remember(fetchProvider, automatic, localFetch) {
                            buildList {
                                add(DsSegmentOption("", automatic))
                                add(DsSegmentOption(PROVIDER_LOCAL_FETCH, localFetch))
                                add(DsSegmentOption(PROVIDER_API_FETCH, "Fetch API"))
                                if (fetchProvider.isNotEmpty() &&
                                    fetchProvider != PROVIDER_LOCAL_FETCH &&
                                    fetchProvider != PROVIDER_API_FETCH
                                ) {
                                    add(DsSegmentOption(fetchProvider, fetchProvider))
                                }
                            }
                        }
                        DsSettingsGroup(1) {
                            DsOptionRow(
                                title = stringResource(R.string.agclio_dsh_engine_fetch_provider),
                                options = fetchOptions,
                                selected = fetchProvider,
                                enabled = !disabled,
                                onSelect = { if (!disabled) fetchProvider = it }
                            )
                        }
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
                                    "" -> stringResource(R.string.agclio_dsh_engine_fetch_auto_help)
                                    PROVIDER_LOCAL_FETCH -> stringResource(R.string.agclio_dsh_engine_fetch_local_help)
                                    PROVIDER_API_FETCH -> stringResource(R.string.agclio_dsh_engine_fetch_api_help)
                                    else -> stringResource(R.string.agclio_dsh_engine_third_party, currentProvider)
                                },
                                style = AgclioDesign.typography.rowSubtitle,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        DsExpandableContent(expanded = fetchProvider == PROVIDER_API_FETCH && apiNs != null) {
                            BillingSelector(
                                label = stringResource(R.string.agclio_dsh_engine_fetch_billing),
                                selected = fetchBilling,
                                advancedOverrides = fetchAdvancedOverrides,
                                enabled = !disabled && fetchAdvancedOverrides.isEmpty(),
                                onSelect = { fetchBilling = it }
                            )
                        }
                    }
                }
            }

            if (available) {
                DsActionPair(
                    secondaryLabel = stringResource(R.string.accounts_ui_cancel),
                    primaryLabel = if (saving) stringResource(R.string.agclio_dsh_engine_saving) else stringResource(R.string.agclio_dsh_engine_save),
                    secondaryEnabled = !saving,
                    primaryEnabled = !disabled && isDirty && !isInvalid,
                    primaryLoading = saving,
                    onSecondary = onDismiss,
                    onPrimary = {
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
                    },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}

@Composable
internal fun formatWebSearchSummary(webNs: DshSettingsNamespace?): String {
    val autoLabel = stringResource(R.string.agclio_dsh_engine_automatic)
    val localFetchLabel = stringResource(R.string.agclio_dsh_engine_local_fetch)
    val searchRaw = webNs?.value.stringField("searchProvider").orEmpty()
    val fetchRaw = webNs?.value.stringField("fetchProvider").orEmpty()
    val searchLabel = when (searchRaw) {
        "" -> autoLabel
        PROVIDER_API_SEARCH -> "Search API"
        else -> searchRaw
    }
    val fetchLabel = when (fetchRaw) {
        "" -> null
        PROVIDER_LOCAL_FETCH -> localFetchLabel
        PROVIDER_API_FETCH -> "Fetch API"
        else -> fetchRaw
    }
    return listOfNotNull(searchLabel, fetchLabel).joinToString(" · ")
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
        DsSettingsGroup(1) {
            DsOptionRow(
                title = label,
                options = listOf(
                    DsSegmentOption("auto", stringResource(R.string.agclio_dsh_engine_automatic)),
                    DsSegmentOption("account", stringResource(R.string.agclio_dsh_engine_account_billing)),
                    DsSegmentOption("api-key", "API Key")
                ),
                selected = selected,
                enabled = enabled,
                onSelect = { if (enabled) onSelect(it) }
            )
        }
        if (advancedOverrides.isNotEmpty()) {
            Text(
                text = stringResource(R.string.agclio_dsh_engine_overrides, advancedOverrides.joinToString()),
                style = AgclioDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(
            text = when (selected) {
                "account" -> stringResource(R.string.agclio_dsh_engine_account_billing_help)
                "api-key" -> stringResource(R.string.agclio_dsh_engine_key_billing_help)
                else -> stringResource(R.string.agclio_dsh_engine_auto_billing_help)
            },
            style = AgclioDesign.typography.rowSubtitle,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
