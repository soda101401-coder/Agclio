package ai.antigem.ui.components

/**
 * Pure presentation-layer secret redaction for sent user messages across all agents.
 * Mirrors official DeepSeek Harness `ui-secret-mask` credential formats so API keys,
 * tokens, URL passwords, and PEM private keys are masked by default in chat bubbles
 * without altering the underlying prompt sent to backends or copied by the user.
 */
object SecretMasking {

    data class MaskResult(
        val maskedText: String,
        val secretCount: Int
    ) {
        val hasSecrets: Boolean get() = secretCount > 0
    }

    private val PEM_BLOCK_REGEX = Regex(
        """-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\s\S]*?-----END [A-Z0-9 ]*PRIVATE KEY-----"""
    )

    private val URL_CREDENTIAL_REGEX = Regex(
        """([a-z][a-z0-9+.-]*://[^\s/:@?#]+:)([^\s/@?#]+)(@)"""
    )

    private val PREFIXED_TOKEN_REGEX = Regex(
        """(?<![A-Za-z0-9_-])(""" +
            """sk-(?=[A-Za-z0-9_-]{0,255}[0-9])[A-Za-z0-9_-]{20,}|""" +
            """AIza[A-Za-z0-9_-]{35}(?![A-Za-z0-9_-])|""" +
            """gh[pousr]_[A-Za-z0-9]{36,}|""" +
            """github_pat_\w{22,}|""" +
            """glpat-[A-Za-z0-9_-]{20,}|""" +
            """npm_[A-Za-z0-9]{36,}|""" +
            """hf_[A-Za-z0-9]{30,}|""" +
            """(?:AKIA|ASIA)[A-Z0-9]{16}\b|""" +
            """LTAI[A-Za-z0-9]{12,20}\b|""" +
            """AKID[A-Za-z0-9]{28,36}\b|""" +
            """xox[abprs]-[A-Za-z0-9-]{10,}|""" +
            """(?:sk|rk)_(?:live|test)_[A-Za-z0-9]{16,}|""" +
            """whsec_[A-Za-z0-9]{24,}|""" +
            """eyJ[A-Za-z0-9_-]{8,}\.eyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}""" +
            """)"""
    )

    fun mask(text: String): MaskResult {
        if (text.length < 14) return MaskResult(text, 0)
        var count = 0
        var out = PEM_BLOCK_REGEX.replace(text) { match ->
            count++
            val header = match.value.lineSequence().firstOrNull().orEmpty()
            val footer = match.value.lineSequence().lastOrNull().orEmpty()
            "$header\n••••••••••••\n$footer"
        }
        out = URL_CREDENTIAL_REGEX.replace(out) { match ->
            count++
            "${match.groupValues[1]}••••••${match.groupValues[3]}"
        }
        out = PREFIXED_TOKEN_REGEX.replace(out) { match ->
            count++
            redactToken(match.value)
        }
        return MaskResult(maskedText = out, secretCount = count)
    }

    private fun redactToken(token: String): String {
        if (token.length <= 10) return "••••••••"
        val prefixLen = when {
            token.startsWith("github_pat_") -> 11
            token.startsWith("sk_live_") || token.startsWith("sk_test_") ||
                token.startsWith("rk_live_") || token.startsWith("rk_test_") -> 8
            token.startsWith("glpat-") || token.startsWith("whsec_") -> 6
            else -> 4
        }.coerceAtMost(token.length - 4)
        val suffix = token.takeLast(4)
        return "${token.take(prefixLen)}••••••$suffix"
    }
}
