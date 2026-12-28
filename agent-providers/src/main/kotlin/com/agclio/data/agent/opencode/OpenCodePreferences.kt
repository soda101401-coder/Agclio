package com.agclio.data.agent.opencode

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Purely local display preferences. Native chat defaults belong to Rust. */
class OpenCodePreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("opencode_prefs", Context.MODE_PRIVATE)

    private val _hiddenModels = MutableStateFlow(prefs.getStringSet(KEY_HIDDEN_MODELS, null)?.toSet().orEmpty())
    /** "provider/model" ids turned off in Settings → OpenCode → Providers: left out of the model picker. */
    val hiddenModels: StateFlow<Set<String>> = _hiddenModels.asStateFlow()

    private val _hiddenProviders = MutableStateFlow(prefs.getStringSet(KEY_HIDDEN_PROVIDERS, null)?.toSet().orEmpty())
    /** Provider ids turned off: none of their models are in the picker (each model keeps its own on/off). */
    val hiddenProviders: StateFlow<Set<String>> = _hiddenProviders.asStateFlow()

    fun setHiddenModels(ids: Set<String>) {
        prefs.edit().putStringSet(KEY_HIDDEN_MODELS, ids.toSet()).apply()
        _hiddenModels.value = ids.toSet()
    }

    fun setHiddenProviders(ids: Set<String>) {
        prefs.edit().putStringSet(KEY_HIDDEN_PROVIDERS, ids.toSet()).apply()
        _hiddenProviders.value = ids.toSet()
    }

    companion object {
        private const val KEY_HIDDEN_MODELS = "hidden_models"
        private const val KEY_HIDDEN_PROVIDERS = "hidden_providers"

        /** OpenCode's own rules (its config and the agent's; most tools run without asking). */
        const val MODE_DEFAULT = "default"
        /** Ask before commands, file edits and web access; reading the project is allowed. */
        const val MODE_ASK = "ask"
        /** Allow everything without asking. */
        const val MODE_AUTO = "auto"
    }
}
