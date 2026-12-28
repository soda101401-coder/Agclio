package com.agclio.data.adb

import android.app.ActivityManager
import android.app.ActivityOptions
import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.hardware.input.InputManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.Surface
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * Shizuku shell UserService owning the independent display lifecycle: display creation,
 * activity launch/resume, display-scoped key injection, and best-effort audio muting
 * with automatic restore on release or owner process death.
 */
class ShizukuBackgroundDisplayService(private val appContext: Context) : Binder() {
    private val appUid = appContext.applicationInfo.uid
    private val userId = appUid / 100_000
    private var active: OwnedDisplay? = null
    private val lock = Any()

    private class OwnedDisplay(
        val owner: IBinder,
        val ownerDeath: IBinder.DeathRecipient,
        val display: VirtualDisplay,
        val surface: Surface,
        val host: Context,
    ) {
        // Lookup hints only. Task membership and audio state are reconciled against Android.
        val launched = mutableSetOf<ComponentName>()
        val muted = mutableSetOf<String>()
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == DESTROY) {
            check(getCallingUid() == SHELL_UID || getCallingUid() == appUid)
            synchronized(lock) { releaseLocked() }
            exitProcess(0)
        }
        if (code !in CREATE..MUTE) return super.onTransact(code, data, reply, flags)
        data.enforceInterface(DESCRIPTOR)
        checkNotNull(reply)
        if (getCallingUid() != appUid || Process.myUid() != SHELL_UID) {
            throw SecurityException("Invalid background display service caller or service identity.")
        }
        val owner = requireNotNull(data.readStrongBinder())
        val identity = clearCallingIdentity()
        try {
            synchronized(lock) {
                try {
                    when (code) {
                        CREATE -> {
                            val surface = requireNotNull(data.readTypedObject(Surface.CREATOR))
                            val width = data.readInt()
                            val height = data.readInt()
                            val density = data.readInt()
                            val id = create(owner, surface, width, height, density)
                            reply.writeNoException()
                            reply.writeInt(id)
                        }
                        LAUNCH -> {
                            val displayId = data.readInt()
                            val target = requireNotNull(data.readTypedObject(ComponentName.CREATOR))
                            val current = requireOwned(owner, displayId)
                            launch(current, target)
                            reply.writeNoException()
                        }
                        CLOSE -> {
                            check(active == null || active?.owner == owner) { "Independent display ownership changed." }
                            releaseLocked()
                            reply.writeNoException()
                        }
                        KEY -> {
                            val displayId = data.readInt()
                            val keyCode = data.readInt()
                            val current = requireOwned(owner, displayId)
                            injectKey(current, keyCode)
                            reply.writeNoException()
                        }
                        MUTE -> {
                            val displayId = data.readInt()
                            val pkg = requireNotNull(data.readString())
                            val current = requireOwned(owner, displayId)
                            muteIfNotOnMain(current, pkg)
                            reply.writeNoException()
                        }
                    }
                } catch (failure: Exception) {
                    val detail = failure.message?.takeIf(String::isNotBlank) ?: failure.javaClass.simpleName
                    reply.writeException(IllegalStateException(detail))
                }
            }
        } finally {
            restoreCallingIdentity(identity)
        }
        return true
    }

    private fun requireOwned(owner: IBinder, displayId: Int): OwnedDisplay {
        val current = requireNotNull(active) { "Independent display is not running." }
        check(current.owner == owner && current.display.display.displayId == displayId) {
            "Independent display ownership changed."
        }
        return current
    }

    private fun create(owner: IBinder, surface: Surface, width: Int, height: Int, density: Int): Int {
        var virtual: VirtualDisplay? = null
        val death = IBinder.DeathRecipient { synchronized(lock) { if (active?.owner == owner) releaseLocked() } }
        var linked = false
        try {
            check(active == null) { "An independent display is already owned by this service." }
            check(surface.isValid && width > 0 && height > 0 && density > 0)
            val host = shellContext()
            check(isUnlocked(host)) { "Unlock the phone before using an independent display." }
            check(host.packageManager.hasSystemFeature(PackageManager.FEATURE_ACTIVITIES_ON_SECONDARY_DISPLAYS)) {
                "Android does not support activities on secondary displays."
            }
            // This is an existing system grant, never requested, manufactured, or bypassed.
            if (host.checkSelfPermission("android.permission.ADD_TRUSTED_DISPLAY") != PackageManager.PERMISSION_GRANTED) {
                throw SecurityException("The authorized shell does not have Android's trusted display permission.")
            }
            val policy = IndependentDisplayPolicy.resolve()
            owner.linkToDeath(death, 0)
            linked = true
            val manager = requireNotNull(host.getSystemService(DisplayManager::class.java))
            virtual = requireNotNull(manager.createVirtualDisplay(
                "Agclio-independent", width, height, density, surface, policy.creationFlags,
                object : VirtualDisplay.Callback() {
                    override fun onStopped() {
                        synchronized(lock) { if (active?.owner == owner) releaseLocked() }
                    }
                }, Handler(Looper.getMainLooper()),
            )) { "Android refused to create an independent display." }
            policy.verify(virtual.display)
            check(owner.isBinderAlive && isUnlocked(host)) { "Independent display authorization ended." }
            active = OwnedDisplay(owner, death, virtual, surface, host)
            return virtual.display.displayId
        } catch (failure: Exception) {
            // No targets have been launched before all platform isolation checks pass.
            runCatching { virtual?.release() }
            runCatching { surface.release() }
            if (linked) runCatching { owner.unlinkToDeath(death, 0) }
            throw failure
        }
    }

    private fun launch(current: OwnedDisplay, target: ComponentName) {
        val context = current.host
        check(current.owner.isBinderAlive && isUnlocked(context)) { "Independent display authorization ended." }
        check(current.display.display.isValid) { "Android removed the independent display." }
        val id = current.display.display.displayId
        val start = SystemClock.elapsedRealtime()
        muteIfNotOnMain(current, target.packageName)
        if (target in current.launched && resumeOnDisplay(context, id, target)) {
            Log.d("AndroidPhoneHost", "display=$id resumeDispatchMs=${SystemClock.elapsedRealtime() - start}")
            return
        }
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            .setComponent(target)
            .addFlags(INDEPENDENT_TASK_FLAGS)
        val canRequireNewTask = Build.VERSION.SDK_INT >= 37 &&
            context.checkSelfPermission("android.permission.REPOSITION_SELF_WINDOWS") == PackageManager.PERMISSION_GRANTED
        val options = ActivityOptions.makeBasic().setLaunchDisplayId(id)
        if (canRequireNewTask) options.setMovableTaskRequired(true)
        context.startActivity(intent, options.toBundle())
        current.launched.add(target)
        Log.d("AndroidPhoneHost", "display=$id launchDispatchMs=${SystemClock.elapsedRealtime() - start}")
    }

    private fun injectKey(current: OwnedDisplay, keyCode: Int) {
        val context = current.host
        check(current.owner.isBinderAlive && isUnlocked(context)) { "Independent display authorization ended." }
        check(current.display.display.isValid) { "Android removed the independent display." }
        val displayId = current.display.display.displayId
        check(displayId != Display.DEFAULT_DISPLAY && keyCode > KeyEvent.KEYCODE_UNKNOWN) {
            "Invalid independent display key request."
        }
        val now = SystemClock.uptimeMillis()
        val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, 0,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD)
        val up = KeyEvent(now, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, keyCode, 0, 0,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD)
        if (injectViaInputManager(down, displayId, 0) && injectViaInputManager(up, displayId, 1)) return
        check(runShell("/system/bin/input", "-d", displayId.toString(), "keyevent", keyCode.toString())) {
            "Android refused key event $keyCode on display #$displayId."
        }
    }

    private fun injectViaInputManager(event: InputEvent, displayId: Int, mode: Int): Boolean = runCatching {
        val (manager, method) = inputInjector ?: return false
        val setDisplay = setEventDisplayId ?: return false
        setDisplay.invoke(event, displayId)
        method.invoke(manager, event, mode) as? Boolean ?: false
    }.getOrDefault(false)

    private fun muteIfNotOnMain(current: OwnedDisplay, pkg: String) {
        val mainTop = topPackageOnDisplay(current.host, Display.DEFAULT_DISPLAY)
        if (mainTop != null && mainTop in current.muted) {
            setPlayAudio(current.host, mainTop, "allow")
            current.muted.remove(mainTop)
        }
        if (pkg.isBlank() || pkg == appContext.packageName || pkg == mainTop || pkg in current.muted) return
        if (setPlayAudio(current.host, pkg, "ignore")) current.muted.add(pkg)
    }

    private fun setPlayAudio(context: Context, pkg: String, mode: String): Boolean {
        if (!PACKAGE_NAME.matches(pkg)) return false
        val u = userId.toString()
        val uid = runCatching { context.packageManager.getPackageUid(pkg, 0) }.getOrNull()?.takeIf { it >= 0 }
        val pkgOk = runShell("/system/bin/cmd", "appops", "set", "--user", u, pkg, "PLAY_AUDIO", mode)
        val uidOk = uid != null &&
            runShell("/system/bin/cmd", "appops", "set", "--user", u, "--uid", uid.toString(), "PLAY_AUDIO", mode)
        return pkgOk || uidOk
    }

    private fun runShell(vararg cmd: String): Boolean = runCatching {
        val process = ProcessBuilder(*cmd)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        try {
            process.waitFor(4, TimeUnit.SECONDS) && process.exitValue() == 0
        } finally {
            process.destroyForcibly()
        }
    }.getOrDefault(false)

    @Suppress("DEPRECATION")
    private fun topPackageOnDisplay(context: Context, displayId: Int): String? {
        val manager = context.getSystemService(ActivityManager::class.java) ?: return null
        val field = taskDisplayId ?: return null
        return runCatching {
            manager.getRunningTasks(16).firstOrNull { field.getInt(it) == displayId }?.topActivity?.packageName
        }.getOrNull()
    }

    /** Read only on a return visit. A missing task observation leaves the normal launch path intact. */
    @Suppress("DEPRECATION")
    private fun resumeOnDisplay(context: Context, displayId: Int, target: ComponentName): Boolean {
        val manager = context.getSystemService(ActivityManager::class.java) ?: return false
        val field = taskDisplayId ?: return false
        val task = try {
            manager.getRunningTasks(64).firstOrNull {
                field.getInt(it) == displayId && it.taskId >= 0 &&
                    it.baseIntent.component == target && it.topActivity?.packageName == target.packageName
            }
        } catch (_: ReflectiveOperationException) {
            null
        } catch (_: RuntimeException) {
            null
        } ?: return false
        // Reorder in the existing root only. Never move a task between displays or replay dispatch.
        manager.moveTaskToFront(task.taskId, 0)
        return true
    }

    private fun shellContext(): Context {
        // The package is the real package of this running shell UID, not an impersonation.
        val manager = appContext.packageManager
        val info = manager.getApplicationInfo(SHELL_PACKAGE, 0)
        check(info.uid == Process.myUid() && info.flags and ApplicationInfo.FLAG_SYSTEM != 0 &&
            SHELL_PACKAGE in manager.getPackagesForUid(Process.myUid()).orEmpty()) {
            "Android did not verify the shell system package identity."
        }
        return appContext.createPackageContext(SHELL_PACKAGE, 0).also {
            check(it.applicationInfo.uid == Process.myUid() && it.packageName == SHELL_PACKAGE)
        }
    }

    private fun releaseLocked() {
        val current = active ?: return
        active = null
        val toRestore = current.muted.toList()
        current.muted.clear()
        toRestore.forEach { pkg -> runCatching { setPlayAudio(current.host, pkg, "allow") } }
        runCatching { current.owner.unlinkToDeath(current.ownerDeath, 0) }
        runCatching { current.display.release() }
        runCatching { current.surface.release() }
    }

    companion object {
        private val PACKAGE_NAME = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$")
        private val taskDisplayId by lazy {
            runCatching { ActivityManager.RunningTaskInfo::class.java.getField("displayId") }.getOrNull()
        }
        private val inputInjector by lazy {
            runCatching {
                val manager = runCatching {
                    Class.forName("android.hardware.input.InputManagerGlobal").getMethod("getInstance").invoke(null)
                }.getOrNull() ?: InputManager::class.java.getMethod("getInstance").invoke(null)
                val method = requireNotNull(manager).javaClass.getMethod(
                    "injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType,
                )
                manager to method
            }.getOrNull()
        }
        private val setEventDisplayId by lazy {
            runCatching { InputEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType) }.getOrNull()
        }
        internal const val INDEPENDENT_TASK_FLAGS = Intent.FLAG_ACTIVITY_NEW_TASK or
            Intent.FLAG_ACTIVITY_MULTIPLE_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
        const val DESCRIPTOR = "com.agclio.data.adb.ShizukuBackgroundDisplayService"
        const val CREATE = IBinder.FIRST_CALL_TRANSACTION
        const val LAUNCH = CREATE + 1
        const val CLOSE = CREATE + 2
        const val KEY = CREATE + 3
        const val MUTE = CREATE + 4
        private const val DESTROY = 16777115
        private const val SHELL_UID = 2000
        private const val SHELL_PACKAGE = "com.android.shell"

        internal fun isUnlocked(context: Context): Boolean =
            context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false &&
                context.getSystemService(PowerManager::class.java)?.isInteractive == true
    }
}

/** Access only ordinary process-visible named system fields; never change reflective accessibility. */
private class IndependentDisplayPolicy private constructor(
    val creationFlags: Int,
    private val requiredFlags: Int,
    private val forbiddenFlags: Int,
    private val destroyMode: Int,
    private val removeMode: java.lang.reflect.Method,
) {
    fun verify(display: Display) {
        val flags = display.flags
        check(display.isValid && display.displayId != Display.DEFAULT_DISPLAY &&
            flags and requiredFlags == requiredFlags && flags and forbiddenFlags == 0 &&
            (removeMode.invoke(display) as? Int) == destroyMode) {
            "Android did not confirm independent focus, non-secure content and task destruction on display removal."
        }
    }

    companion object {
        fun resolve(): IndependentDisplayPolicy {
            fun field(type: Class<*>, name: String) = type.getField(name).getInt(null)
            fun optField(type: Class<*>, name: String) = runCatching { field(type, name) }.getOrDefault(0)
            val manager = DisplayManager::class.java
            val display = Display::class.java
            val creation = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION or
                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
                optField(manager, "VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH") or
                field(manager, "VIRTUAL_DISPLAY_FLAG_TRUSTED") or
                field(manager, "VIRTUAL_DISPLAY_FLAG_OWN_FOCUS") or
                field(manager, "VIRTUAL_DISPLAY_FLAG_STEAL_TOP_FOCUS_DISABLED") or
                field(manager, "VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL")
            val required = Display.FLAG_PRESENTATION or field(display, "FLAG_TRUSTED") or field(display, "FLAG_OWN_FOCUS") or
                field(display, "FLAG_STEAL_TOP_FOCUS_DISABLED")
            val forbidden = Display.FLAG_SECURE or field(display, "FLAG_ALWAYS_UNLOCKED")
            return IndependentDisplayPolicy(
                creation, required, forbidden, field(display, "REMOVE_MODE_DESTROY_CONTENT"),
                display.getMethod("getRemoveMode"),
            )
        }
    }
}
