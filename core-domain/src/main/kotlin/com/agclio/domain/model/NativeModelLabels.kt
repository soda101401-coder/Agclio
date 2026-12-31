package com.agclio.domain.model

/** Protocol IDs are dispatch identifiers, not user-facing model names. */
fun isOpaqueNativeModelLabel(value: String): Boolean =
    value.trim().let {
        it.startsWith("MODEL_PLACEHOLDER_", ignoreCase = true) ||
            it.startsWith("PLACEHOLDER_", ignoreCase = true)
    }

/** The native catalogue owns the name. Known display aliases never replace dispatch IDs. */
fun nativeModelDisplayName(value: String?, kind: AgentKind, acpProviderId: String? = null): String? {
    val name = value?.trim()?.takeIf { it.isNotBlank() && !isOpaqueNativeModelLabel(it) } ?: return null
    return if (kind == AgentKind.AGY && acpProviderId.isNullOrBlank()) agyModelDisplayTitle(name) else name
}

fun AiModel.nativeCatalogDisplayName(kind: AgentKind, acpProviderId: String? = null): String? =
    nativeModelDisplayName(displayName, kind, acpProviderId)
        ?: nativeModelDisplayName(key, kind, acpProviderId)
        ?: nativeModelDisplayName(id, kind, acpProviderId)

/** Use only the caller's scoped native catalogue; exact ID takes precedence over exact key. */
fun resolveNativeCatalogDisplayName(
    modelId: String,
    catalog: List<AiModel>,
    kind: AgentKind,
    acpProviderId: String? = null,
): String? {
    val id = modelId.trim()
    if (id.isEmpty()) return null
    val matches = catalog.filter { it.id == id }.ifEmpty { catalog.filter { it.key == id } }
    return if (matches.isEmpty()) nativeModelDisplayName(id, kind, acpProviderId)
    else matches.map { it.nativeCatalogDisplayName(kind, acpProviderId) }.distinct().singleOrNull()
}
