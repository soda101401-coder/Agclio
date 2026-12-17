@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsAdaptiveSlidingSelector
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSegmentedContent
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

private enum class McpEditMode(val label: String) {
    STDIO("Stdio"),
    SSE("SSE"),
    RAW("JSON")
}

@Composable
internal fun AddEditMcpServerDialog(
    initialSpec: ai.antigem.domain.model.McpServerSpec?,
    onDismiss: () -> Unit,
    onSave: (ai.antigem.domain.model.McpServerSpec, String?) -> Unit
) {
    val context = LocalContext.current
    var mode by remember {
        mutableStateOf(
            if (initialSpec?.serverUrl?.isNotBlank() == true) McpEditMode.SSE
            else McpEditMode.STDIO
        )
    }
    var name by remember { mutableStateOf(initialSpec?.serverName ?: "") }
    var command by remember { mutableStateOf(initialSpec?.command ?: "") }
    var argsText by remember { mutableStateOf(initialSpec?.args?.joinToString(" ") ?: "") }
    var cwdText by remember { mutableStateOf(initialSpec?.cwd ?: "") }
    var serverUrl by remember { mutableStateOf(initialSpec?.serverUrl ?: "") }
    var headersText by remember { mutableStateOf(initialSpec?.headers?.map { "${it.key}: ${it.value}" }?.joinToString("\n") ?: "") }
    var envText by remember { mutableStateOf(initialSpec?.env?.map { "${it.key}=${it.value}" }?.joinToString("\n") ?: "") }
    var validationError by remember { mutableStateOf<String?>(null) }

    fun buildJsonFromFields(): String {
        val obj = org.json.JSONObject()
        if (mode == McpEditMode.SSE || serverUrl.isNotBlank()) {
            obj.put("serverUrl", serverUrl.trim())
            val headersMap = mutableMapOf<String, String>()
            headersText.lines().forEach { line ->
                val trimmed = line.trim()
                if (trimmed.isNotBlank()) {
                    val delimiter = if (trimmed.contains(':')) ':' else if (trimmed.contains('=')) '=' else null
                    if (delimiter != null) {
                        val parts = trimmed.split(delimiter, limit = 2)
                        val k = parts[0].trim()
                        val v = parts[1].trim()
                        if (k.isNotBlank()) headersMap[k] = v
                    }
                }
            }
            if (headersMap.isNotEmpty()) {
                val hObj = org.json.JSONObject()
                headersMap.forEach { (k, v) -> hObj.put(k, v) }
                obj.put("headers", hObj)
            }
        } else {
            obj.put("command", command.trim())
            val argsList = mutableListOf<String>()
            val regex = """[^\s"']+|"([^"]*)"|'([^']*)'""".toRegex()
            regex.findAll(argsText.trim()).forEach { m ->
                val arg = m.groups[1]?.value ?: m.groups[2]?.value ?: m.value
                if (arg.isNotBlank()) argsList.add(arg)
            }
            if (argsList.isNotEmpty()) {
                val arr = org.json.JSONArray()
                argsList.forEach { arr.put(it) }
                obj.put("args", arr)
            }
            if (cwdText.trim().isNotBlank()) {
                obj.put("cwd", cwdText.trim())
            }
            val envMap = mutableMapOf<String, String>()
            envText.lines().forEach { line ->
                val parts = line.split("=", limit = 2)
                if (parts.size == 2 && parts[0].trim().isNotBlank()) {
                    envMap[parts[0].trim()] = parts[1].trim()
                }
            }
            if (envMap.isNotEmpty()) {
                val envObj = org.json.JSONObject()
                envMap.forEach { (k, v) -> envObj.put(k, v) }
                obj.put("env", envObj)
            }
        }
        if (initialSpec?.disabled == true) {
            obj.put("disabled", true)
        }
        return obj.toString(2)
    }

    fun parseFieldsFromJson(rawJson: String) {
        try {
            val obj = org.json.JSONObject(rawJson)
            val sUrl = obj.optString("serverUrl", "")
            if (sUrl.isNotBlank()) {
                serverUrl = sUrl
                val hObj = obj.optJSONObject("headers")
                if (hObj != null) {
                    val lines = mutableListOf<String>()
                    val keys = hObj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        lines.add("$k: ${hObj.optString(k)}")
                    }
                    headersText = lines.joinToString("\n")
                }
            } else {
                val cmd = obj.optString("command", "")
                if (cmd.isNotBlank()) command = cmd
                val argsArr = obj.optJSONArray("args")
                if (argsArr != null) {
                    val list = mutableListOf<String>()
                    for (i in 0 until argsArr.length()) {
                        list.add(argsArr.optString(i))
                    }
                    argsText = list.joinToString(" ")
                }
                val cwd = obj.optString("cwd", "")
                if (cwd.isNotBlank()) cwdText = cwd
                val envObj = obj.optJSONObject("env")
                if (envObj != null) {
                    val lines = mutableListOf<String>()
                    val keys = envObj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        lines.add("$k=${envObj.optString(k)}")
                    }
                    envText = lines.joinToString("\n")
                }
            }
        } catch (_: Exception) {}
    }

    var rawJsonText by remember {
        mutableStateOf(
            if (initialSpec != null) {
                val obj = org.json.JSONObject()
                if (initialSpec.serverUrl.isNotBlank()) {
                    obj.put("serverUrl", initialSpec.serverUrl)
                    if (initialSpec.headers.isNotEmpty()) {
                        val h = org.json.JSONObject()
                        initialSpec.headers.forEach { (k, v) -> h.put(k, v) }
                        obj.put("headers", h)
                    }
                } else {
                    obj.put("command", initialSpec.command)
                    if (initialSpec.args.isNotEmpty()) {
                        val arr = org.json.JSONArray()
                        initialSpec.args.forEach { arr.put(it) }
                        obj.put("args", arr)
                    }
                    if (initialSpec.cwd.isNotBlank()) obj.put("cwd", initialSpec.cwd)
                    if (initialSpec.env.isNotEmpty()) {
                        val envObj = org.json.JSONObject()
                        initialSpec.env.forEach { (k, v) -> envObj.put(k, v) }
                        obj.put("env", envObj)
                    }
                }
                if (initialSpec.disabled) obj.put("disabled", true)
                obj.toString(2)
            } else {
                """{
  "command": "npx",
  "args": [
    "-y",
    "@modelcontextprotocol/server-filesystem",
    "."
  ]
}"""
            }
        )
    }

    LaunchedEffect(initialSpec) {
        if (initialSpec != null && initialSpec.serverName.isNotBlank()) {
            try {
                val configRaw = ai.antigem.data.daemon.IdeApiClient.getMcpConfig()
                if (!configRaw.isNullOrBlank()) {
                    val cfgJson = org.json.JSONObject(configRaw)
                    val sObj = cfgJson.optJSONObject("mcpServers")?.optJSONObject(initialSpec.serverName)
                    if (sObj != null) {
                        rawJsonText = sObj.toString(2)
                    }
                }
            } catch (_: Exception) {}
        }
    }

    SettingsEditor(
        title = if (initialSpec != null && initialSpec.serverName.isNotBlank()) stringResource(R.string.settings_dialog_edit_mcp_server) else stringResource(R.string.settings_dialog_add_mcp_server),
        onSave = {
            val cleanName = name.trim()
            if (cleanName.isBlank()) {
                validationError = context.getString(R.string.review_ui_mcp_server_name_required)
                return@SettingsEditor
            }

            if (mode == McpEditMode.RAW) {
                try {
                    val sObj = org.json.JSONObject(rawJsonText)
                    val sUrl = sObj.optString("serverUrl", "").trim()
                    val sCmd = sObj.optString("command", "").trim()
                    if (sUrl.isBlank() && sCmd.isBlank()) {
                        validationError = context.getString(R.string.ordinary_mcp_json_required)
                        return@SettingsEditor
                    }
                    val isDis = sObj.optBoolean("disabled", initialSpec?.disabled ?: false)
                    val spec = ai.antigem.domain.model.McpServerSpec(
                        serverName = cleanName,
                        command = sCmd,
                        serverUrl = sUrl,
                        disabled = isDis
                    )
                    onSave(spec, rawJsonText.trim())
                } catch (e: Exception) {
                    validationError = context.getString(R.string.ordinary_mcp_json_invalid, e.message)
                    return@SettingsEditor
                }
            } else if (mode == McpEditMode.STDIO) {
                val cleanCmd = command.trim()
                if (cleanCmd.isBlank()) {
                    validationError = context.getString(R.string.review_ui_mcp_command_required)
                    return@SettingsEditor
                }
                val argsList = mutableListOf<String>()
                val regex = """[^\s"']+|"([^"]*)"|'([^']*)'""".toRegex()
                regex.findAll(argsText.trim()).forEach { m ->
                    val arg = m.groups[1]?.value ?: m.groups[2]?.value ?: m.value
                    if (arg.isNotBlank()) argsList.add(arg)
                }
                val envMap = mutableMapOf<String, String>()
                envText.lines().forEach { line ->
                    val parts = line.split("=", limit = 2)
                    if (parts.size == 2 && parts[0].trim().isNotBlank()) {
                        envMap[parts[0].trim()] = parts[1].trim()
                    }
                }
                val spec = ai.antigem.domain.model.McpServerSpec(
                    serverName = cleanName,
                    command = cleanCmd,
                    args = argsList,
                    env = envMap,
                    cwd = cwdText.trim(),
                    disabled = initialSpec?.disabled ?: false
                )
                onSave(spec, null)
            } else {
                val cleanUrl = serverUrl.trim()
                if (cleanUrl.isBlank()) {
                    validationError = context.getString(R.string.review_ui_mcp_url_required)
                    return@SettingsEditor
                }
                val headersMap = mutableMapOf<String, String>()
                headersText.lines().forEach { line ->
                    val trimmed = line.trim()
                    if (trimmed.isNotBlank()) {
                        val delimiter = if (trimmed.contains(':')) ':' else if (trimmed.contains('=')) '=' else null
                        if (delimiter != null) {
                            val parts = trimmed.split(delimiter, limit = 2)
                            val k = parts[0].trim()
                            val v = parts[1].trim()
                            if (k.isNotBlank()) headersMap[k] = v
                        }
                    }
                }
                val spec = ai.antigem.domain.model.McpServerSpec(
                    serverName = cleanName,
                    serverUrl = cleanUrl,
                    headers = headersMap,
                    disabled = initialSpec?.disabled ?: false
                )
                onSave(spec, null)
            }
        },
        onBack = onDismiss
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
        ) {
            DsAdaptiveSlidingSelector(
                style = DsSlidingSelectorStyle.HighContrast,
                options = remember { McpEditMode.entries.map { DsSegmentOption(it, it.label) } },
                selected = mode,
                onSelect = { m ->
                    if (mode != m) {
                        if (m == McpEditMode.RAW) rawJsonText = buildJsonFromFields()
                        else if (mode == McpEditMode.RAW) parseFieldsFromJson(rawJsonText)
                        mode = m
                        validationError = null
                    }
                },
                modifier = Modifier.fillMaxWidth()
            )

            DsSettingsGroup(1) {
                Box(Modifier.padding(AgclioDesign.spacing.cardPadding)) {
                    DsTextField(
                        value = name,
                        onValueChange = { name = it; validationError = null },
                        label = stringResource(R.string.settings_dialog_server_name),
                        placeholder = stringResource(R.string.ordinary_mcp_name_example),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            DsSegmentedContent(
                selected = mode,
                indexOf = { it.ordinal },
                modifier = Modifier.fillMaxWidth(),
                label = "mcp_settings_editor_mode"
            ) { currentMode ->
                when (currentMode) {
                    McpEditMode.RAW -> DsSettingsGroup(1) {
                        Column(
                            modifier = Modifier.padding(AgclioDesign.spacing.cardPadding),
                            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                        ) {
                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                            ) {
                                Text(
                                    text = stringResource(R.string.ordinary_mcp_json_configuration),
                                    modifier = Modifier.align(Alignment.CenterVertically),
                                    style = AgclioDesign.typography.rowTitle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                DsButton(
                                    text = stringResource(R.string.settings_dialog_format),
                                    modifier = Modifier.align(Alignment.CenterVertically),
                                    kind = DsButtonKind.TEXT,
                                    minHeight = 36.dp,
                                    onClick = {
                                        try {
                                            val parsed = org.json.JSONObject(rawJsonText)
                                            rawJsonText = parsed.toString(2)
                                            validationError = null
                                        } catch (e: Exception) {
                                            validationError = context.getString(R.string.ordinary_mcp_json_invalid, e.message)
                                        }
                                    }
                                )
                            }
                            DsTextField(
                                value = rawJsonText,
                                onValueChange = { rawJsonText = it; validationError = null },
                                placeholder = "{\n  \"command\": \"npx\",\n  \"args\": [...]\n}",
                                singleLine = false,
                                minLines = 6,
                                maxLines = 12,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                    McpEditMode.STDIO -> DsSettingsGroup(4) { index ->
                        Box(Modifier.padding(AgclioDesign.spacing.cardPadding)) {
                            when (index) {
                                0 -> DsTextField(
                                    value = command,
                                    onValueChange = { command = it; validationError = null },
                                    label = stringResource(R.string.settings_dialog_command),
                                    placeholder = stringResource(R.string.ordinary_mcp_command_example),
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                                1 -> DsTextField(
                                    value = argsText,
                                    onValueChange = { argsText = it },
                                    label = stringResource(R.string.settings_dialog_arguments_space_separated),
                                    placeholder = stringResource(R.string.settings_dialog_e_g_y_modelcontextprotocol_server_filesystem),
                                    singleLine = false,
                                    minLines = 2,
                                    maxLines = 4,
                                    modifier = Modifier.fillMaxWidth()
                                )
                                2 -> DsTextField(
                                    value = cwdText,
                                    onValueChange = { cwdText = it },
                                    label = stringResource(R.string.settings_dialog_working_directory_optional),
                                    placeholder = stringResource(R.string.settings_dialog_e_g_projects_my_app),
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                                else -> DsTextField(
                                    value = envText,
                                    onValueChange = { envText = it },
                                    label = stringResource(R.string.settings_dialog_environment_variables_key_value_per_line),
                                    placeholder = stringResource(R.string.settings_dialog_api_key_xyz_debug_true),
                                    singleLine = false,
                                    minLines = 2,
                                    maxLines = 4,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                    }
                    McpEditMode.SSE -> DsSettingsGroup(2) { index ->
                        Box(Modifier.padding(AgclioDesign.spacing.cardPadding)) {
                            if (index == 0) {
                                DsTextField(
                                    value = serverUrl,
                                    onValueChange = { serverUrl = it; validationError = null },
                                    label = stringResource(R.string.settings_dialog_sse_endpoint_url),
                                    placeholder = stringResource(R.string.settings_dialog_e_g_https_stitch_googleapis_com_mcp),
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            } else {
                                DsTextField(
                                    value = headersText,
                                    onValueChange = { headersText = it },
                                    label = stringResource(R.string.settings_dialog_http_headers_header_value_per_line),
                                    placeholder = stringResource(R.string.settings_dialog_x_goog_api_key_aq_ab8rn6_authorization),
                                    supportingText = stringResource(R.string.settings_dialog_set_custom_headers_like_api_keys_or),
                                    singleLine = false,
                                    minLines = 3,
                                    maxLines = 6,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                    }
                }
            }

            if (validationError != null) {
                DsHintBanner(
                    text = validationError.orEmpty(),
                    icon = DsRoundedIcons.Error,
                    tone = DsStatusTone.DANGER
                )
            }
        }
    }
}
