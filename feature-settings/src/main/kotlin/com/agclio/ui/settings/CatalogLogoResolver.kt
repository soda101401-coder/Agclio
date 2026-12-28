package com.agclio.ui.settings

import com.agclio.ui.components.BrandLogoResolver

/**
 * Resolves colorful official brand logos (from AGY official/partner catalogs or official website favicons)
 * for plugins and MCP servers across Claude Code, AGY, and shared MCP catalogs.
 */
internal object CatalogLogoResolver {
    fun resolve(
        name: String,
        officialLogos: Map<String, String> = emptyMap(),
        extraUrl: String? = null,
        extraCandidates: List<String> = emptyList(),
    ): String? = BrandLogoResolver.resolveUrls(
        name = name,
        officialLogos = officialLogos,
        extraUrl = extraUrl,
        extraCandidates = extraCandidates,
    ).firstOrNull()

    fun resolveUrls(
        name: String,
        officialLogos: Map<String, String> = emptyMap(),
        extraUrl: String? = null,
        extraCandidates: List<String> = emptyList(),
    ): List<String> = BrandLogoResolver.resolveUrls(
        name = name,
        officialLogos = officialLogos,
        extraUrl = extraUrl,
        extraCandidates = extraCandidates,
    )
}
