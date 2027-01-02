package com.agclio.data.adb

import android.app.ActivityManager
import android.app.AppOpsManager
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
import android.view.MotionEvent
import android.view.Surface
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * Shizuku shell UserService owning the independent display lifecycle: display creation,
 * activity launch/resume, display-scoped key injection, and optional async audio muting.
 */
class ShizukuBackgroundDisplayService(private val appContext: Context) : Binder() {
    private val appUid = appContext.applicationInfo.uid
    private val userId = appUid / 100_000
    @Volatile private var active: OwnedDisplay? = null
    @Volatile private var audioHost: Context? = null
    private var journalOwner: IBinder? = null
    private var journalReady = false
    private val audioLedger = DisplayAudioMuteLedger(
        read = { target -> audioHost?.let { readPlayAudio(it, target) } },
        write = { target, scope, mode -> audioHost?.let { writePlayAudio(it, target, scope, mode) } },
        replaced = { target -> audioHost?.let { resolveAudioTarget(it, target.packageName) }?.let { it != target } == true },
        persist = { records -> journalReady && journalOwner?.let { DisplayAudioJournal.save(it, records) } == true },
    )
    private val lock = Any()
    private val audioExecutor = Executors.newSingleThreadExecutor {
        Thread(it, "agclio-display-audio").apply { isDaemon = true }
    }

    private class OwnedDisplay(
        val owner: IBinder,
        val ownerDeath: IBinder.DeathRecipient,
        val display: VirtualDisplay,
        val surface: Surface,
        val host: Context,
        @Volatile var muteEnabled: Boolean,
    ) {
        val audioOwner = Any()
        val foregroundPending = mutableSetOf<String>()
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == DESTROY) {
            check(getCallingUid() == SHELL_UID || getCallingUid() == appUid)
            synchronized(lock) { releaseLocked(syncRestoreAudio = true) }
            exitProcess(0)
        }
        if (code !in CREATE..SWIPE || code == CREATE + 1) return super.onTransact(code, data, reply, flags)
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
                            val muteAudio = data.dataAvail() >= 4 && data.readInt() != 0
                            val id = create(owner, surface, width, height, density, muteAudio)
                            reply.writeNoException()
                            reply.writeInt(id)
                        }
                        RESUME -> {
                            val current = requireOwned(owner, data.readInt())
                            val target = requireNotNull(data.readTypedObject(ComponentName.CREATOR))
                            verifyOwnerUnlocked(owner)
                            check(current.display.display.isValid) { "Android removed the independent display." }
                            val resumed = resumeOnDisplay(current.host, current.display.display.displayId, target)
                            reply.writeNoException()
                            reply.writeInt(if (resumed) 1 else 0)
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
                        TAP -> {
                            val displayId = data.readInt()
                            val x = data.readFloat()
                            val y = data.readFloat()
                            val longPress = data.readInt() != 0
                            val doubleTap = data.readInt() != 0
                            val current = requireOwned(owner, displayId)
                            val dispatched = injectTap(current, x, y, longPress, doubleTap)
                            reply.writeNoException()
                            reply.writeInt(if (dispatched) 1 else 0)
                        }
                        SWIPE -> {
                            val displayId = data.readInt()
                            val x1 = data.readFloat()
                            val y1 = data.readFloat()
                            val x2 = data.readFloat()
                            val y2 = data.readFloat()
                            val durationMs = data.readLong()
                            val current = requireOwned(owner, displayId)
                            val dispatched = injectSwipe(current, x1, y1, x2, y2, durationMs)
                            reply.writeNoException()
                            reply.writeInt(if (dispatched) 1 else 0)
                        }
                        FOREGROUND -> {
                            val current = requireOwned(owner, data.readInt())
                            val observedPackage = data.readString().orEmpty()
                            // Keep distinct foreground transitions, but never queue the same
                            // event while its actual compensation is still running.
                            if (synchronized(current.foregroundPending) { current.foregroundPending.add(observedPackage) }) {
                                audioExecutor.execute {
                                    try {
                                        if (active === current && audioLedger.pendingCount > 0) {
                                            val uid = resolveAudioUid(current.host, observedPackage)
                                            if (uid == null) audioLedger.restoreAll()
                                            else audioLedger.restoreForeground(observedPackage, uid)
                                        }
                                    } finally {
                                        synchronized(current.foregroundPending) { current.foregroundPending.remove(observedPackage) }
                                    }
                                }
                            }
                            reply.writeNoException()
                        }
                        RECOVER -> {
                            check(active == null) { "Independent display already owned." }
                            val loaded = requireNotNull(DisplayAudioJournal.load(owner)) { "Independent display audio recovery journal unconfirmed." }
                            audioHost = shellContext()
                            val remaining = audioExecutor.submit<Int> {
                                journalOwner = owner
                                journalReady = true
                                audioLedger.recover(loaded)
                                audioLedger.pendingCount
                            }.get(12, TimeUnit.SECONDS)
                            check(remaining == 0) { "Independent display audio recovery remains unconfirmed." }
                            reply.writeNoException()
                        }
                        MUTE -> {
                            val displayId = data.readInt()
                            val enabled = data.readInt() != 0
                            val pkg = data.readString().orEmpty()
                            val current = requireOwned(owner, displayId)
                            updateMuteAsync(current, enabled, pkg)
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

    private fun create(
        owner: IBinder, surface: Surface, width: Int, height: Int, density: Int, muteAudio: Boolean,
    ): Int {
        var virtual: VirtualDisplay? = null
        val death = IBinder.DeathRecipient { synchronized(lock) { if (active?.owner == owner) releaseLocked() } }
        var linked = false
        var stage = "owner"
        try {
            check(active == null) { "An independent display is already owned by this service." }
            check(surface.isValid && width > 0 && height > 0 && density > 0)
            stage = "shell context"
            val host = shellContext()
            stage = "screen state"
            verifyOwnerUnlocked(owner)
            stage = "trusted display permission"
            // This is an existing system grant, never requested, manufactured, or bypassed.
            if (host.checkSelfPermission("android.permission.ADD_TRUSTED_DISPLAY") != PackageManager.PERMISSION_GRANTED) {
                throw SecurityException("The authorized shell does not have Android's trusted display permission.")
            }
            stage = "display policy"
            val policy = IndependentDisplayPolicy.resolve()
            owner.linkToDeath(death, 0)
            linked = true
            stage = "virtual display"
            val manager = requireNotNull(host.getSystemService(DisplayManager::class.java))
            virtual = requireNotNull(manager.createVirtualDisplay(
                "Agclio-independent", width, height, density, surface, policy.creationFlags,
                object : VirtualDisplay.Callback() {
                    override fun onStopped() {
                        synchronized(lock) { if (active?.owner == owner) releaseLocked() }
                    }
                }, Handler(Looper.getMainLooper()),
            )) { "Android refused to create an independent display." }
            stage = "isolation verification"
            policy.verify(virtual.display)
            stage = "owner screen state"
            verifyOwnerUnlocked(owner)
            audioHost = host
            audioExecutor.execute {
                val loaded = DisplayAudioJournal.load(owner)
                journalOwner = owner
                journalReady = loaded != null
                if (loaded != null) audioLedger.recover(loaded)
            }
            active = OwnedDisplay(owner, death, virtual, surface, host, muteAudio)
            return virtual.display.displayId
        } catch (failure: Exception) {
            // No targets have been launched before all platform isolation checks pass.
            runCatching { virtual?.release() }
            runCatching { surface.release() }
            if (linked) runCatching { owner.unlinkToDeath(death, 0) }
            Log.w("AndroidPhoneHost", "Independent display creation failed at $stage", failure)
            throw IllegalStateException("Independent display creation failed at $stage: ${failure.message ?: failure.javaClass.simpleName}", failure)
        }
    }

    private fun verifyOwnerUnlocked(owner: IBinder) {
        verifyDisplayOwnerUnlocked({ owner.isBinderAlive }) { DisplayAudioJournal.readUnlocked(owner) }
    }

    private fun injectKey(current: OwnedDisplay, keyCode: Int) {
        val context = current.host
        verifyOwnerUnlocked(current.owner)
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

    private fun injectTap(
        current: OwnedDisplay, x: Float, y: Float, longPress: Boolean, doubleTap: Boolean,
    ): Boolean {
        verifyOwnerUnlocked(current.owner)
        val display = current.display.display
        check(display.isValid) { "Android removed the independent display." }
        val displayId = display.displayId
        val mode = display.mode
        check(displayId != Display.DEFAULT_DISPLAY && !(longPress && doubleTap) &&
            x.isFinite() && y.isFinite() &&
            x >= 0f && x <= mode.physicalWidth.toFloat() &&
            y >= 0f && y <= mode.physicalHeight.toFloat()) {
            "Invalid independent display touch request."
        }
        if (inputInjector == null || setEventDisplayId == null) return false
        val holdMs = if (longPress) 600L else 20L
        if (!injectTouchStroke(displayId, x, y, holdMs, failIfDownRejected = false)) return false
        if (doubleTap) {
            SystemClock.sleep(90L)
            injectTouchStroke(displayId, x, y, 20L, failIfDownRejected = true)
        }
        return true
    }

    private fun injectTouchStroke(
        displayId: Int, x: Float, y: Float, holdMs: Long, failIfDownRejected: Boolean,
    ): Boolean {
        val downTime = SystemClock.uptimeMillis()
        if (!injectMotion(displayId, downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0)) {
            if (failIfDownRejected) throw IllegalStateException("Touch injection interrupted mid-gesture.")
            return false
        }
        if (holdMs > 0L) SystemClock.sleep(holdMs)
        val upTime = SystemClock.uptimeMillis()
        if (!injectMotion(displayId, downTime, upTime, MotionEvent.ACTION_UP, x, y, 1)) {
            injectMotion(displayId, downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_CANCEL, x, y, 0)
            throw IllegalStateException("Touch release unconfirmed on display #$displayId.")
        }
        return true
    }

    private fun injectSwipe(
        current: OwnedDisplay, x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long,
    ): Boolean {
        verifyOwnerUnlocked(current.owner)
        val display = current.display.display
        check(display.isValid) { "Android removed the independent display." }
        val displayId = display.displayId
        val mode = display.mode
        val maxW = mode.physicalWidth.toFloat()
        val maxH = mode.physicalHeight.toFloat()
        check(displayId != Display.DEFAULT_DISPLAY &&
            x1.isFinite() && y1.isFinite() && x2.isFinite() && y2.isFinite() &&
            x1 >= 0f && x1 <= maxW && y1 >= 0f && y1 <= maxH &&
            x2 >= 0f && x2 <= maxW && y2 >= 0f && y2 <= maxH) {
            "Invalid independent display swipe request."
        }
        if (inputInjector == null || setEventDisplayId == null) return false
        val clampedDuration = durationMs.coerceIn(50L, 5_000L)
        val steps = (clampedDuration / 16L).coerceIn(4L, 60L).toInt()
        val downTime = SystemClock.uptimeMillis()
        if (!injectMotion(displayId, downTime, downTime, MotionEvent.ACTION_DOWN, x1, y1, 0)) return false
        for (i in 1..steps) {
            val fraction = i.toFloat() / steps.toFloat()
            val targetTime = downTime + (clampedDuration * i) / steps
            val wait = targetTime - SystemClock.uptimeMillis()
            if (wait > 0L) SystemClock.sleep(wait)
            val cx = x1 + (x2 - x1) * fraction
            val cy = y1 + (y2 - y1) * fraction
            if (!injectMotion(displayId, downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, cx, cy, 0)) {
                injectMotion(displayId, downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_CANCEL, cx, cy, 0)
                throw IllegalStateException("Swipe move unconfirmed on display #$displayId.")
            }
        }
        val upTime = SystemClock.uptimeMillis()
        if (!injectMotion(displayId, downTime, upTime, MotionEvent.ACTION_UP, x2, y2, 1)) {
            injectMotion(displayId, downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_CANCEL, x2, y2, 0)
            throw IllegalStateException("Swipe release unconfirmed on display #$displayId.")
        }
        return true
    }

    private fun injectMotion(
        displayId: Int, downTime: Long, eventTime: Long, action: Int, x: Float, y: Float, mode: Int,
    ): Boolean {
        val event = MotionEvent.obtain(downTime, eventTime, action, x, y, 0)
        return try {
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            injectViaInputManager(event, displayId, mode)
        } finally {
            event.recycle()
        }
    }

    private fun injectViaInputManager(event: InputEvent, displayId: Int, mode: Int): Boolean = runCatching {
        val (manager, method) = inputInjector ?: return false
        val setDisplay = setEventDisplayId ?: return false
        setDisplay.invoke(event, displayId)
        method.invoke(manager, event, mode) as? Boolean ?: false
    }.getOrDefault(false)

    private fun runShell(vararg cmd: String): Boolean = runCatching {
        val discard = File("/dev/null")
        val process = ProcessBuilder(*cmd)
            .redirectOutput(discard)
            .redirectError(discard)
            .start()
        try {
            process.waitFor(4, TimeUnit.SECONDS) && process.exitValue() == 0
        } finally {
            process.destroyForcibly()
        }
    }.getOrDefault(false)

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

    private fun updateMuteAsync(current: OwnedDisplay, enabled: Boolean, pkg: String) {
        current.muteEnabled = enabled
        audioExecutor.execute {
            if (!enabled) {
                audioLedger.restoreOwner(current.audioOwner)
                audioLedger.restoreRetired(active?.audioOwner)
            } else if (pkg.isNotBlank()) {
                muteIfNotOnMain(current, pkg)
            }
        }
    }

    private fun restoreMainForeground(current: OwnedDisplay): String? {
        if (active !== current) return null
        val mainTop = topPackageOnDisplay(current.host, Display.DEFAULT_DISPLAY)
        if (mainTop == null) audioLedger.restoreAll()
        else {
            val uid = resolveAudioUid(current.host, mainTop)
            if (uid == null) audioLedger.restoreAll() else audioLedger.restoreForeground(mainTop, uid)
        }
        return mainTop
    }

    private fun muteIfNotOnMain(current: OwnedDisplay, pkg: String) {
        if (active !== current || !current.muteEnabled || !journalReady) return
        audioLedger.restoreRetired(current.audioOwner)
        val mainTop = restoreMainForeground(current) ?: return
        val foregroundUid = resolveAudioUid(current.host, mainTop) ?: return
        if (pkg.isBlank() || pkg == appContext.packageName || pkg == mainTop) return
        val target = resolveAudioTarget(current.host, pkg) ?: return
        if (active !== current || !current.muteEnabled) return
        if (!audioLedger.mute(current.audioOwner, target, foregroundUid)) {
            Log.w("AndroidPhoneHost", "Independent display audio mute not confirmed.")
        }
        // The display can close while a real set/readback is in flight.
        if (active !== current || !current.muteEnabled) audioLedger.restoreOwner(current.audioOwner)
    }

    private fun resolveAudioUid(context: Context, pkg: String): Int? {
        if (!PACKAGE_NAME.matches(pkg)) return null
        return runCatching { context.packageManager.getPackageUid(pkg, 0) }.getOrNull()
            ?.takeIf { it >= 0 && it / 100_000 == userId }
    }

    private fun resolveAudioTarget(context: Context, pkg: String): DisplayAudioTarget? {
        val uid = resolveAudioUid(context, pkg) ?: return null
        val installed = runCatching { context.packageManager.getPackageInfo(pkg, 0).firstInstallTime }.getOrNull()
            ?.takeIf { it > 0 } ?: return null
        return DisplayAudioTarget(pkg, uid, installed)
    }

    private fun readPlayAudio(context: Context, target: DisplayAudioTarget): DisplayAudioModes? {
        if (resolveAudioTarget(context, target.packageName) != target) return null
        val output = readShellOutput("/system/bin/cmd", "appops", "get", "--user", userId.toString(),
            target.packageName, "PLAY_AUDIO") ?: return null
        if (resolveAudioTarget(context, target.packageName) != target) return null
        return parseDisplayAudioModes(output, playAudioDefaultMode)
    }

    private fun writePlayAudio(context: Context, target: DisplayAudioTarget, scope: DisplayAudioScope, mode: DisplayAudioMode) {
        if (resolveAudioTarget(context, target.packageName) != target) return
        // Only the selected effective scope is written; package and UID AppOps are not interchangeable.
        val targetArgs = if (scope == DisplayAudioScope.UID) arrayOf("--uid", target.uid.toString())
            else arrayOf(target.packageName)
        runShell("/system/bin/cmd", "appops", "set", "--user", userId.toString(),
            *targetArgs, "PLAY_AUDIO", mode.shellName)
        // The ledger checks real raw readback, not the command exit code.
    }

    private fun readShellOutput(vararg cmd: String): String? = runCatching {
        val process = ProcessBuilder(*cmd).redirectErrorStream(true).start()
        try {
            if (!process.waitFor(4, TimeUnit.SECONDS) || process.exitValue() != 0) return null
            process.inputStream.bufferedReader().use { it.readText() }.takeIf { it.length <= 16_384 }
        } finally {
            process.destroyForcibly()
        }
    }.getOrNull()

    @Suppress("DEPRECATION")
    private fun topPackageOnDisplay(context: Context, displayId: Int): String? {
        val manager = context.getSystemService(ActivityManager::class.java) ?: return null
        val field = taskDisplayId ?: return null
        return runCatching {
            manager.getRunningTasks(16).firstOrNull { field.getInt(it) == displayId }?.topActivity?.packageName
        }.getOrNull()
    }

    private fun releaseLocked(syncRestoreAudio: Boolean = false) {
        val current = active
        active = null
        if (current != null) {
            current.muteEnabled = false
            runCatching { current.owner.unlinkToDeath(current.ownerDeath, 0) }
            runCatching { current.display.release() }
            runCatching { current.surface.release() }
        }
        // One executor serializes in-flight mutations and compensation. A failed restore is kept
        // for the next lifecycle event; destroying the service makes one final best-effort retry.
        if (syncRestoreAudio) {
            runCatching {
                audioExecutor.submit<Int> {
                    audioLedger.restoreAll()
                    audioLedger.pendingCount
                }.get(12, TimeUnit.SECONDS)
            }.onSuccess {
                if (it > 0) Log.w("AndroidPhoneHost", "Independent display audio restore remains unconfirmed ($it).")
            }.onFailure {
                Log.w("AndroidPhoneHost", "Independent display audio restore did not finish.")
            }
        } else {
            audioExecutor.execute { audioLedger.restoreRetired(active?.audioOwner) }
        }
    }

    companion object {
        private val PACKAGE_NAME = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$")
        private val taskDisplayId by lazy {
            runCatching { ActivityManager.RunningTaskInfo::class.java.getField("displayId") }.getOrNull()
        }
        private val playAudioOp by lazy {
            runCatching {
                AppOpsManager::class.java.getMethod("strOpToOp", String::class.java)
                    .invoke(null, "android:play_audio") as? Int
            }.getOrNull()
        }
        private val playAudioDefaultMode by lazy {
            val raw = runCatching {
                AppOpsManager::class.java.getMethod("opToDefaultMode", String::class.java)
                    .invoke(null, "android:play_audio") as? Int
            }.getOrNull() ?: playAudioOp?.let { op ->
                runCatching {
                    AppOpsManager::class.java.getMethod("opToDefaultMode", Int::class.javaPrimitiveType)
                        .invoke(null, op) as? Int
                }.getOrNull()
            }
            raw?.let(DisplayAudioMode::fromAndroid)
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
        // CREATE + 1 was the old shell launch transaction. Never reuse it.
        const val CLOSE = CREATE + 2
        const val KEY = CREATE + 3
        const val MUTE = CREATE + 4
        const val FOREGROUND = CREATE + 5
        const val RECOVER = CREATE + 6
        const val RESUME = CREATE + 7
        const val TAP = CREATE + 8
        const val SWIPE = CREATE + 9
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
