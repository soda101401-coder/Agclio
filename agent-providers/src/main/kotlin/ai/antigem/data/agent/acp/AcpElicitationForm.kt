package ai.antigem.data.agent.acp

import kotlinx.serialization.json.*

private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull
private fun JsonObject.obj(key: String) = get(key) as? JsonObject
private fun JsonObject.number(key: String) = (get(key) as? JsonPrimitive)?.doubleOrNull
private fun JsonElement.stringValue() = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

data class AcpFormChoice(val value: String, val title: String, val description: String? = null)

data class AcpFormField(
    val id: String,
    val title: String,
    val description: String?,
    val type: String,
    val required: Boolean,
    val choices: List<AcpFormChoice>,
    val default: JsonElement?,
    val schema: JsonObject,
    val openCode: Boolean = false,
) {
    val custom: Boolean get() = openCode && (schema["custom"] as? JsonPrimitive)?.booleanOrNull == true
    val hidden: Boolean get() = openCode && (schema["hidden"] as? JsonPrimitive)?.booleanOrNull == true
    val externalUrl: String? get() = if (type == "external") schema.text("url") else null
    val placeholder: String? get() = if (openCode) schema.text("placeholder") else null

    fun active(answers: Map<String, JsonElement>): Boolean =
        !openCode || type == "external" || (schema["when"] as? JsonArray).orEmpty().all { raw ->
            val condition = raw as? JsonObject ?: return@all false
            val key = condition.text("key") ?: return@all false
            val actual = answers[key] ?: return@all false
            val expected = condition["value"] ?: return@all false
            fun equal(a: JsonElement, b: JsonElement): Boolean {
                if (a == b) return true
                val x = a as? JsonPrimitive ?: return false
                val y = b as? JsonPrimitive ?: return false
                return !x.isString && !y.isString && x.doubleOrNull != null && x.doubleOrNull == y.doubleOrNull
            }
            val matches = if (actual is JsonArray) actual.any { equal(it, expected) } else equal(actual, expected)
            when (condition.text("op")) {
                "eq" -> matches
                "neq" -> !matches
                else -> false
            }
        }

    fun accepts(value: JsonElement): Boolean {
        if (type == "external") return value == JsonPrimitive(true)
        if (type == "array") {
            val values = (value as? JsonArray)?.map { it.stringValue() ?: return false } ?: return false
            return values.distinct().size == values.size && (custom || values.all { v -> choices.any { it.value == v } }) &&
                (!openCode || !required || values.isNotEmpty()) &&
                values.size >= (schema.number("minItems") ?: 0.0) &&
                values.size <= (schema.number("maxItems") ?: Double.POSITIVE_INFINITY)
        }
        val primitive = value as? JsonPrimitive ?: return false
        return when (type) {
            "string" -> {
                val v = primitive.stringValue() ?: return false
                val n = if (openCode) v.length else v.codePointCount(0, v.length)
                (!openCode || !required || v.isNotEmpty()) &&
                    (custom || (choices.isEmpty() && (!openCode || !schema.containsKey("options"))) || choices.any { it.value == v }) &&
                    n >= (schema.number("minLength") ?: 0.0) &&
                    n <= (schema.number("maxLength") ?: Double.POSITIVE_INFINITY) &&
                    when (schema.text("format")) {
                        "email" -> if (openCode) Regex("""[^\s@]+@[^\s@]+\.[^\s@]+""").matches(v)
                            else v.contains('@') && !v.any(Char::isWhitespace)
                        "uri" -> runCatching { java.net.URI(v).isAbsolute }.getOrDefault(false)
                        "date" -> runCatching { java.time.LocalDate.parse(v) }.isSuccess
                        "date-time" -> runCatching { java.time.OffsetDateTime.parse(v) }.isSuccess
                        else -> true
                    }
            }
            "boolean" -> !primitive.isString && primitive.booleanOrNull != null
            "integer", "number" -> {
                val n = primitive.doubleOrNull ?: return false
                !primitive.isString && n.isFinite() && (type != "integer" || primitive.longOrNull != null) &&
                    n >= (schema.number("minimum") ?: Double.NEGATIVE_INFINITY) &&
                    n <= (schema.number("maximum") ?: Double.POSITIVE_INFINITY)
            }
            else -> false
        }
    }
}

data class AcpElicitationForm(
    val message: String,
    val fields: List<AcpFormField>,
    val title: String? = null,
    val description: String? = null,
) {
    // Walk in native field order: inactive values must not activate dependent fields.
    fun activeContent(values: Map<String, JsonElement>): JsonObject {
        val content = linkedMapOf<String, JsonElement>()
        fields.forEach { field ->
            if (field.active(content)) values[field.id]?.let { content[field.id] = it }
        }
        return JsonObject(content)
    }

    fun accepts(content: JsonObject): Boolean =
        activeContent(content) == content &&
            fields.all { field -> !field.active(content) || (content[field.id]?.let(field::accepts) ?: !field.required) }

    companion object {
        /** OpenCode native form: preserve keys, wire types and constraints, not MCP response envelopes. */
        fun fromOpenCode(title: String, fields: List<JsonObject>): AcpElicitationForm? {
            val result = fields.map { raw ->
                val id = raw.text("key") ?: return null
                val kind = raw.text("type") ?: return null
                val type = when (kind) {
                    "multiselect" -> "array"
                    "string", "boolean", "integer", "number", "external" -> kind
                    else -> return null
                }
                val choices = (raw["options"] as? JsonArray).orEmpty().map { item ->
                    val option = item as? JsonObject ?: return null
                    val value = option["value"]?.stringValue() ?: return null
                    AcpFormChoice(value, option.text("label") ?: value, option.text("description"))
                }
                val required = type == "external" || (raw["required"] as? JsonPrimitive)?.booleanOrNull == true
                val field = AcpFormField(id, raw.text("title") ?: id, raw.text("description"), type,
                    required, choices, raw["default"], raw, openCode = true)
                // Native pattern constraints use JavaScript regex semantics; the server validates them.
                // Do not execute untrusted regex on the Compose thread or silently drop valid native defaults.
                field.copy(default = field.default?.takeIf(field::accepts))
            }
            if (result.isEmpty() || result.map { it.id }.distinct().size != result.size) return null
            return AcpElicitationForm("", result, title = title)
        }

        fun parse(params: JsonObject): AcpElicitationForm? {
            if (params.text("mode") != "form") return null
            val schema = params.obj("requestedSchema") ?: return null
            if (schema.text("type") != "object") return null
            val properties = schema.obj("properties") ?: return null
            if (properties.size > 64) return null
            val required = (schema["required"] as? JsonArray).orEmpty().map { it.stringValue() ?: return null }.toSet()
            if (!properties.keys.containsAll(required)) return null
            val message = params.text("message") ?: return null
            // Form mode must never collect credentials. Do not execute agent-supplied
            // regular expressions on the UI thread; unsupported constraints fail closed.
            val secret = Regex("password|api[ _-]?key|access[ _-]?token|refresh[ _-]?token|private[ _-]?key|recovery[ _-]?code|credit[ _-]?card|密码|密钥|验证码", RegexOption.IGNORE_CASE)
            val title = schema.text("title")
            val description = schema.text("description")
            if (secret.containsMatchIn(listOfNotNull(message, title, description).joinToString(" "))) return null
            val fields = properties.map { (id, raw) ->
                val field = raw as? JsonObject ?: return null
                if (secret.containsMatchIn(listOf(id, field.text("title"), field.text("description")).joinToString(" "))) return null
                if (field.containsKey("pattern")) return null
                val type = field.text("type") ?: if (field.containsKey("oneOf")) "string" else return null
                if (type !in setOf("string", "boolean", "number", "integer", "array")) return null
                val optionSchema = if (type == "array") field.obj("items") ?: return null else field
                // Do not render an extension's unknown item type as a string choice.
                if (type == "array" && optionSchema.text("type")?.let { it != "string" } == true) return null
                val enumKey = if (type == "array") "anyOf" else "oneOf"
                val choices = when {
                    optionSchema.containsKey(enumKey) -> {
                        val list = optionSchema[enumKey] as? JsonArray ?: return null
                        list.map { item ->
                            val option = item as? JsonObject ?: return null
                            val value = option["const"]?.stringValue() ?: return null
                            AcpFormChoice(value, option.text("title") ?: value, option.text("description"))
                        }.also { if (it.isEmpty()) return null }
                    }
                    optionSchema.containsKey("enum") -> {
                        val list = optionSchema["enum"] as? JsonArray ?: return null
                        list.map { item ->
                            val value = item.stringValue() ?: return null
                            AcpFormChoice(value, value)
                        }.also { if (it.isEmpty()) return null }
                    }
                    else -> emptyList()
                }
                if (type == "array" && choices.isEmpty()) return null
                if (choices.isNotEmpty() && type !in setOf("array", "string")) return null
                if (choices.map { it.value }.distinct().size != choices.size || choices.size > 128) return null
                val item = AcpFormField(id, field.text("title") ?: id, field.text("description"), type,
                    id in required, choices, field["default"], field)
                item.copy(default = item.default?.takeIf(item::accepts))
            }
            return AcpElicitationForm(message, fields, title, description)
        }
    }
}

/** Out-of-band URL elicitation never carries form answers or credentials. */
data class AcpUrlElicitation(val id: String, val url: String, val host: String, val message: String) {
    val warning: Boolean get() = url.startsWith("http:", ignoreCase = true) ||
        host.split('.').any { it.startsWith("xn--", ignoreCase = true) }

    companion object {
        fun parse(params: JsonObject): AcpUrlElicitation? {
            if (params["mode"] != JsonPrimitive("url")) return null
            val id = params["elicitationId"]?.stringValue()?.takeIf { it.isNotBlank() } ?: return null
            val url = params["url"]?.stringValue() ?: return null
            val message = params["message"]?.stringValue() ?: return null
            val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return null
            if (uri.scheme?.lowercase() !in setOf("http", "https") || uri.rawUserInfo != null ||
                uri.host.isNullOrBlank() || uri.port !in -1..65535) return null
            return AcpUrlElicitation(id, url, checkNotNull(uri.host), message)
        }
    }
}

internal fun elicitationResult(action: String, content: JsonObject? = null) = buildJsonObject {
    put("action", action)
    if (action == "accept" && content != null) put("content", content)
}
