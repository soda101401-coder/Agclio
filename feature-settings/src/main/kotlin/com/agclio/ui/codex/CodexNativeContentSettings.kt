package com.agclio.ui.codex

import com.agclio.core.resources.R
import com.agclio.data.agent.codex.CodexSessionFacade
import com.agclio.data.agent.codex.CodexSkillInstallReceipt
import com.agclio.data.agent.codex.CodexExtensionReceiptCursor
import com.agclio.data.agent.codex.currentExtensionReceiptId
import com.agclio.data.agent.codex.observeSkillInstallReceipts
import com.agclio.data.agent.codex.CodexSkillInventoryChange
import com.agclio.data.agent.codex.observeNativeSkillInventoryChanges
import com.agclio.data.agent.codex.readNativeSkillInventoryChange
import com.agclio.data.agent.codex.readSkillInstallInventory
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsConfirmDialog
import com.agclio.ui.designsystem.DsEmptyState
import com.agclio.ui.designsystem.DsEmptyStateKind
import com.agclio.ui.designsystem.DsHintBanner
import com.agclio.ui.designsystem.DsLoadingRow
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.designsystem.DsTopBarIconButton
import com.agclio.ui.designsystem.DsTextField
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsSectionFooter
import com.agclio.ui.settings.AgentCatalogText
import com.agclio.ui.settings.SettingsContentCard
import com.agclio.ui.settings.SettingsPageBody
import com.agclio.ui.settings.NativeMemorySourceDialog
import com.agclio.ui.settings.SettingsSheet
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

@Composable
internal fun CodexNativeSkillsPanel(backend: CodexSessionFacade, inventoryRevision: Int, settingsTarget: String) {
    val catalogText = AgentCatalogText.current()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var skills by remember { mutableStateOf<List<CodexSessionFacade.NativeSkill>>(emptyList()) }
    var busy by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    val readMutex = remember(backend, settingsTarget) { Mutex() }
    val receiptCursor = remember(backend, settingsTarget) { CodexExtensionReceiptCursor(backend.currentExtensionReceiptId()) }
    var installReceipt by remember(backend, settingsTarget) { mutableStateOf<CodexSkillInstallReceipt?>(null) }
    suspend fun readInventory(receipt: CodexSkillInstallReceipt? = null, change: CodexSkillInventoryChange? = null) {
        error = null
        // If an entry/mutation read already started after this receipt, do not read twice.
        val readingReceiptId = receipt?.receiptId ?: backend.currentExtensionReceiptId()
        val result = when {
            change != null -> backend.readNativeSkillInventoryChange(change, settingsTarget)
            receipt != null -> backend.readSkillInstallInventory(receipt, settingsTarget)
            else -> backend.nativeSkills(settingsTarget = settingsTarget)
        }
        currentCoroutineContext().ensureActive()
        result.onSuccess { inventory ->
            if (inventory != null) {
                skills = inventory
                readingReceiptId?.let(receiptCursor::consumeId)
            }
        }.onFailure {
            error = it.message ?: context.getString(R.string.agclio_codex_settings_skills_read_failed)
            receipt?.let(receiptCursor::consume)
        }
    }
    suspend fun reload(receipt: CodexSkillInstallReceipt? = null, change: CodexSkillInventoryChange? = null) = readMutex.withLock {
        if (receipt != null && !receiptCursor.needsRead(receipt)) return@withLock
        busy = true
        try { readInventory(receipt, change) } finally { busy = false }
    }
    LaunchedEffect(backend, inventoryRevision, settingsTarget) { reload() }
    LaunchedEffect(backend, settingsTarget) {
        backend.observeSkillInstallReceipts(settingsTarget).collectLatest { receipt ->
            installReceipt = receipt
            if (receipt != null) reload(receipt)
        }
    }
    LaunchedEffect(backend, settingsTarget) {
        backend.observeNativeSkillInventoryChanges(settingsTarget).collect { change ->
            reload(change = change)
        }
    }
    val pendingReceipt = installReceipt?.takeIf { receipt -> receipt.needsDiscovery &&
        receipt.skillPaths().any { path -> skills.none { it.path == path && it.enabled == true } }
    }
    SettingsContentCard {
        Text(stringResource(R.string.agclio_codex_settings_native_skills), style = AgclioDesign.typography.rowTitle)
        if (busy && skills.isEmpty() && error == null) {
            DsLoadingRow(stringResource(R.string.project_checkpoints_screen_loading))
        }
        error?.let { com.agclio.ui.settings.CliIssueSummary(stringResource(R.string.cli_panel_skills), it) }
        if (!busy && error == null && skills.isEmpty() && pendingReceipt == null) {
            DsEmptyState(
                icon = DsRoundedIcons.Skills,
                title = stringResource(R.string.agclio_codex_settings_skills_none),
                kind = DsEmptyStateKind.INLINE
            )
        }
        pendingReceipt?.let { receipt ->
            DsSectionFooter(text = stringResource(R.string.agclio_codex_settings_skill_next_session, receipt.installed.joinToString(", ")))
        }
        skills.forEach { skill ->
            Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(skill.name, style = AgclioDesign.typography.rowTitle)
                    Text(listOfNotNull(skill.scope?.let(catalogText::name), skill.path).joinToString(" · "),
                        style = AgclioDesign.typography.rowSubtitle, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (skill.description.isNotBlank()) Text(skill.description,
                        style = AgclioDesign.typography.rowSubtitle, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                Spacer(Modifier.width(8.dp))
                val enabled = skill.enabled
                DsButton(text = stringResource(when (enabled) { true -> R.string.agclio_codex_settings_disable; false -> R.string.agclio_codex_settings_enable; null -> R.string.agclio_codex_settings_unknown }),
                    kind = DsButtonKind.SECONDARY, enabled = !busy && enabled != null,
                    onClick = {
                        if (!busy && enabled != null) {
                            busy = true
                            scope.launch {
                                readMutex.withLock {
                                    busy = true
                                    try {
                                        backend.setNativeSkillEnabled(skill.path, !enabled, settingsTarget)
                                            .onSuccess { readInventory() }
                                            .onFailure { error = it.message ?: context.getString(R.string.agclio_codex_settings_skills_write_failed) }
                                    } finally { busy = false }
                                }
                            }
                        }
                    })
            }
        }
    }
}


/** Explicit inspection of native memory; content stays in this page and is not imported or sent. */
@Composable
internal fun CodexNativeMemoryPage(backend: CodexSessionFacade) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var initialReadPending by remember { mutableStateOf(true) }
    var loading by remember { mutableStateOf(false) }
    var settings by remember { mutableStateOf<CodexSessionFacade.NativeMemorySettings?>(null) }
    var settingsNotice by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf<CodexSessionFacade.NativeMemoryStatus?>(null) }
    var statusError by remember { mutableStateOf<String?>(null) }
    var summary by remember { mutableStateOf<CodexSessionFacade.NativeMemorySummary?>(null) }
    var summaryError by remember { mutableStateOf<String?>(null) }
    var sourceToRead by remember(backend) { mutableStateOf<CodexSessionFacade.NativeMemorySummary?>(null) }
    var pendingSetting by remember { mutableStateOf<Pair<Boolean, Boolean>?>(null) }
    var shareSource by remember { mutableStateOf<CodexSessionFacade.NativeMemorySummary?>(null) }
    var excerpt by remember { mutableStateOf("") }
    var shareNotice by remember { mutableStateOf<String?>(null) }

    fun refreshAll() {
        if (loading) return
        loading = true
        settingsNotice = null
        statusError = null
        summaryError = null
        scope.launch {
            try {
                backend.nativeMemorySettings()
                    .onSuccess { settings = it }
                    .onFailure { settingsNotice = it.message ?: context.getString(R.string.agclio_codex_settings_memory_read_failed) }
                backend.nativeMemoryStatus()
                    .onSuccess { status = it }
                    .onFailure { statusError = it.message ?: context.getString(R.string.agclio_codex_settings_memory_read_failed) }
                backend.nativeMemorySummary()
                    .onSuccess { summary = it }
                    .onFailure { summaryError = it.message ?: context.getString(R.string.agclio_codex_settings_memory_read_failed) }
            } finally {
                initialReadPending = false
                loading = false
            }
        }
    }

    LaunchedEffect(Unit) { refreshAll() }

    SettingsPageBody {
        com.agclio.ui.settings.SettingsSection(title = stringResource(R.string.agclio_codex_settings_memory_controls)) {
            if (initialReadPending && settings == null) {
                SettingsContentCard {
                    DsLoadingRow(stringResource(R.string.agclio_codex_settings_memory_loading))
                }
            }
            settings?.let { state ->
                val featureStatus = when (state.featureEnabled) {
                    true -> stringResource(R.string.agclio_codex_settings_enabled)
                    false -> stringResource(R.string.agclio_codex_settings_disabled)
                    null -> stringResource(R.string.agclio_codex_settings_cli_default)
                }
                com.agclio.ui.designsystem.DsSettingsGroup(3) { index ->
                    when (index) {
                        0 -> com.agclio.ui.designsystem.DsSettingsRow(
                            title = stringResource(R.string.agclio_codex_settings_native_memory),
                            trailingText = featureStatus
                        )
                        1 -> com.agclio.ui.designsystem.DsSettingsRow(
                            title = stringResource(R.string.agclio_codex_settings_memory_use),
                            subtitle = if (state.useMemories == null) stringResource(R.string.agclio_codex_settings_cli_default) else null,
                            enabled = !loading,
                            onClick = { pendingSetting = false to (state.useMemories != true) },
                            trailing = {
                                com.agclio.ui.designsystem.DsSwitch(
                                    checked = state.useMemories == true,
                                    enabled = !loading,
                                    onCheckedChange = { pendingSetting = false to it }
                                )
                            }
                        )
                        else -> com.agclio.ui.designsystem.DsSettingsRow(
                            title = stringResource(R.string.agclio_codex_settings_memory_generate),
                            subtitle = if (state.generateMemories == null) stringResource(R.string.agclio_codex_settings_cli_default) else null,
                            enabled = !loading,
                            onClick = { pendingSetting = true to (state.generateMemories != true) },
                            trailing = {
                                com.agclio.ui.designsystem.DsSwitch(
                                    checked = state.generateMemories == true,
                                    enabled = !loading,
                                    onCheckedChange = { pendingSetting = true to it }
                                )
                            }
                        )
                    }
                }
            }
            settingsNotice?.let { DsHintBanner(text = it, tone = DsStatusTone.NEUTRAL) }
        }

        com.agclio.ui.settings.SettingsSection(title = stringResource(R.string.agclio_codex_settings_stored_memory)) {
            SettingsContentCard {
                status?.let { st ->
                    Text(
                        stringResource(
                            R.string.agclio_codex_settings_consolidated,
                            st.consolidatedThreads,
                            stringResource(if (st.ready) R.string.main_ui_ready else R.string.agclio_codex_settings_not_ready),
                        ),
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                val summaryText = summary?.summary?.takeIf { it.isNotBlank() }
                when {
                    initialReadPending -> DsLoadingRow(stringResource(R.string.agclio_codex_settings_stored_loading))
                    summaryText != null -> {
                        DsSettingsRow(
                            title = stringResource(R.string.agclio_native_memory_read_original),
                            showChevron = true,
                            onClick = { sourceToRead = summary },
                        )
                        DsSettingsRow(
                            title = stringResource(R.string.agclio_codex_settings_copy_shared),
                            enabled = !loading,
                            showChevron = true,
                            onClick = {
                                shareSource = summary
                                excerpt = ""
                                shareNotice = null
                            },
                        )
                    }
                    else -> {
                        Text(
                            summaryError ?: statusError ?: stringResource(R.string.agclio_codex_settings_memory_empty),
                            style = AgclioDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                statusError?.takeIf {
                    !initialReadPending && (summaryText != null || (summaryError != null && summaryError != it))
                }?.let { DsHintBanner(text = it, tone = DsStatusTone.WARNING) }
                shareNotice?.let { DsHintBanner(text = it, tone = DsStatusTone.NEUTRAL) }
            }
        }
    }
    pendingSetting?.let { (generate, enabled) ->
        DsConfirmDialog(title = stringResource(R.string.agclio_codex_settings_change_memory_title),
            message = stringResource(
                when {
                    generate && enabled -> R.string.agclio_codex_settings_generate_on
                    generate -> R.string.agclio_codex_settings_generate_off
                    enabled -> R.string.agclio_codex_settings_use_on
                    else -> R.string.agclio_codex_settings_use_off
                }
            ),
            confirmLabel = stringResource(R.string.agclio_codex_settings_confirm), dismissLabel = stringResource(R.string.accounts_ui_cancel), confirmEnabled = !loading,
            onDismiss = { pendingSetting = null },
            onConfirm = {
                val before = settings
                pendingSetting = null
                if (before != null) {
                    loading = true
                    settingsNotice = null
                    scope.launch {
                        try {
                            backend.setNativeMemorySetting(before, generate, enabled).onSuccess {
                                settings = it.settings
                                settingsNotice = context.getString(if (it.overridden) R.string.agclio_codex_settings_overridden else R.string.agclio_codex_settings_saved_verified)
                            }.onFailure { settings = null; settingsNotice = it.message ?: context.getString(R.string.agclio_codex_settings_memory_save_failed) }
                        } finally { loading = false }
                    }
                }
            })
    }
    shareSource?.let { original ->
        val sourceText = original.summary.orEmpty()
        val origin = remember(original) { com.agclio.data.memory.NativeMemoryOrigin.capture(
            "codex", "summary", original.threadId, sourceText, "") }
        val review = com.agclio.ui.settings.rememberNativeMemoryReview(origin, null, sourceText, original.storageScope)
        val valid = excerpt.trim().let { it.isNotBlank() && it.toByteArray(Charsets.UTF_8).size <= 32 * 1024 &&
            original.summary?.contains(it) == true }
        SettingsSheet(
            title = stringResource(R.string.agclio_codex_settings_share_title),
            onDismiss = { shareSource = null },
            leading = {
                DsTopBarIconButton(
                    icon = DsRoundedIcons.Close,
                    contentDescription = stringResource(R.string.accounts_ui_cancel),
                    onClick = { shareSource = null },
                )
            },
            headerActions = {
                DsTopBarIconButton(
                    icon = DsRoundedIcons.Check,
                    contentDescription = stringResource(R.string.agclio_codex_settings_save_excerpt),
                    enabled = valid && review.ready && !loading,
                    onClick = {
                        val text = excerpt
                        shareSource = null
                        excerpt = ""
                        loading = true
                        scope.launch {
                            try {
                                backend.shareNativeMemoryExcerpt(original, text).onSuccess {
                                    shareNotice = context.getString(if (it) R.string.agclio_codex_settings_shared_saved else R.string.agclio_codex_settings_shared_unchanged)
                                }.onFailure { shareNotice = it.message ?: context.getString(R.string.agclio_codex_settings_share_failed) }
                            } finally { loading = false }
                        }
                    },
                )
            },
        ) {
            DsSectionFooter(text = stringResource(R.string.agclio_codex_settings_share_warning))
            com.agclio.ui.settings.NativeMemoryReviewContent(review)
            DsSettingsRow(
                title = stringResource(R.string.agclio_native_memory_read_original),
                showChevron = true,
                onClick = { sourceToRead = original },
            )
            DsTextField(
                value = excerpt,
                onValueChange = { excerpt = it },
                singleLine = false,
                minLines = 4,
                maxLines = 12,
                label = stringResource(R.string.agclio_codex_settings_excerpt),
                isError = excerpt.isNotBlank() && !valid,
                supportingText = if (excerpt.isNotBlank() && !valid)
                    stringResource(R.string.agclio_codex_settings_excerpt_invalid) else null,
            )
        }
    }
    sourceToRead?.let { original ->
        NativeMemorySourceDialog(
            title = stringResource(R.string.agclio_codex_settings_stored_memory),
            sourceText = original.summary.orEmpty(),
            onDismiss = { sourceToRead = null },
        )
    }
}
