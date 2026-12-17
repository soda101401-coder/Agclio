package ai.antigem.data.automation

import android.app.KeyguardManager
import android.content.Context
import android.graphics.Rect
import android.os.PowerManager
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.util.UUID

object AutomationControl {
    enum class Mode { CONFIRM_RISK, AUTO }
    enum class State { READY, PAUSED, STOPPED }
    data class Request(val id: String, val description: String, val reviewInApp: Boolean = false)
    data class Status(
        val mode: Mode = Mode.CONFIRM_RISK, val state: State = State.READY,
        val shell: Boolean = false, val request: Request? = null, val activity: String? = null,
        val shareWithLocalAgents: Boolean = false
    )

    private val mutable = MutableStateFlow(Status())
    val status = mutable.asStateFlow()
    private val calls = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var approval: CompletableDeferred<Boolean>? = null
    private var expire: Job? = null
    private var initialized = false
    @Volatile private var generation = 0L
    private fun prefs(context: Context) = context.getSharedPreferences("phone_automation", Context.MODE_PRIVATE)

    @Synchronized fun initialize(context: Context) {
        if (initialized) return
        val p = prefs(context)
        mutable.value = Status(
            mode = if (p.getBoolean("auto", false)) Mode.AUTO else Mode.CONFIRM_RISK,
            state = State.entries.firstOrNull { it.name == p.getString("state", null) } ?: State.READY,
            shell = p.getBoolean("shell", false),
            shareWithLocalAgents = p.getBoolean("share_with_local_agents", false)
        )
        initialized = true
        AutomationNotice.render(context, mutable.value)
    }

    @Synchronized fun configure(context: Context, mode: Mode? = null, state: State? = null, shell: Boolean? = null,
                                shareWithLocalAgents: Boolean? = null) {
        initialize(context)
        val current = mutable.value
        val next = Status(mode ?: current.mode, state ?: current.state, shell ?: current.shell,
            shareWithLocalAgents = shareWithLocalAgents ?: current.shareWithLocalAgents)
        if ((current.shell && !next.shell) || (current.state != State.STOPPED && next.state == State.STOPPED)) {
            AutomationShell.release()
        }
        prefs(context).edit().putBoolean("auto", next.mode == Mode.AUTO)
            .putString("state", next.state.name).putBoolean("shell", next.shell)
            .putBoolean("share_with_local_agents", next.shareWithLocalAgents).apply()
        clear(context, next)
    }

    /** Changes to Phone Control revoke old automatic reads, even if the user enables them again. */
    @Synchronized fun automaticUiReadGeneration(context: Context): Long? {
        initialize(context)
        if (status.value.mode != Mode.AUTO) return null
        return foregroundReadGeneration(context)
    }

    @Synchronized internal fun foregroundReadGeneration(context: Context): Long? {
        if (status.value.state != State.READY ||
            context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false ||
            context.getSystemService(PowerManager::class.java)?.isInteractive != true) return null
        return generation
    }

    @Synchronized fun disconnect(context: Context) {
        clear(context, mutable.value.copy(request = null, activity = null))
    }

    private fun clear(context: Context, next: Status) {
        generation++
        AndroidAutomation.forgetElements()
        expire?.cancel()
        approval?.complete(false)
        approval = null
        mutable.value = next
        AutomationNotice.render(context, next)
    }

    @Synchronized fun respond(context: Context, id: String, accept: Boolean) {
        if (mutable.value.request?.id != id) return
        if (accept && context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false) return
        approval?.complete(accept)
    }

    private fun label(node: AccessibilityNodeInfo?): String {
        if (node == null || node.isPassword) return ""
        return listOfNotNull(node.text, node.contentDescription, node.viewIdResourceName?.substringAfter(":id/"))
            .joinToString(" ").trim()
    }

    private fun hit(node: AccessibilityNodeInfo?, x: Int, y: Int, depth: Int = 0): String {
        if (node == null || depth > 24 || !node.isVisibleToUser ||
            !Rect().also { node.getBoundsInScreen(it) }.contains(x, y)) return ""
        for (i in node.childCount - 1 downTo 0) {
            val child = hit(node.getChild(i), x, y, depth + 1)
            if (child.isNotEmpty()) return child
        }
        return if (node.isClickable || node.childCount == 0) label(node) else ""
    }

    private data class Target(
        val app: String, val window: Int, val label: String, val bounds: String, val activeWindow: Int
    )
    private fun target(svc: AutomationAccessibilityService, tool: String, args: JSONObject,
                       element: () -> AccessibilityNodeInfo?): Target {
        val root = svc.rootInActiveWindow
        val node = when {
            tool !in setOf("android_tap", "android_type_text") -> null
            args.optString("element_id").isNotBlank() -> element()
            tool == "android_type_text" -> root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            else -> null
        }
        val name = when (tool) {
            "android_tap" -> if (node != null) {
                val clickable = generateSequence(node) { it.parent }.take(8).firstOrNull { it.isClickable }
                listOf(label(node), label(clickable)).distinct().joinToString(" ").trim()
            } else hit(root, args.optInt("x", -1), args.optInt("y", -1))
            "android_type_text" -> node?.viewIdResourceName ?: args.optString("element_id")
            "android_press_key" -> args.optString("key")
            "android_global_action" -> args.optString("action")
            "android_adb_shell" -> args.optString("command")
            "android_install_apk" -> args.optString("path")
            "android_open_intent" -> listOf("action", "package", "uri").joinToString(" ") { args.optString(it) }
            else -> args.optString("package")
        }
        val window = node ?: root
        return Target(window?.packageName?.toString().orEmpty(), window?.windowId ?: -1, name,
            node?.let { Rect().also { r -> it.getBoundsInScreen(r) }.flattenToString() }.orEmpty(), root?.windowId ?: -1)
    }

    internal suspend fun execute(svc: AutomationAccessibilityService, tool: String, args: JSONObject,
                                 element: () -> AccessibilityNodeInfo?, admitted: (() -> Boolean)? = null, action: suspend () -> JSONObject): JSONObject {
        initialize(svc)
        val epoch = generation
        return calls.withLock {
            fun checkActive() {
                check(epoch == generation && mutable.value.state == State.READY &&
                    AutomationAccessibilityService.instance === svc && admitted?.invoke() != false) { "Automation paused, stopped or changed. Wait for the user." }
            }
            checkActive()
            val batch = if (tool == "android_batch") AndroidAutomation.prepareBatch(svc, args, epoch) else null
            val title = AutomationNotice.title(svc, tool)
            val manual = mutable.value.mode == Mode.CONFIRM_RISK
            val before = if (batch == null && manual && AutomationRisk.needsApproval(tool, submit = args.optBoolean("submit")))
                target(svc, tool, args, element) else null
            val confirm = if (batch != null) manual else
                before != null && AutomationRisk.needsApproval(tool, before.label, args.optBoolean("submit"))
            val deferred = if (confirm) CompletableDeferred<Boolean>() else null
            val request = if (confirm) Request(UUID.randomUUID().toString(),
                batch?.review ?: listOfNotNull(before?.app, before?.label?.ifBlank { null } ?: args.optString("element_id").ifBlank {
                    if (tool == "android_tap") "(${args.optInt("x")}, ${args.optInt("y")})" else null
                }).joinToString("\n"), reviewInApp = batch != null) else null
            synchronized(this) {
                checkActive()
                expire?.cancel()
                approval = deferred
                mutable.value = mutable.value.copy(activity = title, request = request)
                AutomationNotice.render(svc, mutable.value)
            }
            var dispatched = false
            try {
                if (deferred != null) {
                    check(withTimeoutOrNull(45_000) { deferred.await() } == true) {
                        "Approval declined or expired. Do not retry without the user."
                    }
                    checkActive()
                    synchronized(this) {
                        checkActive()
                        mutable.value = mutable.value.copy(request = null)
                        AutomationNotice.render(svc, mutable.value)
                    }
                    if (tool in setOf("android_tap", "android_type_text", "android_press_key", "android_global_action")) {
                        // Allow the shade to close or the user to return from settings.
                        delay(350)
                        val sameTarget = withTimeoutOrNull(6000) {
                            var now = target(svc, tool, args, element)
                            while (now.activeWindow != before?.activeWindow) {
                                checkActive()
                                delay(200)
                                now = target(svc, tool, args, element)
                            }
                            now == before
                        }
                        check(sameTarget == true) { "Screen changed. Refresh the UI before retrying." }
                    }
                }
                checkActive()
                dispatched = true
                batch?.execute(afterReview = confirm) ?: action()
            } finally {
                synchronized(this) {
                    if (epoch == generation) {
                        approval = null
                        mutable.value = mutable.value.copy(request = null, activity = title.takeIf { dispatched })
                        AutomationNotice.render(svc, mutable.value)
                        expire = scope.launch {
                            delay(8000)
                            synchronized(this@AutomationControl) {
                                if (epoch == generation && isActive) {
                                    mutable.value = mutable.value.copy(activity = null)
                                    AutomationNotice.render(svc, mutable.value)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
