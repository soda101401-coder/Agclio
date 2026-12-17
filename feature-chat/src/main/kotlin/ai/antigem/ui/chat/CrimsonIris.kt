package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import android.content.res.AssetManager
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.io.IOException
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject

private val PetSide = 68.dp

/** The plan remains actionable; reserve room for the workspace at the opposite end. */
@Composable
internal fun CompanionAndPlan(
    hasWorkspace: Boolean,
    conversationId: String?,
    plan: StructuredBlock.PlanProgress?,
    subagents: List<StructuredBlock.SubagentActivity> = emptyList(),
    onOpenChild: ((String) -> Unit)? = null,
    pet: @Composable () -> Unit
) {
    BoxWithConstraints {
        val room = maxWidth - (if (hasWorkspace) 96.dp else 0.dp)
        val hasStatus = conversationId != null && (plan != null || subagents.isNotEmpty())
        val showPet = room >= PetSide + (if (hasStatus) 80.dp else 0.dp)
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (hasStatus) {
                val limit = if (showPet) room - PetSide else room.coerceAtLeast(80.dp)
                Box(Modifier.widthIn(max = limit)) {
                    ChatComposerExecutionPlanSlot(
                        convId = conversationId!!,
                        latestPlan = plan,
                        subagents = subagents,
                        onOpenChild = onOpenChild
                    )
                }
            }
            if (showPet) pet()
        }
    }
}

private enum class Pose(val id: String, val cycles: Int = 0, val hold: Int = 0) {
    Idle("idle"), Thinking("thinking"), Working("working"),
    Error("error", cycles = 2), Done("done", cycles = 1, hold = 1), Tap("surprised", cycles = 1)
}

private fun AgentRunPhase.pose() = when (this) {
    AgentRunPhase.COMPLETED -> Pose.Done
    AgentRunPhase.FAILED -> Pose.Error
    AgentRunPhase.WAITING_MODEL, AgentRunPhase.THINKING, AgentRunPhase.QUEUED,
    AgentRunPhase.RETRYING, AgentRunPhase.RECONNECTING -> Pose.Thinking
    AgentRunPhase.GENERATING, AgentRunPhase.READING, AgentRunPhase.SEARCHING,
    AgentRunPhase.EDITING, AgentRunPhase.RUNNING_COMMAND, AgentRunPhase.CALLING_MCP,
    AgentRunPhase.TESTING_BUILDING, AgentRunPhase.DELEGATING, AgentRunPhase.COMPACTING -> Pose.Working
    AgentRunPhase.IDLE, AgentRunPhase.INTERRUPTED, AgentRunPhase.CANCELED,
    AgentRunPhase.WAITING_INPUT, AgentRunPhase.WAITING_APPROVAL, AgentRunPhase.RATE_LIMITED -> Pose.Idle
}

private data class Strip(
    val pose: Pose,
    val image: ImageBitmap,
    val frame: IntSize,
    val seat: Float,
    val ticks: IntArray,
    val period: Int
)

private const val Folder = "crimson_iris/"

/** Scoped to the visible chat. Two 1536 × 256 strips occupy about 3 MiB in ARGB_8888. */
private class IrisAssets(private val assets: AssetManager) {
    private val sheets = LruCache<Pose, Strip>(2)
    private val states by lazy {
        val json = assets.open(Folder + "manifest.json").bufferedReader().use { it.readText() }
        JSONObject(json).getJSONArray("states")
    }

    fun load(pose: Pose): Strip? {
        sheets.get(pose)?.let { return it }
        val item = (0 until states.length()).asSequence().map { states.getJSONObject(it) }
            .firstOrNull { it.getString("id") == pose.id } ?: return null
        val frame = IntSize(item.getInt("frameWidth"), item.getInt("frameHeight"))
        val count = item.getInt("frameCount")
        val fps = item.getInt("fps")
        val seat = item.getJSONArray("seatAnchor").getDouble(1).toFloat()
        val sequence = item.getJSONArray("ticks")
        val ticks = IntArray(sequence.length()) { sequence.getInt(it) }
        if (fps <= 0 || ticks.isEmpty() || ticks.any { it !in 0 until count } || pose.hold >= count) return null
        val bitmap = assets.open(Folder + item.getString("sheet")).use { BitmapFactory.decodeStream(it) }
            ?.asImageBitmap() ?: return null
        if (bitmap.width != frame.width * count || bitmap.height != frame.height) return null
        bitmap.prepareToDraw()
        return Strip(pose, bitmap, frame, seat, ticks, ticks.size * 1000 / fps).also { sheets.put(pose, it) }
    }
}

@Composable
internal fun CrimsonIris(phase: AgentRunPhase, visible: Boolean) {
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    val foreground = visible && lifecycle.isAtLeast(Lifecycle.State.RESUMED) && LocalWindowInfo.current.isWindowFocused
    val reduced = AgclioDesign.reducedMotion
    val actual = phase.pose()
    // A real transition cancels a greeting immediately. Never hide success or failure.
    var greeting by remember(actual, foreground, reduced) { mutableStateOf(false) }
    val target = if (greeting) Pose.Tap else actual
    val assets = LocalContext.current.assets
    val store = remember(assets) { IrisAssets(assets) }
    // Retain the last strip during a switch; never decode a bitmap on the UI thread.
    val strip by produceState<Strip?>(null, store, target, foreground) {
        if (!foreground) return@produceState
        value = withContext(Dispatchers.IO) {
            try {
                store.load(target)
            } catch (_: IOException) {
                null
            } catch (_: JSONException) {
                null
            }
        }
        if (value == null && target == Pose.Tap) greeting = false
    }
    val current = strip
    val canGreet = foreground && !reduced && !greeting && !phase.isTerminal && current?.pose == target
    val title = stringResource(R.string.chat_companion_iris)
    val greet = stringResource(R.string.chat_companion_greet)
    val tap = if (canGreet) Modifier.focusProperties { canFocus = false }
        .clickable(onClickLabel = greet) { greeting = true } else Modifier
    // The shared status row already has a 6dp gutter. Only the drawing, not the
    // touch target, crosses the input edge. Reserve the same space before decoding.
    val slot = Modifier.width(PetSide).height(48.dp).then(tap)
        .semantics { contentDescription = title }
    if (current == null) {
        Box(slot)
        return
    }
    key(current.pose) {
        val running = foreground && !reduced && current.pose == target
        var held by remember { mutableStateOf(false) }
        LaunchedEffect(running) {
            if (running && !held && target.cycles > 0) {
                delay(current.period.toLong() * target.cycles)
                if (target == Pose.Tap) greeting = false else held = true
            }
        }
        val clock = AppMotion.repeatingPhase(running && !held, current.period, "crimson-iris")
        val frame by remember(current, clock, reduced, held) {
            derivedStateOf {
                when {
                    reduced -> 0
                    held -> current.pose.hold
                    else -> current.ticks[((clock?.value ?: 0f) * current.ticks.size).toInt() % current.ticks.size]
                }
            }
        }
        Canvas(slot) {
            val side = size.width.roundToInt()
            val top = (size.height + 6.dp.toPx() - current.seat * side).roundToInt()
            drawImage(
                image = current.image,
                srcOffset = IntOffset(frame * current.frame.width, 0),
                srcSize = current.frame,
                dstOffset = IntOffset(0, top),
                dstSize = IntSize(side, side),
                filterQuality = FilterQuality.Low
            )
        }
    }
}
