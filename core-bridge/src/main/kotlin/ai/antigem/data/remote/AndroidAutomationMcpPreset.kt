package ai.antigem.data.remote

/** App-owned Android MCP address. Provider adapters only convert it to their native config format. */
class AndroidAutomationMcpPreset private constructor(
    val url: String,
    val headers: Map<String, String>,
) {
    val name: String get() = SERVER

    fun hasOldAddress(otherUrl: String, otherHeaders: Map<String, String>): Boolean =
        otherUrl != url && isAppPreset(otherUrl, otherHeaders) &&
            otherHeaders.entries.single().let { (key, value) ->
                key.equals(DEVICE_HEADER, ignoreCase = true) && value == headers[DEVICE_HEADER]
            }

    companion object {
        const val SERVER = "android_automation_mcp"
        const val DEVICE_HEADER = "X-Device-Id"
        internal fun forManagedClient(port: Int, token: String): AndroidAutomationMcpPreset =
            AndroidAutomationMcpPreset("http://127.0.0.1:$port$PATH", mapOf(PhoneAgentMcp.HEADER to token))

        internal const val PATH = "/android"
        private val localUrl = Regex("""http://127\.0\.0\.1:[1-9][0-9]{0,4}$PATH""")

        fun isAppPreset(url: String, headers: Map<String, String>): Boolean =
            localUrl.matches(url) && headers.size == 1 && headers.entries.single().let { (key, value) ->
                key.equals(DEVICE_HEADER, ignoreCase = true) && value.length > 5
            }

        internal fun forListener(port: Int?, deviceId: String): AndroidAutomationMcpPreset? {
            if (port == null || port !in 1..65535 || deviceId.length <= 5) return null
            return AndroidAutomationMcpPreset("http://127.0.0.1:$port$PATH", mapOf(DEVICE_HEADER to deviceId))
        }
    }
}
