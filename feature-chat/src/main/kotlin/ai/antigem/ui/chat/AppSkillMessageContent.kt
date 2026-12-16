package ai.antigem.ui.chat

private val appSkillIdPattern = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")

internal fun appSkillMessageBytes(id: String, preview: String): ByteArray? {
    if (!appSkillIdPattern.matches(id) || preview.isBlank() ||
        preview.any { it.isISOControl() && it !in "\r\n\t" }) return null
    return preview.toByteArray(Charsets.UTF_8).takeIf { it.size <= 32 * 1024 }
}
