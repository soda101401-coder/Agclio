package ai.antigem.data.device

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log

object TerminalLauncherManager {
    // User-visible labels come from @string/agclio_terminal_name (Agclio Terminal) and @string/classic_terminal_name (Terminal).
    const val STYLE_AGCLIO_TERMINAL = "AGCLIO_TERMINAL"
    const val STYLE_CLASSIC_TERMINAL = "TERMINAL"
    private const val LEGACY_STYLE_CLASSIC_TERMINAL = "TERMUX"

    private const val TAG = "TerminalLauncherMgr"

    fun getAgclioTerminalComponent(context: Context): ComponentName =
        ComponentName(context.packageName, "ai.antigem.AgclioTerminalAlias")

    fun getClassicTermComponent(context: Context): ComponentName =
        ComponentName(context.packageName, "ai.antigem.ClassicTermAlias")

    fun getDirectActivityComponent(context: Context): ComponentName =
        ComponentName(context.packageName, "ai.antigem.TerminalActivity")

    /**
     * Inspects the Android PackageManager directly to determine if any standalone terminal launcher alias/activity is enabled.
     */
    fun isLauncherEnabled(context: Context): Boolean {
        return try {
            val pm = context.packageManager
            val agclioTerminalState = pm.getComponentEnabledSetting(getAgclioTerminalComponent(context))
            val classicState = pm.getComponentEnabledSetting(getClassicTermComponent(context))

            // both aliases are disabled in the manifest, so only an explicit "enabled" from Settings shows an icon
            // (TerminalActivity itself has no launcher entry, so it never adds one)
            val isAgclioTerminalActive = agclioTerminalState == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            val isClassicActive = classicState == PackageManager.COMPONENT_ENABLED_STATE_ENABLED

            isAgclioTerminalActive || isClassicActive
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Inspects the Android PackageManager directly to determine which style alias is active.
     */
    fun getLauncherStyle(context: Context): String {
        return try {
            val pm = context.packageManager
            val classicState = pm.getComponentEnabledSetting(getClassicTermComponent(context))
            if (classicState == PackageManager.COMPONENT_ENABLED_STATE_ENABLED) {
                STYLE_CLASSIC_TERMINAL
            } else {
                STYLE_AGCLIO_TERMINAL
            }
        } catch (_: Exception) {
            STYLE_AGCLIO_TERMINAL
        }
    }

    /**
     * Applies the launcher alias state based on user preference.
     *
     * @param context Application context
     * @param enabled Whether the standalone terminal icon should appear in launcher / app drawer
     * @param style Either [STYLE_AGCLIO_TERMINAL] or [STYLE_CLASSIC_TERMINAL]
     */
    fun applyLauncherSetting(context: Context, enabled: Boolean, style: String) {
        val pm = context.packageManager
        val agclioTerminal = getAgclioTerminalComponent(context)
        val classic = getClassicTermComponent(context)
        val direct = getDirectActivityComponent(context)

        try {
            // Ensure direct activity is not acting as a duplicate launcher if aliases exist
            try {
                val directState = pm.getComponentEnabledSetting(direct)
                if (directState != PackageManager.COMPONENT_ENABLED_STATE_DISABLED) {
                    pm.setComponentEnabledSetting(
                        direct,
                        PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                        PackageManager.DONT_KILL_APP
                    )
                }
            } catch (_: Exception) {}

            if (!enabled) {
                // Disable both aliases
                setComponentSafe(pm, agclioTerminal, PackageManager.COMPONENT_ENABLED_STATE_DISABLED)
                setComponentSafe(pm, classic, PackageManager.COMPONENT_ENABLED_STATE_DISABLED)
                Log.d(TAG, "Standalone Terminal Launcher icon disabled")
            } else {
                if (style == STYLE_CLASSIC_TERMINAL || style == LEGACY_STYLE_CLASSIC_TERMINAL) {
                    setComponentSafe(pm, agclioTerminal, PackageManager.COMPONENT_ENABLED_STATE_DISABLED)
                    setComponentSafe(pm, classic, PackageManager.COMPONENT_ENABLED_STATE_ENABLED)
                    Log.d(TAG, "Enabled classic Terminal launcher alias")
                } else {
                    setComponentSafe(pm, classic, PackageManager.COMPONENT_ENABLED_STATE_DISABLED)
                    setComponentSafe(pm, agclioTerminal, PackageManager.COMPONENT_ENABLED_STATE_ENABLED)
                    Log.d(TAG, "Enabled Agclio Terminal launcher alias")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error updating launcher component settings: ${e.message}", e)
        }
    }

    private fun setComponentSafe(pm: PackageManager, component: ComponentName, state: Int) {
        try {
            pm.setComponentEnabledSetting(component, state, PackageManager.DONT_KILL_APP)
        } catch (e: Exception) {
            Log.w(TAG, "Component ${component.shortClassName} update warning: ${e.message}")
        }
    }
}
