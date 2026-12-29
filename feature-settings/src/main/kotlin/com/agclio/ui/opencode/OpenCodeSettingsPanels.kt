package com.agclio.ui.opencode

import com.agclio.data.agent.opencode.observeNativeSettingsInventoryChanges
import kotlinx.coroutines.flow.collect

import com.agclio.ui.designsystem.DsInlineHint
import android.content.res.Resources
import com.agclio.core.resources.R
import com.agclio.data.agent.opencode.OpenCodeSessionFacade
import com.agclio.data.agent.opencode.a
import com.agclio.data.agent.opencode.obj
import com.agclio.data.agent.opencode.str
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsConfirmDialog
import com.agclio.ui.designsystem.DsGroupedCard
import com.agclio.ui.designsystem.DsHairlineDivider
import com.agclio.ui.designsystem.DsHintBanner
import com.agclio.ui.designsystem.DsInsetDivider
import com.agclio.ui.designsystem.DsLoadingRow
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.settings.AgentSettingAction
import com.agclio.ui.settings.SettingsContentCard
import com.agclio.ui.settings.SettingsSection
import com.agclio.ui.settings.rememberSettingsOperation
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import com.agclio.ui.designsystem.DsExpandableContent

/** The runtime catalogue is distinct from the installed SKILL.md file inventory. */
@Composable
internal fun OpenCodeRegisteredSkills(backend: OpenCodeSessionFacade, inventoryRevision: Int) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val project by com.agclio.data.daemon.IdeDaemonManager.activeProject.collectAsStateWithLifecycle()
    val runtime by remember(context) { com.agclio.data.local.RuntimeEnvironments.observeCurrent(context) }
        .collectAsStateWithLifecycle(initialValue = com.agclio.data.local.RuntimeEnvironments.current(context))
    val remote = com.agclio.data.preferences.AuthPreferences.isRemoteEndpoint()
    val endpoint = com.agclio.data.preferences.AuthPreferences.currentBridgeHttpUrl
    val directory = project?.path?.removePrefix("file://")?.takeIf { it.startsWith("/") }?.let {
        if (remote) it else com.agclio.data.local.RuntimeEnvironments.projectPathForCurrent(context, it)
    }
    val state by backend.state.collectAsStateWithLifecycle()
    var expanded by remember(backend, runtime.id, endpoint, directory) { mutableStateOf(false) }
    var skills by remember(backend, runtime.id, endpoint, directory) { mutableStateOf<List<Pair<String, String>>?>(null) }
    var failure by remember(backend, runtime.id, endpoint, directory) { mutableStateOf<String?>(null) }
    var loading by remember(backend, runtime.id, endpoint, directory) { mutableStateOf(true) }

    var nativeRevision by remember(backend,runtime.id,endpoint,directory) { mutableStateOf(0) }
    LaunchedEffect(backend,runtime.id,endpoint,directory) {
        backend.observeNativeSettingsInventoryChanges("openCodeSlashChange").collect { change ->
            if (change.eventType != "command.updated") {
                val location = try { backend.client.mcpLocation(directory, existingObservedOnly = true) }
                catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (_: Exception) { return@collect }
                if (change.matches(location)) nativeRevision += 1
            }
        }
    }
    LaunchedEffect(backend, runtime.id, endpoint, directory, state, inventoryRevision,nativeRevision) {
        loading = skills == null
        failure = null
        try {
            val location = backend.client.mcpLocation(directory, existingObservedOnly = true)
            if (location.isNative && !location.isNativeConnected) {
                error(context.getString(R.string.agclio_settings_not_connected))
            }
            val registered = backend.readRegisteredSkills(location).getOrThrow().obj()?.a("data")
                ?: error(context.getString(R.string.open_code_registered_skills_directory_missing))
            skills = registered.mapNotNull { entry ->
                val item = entry.obj() ?: return@mapNotNull null
                val id = item.str("id")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                id to item.str("description").orEmpty()
            }.sortedBy { it.first.lowercase() }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            failure = e.message ?: context.getString(R.string.open_code_registered_skills_read_failed)
        } finally {
            loading = false
        }
    }
    SettingsSection(
        footer = stringResource(R.string.open_code_registered_skills_footer)
    ) {
        DsSectionHeader(
            stringResource(R.string.open_code_registered_skills_title),
            subtitle = directory ?: stringResource(R.string.open_code_registered_skills_default_workspace)
        )
        SettingsContentCard {
            failure?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
            if (loading) Text(stringResource(R.string.open_code_registered_skills_loading), style = AgclioDesign.typography.rowSubtitle)
            skills?.let { entries ->
                if (entries.isEmpty()) Text(stringResource(R.string.open_code_registered_skills_empty), style = AgclioDesign.typography.rowSubtitle)
                else {
                    DsButton(
                        text = stringResource(
                            if (expanded) R.string.open_code_registered_skills_hide
                            else R.string.open_code_registered_skills_show,
                            entries.size
                        ),
                        kind = DsButtonKind.TEXT,
                        onClick = { expanded = !expanded }
                    )
                    DsExpandableContent(expanded = expanded) {
                        entries.forEachIndexed { index, (id, description) ->
                            if (index > 0) DsHairlineDivider()
                            Text(id, style = AgclioDesign.typography.rowTitle)
                            if (description.isNotBlank()) Text(description, style = AgclioDesign.typography.rowSubtitle)
                        }
                    }
                }
            }
        }
    }
}

/** OpenCode owns shell selection. Read and mutate only the current authenticated server. */
private data class OpenCodeShellChoice(val path: String, val name: String, val acceptable: Boolean)
private data class OpenCodeShellSettings(val selected: String?, val options: List<OpenCodeShellChoice>)

private suspend fun readOpenCodeShellSettings(
    client: com.agclio.data.agent.opencode.OpenCodeBridgeClient,
    location: com.agclio.data.agent.opencode.OpenCodeBridgeClient.McpLocation,
    resources: Resources,
): OpenCodeShellSettings {
    fun rows(response: kotlinx.serialization.json.JsonElement): kotlinx.serialization.json.JsonArray {
        val payload = (response as? kotlinx.serialization.json.JsonObject)?.get("data") ?: response
        return payload as? kotlinx.serialization.json.JsonArray ?: error(resources.getString(R.string.open_code_default_shell_invalid_config))
    }
    val options = rows(client.get("/config/shell", location).getOrThrow()).map { row ->
        val option = row as? kotlinx.serialization.json.JsonObject ?: error(resources.getString(R.string.open_code_default_shell_invalid_entry))
        val path = (option["path"] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content
            ?.takeIf { it.isNotBlank() } ?: error(resources.getString(R.string.open_code_default_shell_missing_path))
        val name = (option["name"] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content ?: path
        val acceptable = (option["acceptable"] as? kotlinx.serialization.json.JsonPrimitive)
            ?.takeUnless { it.isString }?.content == "true"
        OpenCodeShellChoice(path, name, acceptable)
    }.distinctBy { it.path }
    val layers = rows(client.get("/config", location).getOrThrow())
    // OpenCode 2 returns config layers from lowest to highest priority.
    val selected = layers.mapNotNull { row ->
        val info = (row as? kotlinx.serialization.json.JsonObject)?.get("info") as? kotlinx.serialization.json.JsonObject
        (info?.get("shell") as? kotlinx.serialization.json.JsonPrimitive)
            ?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
    }.lastOrNull()
    return OpenCodeShellSettings(selected, options)
}

@Composable
internal fun OpenCodeDefaultShellPanel(
    client: com.agclio.data.agent.opencode.OpenCodeBridgeClient,
    serviceReady: Boolean = true
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val runtime by remember(context) { com.agclio.data.local.RuntimeEnvironments.observeCurrent(context) }
        .collectAsStateWithLifecycle(initialValue = com.agclio.data.local.RuntimeEnvironments.current(context))
    val auth = remember(context) { com.agclio.data.preferences.AuthPreferences.getInstance(context) }
    val remote by remember(auth) { auth.observeRemoteMode() }
        .collectAsStateWithLifecycle(initialValue = com.agclio.data.preferences.AuthPreferences.currentRemoteMode)
    val endpoint by auth.agyBridgeHttpUrl.collectAsStateWithLifecycle(initialValue = com.agclio.data.preferences.AuthPreferences.currentBridgeHttpUrl)
    val scope = rememberCoroutineScope()
    var location by remember(client, runtime.id, remote, endpoint) {
        mutableStateOf<com.agclio.data.agent.opencode.OpenCodeBridgeClient.McpLocation?>(null)
    }
    var settings by remember(client, runtime.id, remote, endpoint) { mutableStateOf<OpenCodeShellSettings?>(null) }
    val pageOperation = rememberSettingsOperation(client, runtime.id, remote, endpoint)
    val busy by pageOperation.busy
    var failure by remember(client, runtime.id, remote, endpoint) { mutableStateOf<String?>(null) }

    fun runSelection(value: String?, change: Boolean) {
        val previous = location
        val previousSettings = settings
        pageOperation.launch(scope, onStart = { failure = null }) {
            try {
                val target = client.mcpLocation(null)
                if (target.isNative && !target.isNativeConnected) error(context.getString(R.string.open_code_default_shell_start_service))
                if (change) {
                    check(client.sameServer(previous, target) && previousSettings != null) { context.getString(R.string.open_code_default_shell_retry_connection) }
                    check(value == null || previousSettings.options.any { it.path == value && it.acceptable }) {
                        context.getString(R.string.open_code_default_shell_unavailable_choice)
                    }
                    client.api("PATCH", "/experimental/config", buildJsonObject {
                        put("shell", value?.let { kotlinx.serialization.json.JsonPrimitive(it) }
                            ?: kotlinx.serialization.json.JsonNull)
                    }, target).getOrThrow()
                }
                val confirmed = readOpenCodeShellSettings(client, target, context.resources)
                check(client.sameServer(target, client.mcpLocation(null))) { context.getString(R.string.open_code_default_shell_refresh_connection) }
                location = target
                settings = confirmed
                if (change && confirmed.selected != value) {
                    failure = context.getString(R.string.open_code_default_shell_effective_mismatch)
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                location = null
                settings = null
                failure = if (change) context.getString(
                    R.string.open_code_default_shell_change_unconfirmed, error.message.orEmpty()
                )
                    else error.message ?: context.getString(R.string.open_code_default_shell_unsupported)
            }
        }
    }

    LaunchedEffect(client, runtime.id, remote, endpoint, serviceReady) {
        if (serviceReady) {
            runSelection(null, false)
        } else {
            location = null
            settings = null
            failure = null
        }
    }

    SettingsSection(
        title = stringResource(R.string.open_code_default_shell_title),
        footer = stringResource(R.string.open_code_default_shell_footer)
    ) {
        DsGroupedCard {
            val hasHeaderStatus = (busy && settings == null) || failure != null
            if (hasHeaderStatus) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (busy && settings == null) DsLoadingRow(label = stringResource(R.string.open_code_default_shell_loading))
                    failure?.let { DsInlineHint(text = it, tone = DsStatusTone.WARNING) }
                }
            }
            settings?.let { current ->
                if (hasHeaderStatus) DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
                DsSettingsRow(
                    title = stringResource(R.string.open_code_default_shell_auto),
                    subtitle = if (current.selected == null) stringResource(R.string.open_code_default_shell_active) else null,
                    enabled = !busy && current.selected != null,
                    trailing = if (current.selected == null) {
                        { Icon(DsRoundedIcons.Check, contentDescription = null, tint = MaterialTheme.colorScheme.primary) }
                    } else null,
                    onClick = { runSelection(null, true) }
                )
                current.options.forEach { option ->
                    DsInsetDivider()
                    val active = current.selected == option.path
                    DsSettingsRow(
                        title = option.name,
                        subtitle = option.path,
                        enabled = !busy && option.acceptable && !active,
                        trailing = if (active) {
                            { Icon(DsRoundedIcons.Check, contentDescription = null, tint = MaterialTheme.colorScheme.primary) }
                        } else null,
                        onClick = { runSelection(option.path, true) }
                    )
                }
            }
        }
    }
}

@Composable
internal fun OpenCodeNativeImportPanel(backend: OpenCodeSessionFacade) {
    val scope = rememberCoroutineScope()
    val context = androidx.compose.ui.platform.LocalContext.current
    var nativeImportReview by remember(backend) {
        mutableStateOf<OpenCodeSessionFacade.NativeImportReview?>(null)
    }
    var nativeImportBusy by remember(backend) { mutableStateOf(false) }
    val nativeImportPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && !nativeImportBusy) {
            nativeImportBusy = true
            scope.launch {
                try {
                    val text = withContext(Dispatchers.IO) {
                        val limit = 16 * 1024 * 1024
                        val stream = context.contentResolver.openInputStream(uri) ?: error(context.getString(R.string.open_code_native_import_open_failed))
                        stream.use { input ->
                            val output = java.io.ByteArrayOutputStream()
                            val buffer = ByteArray(8192)
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val count = input.read(buffer)
                                if (count < 0) break
                                require(output.size() + count <= limit) { context.getString(R.string.open_code_native_import_too_large) }
                                output.write(buffer, 0, count)
                            }
                            output.toByteArray().toString(Charsets.UTF_8)
                        }
                    }
                    nativeImportReview = backend.prepareNativeImport(text).getOrThrow()
                } catch (failure: Exception) {
                    if (failure is kotlinx.coroutines.CancellationException) throw failure
                    openCodeSettingsToast(failure.message ?: context.getString(R.string.open_code_native_import_read_failed), ok = false)
                } finally {
                    nativeImportBusy = false
                }
            }
        }
    }

    nativeImportReview?.let { review ->
        DsConfirmDialog(
            title = stringResource(R.string.open_code_native_import_title),
            message = listOfNotNull(
                stringResource(R.string.open_code_native_import_target, review.directory,
                    review.title.ifBlank { review.id }, review.messageCount),
                review.parentId?.let { stringResource(R.string.open_code_native_import_parent, it) },
                if (review.carriesPermissions) stringResource(R.string.open_code_native_import_permissions) else null,
                stringResource(R.string.open_code_native_import_limits)
            ).joinToString("\n"),
            confirmLabel = stringResource(R.string.open_code_native_import_confirm),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            confirmEnabled = !nativeImportBusy,
            onDismiss = { nativeImportReview = null },
            onConfirm = {
                nativeImportReview = null
                if (!nativeImportBusy) {
                    nativeImportBusy = true
                    scope.launch {
                        try {
                            backend.confirmNativeImport(review).getOrThrow()
                            openCodeSettingsToast(context.getString(R.string.open_code_native_import_success))
                        } catch (failure: Exception) {
                            if (failure is kotlinx.coroutines.CancellationException) throw failure
                            openCodeSettingsToast(context.getString(R.string.open_code_native_import_unconfirmed, failure.message.orEmpty()), ok = false)
                        } finally {
                            nativeImportBusy = false
                        }
                    }
                }
            }
        )
    }

    SettingsSection(
        title = stringResource(R.string.open_code_native_import_section),
        footer = stringResource(R.string.open_code_native_import_footer)
    ) {
        DsGroupedCard {
            AgentSettingAction(
                title = stringResource(R.string.open_code_native_import_action),
                icon = DsRoundedIcons.Upload,
                enabled = !nativeImportBusy && nativeImportReview == null,
                busy = nativeImportBusy
            ) {
                nativeImportPicker.launch(arrayOf("application/json", "text/plain", "application/octet-stream"))
            }
        }
    }
}
