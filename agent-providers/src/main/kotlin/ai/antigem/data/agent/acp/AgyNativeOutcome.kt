package ai.antigem.data.agent.acp

import kotlinx.serialization.json.*
import java.time.Instant
import kotlin.math.ceil

/** Classify only native error/result envelopes and root Stop observations. No prompt-text heuristics. */
internal enum class AgyFailureKind(val label: String) {
    QUOTA("订阅额度耗尽"), RATE_LIMIT("请求限流或资源限制"), AUTH("需要登录或重新认证"),
    PERMISSION("权限或组织策略拒绝"), MODEL("模型不可用"), CONTEXT("上下文限制"),
    SESSION("原生会话不兼容"), SERVICE("服务端异常"), CANCELLED("用户取消"),
    TOKEN_LIMIT("原生 Token 限制"), INTERRUPTED("原生回合中断"), UNKNOWN("原生执行错误")
}

internal data class AgyNativeOutcome(val kind: AgyFailureKind, val code: String? = null, val resetAt: Instant? = null) {
    fun notice(): String = buildList {
        add(kind.label)
        code?.let { add("原生代码 " + it) }
        resetAt?.let { add("原生报告恢复时间 " + it) }
        add(when (kind) {
            AgyFailureKind.AUTH -> "请核对 CLI 账号"
            AgyFailureKind.QUOTA, AgyFailureKind.RATE_LIMIT -> "请查看官方 /usage 或稍后手动继续"
            AgyFailureKind.PERMISSION -> "请核对官方 /permissions"
            AgyFailureKind.CONTEXT -> "请在当前会话核对 /context；按需手动压缩"
            AgyFailureKind.MODEL -> "请核对当前模型"
            AgyFailureKind.SESSION -> "保留当前历史，使用原生历史入口核对；不自动新建会话"
            AgyFailureKind.CANCELLED -> "不自动重发"
            else -> "请查看原生返回或终端；不自动重试"
        })
    }.joinToString(" · ")
}

internal object AgyNativeOutcomeReader {
    private val duration = Regex("""(\d+(?:\.\d+)?)(ns|us|µs|μs|ms|h|m|s)""")
    private val resetClause = Regex("""\bResets in ((?:\d+(?:\.\d+)?(?:ns|us|µs|μs|ms|h|m|s))+)(?!\w|\.\d)""")
    private val resetStamp = Regex("""\bquotaResetTimeStamp:([^\s\]]+)""")
    private val quotaReason = Regex("""\breason:\s*QUOTA_EXHAUSTED\b""")
    private fun goSeconds(value: String): Long? {
        if (value.length > 80) return null
        val parts = duration.findAll(value).toList()
        if (parts.joinToString("") { it.value } != value || parts.isEmpty()) return null
        val total = parts.sumOf {
            val number = it.groupValues[1].toDoubleOrNull() ?: return null
            number * when (it.groupValues[2]) {
                "h" -> 3600.0; "m" -> 60.0; "s" -> 1.0; "ms" -> .001
                "us", "µs", "μs" -> .000001; else -> .000000001
            }
        }
        return ceil(total).takeIf { it.isFinite() && it in 0.0..31_536_000.0 }?.toLong()
    }
    private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
    fun rpc(error: JsonElement, observedAtMs: Long): AgyNativeOutcome {
        val obj = error as? JsonObject
        val code = (obj?.get("code") as? JsonPrimitive)?.intOrNull
        if (code == -32000) return AgyNativeOutcome(AgyFailureKind.AUTH, code.toString())
        if (code == -32002) return AgyNativeOutcome(AgyFailureKind.SESSION, code.toString())
        return classify(error, observedAtMs) ?: AgyNativeOutcome(AgyFailureKind.UNKNOWN, code?.toString())
    }
    fun stop(reason: String?, error: JsonElement?, observedAtMs: Long): AgyNativeOutcome? {
        val nativeReason = reason?.trim()
        val normalized = nativeReason?.uppercase(java.util.Locale.ROOT)
        if (normalized in setOf("CANCELLED", "CANCELED", "USER_CANCELLED", "USER_CANCELED"))
            return AgyNativeOutcome(AgyFailureKind.CANCELLED)
        val reported = classify(error, observedAtMs)
        if (reported != null && reported.kind != AgyFailureKind.UNKNOWN) return reported
        // Native Hook enum names and older ACP/lowercase spellings are distinct
        // from subscription quota and context-window exhaustion.
        return when (normalized) {
            "MAX_TOKENS", "MAX_TOKEN_BUDGET_EXCEEDED" -> AgyNativeOutcome(AgyFailureKind.TOKEN_LIMIT, nativeReason)
            "MAX_TURN_REQUESTS", "MAX_INVOCATIONS", "MAX_FORCED_INVOCATIONS", "MAX_STEPS_EXCEEDED",
            "REFUSAL" -> AgyNativeOutcome(AgyFailureKind.INTERRUPTED, nativeReason)
            "ERROR", "FAILED", "TERMINAL_ERROR" -> reported ?: AgyNativeOutcome(AgyFailureKind.UNKNOWN, nativeReason)
            else -> reported
        }
    }
    private fun classify(error: JsonElement?, observedAtMs: Long): AgyNativeOutcome? {
        if (error == null || error == JsonNull || error == JsonPrimitive(false)) return null
        val fragments = mutableListOf<String>()
        val reasons = mutableSetOf<String>()
        val codes = mutableSetOf<Int>()
        val metadata = mutableListOf<JsonObject>()
        fun visit(value: JsonElement, depth: Int = 0) {
            if (depth > 6 || fragments.size > 64) return
            when (value) {
                is JsonObject -> {
                    for (key in listOf("reason", "status", "type")) {
                        value.string(key)?.let { reasons += it.trim().uppercase(java.util.Locale.ROOT) }
                    }
                    (value["code"] as? JsonPrimitive)?.intOrNull?.let { codes += it }
                    (value["metadata"] as? JsonObject)?.let { metadata += it }
                    metadata += value
                    for (key in listOf("message", "details", "error", "data", "status", "reason", "code")) value[key]?.let { visit(it, depth + 1) }
                }
                is JsonArray -> value.take(32).forEach { visit(it, depth + 1) }
                is JsonPrimitive -> if (value.isString) fragments += value.content.take(16_384)
            }
        }
        visit(error)
        val text = fragments.joinToString("\n")
        val resource = 429 in codes || "RESOURCE_EXHAUSTED" in reasons ||
            "(ResourceExhausted, HTTP 429)" in text || "RESOURCE_EXHAUSTED (code 429)" in text ||
            Regex("""\bError 429, Message:""").containsMatchIn(text)
        val explicitQuota = "QUOTA_EXHAUSTED" in reasons || quotaReason.containsMatchIn(text) ||
            (resource && resetClause.containsMatchIn(text) && Regex("""(?i)\bquota\b""").containsMatchIn(text))
        val reset = if (explicitQuota || resource) {
            (metadata.firstNotNullOfOrNull { it.string("quotaResetTimeStamp") } ?: resetStamp.find(text)?.groupValues?.get(1))
                ?.let { runCatching { Instant.parse(it) }.getOrNull() }
                ?: (metadata.firstNotNullOfOrNull { it.string("quotaResetDelay") }?.let(::goSeconds)
                    ?: metadata.firstNotNullOfOrNull { it.string("retryDelay") }?.let(::goSeconds)
                    ?: resetClause.find(text)?.groupValues?.get(1)?.let(::goSeconds))
                    ?.let { runCatching { Instant.ofEpochMilli(observedAtMs).plusSeconds(it) }.getOrNull() }
        } else null
        val kind = when {
            explicitQuota -> AgyFailureKind.QUOTA
            resource || "RATE_LIMIT_EXCEEDED" in reasons || "TOO_MANY_REQUESTS" in reasons -> AgyFailureKind.RATE_LIMIT
            401 in codes || "UNAUTHENTICATED" in reasons -> AgyFailureKind.AUTH
            403 in codes || "PERMISSION_DENIED" in reasons -> AgyFailureKind.PERMISSION
            "MODEL_NOT_FOUND" in reasons || "MODEL_UNAVAILABLE" in reasons -> AgyFailureKind.MODEL
            "CONTEXT_LENGTH_EXCEEDED" in reasons || "CONTEXT_WINDOW_EXCEEDED" in reasons -> AgyFailureKind.CONTEXT
            -32002 in codes -> AgyFailureKind.SESSION
            codes.any { it in 500..599 } || reasons.any { it in setOf("INTERNAL", "UNAVAILABLE", "DEADLINE_EXCEEDED") } -> AgyFailureKind.SERVICE
            else -> AgyFailureKind.UNKNOWN
        }
        if (text.isBlank() && reasons.isEmpty() && codes.isEmpty() && (error is JsonPrimitive || error is JsonObject && error.isEmpty() || error is JsonArray && error.isEmpty())) return null
        return AgyNativeOutcome(kind, codes.firstOrNull()?.toString(), reset)
    }
}
