package com.agclio.data.appfunctions

import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure JVM validation, POSIX quoting, shell output parsing, and untrusted-output budgeting
 * for Android 16/17 AppFunctions discovery and execution.
 */
object AppFunctionMetadataParser {
    private val PACKAGE_NAME_REGEX = Regex("^[a-zA-Z0-9_]+(\\.[a-zA-Z0-9_]+)+$")

    fun isValidPackageName(value: String?): Boolean {
        if (value.isNullOrBlank() || value.length !in 3..200) return false
        return PACKAGE_NAME_REGEX.matches(value)
    }

    fun isValidFunctionId(value: String?): Boolean {
        if (value.isNullOrBlank() || value.length > 256) return false
        return value.none { it.isISOControl() || it.isWhitespace() }
    }

    fun shellSingleQuote(value: String): String =
        "'" + value.replace("'", "'\"'\"'") + "'"

    fun sanitizeSingleLine(value: String?, maxChars: Int): String {
        if (value.isNullOrBlank()) return ""
        val collapsed = value.replace(Regex("[\\r\\n\\t]+"), " ").trim()
        return if (collapsed.length <= maxChars) collapsed else collapsed.take(maxChars - 1) + "…"
    }

    /**
     * Parses output from `cmd app_function list-app-functions`, tolerating leading/trailing
     * stderr warning lines merged into the shell output buffer.
     */
    fun parseShellListOutput(rawOutput: String): List<AppFunctionDescriptor> {
        val trimmed = rawOutput.trim()
        if (trimmed.isEmpty()) return emptyList()

        val jsonText = extractJsonPayload(trimmed)
        if (jsonText != null) {
            return runCatching {
                when {
                    jsonText.startsWith("[") -> parseDescriptorArray(JSONArray(jsonText))
                    jsonText.startsWith("{") -> parseDescriptorObject(JSONObject(jsonText))
                    else -> emptyList()
                }
            }.getOrDefault(emptyList())
        }

        // Keep exact explicit function IDs and enabled flags; never reconstruct a
        // class#method identifier from a partial substring in a diagnostic line.
        val parsed = mutableListOf<AppFunctionDescriptor>()
        val pkgPattern = Regex("""(?:^|\s)(?:packageName|package_name|package)=([^\s]+)""")
        val fnPattern = Regex("""(?:^|\s)(?:functionId|functionIdentifier|function_id|function)=([^\s]+)""")
        val enabledPattern = Regex("""(?:^|\s)enabled=(true|false)(?:\s|$)""")
        for (line in trimmed.lineSequence()) {
            val pkg = pkgPattern.find(line)?.groupValues?.get(1) ?: continue
            val fnId = fnPattern.find(line)?.groupValues?.get(1) ?: continue
            if (isValidPackageName(pkg) && isValidFunctionId(fnId)) {
                parsed += AppFunctionDescriptor(packageName = pkg, functionId = fnId,
                    enabled = enabledPattern.find(line)?.groupValues?.get(1) != "false")
            }
        }
        return parsed.distinctBy { "${it.packageName}#${it.functionId}" }
    }

    fun parseShellExecuteOutput(
        packageName: String,
        functionId: String,
        rawOutput: String,
        exitCode: Int
    ): AppFunctionExecutionResult {
        val trimmed = rawOutput.trim()
        val jsonText = extractJsonPayload(trimmed)
        if (exitCode != 0) {
            val msg = sanitizeSingleLine(trimmed.ifEmpty { "Shell command failed (exit $exitCode)" }, 512)
            return AppFunctionExecutionResult(
                success = false,
                packageName = packageName,
                functionId = functionId,
                errorCode = "SHELL_EXEC_FAILED",
                errorMessage = msg,
                transport = "shell"
            )
        }
        if (jsonText != null) {
            val parsedObj = runCatching { JSONObject(jsonText) }.getOrNull()
            if (parsedObj != null) {
                val errCode = parsedObj.optString("errorCode").takeIf { it.isNotBlank() }
                    ?: parsedObj.optString("error_code").takeIf { it.isNotBlank() }
                if (errCode != null) {
                    return AppFunctionExecutionResult(
                        success = false,
                        packageName = packageName,
                        functionId = functionId,
                        errorCode = errCode,
                        errorMessage = sanitizeSingleLine(
                            parsedObj.optString("errorMessage").ifBlank { parsedObj.optString("error") },
                            512
                        ),
                        transport = "shell"
                    )
                }
                val returnVal = parsedObj.opt("returnValue") ?: parsedObj.opt("result") ?: parsedObj
                val (clamped, truncated) = clampValue(returnVal)
                return AppFunctionExecutionResult(
                    success = true,
                    packageName = packageName,
                    functionId = functionId,
                    data = clamped,
                    truncated = truncated,
                    transport = "shell"
                )
            }
        }
        return AppFunctionExecutionResult(
            success = false,
            packageName = packageName,
            functionId = functionId,
            errorCode = "SHELL_RECEIPT_UNCONFIRMED",
            errorMessage = sanitizeSingleLine(trimmed.ifEmpty { "Missing AppFunction result" }, 400) + " (outcome unconfirmed; do not replay)",
            transport = "shell"
        )
    }

    fun formatListJson(
        items: List<AppFunctionDescriptor>,
        packageFilter: String?,
        functionFilter: String?,
        query: String?
    ): JSONObject {
        val filtered = items.filter { item ->
            val matchPkg = packageFilter.isNullOrBlank() || item.packageName.equals(packageFilter, ignoreCase = true)
            val matchFn = functionFilter.isNullOrBlank() || item.functionId.contains(functionFilter, ignoreCase = true)
            val matchQuery = query.isNullOrBlank() ||
                item.functionId.contains(query, ignoreCase = true) ||
                item.displayName.contains(query, ignoreCase = true) ||
                item.description.contains(query, ignoreCase = true) ||
                item.packageName.contains(query, ignoreCase = true)
            matchPkg && matchFn && matchQuery
        }

        val capped = filtered.take(AppFunctionLimits.MAX_LIST_RESULTS)
        val includeSchema = !packageFilter.isNullOrBlank() ||
            !functionFilter.isNullOrBlank() ||
            capped.size <= AppFunctionLimits.MAX_SCHEMA_AUTO_INCLUDE

        val array = JSONArray()
        var budgetBytes = 0
        var truncated = filtered.size > capped.size

        for (item in capped) {
            val obj = JSONObject()
                .put("package_name", item.packageName)
                .put("function_id", item.functionId)
                .put("enabled", item.enabled)
            if (item.displayName.isNotBlank()) obj.put("display_name", sanitizeSingleLine(item.displayName, 120))
            if (item.appLabel.isNotBlank()) obj.put("app_label", sanitizeSingleLine(item.appLabel, AppFunctionLimits.MAX_APP_LABEL_CHARS))
            if (item.description.isNotBlank()) obj.put("description", sanitizeSingleLine(item.description, AppFunctionLimits.MAX_FUNCTION_DESC_CHARS))
            if (includeSchema && item.parameters.isNotEmpty()) {
                val paramsArr = JSONArray()
                for (param in item.parameters.take(24)) {
                    paramsArr.put(
                        JSONObject()
                            .put("name", param.name)
                            .put("type", param.type)
                            .put("required", param.required)
                            .apply {
                                if (param.description.isNotBlank()) {
                                    put("description", sanitizeSingleLine(param.description, 200))
                                }
                            }
                    )
                }
                obj.put("parameters", paramsArr)
            } else if (!includeSchema && item.parameters.isNotEmpty()) {
                obj.put("schema_omitted", true)
            }
            val size = obj.toString().toByteArray(Charsets.UTF_8).size
            if (budgetBytes + size > AppFunctionLimits.MAX_RESPONSE_BYTES) {
                truncated = true
                break
            }
            budgetBytes += size
            array.put(obj)
        }

        return JSONObject()
            .put("source_role", AppFunctionLimits.SOURCE_ROLE_METADATA)
            .put("count", array.length())
            .put("total_matched", filtered.size)
            .put("truncated", truncated)
            .put("functions", array)
    }

    fun formatExecuteJson(result: AppFunctionExecutionResult): JSONObject {
        val obj = JSONObject()
            .put("source_role", AppFunctionLimits.SOURCE_ROLE_OUTPUT)
            .put("success", result.success)
            .put("package_name", result.packageName)
            .put("function_id", result.functionId)
            .put("transport", result.transport)
            .put("truncated", result.truncated)
        if (result.success) {
            obj.put("result", result.data ?: JSONObject.NULL)
        } else {
            obj.put("error_code", result.errorCode ?: "APP_FUNCTION_ERROR")
            obj.put("error", result.errorMessage ?: "AppFunction execution failed")
        }
        return obj
    }

    private fun extractJsonPayload(text: String): String? {
        val objIdx = text.indexOf('{')
        val arrIdx = text.indexOf('[')
        val start = listOf(objIdx, arrIdx).filter { it >= 0 }.minOrNull() ?: return null
        val closing = if (text[start] == '{') '}' else ']'
        val end = text.lastIndexOf(closing)
        if (end <= start) return null
        return text.substring(start, end + 1).trim()
    }

    private fun parseDescriptorObject(root: JSONObject): List<AppFunctionDescriptor> {
        val listKey = listOf("functions", "appFunctions", "items", "metadata")
            .firstOrNull { root.optJSONArray(it) != null }
        if (listKey != null) {
            return parseDescriptorArray(root.getJSONArray(listKey))
        }
        val single = parseSingleDescriptor(root)
        return if (single != null) listOf(single) else emptyList()
    }

    private fun parseDescriptorArray(arr: JSONArray): List<AppFunctionDescriptor> {
        val out = mutableListOf<AppFunctionDescriptor>()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            parseSingleDescriptor(item)?.let(out::add)
        }
        return out
    }

    private fun parseSingleDescriptor(obj: JSONObject): AppFunctionDescriptor? {
        val pkg = firstString(obj, "packageName", "package_name", "package") ?: return null
        val fnId = firstString(obj, "functionId", "functionIdentifier", "function_id", "id") ?: return null
        if (!isValidPackageName(pkg) || !isValidFunctionId(fnId)) return null
        val params = mutableListOf<AppFunctionParameterSpec>()
        val rawParams = obj.optJSONArray("parameters")
        if (rawParams != null) {
            for (i in 0 until rawParams.length()) {
                val p = rawParams.optJSONObject(i) ?: continue
                val name = firstString(p, "name") ?: continue
                val type = firstString(p, "type", "dataType") ?: "string"
                params += AppFunctionParameterSpec(
                    name = name,
                    type = type,
                    description = firstString(p, "description").orEmpty(),
                    required = p.optBoolean("isRequired", p.optBoolean("required", false))
                )
            }
        }
        return AppFunctionDescriptor(
            packageName = pkg,
            functionId = fnId,
            displayName = firstString(obj, "displayName", "display_name", "name").orEmpty(),
            description = firstString(obj, "description").orEmpty(),
            appLabel = firstString(obj, "appLabel", "app_label").orEmpty(),
            enabled = obj.optBoolean("enabled", obj.optBoolean("enabledByDefault", true)),
            parameters = params
        )
    }

    private fun firstString(obj: JSONObject, vararg keys: String): String? {
        for (key in keys) {
            val v = obj.opt(key)
            when (v) {
                is String -> if (v.isNotBlank()) return v.trim()
                is JSONArray -> if (v.length() == 1 && v.opt(0) is String) {
                    val s = v.optString(0).trim()
                    if (s.isNotBlank()) return s
                }
            }
        }
        return null
    }

    private fun clampString(raw: String): Pair<String, Boolean> {
        if (raw.length <= AppFunctionLimits.MAX_EXEC_RESULT_CHARS) return raw to false
        return (raw.take(AppFunctionLimits.MAX_EXEC_RESULT_CHARS) + "…[truncated]") to true
    }

    private fun clampValue(value: Any): Pair<Any, Boolean> {
        val serialized = value.toString()
        if (serialized.toByteArray(Charsets.UTF_8).size <= AppFunctionLimits.MAX_RESPONSE_BYTES - 4096) {
            return value to false
        }
        return clampString(serialized)
    }
}
