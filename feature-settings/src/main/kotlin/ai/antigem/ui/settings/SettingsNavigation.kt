package ai.antigem.ui.settings

/** Shortcuts can be nested (automation → extensions → native plugin).
 * Only actual shortcut sources are saved; ordinary pages retain their declared parent.
 */
internal fun settingsNavigationPath(
    current: SettingsSection,
    entryRoot: SettingsSection,
    shortcutSources: List<SettingsSection> = emptyList()
): List<SettingsSection> {
    fun declaredPath(page: SettingsSection): List<SettingsSection> =
        generateSequence(page) { if (it == SettingsSection.MAIN) null else it.parent }
            .toList().asReversed()

    val path = mutableListOf<SettingsSection>(entryRoot)
    (shortcutSources + current).forEach { target ->
        val existing = path.indexOf(target)
        if (existing >= 0) {
            while (path.lastIndex > existing) path.removeAt(path.lastIndex)
        } else {
            val declared = declaredPath(target)
            val ancestor = declared.indexOf(path.last())
            if (ancestor >= 0) path.addAll(declared.drop(ancestor + 1))
            else path.add(target) // Explicit shortcut from another context, including direct chat entry.
        }
    }
    return path
}

fun providerLoginRouteFor(agent: ai.antigem.domain.model.AgentKind): SettingsSection = when (agent) {
    ai.antigem.domain.model.AgentKind.AGY -> SettingsSection.AGY_CLI
    ai.antigem.domain.model.AgentKind.CLAUDE -> SettingsSection.CLAUDE
    ai.antigem.domain.model.AgentKind.CODEX -> SettingsSection.CODEX
    ai.antigem.domain.model.AgentKind.OPENCODE -> SettingsSection.OPENCODE
    ai.antigem.domain.model.AgentKind.DSH -> SettingsSection.DSH
    else -> SettingsSection.AGENTS
}
