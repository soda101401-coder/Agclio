package ai.antigem.data.automation.skydive

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Pure-Kotlin Skydive desktop-command translator & freshness state machine
 * (replaces QuickJS `commands.mjs` + `android.mjs` with zero JS engine overhead).
 *
 * Translates macOS desktop commands (`computer.move`, `computer.click`, `computer.drag`,
 * `computer.release`, `computer.scroll`, `computer.hold`, `computer.press`,
 * `computer.hotkey`, `computer.text`, `computer.ink`, `computer.annotations.clear`,
 * `computer.label`, `computer.sleep`, `computer.stop`, `computer.hangup`) into safe
 * Android actions while enforcing per-frame `input_video_capture_ntp_ms` + `input_window`
 * freshness and zero-replay discipline.
 */
class SkydiveCommandTranslator(
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    data class FrameObservation(
        val ntpMs: Long,
        val windowGeneration: Long,
        val width: Int,
        val height: Int,
    )

    data class Point(val x: Int, val y: Int)

    sealed class Action {
        data class MoveCursor(val x: Int, val y: Int, val pictureWidth: Int, val pictureHeight: Int) : Action()
        data class Click(
            val x: Int,
            val y: Int,
            val longPress: Boolean,
            val pictureWidth: Int,
            val pictureHeight: Int,
        ) : Action()
        data class DragPhase(
            val gestureId: Long,
            val phase: String,
            val x: Int,
            val y: Int,
            val pictureWidth: Int,
            val pictureHeight: Int,
        ) : Action()
        data class ScrollSwipe(
            val fromX: Int,
            val fromY: Int,
            val toX: Int,
            val toY: Int,
            val pictureWidth: Int,
            val pictureHeight: Int,
        ) : Action()
        data class TypeText(
            val text: String,
            val requireSelection: Boolean,
            val afterDelete: Boolean,
        ) : Action()
        data class PressKey(
            val key: String,
            val requireSelection: Boolean,
            val afterDelete: Boolean,
        ) : Action()
        data class InkDraw(
            val xy: IntArray,
            val pictureWidth: Int,
            val pictureHeight: Int,
            val color: String,
            val size: Float,
            val text: String?,
        ) : Action()
        data object ClearInk : Action()
        data class AnnounceLabel(val text: String) : Action()
        data class Sleep(val ms: Long) : Action()
        data class StopSession(val hangup: Boolean) : Action()
        data object Noop : Action()
    }

    data class TranslatedCommand(
        val commandId: String,
        val action: Action?,
        val status: String? = null, // "skipped" or "failed" if rejected locally
        val code: String? = null,   // "stale_context" or "invalid_command"
        val windowGeneration: Long = -1L,
    )

    private data class DragState(val gestureId: Long, val stamp: Long, val windowGeneration: Long)
    private data class TapState(val stamp: Long, val windowGeneration: Long, val revision: Long, val origin: Point, val atMs: Long)
    private data class EditState(val stamp: Long, val observation: FrameObservation, val replacement: String?, val finished: Boolean)

    private val frames = LinkedHashMap<Long, FrameObservation>(64, 0.75f, false)
    private val pendingMeta = HashMap<String, Pair<Long?, String?>>()
    private val completedIds = HashSet<String>()
    private val spentScrollStamps = HashSet<Long>()
    private val heldModifiers = mutableListOf<String>()

    private var cursor: Point? = null
    private var drag: DragState? = null
    private var lastTap: TapState? = null
    private var edit: EditState? = null
    private var gestureSeq = 0L
    var revision: Long = 0L
        private set
    var safetyPaused: Boolean = false
        private set

    fun recordFrame(generation: Long, ntpMs: Long, width: Int, height: Int) {
        if (generation < 0 || width <= 0 || height <= 0) return
        val last = frames.values.lastOrNull()
        if (last != null && last.windowGeneration != generation) {
            frames.clear()
            interrupt()
        }
        frames[ntpMs] = FrameObservation(ntpMs, generation, width, height)
        while (frames.size > MAX_CACHED_FRAMES) {
            val iterator = frames.keys.iterator()
            val oldest = iterator.next()
            if (oldest == drag?.stamp && iterator.hasNext()) {
                val second = iterator.next()
                frames.remove(second)
            } else {
                frames.remove(oldest)
            }
        }
    }

    fun interrupt(keepCursor: Boolean = false): Long? {
        revision++
        heldModifiers.clear()
        edit = null
        lastTap = null
        spentScrollStamps.clear()
        if (!keepCursor || drag != null) {
            cursor = null
        }
        val cancelledDrag = drag?.gestureId
        drag = null
        return cancelledDrag
    }

    fun onSafetyStarted() {
        safetyPaused = true
        interrupt()
    }

    fun onSafetyFinished(allowed: Boolean): Boolean {
        safetyPaused = false
        return allowed
    }

    /**
     * Processes a `computer.commands` batch and returns ordered [TranslatedCommand] items.
     */
    fun processCommandBatch(updates: JSONArray): List<TranslatedCommand> {
        val output = mutableListOf<TranslatedCommand>()
        for (i in 0 until updates.length()) {
            val update = updates.optJSONObject(i) ?: continue
            val id = update.optString("command_id").trim()
            if (id.isEmpty() || id in completedIds) continue
            val op = update.optString("op")
            val prev = pendingMeta[id]
            val stamp = if (update.has("input_video_capture_ntp_ms")) {
                update.optLong("input_video_capture_ntp_ms", -1L).takeIf { it >= 0L }
            } else {
                prev?.first
            }

            when (op) {
                "begin" -> {
                    pendingMeta[id] = stamp to update.optString("command_type").ifBlank { null }
                }
                "delta" -> {
                    // Previews are speculative; wait for "ready".
                }
                "cancelled" -> {
                    pendingMeta.remove(id)
                    completedIds.add(id)
                    if (prev?.second in SEQUENCE_BREAKING_TYPES) interrupt()
                }
                "ready" -> {
                    pendingMeta.remove(id)
                    completedIds.add(id)
                    val command = update.optJSONObject("command")
                    if (command == null || safetyPaused) {
                        output += TranslatedCommand(id, null, status = "skipped", code = "stale_context")
                        continue
                    }
                    output += translateReadyCommand(id, command, stamp)
                }
            }
        }
        return output
    }

    private fun translateReadyCommand(
        id: String,
        command: JSONObject,
        stamp: Long?,
    ): TranslatedCommand {
        val type = command.optString("type")
        if (type == "computer.stop" || type == "computer.hangup") {
            interrupt(keepCursor = type == "computer.stop")
            return TranslatedCommand(id, Action.StopSession(hangup = type == "computer.hangup"))
        }
        if (type == "computer.sleep") {
            val ms = command.optLong("ms", -1L)
            if (ms < 0L || ms >= MAX_SLEEP_MS) {
                return invalid(id)
            }
            return TranslatedCommand(id, Action.Sleep(ms))
        }

        val effectiveStamp = stamp ?: frames.keys.lastOrNull()
        val obs = effectiveStamp?.let { frames[it] }
            ?: edit?.takeIf { it.stamp == effectiveStamp }?.observation
            ?: lastTap?.takeIf { it.stamp == effectiveStamp && type == "computer.click" }?.let { tap ->
                FrameObservation(tap.stamp, tap.windowGeneration, frames.values.lastOrNull()?.width ?: 540, frames.values.lastOrNull()?.height ?: 1200)
            }
            ?: return stale(id)

        // Check double-tap continuation on same spent frame
        val isLeftClick = type == "computer.click" && command.optString("button") == "left"
        if (isLeftClick && lastTap != null && lastTap?.stamp == obs.ntpMs) {
            val tap = lastTap!!
            val age = nowMs() - tap.atMs
            if (age !in 0L..DOUBLE_TAP_LIMIT_MS || tap.revision != revision || tap.origin != cursor) {
                lastTap = null
                return stale(id)
            }
            lastTap = null
            return TranslatedCommand(
                id,
                Action.Click(tap.origin.x, tap.origin.y, longPress = false, obs.width, obs.height),
                windowGeneration = obs.windowGeneration,
            )
        }
        lastTap = null

        // Modifier holds & editor key chords
        if (drag == null && (type == "computer.hold" || type == "computer.press" || type == "computer.hotkey" ||
                (heldModifiers.isNotEmpty() && type == "computer.release"))
        ) {
            when (val keyResult = decodeEditorKey(command, heldModifiers)) {
                is EditorKeyResult.ModifiersChanged -> {
                    heldModifiers.clear()
                    heldModifiers.addAll(keyResult.held)
                    return TranslatedCommand(id, Action.Noop, windowGeneration = obs.windowGeneration)
                }
                is EditorKeyResult.Chord -> {
                    if (edit?.replacement == "deleted" && (keyResult.key == "BackSpace" || keyResult.key == "Delete")) {
                        return TranslatedCommand(id, Action.Noop, windowGeneration = obs.windowGeneration)
                    }
                    val reqSel = edit?.replacement != null &&
                        keyResult.key in setOf("BackSpace", "Delete", "ctrl+x", "ctrl+v", "ctrl+c")
                    val afterDel = reqSel && edit?.replacement == "deleted" && keyResult.key == "ctrl+v"
                    val deleting = keyResult.key == "BackSpace" || keyResult.key == "Delete"
                    val nextReplacement = when {
                        keyResult.key == "ctrl+a" -> "selected"
                        deleting && edit?.replacement != null -> "deleted"
                        else -> null
                    }
                    val finished = keyResult.key in setOf("ctrl+c", "ctrl+x", "ctrl+v", "ctrl+z", "ctrl+shift+z")
                    edit = EditState(obs.ntpMs, obs, nextReplacement, finished)
                    return TranslatedCommand(
                        id,
                        Action.PressKey(keyResult.key, reqSel, afterDel),
                        windowGeneration = obs.windowGeneration,
                    )
                }
                is EditorKeyResult.Invalid -> return invalid(id)
                EditorKeyResult.NotEditorKey -> Unit
            }
        }

        if (type != "computer.text") edit = null

        return when (type) {
            "computer.move" -> {
                val x = decodeAxis(command.optJSONObject("x"), cursor?.x) ?: return invalid(id)
                val y = decodeAxis(command.optJSONObject("y"), cursor?.y) ?: return invalid(id)
                if (x !in 0 until obs.width || y !in 0 until obs.height) return invalid(id)
                cursor = Point(x, y)
                val activeDrag = drag
                if (activeDrag != null) {
                    TranslatedCommand(
                        id,
                        Action.DragPhase(activeDrag.gestureId, "move", x, y, obs.width, obs.height),
                        windowGeneration = obs.windowGeneration,
                    )
                } else {
                    TranslatedCommand(
                        id,
                        Action.MoveCursor(x, y, obs.width, obs.height),
                        windowGeneration = obs.windowGeneration,
                    )
                }
            }
            "computer.click" -> {
                val pos = cursor ?: return invalid(id)
                val button = command.optString("button")
                if (button != "left" && button != "right") return invalid(id)
                if (button == "left") {
                    lastTap = TapState(obs.ntpMs, obs.windowGeneration, revision, pos, nowMs())
                }
                TranslatedCommand(
                    id,
                    Action.Click(pos.x, pos.y, longPress = button == "right", obs.width, obs.height),
                    windowGeneration = obs.windowGeneration,
                )
            }
            "computer.drag" -> {
                val pos = cursor ?: return invalid(id)
                if (drag != null || command.optString("button") != "left") return invalid(id)
                val gid = ++gestureSeq
                drag = DragState(gid, obs.ntpMs, obs.windowGeneration)
                TranslatedCommand(
                    id,
                    Action.DragPhase(gid, "down", pos.x, pos.y, obs.width, obs.height),
                    windowGeneration = obs.windowGeneration,
                )
            }
            "computer.release" -> {
                val activeDrag = drag ?: return stale(id)
                val pos = cursor ?: return stale(id)
                drag = null
                TranslatedCommand(
                    id,
                    Action.DragPhase(activeDrag.gestureId, "up", pos.x, pos.y, obs.width, obs.height),
                    windowGeneration = obs.windowGeneration,
                )
            }
            "computer.scroll" -> {
                if (obs.ntpMs in spentScrollStamps) return stale(id)
                val dx = command.optInt("dx", 0)
                val dy = command.optInt("dy", 0)
                if (dx == 0 && dy == 0) {
                    return TranslatedCommand(id, Action.Noop, windowGeneration = obs.windowGeneration)
                }
                spentScrollStamps.add(obs.ntpMs)
                val scale = max(1.0, max(abs(dx).toDouble() / (obs.width - 1), abs(dy).toDouble() / (obs.height - 1)))
                val sdx = (dx / scale).roundToInt()
                val sdy = (dy / scale).roundToInt()
                val origin = cursor ?: Point(obs.width / 2, obs.height / 2)
                val startX = clampScrollOrigin(origin.x, sdx, obs.width)
                val startY = clampScrollOrigin(origin.y, sdy, obs.height)
                TranslatedCommand(
                    id,
                    Action.ScrollSwipe(startX, startY, startX + sdx, startY + sdy, obs.width, obs.height),
                    windowGeneration = obs.windowGeneration,
                )
            }
            "computer.text" -> {
                val text = command.optString("text")
                if (text.isEmpty() || text.length > 8192) return invalid(id)
                val reqSel = edit?.replacement != null
                val afterDel = edit?.replacement == "deleted"
                edit = null
                TranslatedCommand(
                    id,
                    Action.TypeText(text, reqSel, afterDel),
                    windowGeneration = obs.windowGeneration,
                )
            }
            "computer.press" -> {
                val raw = command.optString("key").ifBlank { command.optString("character") }
                if (raw.isBlank() || !Regex("^[A-Za-z0-9_+]+$").matches(raw)) return invalid(id)
                TranslatedCommand(
                    id,
                    Action.PressKey(raw, requireSelection = false, afterDelete = false),
                    windowGeneration = obs.windowGeneration,
                )
            }
            "computer.hotkey" -> {
                val name = command.optString("name")
                if (name == "spotlight") {
                    TranslatedCommand(
                        id,
                        Action.PressKey("spotlight", requireSelection = false, afterDelete = false),
                        windowGeneration = obs.windowGeneration,
                    )
                } else {
                    invalid(id)
                }
            }
            "computer.annotations.clear" -> TranslatedCommand(id, Action.ClearInk, windowGeneration = obs.windowGeneration)
            "computer.ink" -> decodeInk(id, command, obs)
            "computer.label" -> {
                val text = command.optString("text").trim()
                if (text.isEmpty() || text.length > 8192) invalid(id)
                else TranslatedCommand(id, Action.AnnounceLabel(text), windowGeneration = obs.windowGeneration)
            }
            else -> invalid(id)
        }
    }

    private fun decodeInk(id: String, command: JSONObject, obs: FrameObservation): TranslatedCommand {
        val tool = command.optString("tool")
        val writing = tool == "text1"
        if (!writing && !Regex("^pen[2-7]?$").matches(tool)) return invalid(id)
        val points = command.optJSONArray("points") ?: return invalid(id)
        if (points.length() == 0 || points.length() > 4096) return invalid(id)
        val text = if (writing) command.optString("text").trim() else null
        if (writing && (text.isNullOrEmpty() || text.length > 8192 || points.length() != 1)) return invalid(id)
        val xy = IntArray(points.length() * 2)
        for (i in 0 until points.length()) {
            val pair = points.optString(i)
            val m = INK_POINT_REGEX.matchEntire(pair) ?: return invalid(id)
            val px = m.groupValues[1].toInt()
            val py = m.groupValues[2].toInt()
            if (px >= obs.width || py >= obs.height) return invalid(id)
            xy[i * 2] = px
            xy[i * 2 + 1] = py
        }
        val color = command.optString("color").takeIf { COLOR_REGEX.matches(it) }
            ?: if (writing) "white" else "blue"
        val size = command.optDouble("size", if (writing) 24.0 else 4.0).toFloat()
            .takeIf { it.isFinite() && it > 0f } ?: return invalid(id)
        return TranslatedCommand(
            id,
            Action.InkDraw(xy, obs.width, obs.height, color, size, text),
            windowGeneration = obs.windowGeneration,
        )
    }

    private fun stale(id: String) = TranslatedCommand(id, null, status = "skipped", code = "stale_context")
    private fun invalid(id: String) = TranslatedCommand(id, null, status = "failed", code = "invalid_command")

    private sealed class EditorKeyResult {
        data class ModifiersChanged(val held: List<String>) : EditorKeyResult()
        data class Chord(val key: String) : EditorKeyResult()
        data object Invalid : EditorKeyResult()
        data object NotEditorKey : EditorKeyResult()
    }

    companion object {
        private const val MAX_CACHED_FRAMES = 64
        private const val MAX_SLEEP_MS = 12_000L
        private const val DOUBLE_TAP_LIMIT_MS = 500L
        private val INK_POINT_REGEX = Regex("^(\\d{1,5}),(\\d{1,5})$")
        private val COLOR_REGEX = Regex("^(#[\\da-f]{6}|[a-z]{1,16})$", RegexOption.IGNORE_CASE)
        private val SEQUENCE_BREAKING_TYPES = setOf("computer.move", "computer.drag", "computer.release")

        private val HOTKEY_SHORTCUTS = mapOf(
            "select_all" to "ctrl+a",
            "undo" to "ctrl+z",
            "redo" to "ctrl+shift+z",
            "copy" to "ctrl+c",
            "cut" to "ctrl+x",
            "paste" to "ctrl+v",
        )

        internal fun clampScrollOrigin(pos: Int, delta: Int, size: Int): Int =
            max(0, max(-delta, minOf(pos, size - 1 - delta)))

        internal fun decodeAxis(obj: JSONObject?, origin: Int?): Int? {
            obj ?: return null
            val hasAbs = obj.has("absolute") && !obj.isNull("absolute")
            val hasRel = obj.has("relative") && !obj.isNull("relative")
            if (hasAbs && !hasRel) {
                val v = obj.optInt("absolute", -1)
                return v.takeIf { it >= 0 }
            }
            if (hasRel && !hasAbs && origin != null) {
                val pos = origin + obj.optInt("relative", 0)
                return pos.takeIf { it >= 0 }
            }
            return null
        }

        private fun normalizeModifier(key: String?): String? {
            if (key.isNullOrBlank()) return null
            return when (key.lowercase().replace(Regex("^(left|right)_?|_?(left|right)$"), "")) {
                "shift" -> "shift"
                "alt", "option" -> "option"
                "ctrl", "control" -> "ctrl"
                "cmd", "command", "meta", "super" -> "cmd"
                else -> null
            }
        }

        internal fun mapMacChord(raw: String, held: List<String>): String? {
            val parts = raw.lowercase().split('+').toMutableList()
            val key = parts.removeAt(parts.lastIndex)
            val mods = LinkedHashSet<String>()
            for (h in held) mods.add(h)
            for (p in parts) {
                val norm = normalizeModifier(p) ?: return null
                if (!mods.add(norm)) return null
            }
            val shift = if (mods.remove("shift")) "shift+" else ""
            if (mods.size > 1) return null
            val mod = mods.firstOrNull()
            if (mod == "ctrl" || mod == "cmd") {
                if (key == "z") return "ctrl+${shift}z"
                if (shift.isEmpty() && Regex("^[acxv]$").matches(key)) return "ctrl+$key"
                if (shift.isEmpty() && key == "y") return "ctrl+shift+z"
            }
            if (mod == null && shift.isEmpty()) {
                if (key == "backspace" || key == "delete") return "BackSpace"
                if (Regex("^forward_?delete$").matches(key)) return "Delete"
            }
            val dir = key.replace(Regex("^arrow_?|_?arrow$"), "")
            val arrow = dir.takeIf { Regex("^(left|right|up|down)$").matches(it) }
            if (arrow != null && mod == "cmd") {
                val edge = if (arrow == "left" || arrow == "up") "Home" else "End"
                val docPrefix = if (arrow == "up" || arrow == "down") "ctrl+" else ""
                return "$docPrefix$shift$edge"
            }
            if (mod == "option" && arrow != "left" && arrow != "right") return null
            val motion = arrow ?: key.takeIf { it == "home" || it == "end" } ?: return null
            if (mod == "cmd") return null
            val prefix = if (mod != null) "ctrl+" else ""
            return "$prefix$shift${motion.replaceFirstChar { it.uppercase() }}"
        }

        private fun decodeEditorKey(command: JSONObject, held: List<String>): EditorKeyResult {
            val type = command.optString("type")
            if (type == "computer.hold" || (held.isNotEmpty() && type == "computer.release")) {
                if (type == "computer.release" && !command.has("key")) {
                    return EditorKeyResult.ModifiersChanged(emptyList())
                }
                val mod = normalizeModifier(command.optString("key")) ?: return EditorKeyResult.Invalid
                val isRelease = type == "computer.release"
                if ((mod in held) != isRelease) return EditorKeyResult.Invalid
                val next = if (isRelease) held.filter { it != mod } else held + mod
                return EditorKeyResult.ModifiersChanged(next)
            }
            if (type == "computer.press") {
                val key = command.optString("key").ifBlank { null }
                val character = command.optString("character").ifBlank { null }
                if ((key == null) == (character == null)) return EditorKeyResult.NotEditorKey
                // Preserve Android Back binding for Alt+Left
                if (held.isEmpty() && key?.equals("alt+left", ignoreCase = true) == true) {
                    return EditorKeyResult.NotEditorKey
                }
                val value = key ?: character!!
                if (key != null || Regex("^[a-zA-Z]$").matches(value)) {
                    mapMacChord(value, held)?.let { return EditorKeyResult.Chord(it) }
                }
                if (key != null && '+' in key) return EditorKeyResult.Invalid
            }
            if (held.isNotEmpty()) return EditorKeyResult.Invalid
            if (type == "computer.hotkey") {
                HOTKEY_SHORTCUTS[command.optString("name")]?.let { return EditorKeyResult.Chord(it) }
            }
            return EditorKeyResult.NotEditorKey
        }
    }
}
