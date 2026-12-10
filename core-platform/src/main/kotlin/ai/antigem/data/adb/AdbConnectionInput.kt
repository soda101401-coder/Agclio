package ai.antigem.data.adb

import java.net.InetAddress

private val dnsLabel = Regex("[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?")
private val ipv6Characters = Regex("[0-9a-fA-F:.]+")

internal fun normalizeAdbConnectionHost(input: String): String? {
    val host = input.trim()
    if (host.isEmpty() || host.length > 253) return null
    if (':' in host) {
        val raw = host.removeSurrounding("[", "]")
        if (!ipv6Characters.matches(raw)) return null
        // A colon and an address-only alphabet rule out a DNS lookup.
        if (runCatching { InetAddress.getByName(raw) }.isFailure) return null
        return "[$raw]"
    }
    val literal = host.removeSuffix(".")
    val labels = literal.split('.')
    if (labels.any { !dnsLabel.matches(it) }) return null
    if (labels.size > 1 && literal.all { it == '.' || it in '0'..'9' } &&
        (labels.size != 4 || labels.any { it.toIntOrNull()?.let { octet -> octet !in 0..255 } != false })) return null
    return host
}

internal fun parseAdbConnectionPort(input: String): Int? =
    input.trim().takeIf { text -> text.isNotEmpty() && text.all { it in '0'..'9' } }
        ?.toIntOrNull()?.takeIf { it in 1..65535 }
