

package com.agclio.data.automation

import android.accessibilityservice.AccessibilityService
import android.app.ActivityOptions
import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.WindowManager
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import com.agclio.data.adb.AdbConnectManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Shared Android executor for native phone tools and the compatibility MCP endpoint.
 */
object AndroidAutomation {

    const val INSTRUCTIONS = "Phone control workflow:\n" +
        "- Start: open a known app/link directly via android_launch_app or android_open_intent (required first when the secondary display is empty); otherwise call android_get_ui_tree(compact=true).\n" +
        "- Read: use android_screenshot for visual details (pass its frame_id with image_coordinates=true for pixel taps/swipes/drags, or frame_id on android_scroll; pass include_final_screenshot=true on supported actions for one-turn visual feedback), android_get_status for display mode and screen state, android_list_apps to find package names.\n" +
        "- Act: chain same-screen steps with android_batch; use single actions for navigation, android_drag for continuous multi-step drags, and back via android_global_action(action=\"back\") or android_press_key(key=\"BACK\").\n" +
        "- Continue: reuse the latest compact snapshot and fresh element ids for the next step or batch. For continuous drag on the selected display, pass the gesture_id from down to move, up or cancel.\n" +
        "- Memory: saved app notes appear automatically on launch; use android_app_note(action=\"save\") only for reusable navigation paths, direct intents, or recurring quirks.\n" +
        "- Finish: for a final text check, pass expected_text with include_final_snapshot=false. On [screen_changed_look_again], [stale_element], [duplicate_scroll_on_frame] or [human_touch_interrupt], re-read the screen before retrying; on pause or stop, report progress to the user."

    private const val ADB_NEEDED = "Enable Shizuku in Android Automation or connect ADB."
    private val elements = ConcurrentHashMap<String, AccessibilityNodeInfo>()
    private val elementSequence = java.util.concurrent.atomic.AtomicLong()
    @Volatile private var previousSnapshot: UiSnapshot? = null
    internal val frameGuard = AutomationFrameGuard()
    internal fun forgetElements() { elements.clear(); previousSnapshot = null; frameGuard.invalidate() }
    private fun component(context: Context) = ComponentName(context, AutomationAccessibilityService::class.java)

    fun isServiceRunning(): Boolean = AutomationAccessibilityService.instance != null

    fun phoneControlReady(): Boolean = isServiceRunning() && AutomationControl.status.value.state == AutomationControl.State.READY

    fun isServiceEnabledInSettings(context: Context): Boolean {
        val enabled = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
        val c = component(context)
        return enabled.split(':').any { it.equals(c.flattenToString(), true) || it.equals(c.flattenToShortString(), true) }
    }

    fun observeServiceEnabledInSettings(context: Context): kotlinx.coroutines.flow.Flow<Boolean> {
        val app = context.applicationContext
        return observeAccessibilityGrant(app) { isServiceEnabledInSettings(app) }
    }

    fun canTakeScreenshots(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    /** Why the MCP can't be used yet, or null when it can. */
    fun notReadyMessage(context: Context): String? = when {
        isServiceRunning() -> null
        isServiceEnabledInSettings(context) -> "Android Automation's accessibility service is turned on but not running. " +
            "Ask the user to turn \"Agclio Android Automation\" off and on again in Android Settings → Accessibility, then reconnect this MCP server."
        else -> "Android Automation is not set up. Ask the user to open Agclio → Settings → Android Automation and grant the permissions there " +
            "(the Accessibility service; on Android 13+ they may first need App info → ⋮ → Allow restricted settings). Then reconnect this MCP server."
    }

    fun openAccessibilitySettings(context: Context) {
        runCatching { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    /** Turns the accessibility service on through adb, which also works when Android blocks it as a restricted setting. */
    suspend fun enableViaAdb(context: Context): Result<Unit> {
        val device = AdbConnectManager.ensureConnected() ?: return Result.failure(IllegalStateException("ADB is not connected"))
        val name = component(context).flattenToString()
        val current = AdbConnectManager.deviceShell(device, "settings get secure enabled_accessibility_services").output.trim()
        val services = current.split(':').filter { it.isNotBlank() && it != "null" }.toMutableList()
        if (services.none { it.equals(name, true) }) services += name
        AdbConnectManager.deviceShell(device, "settings put secure enabled_accessibility_services ${services.joinToString(":")}")
        AdbConnectManager.deviceShell(device, "settings put secure accessibility_enabled 1")
        return awaitAccessibilityEnabled(context)
    }

    /** Only called from the explicit Root action in Android Automation settings. */
    suspend fun enableViaRoot(context: Context): Result<Unit> {
        val result = withContext(Dispatchers.IO) {
            runCatching {
                val component = component(context)
                val services = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                    .orEmpty().split(':').filter { it.isNotBlank() && it != "null" }.toMutableList()
                if (services.none { ComponentName.unflattenFromString(it) == component }) {
                    services += component.flattenToString()
                }
                val user = android.os.Process.myUid() / 100_000
                val values = AdbConnectManager.shellQuote(services.joinToString(":"))
                val command = "/system/bin/settings --user $user put secure enabled_accessibility_services $values && " +
                    "/system/bin/settings --user $user put secure accessibility_enabled 1"
                com.agclio.data.local.RootAccessManager.runRootCommand(command, timeoutSeconds = 30L)
                    .getOrElse { failure ->
                        throw IllegalStateException(
                            "Root 授权失败或超时，请先在 Root 管理器中授予 Agclio 权限。（${failure.message ?: "unknown"}）",
                            failure,
                        )
                    }
                Unit
            }
        }
        return if (result.isSuccess) awaitAccessibilityEnabled(context) else result
    }

    suspend fun awaitAccessibilityEnabled(context: Context): Result<Unit> =
        awaitAccessibilityConnection(AutomationControl.accessibilityRunning, { isServiceEnabledInSettings(context) })

    fun tools(): JSONArray = AutomationTools.tools()

    internal fun phoneTools(): JSONArray = tools().apply {
        for (i in 0 until length()) {
            val spec = getJSONObject(i)
            val name = spec.getString("name")
            if (name == "android_get_ui_tree") spec.put("description", spec.getString("description") + "\n" + INSTRUCTIONS)
        }
    }

    // ---------------- results ----------------

    internal fun text(message: String) = JSONObject().put("content", JSONArray().put(JSONObject().put("type", "text").put("text", message)))
    internal fun error(message: String) = text(message).put("isError", true)
    private fun staleElement(id: String) = error(
        refusalMessage(PhoneRefusal.STALE_ELEMENT, "Element $id isn't in the latest UI tree (the screen changed). Call android_get_ui_tree again.")
    )

    internal fun prepareBatch(svc: AutomationAccessibilityService, args: JSONObject, epoch: Long, admitted: (() -> Boolean)?): AndroidUiBatch {
        val snapshot = previousSnapshot ?: throw GuiBatchStop("Read a compact snapshot first.")
        return AndroidUiBatch(svc, epoch, args, snapshot, admitted, { id ->
            elements[id]?.takeIf { it.refresh() && it.isVisibleToUser && AndroidUiTreeRead.ownsElement(svc, it) }
        }) { getRoot ->
            uiTree(svc, JSONObject().put("since_snapshot", snapshot.token), compact = true, checkedRoot = getRoot())
        }
    }

    // ---------------- calls ----------------

    suspend fun call(context: Context, name: String, args: JSONObject,
                     currentAutomaticRead: (() -> Boolean)? = null, admitted: (() -> Boolean)? = null,
                     binaryImage: ((ByteArray) -> Unit)? = null): JSONObject {
        notReadyMessage(context)?.let { return error(it) }
        val svc = AutomationAccessibilityService.instance ?: return error(notReadyMessage(context) ?: "Accessibility service not running")
        if (currentAutomaticRead != null && name != "android_get_ui_tree") return error("Read capability only.")
        val foregroundAdmitted = com.agclio.data.automation.background.ExperimentalPhoneAutomation.foregroundScope(admitted) ?: return error("Independent display selected; this connection cannot operate it. Use its scoped phone connection if supported; otherwise ask the user to turn off Background phone control to use the main screen. Do not substitute shell, ADB, Shizuku input or main-screen actions.")
        return try {
            AutomationControl.execute(svc, name, foregroundAdmitted) { checkActive, generation ->
                if (name == "android_batch") return@execute prepareBatch(svc, args, generation, foregroundAdmitted).execute()
                fun revoked() = error("Automatic foreground UI access is no longer authorized. Unlock the phone and check Phone Control. Do not retry here.")
                if (currentAutomaticRead != null) {
                    if (!currentAutomaticRead()) return@execute revoked()
                    if (args.optBoolean("all_windows")) return@execute error("Automatic UI reads are limited to the foreground window.")
                }
                val compact = name == "android_get_ui_tree" &&
                    (args.optBoolean("compact") || args.optString("since_snapshot").isNotBlank())
                val epoch = if (compact) {
                    if (args.optBoolean("all_windows")) return@execute error("Compact snapshots require the active window only.")
                    AutomationControl.foregroundReadGeneration(svc) ?: return@execute error("Unlock the phone before reading.")
                } else null
                val observeScreenshot = name in AutomationTools.verifiable && args.optBoolean("include_final_screenshot", false)
                val observe = name in AutomationTools.verifiable && if (args.has("include_final_snapshot")) {
                    args.optBoolean("include_final_snapshot", true)
                } else {
                    !observeScreenshot
                }
                val observeEpoch = if (observe || observeScreenshot) AutomationControl.foregroundReadGeneration(svc) else null
                val result = if (name == "android_get_ui_tree") {
                    text(uiTree(svc, args, compact))
                } else if (name == "android_wait_for") {
                    waitFor(svc, args, checkActive)
                } else if (name == "android_screenshot") {
                    phoneScreenshot(context, svc, args, binaryImage)
                } else if (name == "android_drag") {
                    runAutomationDrag(
                        args, { svc.gestureEngine }, frameGuard, { screenSize(context) },
                        svc::currentWindowGeneration, checkActive,
                        readReady = { AutomationControl.foregroundReadGeneration(svc) != null },
                        awaitIdle = { svc.awaitIdle() },
                    )
                } else dispatch(context, svc, name, args)
                if (!foregroundAdmitted() || currentAutomaticRead?.invoke() == false || (epoch != null &&
                    (AutomationControl.foregroundReadGeneration(svc) != epoch || AutomationAccessibilityService.instance !== svc))) {
                    forgetElements()
                    return@execute revoked()
                }
                val expected = args.optString("expected_text")
                if (result.optBoolean("isError")) return@execute result
                if (expected.isNotBlank() && name in AutomationTools.verifiable) {
                    val verification = waitFor(svc, JSONObject().put("text", expected), checkActive)
                    if (verification.optBoolean("isError")) {
                        return@execute error("Action dispatched, expected text not observed. Inspect the screen before retrying.")
                    }
                    result.getJSONArray("content").put(verification.getJSONArray("content").get(0))
                }
                if (observe || observeScreenshot) {
                    fun valid() = observeEpoch != null && AutomationControl.foregroundReadGeneration(svc) == observeEpoch &&
                        AutomationAccessibilityService.instance === svc && foregroundAdmitted()
                    if (observe) {
                        val tree = if (valid()) runCatching { uiTree(svc, JSONObject(), compact = true) }.getOrNull() else null
                        val feedback = if (tree != null && valid()) tree else {
                            forgetElements()
                            "Action dispatched. Foreground snapshot unavailable. Do not replay."
                        }
                        result.getJSONArray("content").put(JSONObject().put("type", "text").put("text", feedback))
                    }
                    if (observeScreenshot && valid()) {
                        val shot = try {
                            phoneScreenshot(context, svc, JSONObject(), binaryImage)
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            null
                        }
                        val shotItems = shot?.optJSONArray("content")
                        val target = result.getJSONArray("content")
                        if (shotItems != null && valid()) {
                            for (i in 0 until shotItems.length()) target.put(shotItems.get(i))
                        } else if (valid()) {
                            target.put(JSONObject().put("type", "text")
                                .put("text", "Screenshot unavailable after action; call android_screenshot to inspect."))
                        }
                    }
                }
                result
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error("$name failed: ${failure.message ?: failure.javaClass.simpleName}")
        }
    }

    private suspend fun dispatch(context: Context, svc: AutomationAccessibilityService,
                                 name: String, args: JSONObject): JSONObject {
        return when (name) {
            "android_get_status" -> status(context, svc)
            "android_get_device_info" -> text(deviceInfo(context, args.optString("sections")).toString(2))
            "android_tap" -> tap(context, svc, args)
            "android_type_text" -> typeText(svc, args)
            "android_scroll" -> scroll(context, svc, args)
            "android_swipe" -> {
                val (w, h) = screenSize(context)
                val frameId = args.optString("frame_id").ifBlank { null }
                val imgCoords = args.optBoolean("image_coordinates")
                val winGen = svc.currentWindowGeneration()
                val start = frameGuard.resolveCoordinates(
                    frameId, args.getDouble("x1").toFloat(), args.getDouble("y1").toFloat(), winGen, w, h, imgCoords,
                )
                if (start is CoordResolution.Refused) return error(start.message)
                val end = frameGuard.resolveCoordinates(
                    frameId, args.getDouble("x2").toFloat(), args.getDouble("y2").toFloat(), winGen, w, h, imgCoords,
                )
                if (end is CoordResolution.Refused) return error(end.message)
                val s = start as CoordResolution.Valid
                val e = end as CoordResolution.Valid
                val dur = args.optLong("duration_ms", 300)
                val outcome = svc.gestureEngine.swipeAwait(s.x, s.y, e.x, e.y, dur)
                if (outcome != GestureOutcome.COMPLETED) return gestureFailure(outcome, "Swipe")
                svc.awaitIdle()
                text("Swiped. ${foreground(svc)}")
            }
            "android_global_action" -> globalAction(svc, args.getString("action"))
            "android_list_apps" -> listApps(context, args.optString("filter"))
            "android_app_note" -> PhoneAppMemory.handleTool(context, args, svc.foregroundPackage)
            "android_launch_app" -> launchApp(context, svc, args)
            "android_open_intent" -> openIntent(svc, args)
            "android_press_key" -> pressKey(svc, args.getString("key"))
            "android_install_apk" -> {
                val path = args.getString("path")
                val quoted = AdbConnectManager.shellQuote(path)
                val out = if (AutomationShell.ready() && path.startsWith("/data/local/tmp/") &&
                    ".." !in path.split('/')) {
                    AutomationShell.run(context, "pm install -r $quoted", 60)?.output
                } else {
                    val d = AdbConnectManager.ensureConnected()
                        ?: return error("Provide a Shizuku-readable APK in /data/local/tmp or connect ADB for guest files.")
                    AdbConnectManager.runAdb(d, "install -r $quoted", 240).output
                }.orEmpty().trim()
                if (out.contains("Success")) text("Installed.") else error(out.ifBlank { "Install failed" })
            }
            "android_uninstall_app" -> uninstall(context, svc, args)
            "android_force_stop_app" -> {
                val pkg = packageArg(args)
                val result = AutomationShell.run(context, "am force-stop $pkg") ?: return error(ADB_NEEDED)
                if (result.code == 0) text("Force-stopped $pkg.") else error(result.output.ifBlank { "Force stop failed" })
            }
            "android_adb_shell" -> {
                val seconds = args.optInt("timeout_seconds", 30).coerceIn(1, 300)
                val result = AutomationShell.run(context, args.getString("command"), seconds) ?: return error(ADB_NEEDED)
                val out = result.output.ifBlank { "(no output)" }.take(60000)
                if (result.code == 0) text(out) else error("Exit code ${result.code}\n$out")
            }
            else -> error("Unknown tool $name")
        }
    }

    private fun packageArg(args: JSONObject): String {
        val pkg = args.getString("package").trim()
        require(Regex("^[A-Za-z0-9_.]+$").matches(pkg)) { "invalid package name \"$pkg\"" }
        return pkg
    }

    internal fun screenSize(context: Context): Pair<Int, Int> {
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        context.getSystemService(WindowManager::class.java).defaultDisplay.getRealMetrics(metrics)
        return metrics.widthPixels to metrics.heightPixels
    }

    internal fun foreground(svc: AutomationAccessibilityService): String {
        val pkg = AndroidUiTreeRead.root(svc)?.packageName ?: svc.foregroundPackage
        return "In front: ${pkg ?: "unknown"}"
    }

    private fun status(context: Context, svc: AutomationAccessibilityService): JSONObject {
        val (w, h) = screenSize(context)
        val adb = AdbConnectManager.state.value.connectedDevice
        val power = context.getSystemService(PowerManager::class.java)
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        return text(JSONObject().apply {
            put("android", "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
            put("screen_px", "${w}x$h")
            put("screen_on", power.isInteractive)
            put("locked", keyguard.isKeyguardLocked)
            put("foreground_package", AndroidUiTreeRead.root(svc)?.packageName ?: svc.foregroundPackage ?: JSONObject.NULL)
            put("foreground_activity", svc.foregroundClass ?: JSONObject.NULL)
            put("screenshots", if (canTakeScreenshots()) "yes" else if (adb != null) "via ADB" else "no (needs Android 11+, Shizuku or ADB)")
            put("adb", adb?.serial ?: "not connected")
            put("shizuku", AutomationShell.ready())
            put("window_generation", svc.currentWindowGeneration())
            put("active_drag", svc.gestureEngine.hasActiveTouch())
            put("approval", "AUTO")
        }.toString(2))
    }

    // ---------------- device info ----------------

    internal fun deviceInfo(context: Context, sections: String): JSONObject {
        val wanted = sections.split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
        fun want(name: String) = wanted.isEmpty() || name in wanted
        val gb = 1024.0 * 1024 * 1024
        fun gib(bytes: Long) = "%.2f GB".format(java.util.Locale.US, bytes / gb)
        val info = JSONObject()

        if (want("battery")) info.put("battery", JSONObject().apply {
            val intent = context.registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val bm = context.getSystemService(android.os.BatteryManager::class.java)
            val level = intent?.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = intent?.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100) ?: 100
            put("level_percent", if (level >= 0) level * 100 / scale.coerceAtLeast(1) else (bm?.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1))
            put("status", when (intent?.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1)) {
                android.os.BatteryManager.BATTERY_STATUS_CHARGING -> "charging"
                android.os.BatteryManager.BATTERY_STATUS_FULL -> "full"
                android.os.BatteryManager.BATTERY_STATUS_DISCHARGING -> "discharging"
                android.os.BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "not charging"
                else -> "unknown"
            })
            put("plugged", when (intent?.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0)) {
                android.os.BatteryManager.BATTERY_PLUGGED_AC -> "AC"
                android.os.BatteryManager.BATTERY_PLUGGED_USB -> "USB"
                android.os.BatteryManager.BATTERY_PLUGGED_WIRELESS -> "wireless"
                0 -> "unplugged"
                else -> "other"
            })
            put("health", when (intent?.getIntExtra(android.os.BatteryManager.EXTRA_HEALTH, -1)) {
                android.os.BatteryManager.BATTERY_HEALTH_GOOD -> "good"
                android.os.BatteryManager.BATTERY_HEALTH_OVERHEAT -> "overheat"
                android.os.BatteryManager.BATTERY_HEALTH_DEAD -> "dead"
                android.os.BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "over voltage"
                android.os.BatteryManager.BATTERY_HEALTH_COLD -> "cold"
                android.os.BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE -> "failure"
                else -> "unknown"
            })
            intent?.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)?.takeIf { it != Int.MIN_VALUE }?.let { put("temperature_c", it / 10.0) }
            intent?.getIntExtra(android.os.BatteryManager.EXTRA_VOLTAGE, -1)?.takeIf { it > 0 }?.let { put("voltage_mv", it) }
            intent?.getStringExtra(android.os.BatteryManager.EXTRA_TECHNOLOGY)?.let { put("technology", it) }
            bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CURRENT_NOW).takeIf { it != Int.MIN_VALUE && it != 0 }?.let { put("current_now_ua", it) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) bm.computeChargeTimeRemaining().takeIf { it > 0 }?.let { put("charge_time_remaining_min", it / 60_000) }
            put("power_save_mode", context.getSystemService(PowerManager::class.java).isPowerSaveMode)
        })

        if (want("device")) info.put("device", JSONObject().apply {
            put("manufacturer", Build.MANUFACTURER)
            put("brand", Build.BRAND)
            put("model", Build.MODEL)
            put("device", Build.DEVICE)
            put("product", Build.PRODUCT)
            put("hardware", Build.HARDWARE)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) put("soc", "${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}")
            put("android_version", Build.VERSION.RELEASE)
            put("api_level", Build.VERSION.SDK_INT)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) put("security_patch", Build.VERSION.SECURITY_PATCH)
            put("build", Build.DISPLAY)
            put("fingerprint", Build.FINGERPRINT)
            put("abis", JSONArray(Build.SUPPORTED_ABIS.toList()))
            put("cpu_cores", Runtime.getRuntime().availableProcessors())
        })

        if (want("memory")) info.put("memory", JSONObject().apply {
            val mi = android.app.ActivityManager.MemoryInfo()
            context.getSystemService(android.app.ActivityManager::class.java).getMemoryInfo(mi)
            put("ram_total", gib(mi.totalMem))
            put("ram_available", gib(mi.availMem))
            put("ram_used_percent", ((mi.totalMem - mi.availMem) * 100 / mi.totalMem.coerceAtLeast(1)).toInt())
            put("low_memory", mi.lowMemory)
        })

        if (want("storage")) info.put("storage", JSONObject().apply {
            fun stat(dir: java.io.File) = runCatching { android.os.StatFs(dir.path) }.getOrNull()?.let {
                JSONObject().put("total", gib(it.totalBytes)).put("free", gib(it.availableBytes))
                    .put("used_percent", ((it.totalBytes - it.availableBytes) * 100 / it.totalBytes.coerceAtLeast(1)).toInt())
            }
            stat(android.os.Environment.getDataDirectory())?.let { put("internal", it) }
            context.getExternalFilesDirs(null).drop(1).filterNotNull().forEachIndexed { i, dir -> stat(dir)?.let { put("sd_card_${i + 1}", it) } }
        })

        if (want("display")) info.put("display", JSONObject().apply {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            val display = context.getSystemService(WindowManager::class.java).defaultDisplay
            @Suppress("DEPRECATION")
            display.getRealMetrics(metrics)
            put("resolution_px", "${metrics.widthPixels}x${metrics.heightPixels}")
            put("density_dpi", metrics.densityDpi)
            put("refresh_rate_hz", display.refreshRate.toInt())
            put("rotation_degrees", display.rotation * 90)
            put("font_scale", context.resources.configuration.fontScale)
            put("dark_mode", (context.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES)
            runCatching { Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS) }.getOrNull()?.let { put("brightness_0_255", it) }
            runCatching { Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE) == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC }.getOrNull()?.let { put("auto_brightness", it) }
            runCatching { Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_OFF_TIMEOUT) }.getOrNull()?.let { put("screen_timeout_s", it / 1000) }
            put("screen_on", context.getSystemService(PowerManager::class.java).isInteractive)
            put("locked", context.getSystemService(KeyguardManager::class.java).isKeyguardLocked)
        })

        if (want("network")) info.put("network", JSONObject().apply {
            val cm = context.getSystemService(android.net.ConnectivityManager::class.java)
            val caps = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) cm.getNetworkCapabilities(cm.activeNetwork) else null
            put("connected", caps != null)
            if (caps != null) {
                put("type", when {
                    caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                    caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                    caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                    caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_BLUETOOTH) -> "bluetooth"
                    else -> "other"
                })
                put("vpn", caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN))
                put("internet_validated", caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED))
                put("metered", cm.isActiveNetworkMetered)
                put("down_kbps", caps.linkDownstreamBandwidthKbps)
                put("up_kbps", caps.linkUpstreamBandwidthKbps)
            }
            put("ip_addresses", JSONArray(runCatching {
                java.net.NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
                    .flatMap { nif -> nif.inetAddresses.toList().filter { !it.isLinkLocalAddress }.map { "${nif.name}: ${it.hostAddress}" } }
            }.getOrDefault(emptyList())))
            put("airplane_mode", Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) == 1)
            put("wireless_debugging", Settings.Global.getInt(context.contentResolver, "adb_wifi_enabled", 0) == 1)
        })

        if (want("audio")) info.put("audio", JSONObject().apply {
            val am = context.getSystemService(android.media.AudioManager::class.java)
            put("ringer_mode", when (am.ringerMode) {
                android.media.AudioManager.RINGER_MODE_SILENT -> "silent"
                android.media.AudioManager.RINGER_MODE_VIBRATE -> "vibrate"
                else -> "normal"
            })
            listOf(
                "media" to android.media.AudioManager.STREAM_MUSIC, "ring" to android.media.AudioManager.STREAM_RING,
                "notification" to android.media.AudioManager.STREAM_NOTIFICATION, "alarm" to android.media.AudioManager.STREAM_ALARM,
                "call" to android.media.AudioManager.STREAM_VOICE_CALL
            ).forEach { (label, stream) -> put("${label}_volume", "${am.getStreamVolume(stream)}/${am.getStreamMaxVolume(stream)}") }
            put("music_playing", am.isMusicActive)
            put("headphones_connected", if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M)
                am.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS).any {
                    it.type == android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES || it.type == android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                        it.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || it.type == android.media.AudioDeviceInfo.TYPE_USB_HEADSET
                } else am.isWiredHeadsetOn)
        })

        if (want("system")) info.put("system", JSONObject().apply {
            val nm = context.getSystemService(android.app.NotificationManager::class.java)
            put("do_not_disturb", if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M)
                nm.currentInterruptionFilter != android.app.NotificationManager.INTERRUPTION_FILTER_ALL else false)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
                put("location_enabled", context.getSystemService(android.location.LocationManager::class.java)?.isLocationEnabled == true)
            put("developer_options", Settings.Global.getInt(context.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1)
            put("locale", java.util.Locale.getDefault().toLanguageTag())
            put("time_zone", java.util.TimeZone.getDefault().id)
            put("local_time", java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", java.util.Locale.US).format(java.util.Date()))
            put("uptime", android.os.SystemClock.elapsedRealtime().let { "%dd %02dh %02dm".format(java.util.Locale.US, it / 86_400_000, it / 3_600_000 % 24, it / 60_000 % 60) })
            put("adb", AdbConnectManager.state.value.connectedDevice?.serial ?: "not connected")
        })

        if (info.length() == 0) info.put("error", "No known sections in \"$sections\". Use battery, device, memory, storage, display, network, audio, system.")
        return info
    }

    // ---------------- UI tree ----------------

    private fun uiTree(
        svc: AutomationAccessibilityService, args: JSONObject, compact: Boolean,
        checkedRoot: AccessibilityNodeInfo? = null
    ): String {
        val filter = args.optString("filter").ifBlank { null }
        val allWindows = !compact && args.optBoolean("all_windows")
        val max = args.optInt("max_elements", if (compact) 120 else 300).coerceIn(10, 2000)
        val bounds = args.optBoolean("include_bounds")
        val previous = previousSnapshot
        forgetElements()
        val read = AndroidUiTreeRead()
        val roots = if (allWindows) AndroidUiTreeRead.withMainWindows(svc) { windows ->
            windows.mapNotNull { w -> w.root?.let { "${w.title ?: it.packageName} (${windowType(w.type)})" to it } }
        }
        else listOfNotNull((checkedRoot ?: read.activeRoot(svc))?.let { "${it.packageName}" to it })
        if (roots.isEmpty()) return "No window content available (the screen may be off, or showing a secure lock screen)."
        read.rootsReady()
        val shortRows = if (compact) linkedMapOf<String, String>() else null
        val out = StringBuilder()
        var count = 0
        var truncated = false
        val rect = Rect()

        fun walk(node: AccessibilityNodeInfo, depth: Int) {
            if (!node.isVisibleToUser) return
            val label = if (node.isPassword) "" else node.text?.toString()?.trim().orEmpty()
            val desc = if (node.isPassword) "" else node.contentDescription?.toString()?.trim().orEmpty()
            val hint = if (!node.isPassword && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) node.hintText?.toString()?.trim().orEmpty() else ""
            val resId = node.viewIdResourceName?.substringAfter(":id/").orEmpty()
            val actionable = node.isClickable || node.isLongClickable || node.isEditable || node.isScrollable || node.isCheckable
            val matches = filter == null || listOf(label, desc, hint, resId).any { it.contains(filter, ignoreCase = true) }
            val inspectChild = compact && filter == null && !bounds && canLabelFromChild(node)
            val single = if (inspectChild) read.child(node, 0) else null
            val folded = if (inspectChild) buttonLabel(node, single) else null
            var childDepth = depth
            if ((actionable || label.isNotEmpty() || desc.isNotEmpty()) && matches) {
                if (count >= max) { truncated = true; return }
                count++
                val id = "e${elementSequence.incrementAndGet()}"
                elements[id] = node
                node.getBoundsInScreen(rect)
                if (shortRows != null) {
                    shortRows[id] = compactRow(node, rect, folded ?: label, desc, hint, resId, bounds)
                } else {
                    out.append("  ".repeat(depth)).append('[').append(id).append("] ").append(node.className?.toString()?.substringAfterLast('.') ?: "View")
                    if (label.isNotEmpty()) out.append(" \"").append(label.take(120).replace('\n', ' ')).append('"')
                    if (desc.isNotEmpty() && desc != label) out.append(" desc=\"").append(desc.take(120).replace('\n', ' ')).append('"')
                    if (hint.isNotEmpty() && hint != label) out.append(" hint=\"").append(hint.take(60)).append('"')
                    if (resId.isNotEmpty()) out.append(" id=").append(resId)
                    out.append(" @").append(rect.centerX()).append(',').append(rect.centerY())
                    out.append(" [").append(rect.left).append(',').append(rect.top).append(',').append(rect.right).append(',').append(rect.bottom).append(']')
                    val flags = buildList {
                        if (node.isClickable) add("clickable")
                        if (node.isLongClickable) add("long-clickable")
                        if (node.isEditable) add("editable")
                        if (node.isScrollable) add("scrollable")
                        if (node.isCheckable) add(if (node.isChecked) "checked" else "unchecked")
                        if (node.isSelected) add("selected")
                        if (node.isFocused) add("focused")
                        if (!node.isEnabled) add("disabled")
                        if (node.isPassword) add("password")
                    }
                    if (flags.isNotEmpty()) out.append(' ').append(flags.joinToString(","))
                    out.append('\n')
                }
                if (filter == null) childDepth = depth + 1
            }
            if (inspectChild) {
                if (folded == null && single != null) walk(single, childDepth)
                return
            }
            for (i in 0 until node.childCount) {
                if (truncated) return
                read.child(node, i)?.let { walk(it, childDepth) }
            }
        }

        roots.forEach { (title, root) ->
            out.append("Window: ").append(title).append('\n')
            walk(root, 1)
        }
        read.walkFinished()
        val result = if (shortRows != null) {
            val root = roots.single().second
            val scope = UiSnapshot.scope(root.windowId, root.packageName?.toString().orEmpty(), filter, max, bounds)
            val snapshot = UiSnapshot.capture(scope, shortRows, truncated, includeBounds = bounds, foldLabels = filter == null && !bounds)
            previousSnapshot = snapshot
            snapshot.render(shortRows, previous, args.optString("since_snapshot"))
        } else {
            if (count == 0) out.append(if (filter != null) "No elements match \"$filter\".\n" else "No readable elements; try android_screenshot.\n")
            if (truncated) out.append("…more elements not shown; use filter or max_elements.\n")
            out.toString()
        }
        read.report(count, truncated)
        val pkg = roots.firstOrNull()?.second?.packageName?.toString()
        return PhoneAppMemory.withNotes(svc, pkg, "main:${svc.foregroundPackage.orEmpty()}", result)
    }

    private fun windowType(type: Int) = when (type) {
        android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION -> "app"
        android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD -> "keyboard"
        android.view.accessibility.AccessibilityWindowInfo.TYPE_SYSTEM -> "system"
        android.view.accessibility.AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER -> "divider"
        else -> "other"
    }

    private fun element(svc: AutomationAccessibilityService, args: JSONObject): Pair<String?, AccessibilityNodeInfo?> {
        val id = args.optString("element_id").trim().ifBlank { null } ?: return null to null
        return id to elements[id]?.takeIf { it.refresh() && it.isVisibleToUser && AndroidUiTreeRead.ownsElement(svc, it) }
    }

    // ---------------- actions ----------------

    private suspend fun tapAt(svc: AutomationAccessibilityService, x: Float, y: Float, long: Boolean): GestureOutcome =
        svc.gestureEngine.tapAwait(x, y, longPress = long)

    internal fun gestureFailure(outcome: GestureOutcome, actionLabel: String): JSONObject =
        when (outcome) {
            GestureOutcome.INTERRUPTED -> error(refusalMessage(
                PhoneRefusal.HUMAN_TOUCH_INTERRUPT,
                "$actionLabel was interrupted by user touch or pause. Read the screen before acting again.",
            ))
            else -> error("$actionLabel was not dispatched (screen may be off/locked or another gesture is active).")
        }

    private fun verifyElementSnapshot(id: String, node: AccessibilityNodeInfo): JSONObject? {
        val snap = previousSnapshot ?: return null
        if (!snap.hasId(id)) return null
        val rawText = if (node.isPassword) "" else node.text?.toString()?.trim().orEmpty()
        val desc = if (node.isPassword) "" else node.contentDescription?.toString()?.trim().orEmpty()
        val hint = if (!node.isPassword && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) node.hintText?.toString()?.trim().orEmpty() else ""
        val folded = if (snap.foldLabels && canLabelFromChild(node)) buttonLabel(node, node.getChild(0, 0)) else null
        val line = compactRow(
            node,
            Rect().also { node.getBoundsInScreen(it) },
            folded ?: rawText,
            desc,
            hint,
            node.viewIdResourceName?.substringAfter(":id/").orEmpty(),
            snap.includeBounds,
        )
        if (!snap.matches(id, line)) {
            return error(refusalMessage(
                PhoneRefusal.STALE_ELEMENT,
                "$id changed since the last snapshot. Read android_get_ui_tree(compact=true) for fresh ids.",
            ))
        }
        return null
    }

    private suspend fun tap(context: Context, svc: AutomationAccessibilityService, args: JSONObject): JSONObject {
        val long = args.optBoolean("long_press")
        val (id, node) = element(svc, args)
        val what: String
        if (id != null) {
            node ?: return staleElement(id)
            verifyElementSnapshot(id, node)?.let { return it }
            val r = Rect().also { node.getBoundsInScreen(it) }
            val action = if (long) AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK
            val target = generateSequence(node) { it.parent }.firstOrNull { if (long) it.isLongClickable else it.isClickable }
            if (target?.performAction(action) == true) {
                svc.overlay.showPointer(r.exactCenterX(), r.exactCenterY(), pulse = true)
            } else {
                // Not clickable through accessibility (custom views, games): touch its center instead
                val outcome = tapAt(svc, r.exactCenterX(), r.exactCenterY(), long)
                if (outcome != GestureOutcome.COMPLETED) return gestureFailure(outcome, "Tap on $id")
            }
            what = id
        } else {
            if (!args.has("x") || !args.has("y")) return error("Give element_id, or x and y.")
            val (w, h) = screenSize(context)
            val resolved = frameGuard.resolveCoordinates(
                frameId = args.optString("frame_id").ifBlank { null },
                rawX = args.getDouble("x").toFloat(),
                rawY = args.getDouble("y").toFloat(),
                currentWindowGeneration = svc.currentWindowGeneration(),
                screenWidth = w,
                screenHeight = h,
                imageCoordinates = args.optBoolean("image_coordinates"),
            )
            if (resolved is CoordResolution.Refused) return error(resolved.message)
            val pt = resolved as CoordResolution.Valid
            val outcome = tapAt(svc, pt.x, pt.y, long)
            if (outcome != GestureOutcome.COMPLETED) return gestureFailure(outcome, "Tap")
            what = "${pt.x.toInt()},${pt.y.toInt()}"
        }
        svc.awaitIdle()
        return text("${if (long) "Long-pressed" else "Tapped"} $what. ${foreground(svc)}")
    }

    private suspend fun typeText(svc: AutomationAccessibilityService, args: JSONObject): JSONObject {
        val (id, node) = element(svc, args)
        if (id != null) {
            node ?: return staleElement(id)
            verifyElementSnapshot(id, node)?.let { return it }
        }
        val input = args.getString("text")
        val append = args.optBoolean("append")
        val submit = args.optBoolean("submit")
        val safeTarget = svc.resolveSafeTarget(allowSelfPackage = true)
        if (node != null && (node.isPassword || AutomationEditor.isSensitiveInputType(node.inputType))) {
            return error("Refusing to type into a password field.")
        }
        val ok = AutomationEditor.commitText(
            svc = svc,
            text = input,
            target = safeTarget,
            explicitNode = node,
            replaceExisting = !append,
            submit = submit,
        )
        if (!ok) {
            return error("No editable text field accepted text (password fields are blocked). Tap an input field first, or pass element_id.")
        }
        val note = if (submit) " Submitted." else ""
        svc.awaitIdle()
        return text("Typed.$note ${foreground(svc)}")
    }

    private suspend fun scroll(context: Context, svc: AutomationAccessibilityService, args: JSONObject): JSONObject {
        val direction = args.getString("direction").lowercase()
        val (id, node) = element(svc, args)
        if (id != null) {
            node ?: return staleElement(id)
            verifyElementSnapshot(id, node)?.let { return it }
            val scrollable = generateSequence(node) { it.parent }.firstOrNull { it.isScrollable }
                ?: return error("$id isn't inside anything scrollable. Omit element_id to swipe instead.")
            val ok = scrollable.scrollNode(direction) { AndroidUiTreeRead.ownsElement(svc, scrollable) }
            svc.awaitIdle()
            return if (ok) text("Scrolled $direction.") else error("It can't scroll $direction any further.")
        }
        val (w, h) = screenSize(context)
        val d = args.optDouble("distance", 0.5).coerceIn(0.1, 0.9).toFloat()
        // Swipe opposite to the direction of travel: to see content below, the finger moves up
        val (dx, dy) = when (direction) {
            "down" -> 0f to -h * d
            "up" -> 0f to h * d
            "right" -> -w * d to 0f
            "left" -> w * d to 0f
            else -> return error(refusalMessage(PhoneRefusal.UNSUPPORTED_ACTION, "Unknown scroll direction \"$direction\"."))
        }
        val frameId = args.optString("frame_id").ifBlank { null }
        val claim = frameGuard.claimScroll(frameId, svc.currentWindowGeneration(), w, h)
        if (claim is ScrollClaim.Refused) return error(claim.message)
        val originX = (w / 2f) - dx / 2f
        val originY = (h / 2f) - dy / 2f
        val swipe = AutomationFrameGuard.clampedScrollSwipe(originX, originY, dx, dy, w, h)
            ?: return error(refusalMessage(PhoneRefusal.OUT_OF_BOUNDS, "Unable to compute in-bounds scroll swipe."))
        val outcome = svc.gestureEngine.swipeAwait(swipe.fromX, swipe.fromY, swipe.toX, swipe.toY, 350L)
        if (outcome != GestureOutcome.COMPLETED) return gestureFailure(outcome, "Scroll swipe")
        svc.awaitIdle()
        return text("Scrolled $direction.")
    }

    private fun mainDisplayLaunchOptions(): Bundle = ActivityOptions.makeBasic()
        .setLaunchDisplayId(Display.DEFAULT_DISPLAY).toBundle()

    // performGlobalAction has no display argument. While the old secondary
    // display is still being released, do not claim a screen-specific global
    // action succeeded when Android reports another focused display.
    internal fun mainGlobalActionTargetKnown(svc: AutomationAccessibilityService): Boolean {
        if (!com.agclio.data.automation.background.ExperimentalPhoneSession.hasUnconfirmedDisplay) return true
        val displays = svc.windowsOnAllDisplays
        val focused = mutableSetOf<Int>()
        for (i in 0 until displays.size()) {
            for (window in displays.valueAt(i)) {
                if (window.isFocused) focused.add(window.displayId)
                @Suppress("DEPRECATION")
                window.recycle()
            }
        }
        return focused == setOf(Display.DEFAULT_DISPLAY)
    }

    private suspend fun globalAction(svc: AutomationAccessibilityService, action: String): JSONObject {
        val code = when (action) {
            "back" -> AccessibilityService.GLOBAL_ACTION_BACK
            "home" -> AccessibilityService.GLOBAL_ACTION_HOME
            "recents" -> AccessibilityService.GLOBAL_ACTION_RECENTS
            "notifications" -> AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" -> AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS
            "power_dialog" -> AccessibilityService.GLOBAL_ACTION_POWER_DIALOG
            "split_screen" -> AccessibilityService.GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN
            "lock_screen" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN
                else return error("lock_screen needs Android 9+")
            else -> return error("Unknown action $action")
        }
        if (!mainGlobalActionTargetKnown(svc)) return error("Android has not confirmed the main-screen focus. Tap the main screen and try again.")
        if (!svc.performGlobalAction(code)) return error("Android refused $action.")
        svc.awaitIdle()
        return text("Done: $action. ${foreground(svc)}")
    }

    private fun launchableApps(context: Context): List<Pair<String, String>> {
        val pm = context.packageManager
        @Suppress("DEPRECATION")
        return pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .map { it.loadLabel(pm).toString() to it.activityInfo.packageName }
            .distinctBy { it.second }
            .sortedBy { it.first.lowercase() }
    }

    private fun listApps(context: Context, filter: String): JSONObject {
        val apps = launchableApps(context).filter { filter.isBlank() || it.first.contains(filter, true) || it.second.contains(filter, true) }
        if (apps.isEmpty()) return text("No apps match \"$filter\".")
        return text(apps.take(500).joinToString("\n") { "${it.first} — ${it.second}" })
    }

    private suspend fun launchApp(context: Context, svc: AutomationAccessibilityService, args: JSONObject): JSONObject {
        val name = args.optString("name").trim()
        val pkg = args.optString("package").trim().ifBlank {
            if (name.isBlank()) return error("Give package or name.")
            val apps = launchableApps(context)
            (apps.firstOrNull { it.first.equals(name, true) } ?: apps.firstOrNull { it.first.contains(name, true) })?.second
                ?: return error("No app called \"$name\". Use android_list_apps to see what's installed.")
        }
        val intent = context.packageManager.getLaunchIntentForPackage(pkg)
            ?: return error("$pkg isn't installed or can't be opened.")
        // Started from the accessibility service, which Android lets open activities from the background
        svc.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), mainDisplayLaunchOptions())
        svc.awaitIdle(500, 4_000)
        return text(PhoneAppMemory.withNotes(context, pkg, "main:$pkg", "Opened $pkg. ${foreground(svc)}", force = true))
    }

    private suspend fun openIntent(svc: AutomationAccessibilityService, args: JSONObject): JSONObject {
        val intent = try { phoneActivityIntent(args) } catch (e: IllegalArgumentException) {
            return error(e.message.orEmpty())
        }
        return try {
            svc.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), mainDisplayLaunchOptions())
            svc.awaitIdle(500, 4_000)
            text("Started. ${foreground(svc)}")
        } catch (e: android.content.ActivityNotFoundException) {
            error("No app can handle that intent.")
        }
    }

    private suspend fun waitFor(svc: AutomationAccessibilityService, args: JSONObject, checkActive: () -> Unit): JSONObject {
        val timeout = args.optLong("timeout_ms", 5_000).coerceIn(100, 30_000)
        val wanted = args.optString("text").ifBlank { null }
        if (wanted == null) {
            svc.awaitIdle(500, timeout)
            return text("The screen is idle. ${foreground(svc)}")
        }
        val gone = args.optBoolean("gone")
        val matched = awaitGuiCondition(svc.uiChanges, timeout, checkActive) {
            // Text search runs in the target app. Fetch roots lazily and skip descendant prefetch.
            AndroidUiTreeRead.withMainWindows(svc) { windows ->
                var observed = false
                val found = windows.asSequence().mapNotNull { it.getRoot(0) }.any { root ->
                    observed = true
                    root.findAccessibilityNodeInfosByText(wanted).any { it.isVisibleToUser }
                }
                observed && found != gone
            }
        }
        if (matched) return text(if (gone) "\"$wanted\" is gone." else "\"$wanted\" is on screen.")
        return error("Timed out after ${timeout}ms: \"$wanted\" ${if (gone) "is still on screen" else "never appeared"}.")
    }

    private suspend fun pressKey(svc: AutomationAccessibilityService, key: String): JSONObject {
        val raw = key.trim()
        val name = raw.uppercase().removePrefix("KEYCODE_")
        if (!Regex("^[A-Za-z0-9_+]+$").matches(raw)) return error("Invalid key \"$key\".")
        val global = when (name) {
            "BACK", "4" -> AccessibilityService.GLOBAL_ACTION_BACK
            "HOME", "3" -> AccessibilityService.GLOBAL_ACTION_HOME
            "APP_SWITCH", "187" -> AccessibilityService.GLOBAL_ACTION_RECENTS
            else -> null
        }
        val handled = when {
            global != null && mainGlobalActionTargetKnown(svc) && svc.performGlobalAction(global) -> true
            AutomationEditor.sendKeyChord(svc, raw, svc.resolveSafeTarget(allowSelfPackage = true)) -> true
            else -> false
        }
        if (!handled) {
            if (!Regex("^[A-Z0-9_]+$").matches(name)) return error("Key chord \"$key\" requires a focused editor.")
            val code = if (name.all(Char::isDigit)) name else "KEYCODE_$name"
            val result = AutomationShell.run(svc, "input -d ${Display.DEFAULT_DISPLAY} keyevent $code", 15) ?: return error(ADB_NEEDED)
            if (result.code != 0) return error(result.output.ifBlank { "input keyevent failed" })
        }
        svc.awaitIdle()
        return text("Pressed $raw. ${foreground(svc)}")
    }

    private suspend fun uninstall(context: Context, svc: AutomationAccessibilityService, args: JSONObject): JSONObject {
        val pkg = packageArg(args)
        if (pkg == context.packageName) return error("Refusing to uninstall Agclio itself.")
        val keep = if (args.optBoolean("keep_data")) "-k " else ""
        AutomationShell.run(context, "pm uninstall $keep$pkg", 60)?.let { result ->
            val out = result.output.trim()
            return if (result.code == 0 && out.contains("Success")) text("Uninstalled $pkg.")
                else error(out.ifBlank { "pm uninstall failed" })
        }
        @Suppress("DEPRECATION")
        svc.startActivity(Intent(Intent.ACTION_DELETE, Uri.parse("package:$pkg")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), mainDisplayLaunchOptions())
        svc.awaitIdle(500, 3_000)
        return text("ADB isn't connected, so Android's uninstall dialog is open for $pkg. Read the UI tree and tap OK/Uninstall to confirm.")
    }
}
