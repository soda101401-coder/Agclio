package ai.antigem.data.session

/**
 * Runtime capability gate modeled on Zed/ACP v2 + HAPI capability advertisement:
 * - Fail-open when [capabilities] has not yet been observed (`null`), so booting or legacy bridges
 *   are never blocked before the first `GET /api/v2/providers` probe completes.
 * - Fail-fast with a clear error message when [capabilities] explicitly advertises that a
 *   lifecycle operation is unsupported, or when a complete native action catalog excludes it.
 *   Missing actions in partial or older catalogs go to the native driver. This is not authorization.
 */
object ProviderCapabilityGuard {

    enum class LifecycleOperation(val label: String) {
        DELETE("delete"),
        RENAME("rename"),
        ARCHIVE("archive"),
        FORK("fork"),
        COMPACT("compact"),
        REVERT("revert"),
        STEER("steer"),
        QUEUE("queue"),
    }

    fun unsupportedReason(
        provider: ProviderId,
        capabilities: ProviderCapabilities?,
        operation: LifecycleOperation,
    ): String? {
        val caps = capabilities?.takeIf { it.provider == provider } ?: return null
        val supported = when (operation) {
            LifecycleOperation.DELETE -> caps.supportsDelete
            LifecycleOperation.RENAME -> caps.supportsRename
            LifecycleOperation.ARCHIVE -> caps.supportsArchive
            LifecycleOperation.FORK -> caps.supportsFork
            LifecycleOperation.COMPACT -> caps.supportsCompact
            LifecycleOperation.REVERT -> caps.supportsRevert
            LifecycleOperation.STEER -> caps.supportsSteer
            LifecycleOperation.QUEUE -> caps.supportsQueue
        }
        return if (supported) null else "${provider.wire} does not support ${operation.label}"
    }

    fun unsupportedNativeActionReason(
        provider: ProviderId,
        capabilities: ProviderCapabilities?,
        action: String,
    ): String? {
        val caps = capabilities?.takeIf { it.provider == provider } ?: return null
        val trimmed = action.trim()
        if (trimmed.isEmpty()) return "${provider.wire} native action cannot be empty"
        return if (!caps.nativeActionsComplete || caps.supportsNativeAction(trimmed)) {
            null
        } else {
            "${provider.wire} does not support native action '$trimmed'"
        }
    }
}
