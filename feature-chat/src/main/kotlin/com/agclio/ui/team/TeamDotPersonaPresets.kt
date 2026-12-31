package com.agclio.ui.team

import androidx.annotation.StringRes
import com.agclio.core.resources.R

/** Editable conversation-style templates, not identities, work roles, or routing directives. */
internal enum class DotPersonaPreset(@StringRes val title: Int, @StringRes val instructions: Int) {
    WARM(R.string.team_dot_persona_warm, R.string.team_dot_persona_warm_text),
    MINIMAL(R.string.team_dot_persona_minimal, R.string.team_dot_persona_minimal_text),
    STRAIGHT(R.string.team_dot_persona_straight, R.string.team_dot_persona_straight_text),
    SOCRATIC(R.string.team_dot_persona_socratic, R.string.team_dot_persona_socratic_text),
    WIT(R.string.team_dot_persona_wit, R.string.team_dot_persona_wit_text),
    ENERGETIC(R.string.team_dot_persona_energetic, R.string.team_dot_persona_energetic_text),
    PLAYFUL(R.string.team_dot_persona_playful, R.string.team_dot_persona_playful_text),
    OBSERVER(R.string.team_dot_persona_observer, R.string.team_dot_persona_observer_text),
    CURIOUS(R.string.team_dot_persona_curious, R.string.team_dot_persona_curious_text),
}

/** null means applying without losing custom text would exceed the editor limit.
 * Callers may only replace that draft after an explicit choice.
 */
internal fun personaDraftWithPreset(
    current: String,
    preset: String,
    knownTemplates: Collection<String>,
    maxChars: Int = TeamDotPreferences.MAX_MEMBER_PERSONA_CHARS,
): String? {
    if (preset.isBlank() || preset.length > maxChars) return null
    if (current.isBlank() || current in knownTemplates) return preset
    if (current == preset || current.split("\n\n").any { it == preset }) return current
    val combined = "$current\n\n$preset"
    return combined.takeIf { it.length <= maxChars }
}
