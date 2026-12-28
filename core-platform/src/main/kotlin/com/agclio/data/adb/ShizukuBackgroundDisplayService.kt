package com.agclio.data.adb

import android.app.ActivityManager
import android.app.ActivityOptions
import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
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
import android.view.Surface
import kotlin.system.exitProcess

/**
 * Only the already user-authorized shell UserService owns this display; no input injection,
 * permission changes, screen mirroring, hidden-API exemption, or fallback to another display.
 * System display symbols are accepted only when normally accessible and their returned flags
 * and removal policy are confirmed. This is deliberately conditional on actual ROM support.
 */
class ShizukuBackgroundDisplayService(private val appContext: Context) : Binder() {
    private val appUid = appContext.applicationInfo.uid
    private var active: OwnedDisplay? = null
    private val lock = Any()

    private class OwnedDisplay(
        val owner: IBinder,
        val ownerDeath: IBinder.DeathRecipient,
        val display: VirtualDisplay,
        val surface: Surface,
        val host: Context,
    ) {
        // A lookup hint only. Task ids and display membership can change between launches.
        val launched = mutableSetOf<ComponentName>()
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == DESTROY) {
            check(getCallingUid() == SHELL_UID || getCallingUid() == appUid)
            synchronized(lock) { releaseLocked() }
            exitProcess(0)
        }
        if (code !in CREATE..CLOSE) return super.onTransact(code, data, reply, flags)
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
                            val current = requireNotNull(active) { "Independent display is not running." }
                            check(current.owner == owner && current.display.display.displayId == displayId) {
                                "Independent display ownership changed."
                            }
                            launch(current, target)
                            reply.writeNoException()
                        }
                        CLOSE -> {
                            check(active == null || active?.owner == owner) { "Independent display ownership changed." }
                            releaseLocked()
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
        if (target in current.launched && resumeOnDisplay(context, id, target)) {
            Log.d("AndroidPhoneHost", "display=$id resumeDispatchMs=${SystemClock.elapsedRealtime() - start}")
            return
        }
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            .setComponent(target)
            .addFlags(INDEPENDENT_TASK_FLAGS)
        val canRequireNewTask = Build.VERSION.SDK_INT >= 37 &&
            context.checkSelfPermission("android.permission.REPOSITION_SELF_WINDOWS") == PackageManager.PERMISSION_GRANTED
        if (!canRequireNewTask) {
            val info = context.packageManager.getActivityInfo(target, 0)
            check(!mayReuseOtherTask(info.launchMode, info.documentLaunchMode)) {
                "Android may reuse an existing task for this activity. Independent launch unavailable."
            }
        }
        val options = ActivityOptions.makeBasic().setLaunchDisplayId(id)
        if (canRequireNewTask) options.setMovableTaskRequired(true)
        context.startActivity(intent, options.toBundle())
        current.launched.add(target)
        Log.d("AndroidPhoneHost", "display=$id launchDispatchMs=${SystemClock.elapsedRealtime() - start}")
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
        runCatching { current.owner.unlinkToDeath(current.ownerDeath, 0) }
        runCatching { current.display.release() }
        runCatching { current.surface.release() }
    }

    companion object {
        private val taskDisplayId by lazy {
            runCatching { ActivityManager.RunningTaskInfo::class.java.getField("displayId") }.getOrNull()
        }
        internal const val INDEPENDENT_TASK_FLAGS = Intent.FLAG_ACTIVITY_NEW_TASK or
            Intent.FLAG_ACTIVITY_MULTIPLE_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
        const val DESCRIPTOR = "com.agclio.data.adb.ShizukuBackgroundDisplayService"
        const val CREATE = IBinder.FIRST_CALL_TRANSACTION
        const val LAUNCH = CREATE + 1
        const val CLOSE = CREATE + 2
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
            val manager = DisplayManager::class.java
            val display = Display::class.java
            val creation = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION or
                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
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

/**
 * Mirrors ActivityStarter.resolveReusableTask and adjustLaunchFlagsToDocumentMode.
 * NEW_TASK | MULTIPLE_TASK skips existing tasks except for singleton activities.
 * With documentLaunchMode=never, Android strips MULTIPLE_TASK except for
 * singleInstancePerTask when NEW_DOCUMENT is absent.
 */
internal fun mayReuseOtherTask(launchMode: Int, documentLaunchMode: Int): Boolean =
    launchMode == ActivityInfo.LAUNCH_SINGLE_TASK || launchMode == ActivityInfo.LAUNCH_SINGLE_INSTANCE ||
        (documentLaunchMode == ActivityInfo.DOCUMENT_LAUNCH_NEVER &&
            launchMode != ActivityInfo.LAUNCH_SINGLE_INSTANCE_PER_TASK)
