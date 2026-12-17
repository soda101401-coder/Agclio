package ai.antigem.ui.chat

import ai.antigem.data.agent.paseo.PaseoProvider

internal fun paseoDraftSwitchTarget(
    target: String?,
    enabled: Boolean,
    catalogReady: Boolean,
    providers: List<PaseoProvider>,
): String? {
    if (!enabled || target == null) return null
    return target.takeIf { !catalogReady || providers.any { it.id == target && it.available } }
}
