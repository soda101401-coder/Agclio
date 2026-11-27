package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.agent.agy.AgyNativeToolsManager
import ai.antigem.data.agent.agy.AgyToolCatalog
import ai.antigem.ui.designsystem.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun AgyNativeToolsPage(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val manager = remember(context) { AgyNativeToolsManager(context) }
    val scope = rememberCoroutineScope()
    var current by remember { mutableStateOf<AgyToolCatalog?>(null) }
    var draft by remember { mutableStateOf(emptySet<String>()) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var confirmDiscover by remember { mutableStateOf(false) }
    var showNative by remember { mutableStateOf(false) }
    var extraName by remember { mutableStateOf("") }
    var showExtra by remember { mutableStateOf(false) }

    fun perform(operation: Int) {
        if (busy) return
        busy = true
        failed = false
        scope.launch {
            try {
                val next = when (operation) {
                    1 -> manager.discover(checkNotNull(current))
                    2 -> manager.save(checkNotNull(current), draft)
                    else -> manager.inspect()
                }
                current = next
                if (operation != 1) draft = next.disabled
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failed = true
                if (operation != 1) current = null
            } finally { busy = false }
        }
    }
    LaunchedEffect(manager) { perform(0) }

    SettingsSubPage(title = stringResource(R.string.agy_native_tools_title), onBack = onDismiss,
        onSave = { perform(2) }, canSave = !busy && current != null && current?.disabled != draft) {
        val state = current
        DsSettingsGroup(2) { index ->
            if (index == 0) DsSettingsRow(title = stringResource(R.string.agy_native_tools_version),
                trailingText = state?.version, icon = DsRoundedIcons.Refresh, enabled = !busy, onClick = { perform(0) })
            else DsSettingsRow(title = stringResource(R.string.agy_native_tools_discover),
                trailingText = state?.nativeTools?.size?.takeIf { it > 0 }?.toString(),
                showChevron = true, enabled = state != null && !busy, onClick = { confirmDiscover = true })
        }
        if (busy) DsLoadingRow(label = stringResource(R.string.shared_mcp_loading))
        if (failed) DsHintBanner(text = stringResource(R.string.agy_native_tools_failure), tone = DsStatusTone.DANGER,
            actionLabel = stringResource(R.string.agent_sheet_ui_refresh), onAction = { perform(0) })
        if (state != null) {
            val model = state.modelReference
            val native = state.nativeTools.filterNot { it in model }
            val other = draft.filterNot { it in model || it in native }.sorted()
            val names = (model + native + other).distinct()
            DsHintBanner(text = stringResource(R.string.agy_native_tools_scope))
            DsSettingsGroup(3) { index ->
                when (index) {
                    0 -> DsSettingsRow(title = stringResource(R.string.agy_native_tools_restore), enabled = !busy,
                        onClick = { draft = emptySet() })
                    1 -> DsSettingsRow(title = stringResource(R.string.agy_native_tools_filter_listed), enabled = !busy && names.isNotEmpty(),
                        onClick = { draft = draft + names })
                    else -> DsSettingsRow(title = stringResource(R.string.agy_native_tools_add), icon = DsRoundedIcons.Add,
                        enabled = !busy, onClick = { extraName = ""; showExtra = true })
                }
            }
            if (model.isNotEmpty()) {
                DsSectionHeader(stringResource(R.string.agy_native_tools_model_reference))
                DsSettingsGroup(model.size) { index ->
                    val name = model[index]
                    DsSettingsRow(title = name, trailing = {
                        DsSwitch(checked = name !in draft, enabled = !busy, onCheckedChange = { next ->
                            draft = if (next) draft - name else draft + name
                        })
                    })
                }
            }
            if (native.isNotEmpty()) {
                DsGroupedCard {
                    DsSettingsRow(title = stringResource(R.string.agy_native_tools_catalog),
                        trailingText = native.size.toString(), expanded = showNative,
                        onClick = { showNative = !showNative })
                    DsExpandableContent(expanded = showNative) {
                        native.forEach { name ->
                            DsSettingsRow(title = name, trailing = {
                                DsSwitch(checked = name !in draft, enabled = !busy, onCheckedChange = { next ->
                                    draft = if (next) draft - name else draft + name
                                })
                            })
                        }
                    }
                }
            }
            if (other.isNotEmpty()) {
                DsSectionHeader(stringResource(R.string.agy_native_tools_other))
                DsSettingsGroup(other.size) { index ->
                    val name = other[index]
                    DsSettingsRow(title = name, trailing = {
                        DsSwitch(checked = false, enabled = !busy, onCheckedChange = { if (it) draft = draft - name })
                    })
                }
            }
        }
    }
    if (confirmDiscover) DsConfirmDialog(
        title = stringResource(R.string.agy_native_tools_discover),
        message = stringResource(R.string.agy_native_tools_discover_cost),
        confirmLabel = stringResource(R.string.agy_native_tools_discover),
        dismissLabel = stringResource(R.string.accounts_ui_cancel),
        onConfirm = { confirmDiscover = false; perform(1) },
        onDismiss = { confirmDiscover = false }
    )
    if (showExtra) DsConfirmDialog(
        title = stringResource(R.string.agy_native_tools_add),
        confirmLabel = stringResource(R.string.agy_native_tools_add),
        dismissLabel = stringResource(R.string.accounts_ui_cancel),
        confirmEnabled = AgyNativeToolsManager.validName(extraName.trim()) && draft.size < 512,
        onConfirm = { draft = draft + extraName.trim(); showExtra = false },
        onDismiss = { showExtra = false },
        content = { DsTextField(value = extraName, onValueChange = { extraName = it }, label = stringResource(R.string.agy_native_tools_name)) }
    )
}
