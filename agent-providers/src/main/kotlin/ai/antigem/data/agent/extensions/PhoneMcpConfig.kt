package ai.antigem.data.agent.extensions

import ai.antigem.data.remote.AndroidAutomationMcpPreset
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.net.URI

internal fun hasPhoneMcpBinding(config: JsonObject, name: String? = config.string("name")): Boolean {
    if (name == AndroidAutomationMcpPreset.SERVER || name == "android" || name?.startsWith("agclio_android_") == true) return true
    return listOf("serverUrl", "url", "httpUrl").any { field ->
        val uri = config.string(field)?.let { runCatching { URI(it) }.getOrNull() }
        uri?.host in setOf("127.0.0.1", "localhost", "[::1]", "::1") && uri?.path?.trimEnd('/') == "/android"
    }
}

private fun JsonObject.string(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull

/** Never offer phone connection headers to an environment that might proxy loopback. */
internal fun phoneMcpDirectLoopback(environment: Map<String, String>): Boolean {
    val exclusions = environment.filterKeys { it.equals("NO_PROXY", ignoreCase = true) }
    if (exclusions.values.any { value -> value.split(',').none { it.trim() in setOf("127.0.0.1", "*") } }) return false
    val proxies = environment.any { (key, value) ->
        key.uppercase() in setOf("HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY") && value.isNotBlank()
    }
    return !proxies || exclusions.isNotEmpty()
}
