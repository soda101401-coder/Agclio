package com.agclio.ui.codex

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.res.stringResource
import com.agclio.core.resources.R
import com.agclio.data.agent.codex.CodexExtensionReceiptCursor
import com.agclio.data.agent.codex.CodexPluginInstallReceipt
import com.agclio.data.agent.codex.CodexPluginReceiptAvailability
import com.agclio.data.agent.codex.CodexSessionFacade
import com.agclio.data.agent.codex.currentRegisteredPluginReceiptId
import com.agclio.data.agent.codex.observePluginInstallReceipts
import com.agclio.data.agent.codex.readPluginInstallInventory
import com.agclio.data.local.RustCodexRuntime
import com.agclio.ui.settings.Hint
import com.agclio.ui.settings.SettingsDesign
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.serialization.json.JsonElement

internal class CodexPluginReceiptPage(initialId: String?) {
    val cursor = CodexExtensionReceiptCursor(initialId)
    val catalog = CodexPluginReceiptCatalog()
    var receipt by mutableStateOf<CodexPluginInstallReceipt?>(null)
        private set
    private val superseded = mutableSetOf<String>()

    fun observed(value: CodexPluginInstallReceipt?) { receipt = value?.takeUnless { it.receiptId in superseded } }
    fun clearAfterMutation() {
        receipt?.let { superseded.add(it.receiptId); cursor.consumeId(it.receiptId) }
        catalog.clear()
        receipt = null
    }
}

@Composable
internal fun rememberCodexPluginReceiptPage(
    backend: CodexSessionFacade,
    runtimeId: String,
    binding: RustCodexRuntime.Binding?,
    remote: Boolean,
    dataByTab: MutableMap<Int, CxPluginData>,
    mutationRevision: () -> Int,
    parse: suspend (Result<JsonElement>) -> Result<CxPluginData>,
): CodexPluginReceiptPage {
    val page = remember(backend, runtimeId, remote) { CodexPluginReceiptPage(backend.currentRegisteredPluginReceiptId()) }
    val currentMutation by rememberUpdatedState(mutationRevision)
    val parser by rememberUpdatedState(parse)
    LaunchedEffect(backend, runtimeId, binding?.bindingId, remote) {
        if (remote || binding == null) return@LaunchedEffect
        backend.observePluginInstallReceipts(runtimeId, binding.bindingId).collectLatest { receipt ->
            page.observed(receipt)
            if (receipt == null || !receipt.marketplaceRegistered || !page.cursor.needsReadId(receipt.receiptId)) return@collectLatest
            val revision = currentMutation()
            val reply = backend.readPluginInstallInventory(receipt, runtimeId, binding.bindingId)
            currentCoroutineContext().ensureActive()
            if (currentMutation() != revision) return@collectLatest
            val raw = reply.getOrNull() ?: run {
                if (reply.isFailure) page.cursor.consumeId(receipt.receiptId)
                return@collectLatest
            }
            val result = parser(Result.success(raw)).getOrNull()
            currentCoroutineContext().ensureActive()
            if (currentMutation() != revision) return@collectLatest
            page.cursor.consumeId(receipt.receiptId)
            val market = result?.exactReceiptMarket(receipt.marketplacePath, receipt.pluginId, receipt.pluginName, receipt.nativeSourcePath)
                ?: return@collectLatest
            page.catalog.record(market)
            dataByTab.keys.toList().forEach { index ->
                dataByTab[index]?.let { dataByTab[index] = it.withReceiptMarket(market) }
            }
        }
    }
    return page
}

@Composable
internal fun CodexPluginReceiptHint(receipt: CodexPluginInstallReceipt?, data: CxPluginData?, loading: Boolean) {
    val value = receipt ?: return
    val native = data?.exactReceiptMarket(value.marketplacePath, value.pluginId, value.pluginName, value.nativeSourcePath)
        ?.plugins?.singleOrNull { it.id == value.pluginId }
    val message = when (value.availability) {
        CodexPluginReceiptAvailability.STAGED -> when {
            native?.installed == true -> R.string.agclio_codex_plugin_receipt_source_unconfirmed
            value.marketplaceRegistered -> R.string.agclio_codex_plugin_receipt_registered
            else -> R.string.agclio_codex_plugin_receipt_staged
        }
        CodexPluginReceiptAvailability.PROJECT_ENABLED_UNCONFIRMED -> if (native?.installed == true)
            R.string.agclio_codex_plugin_receipt_source_unconfirmed else R.string.agclio_codex_plugin_receipt_project_unconfirmed
        CodexPluginReceiptAvailability.NATIVE_INSTALLED_SOURCE_UNCONFIRMED -> R.string.agclio_codex_plugin_receipt_source_unconfirmed
        CodexPluginReceiptAvailability.NATIVE_INSTALLED -> if (!loading && native == null)
            R.string.agclio_codex_plugin_receipt_readback_missing else return
    }
    Hint(stringResource(message, value.pluginName), Modifier.padding(SettingsDesign.PageGutter))
}
