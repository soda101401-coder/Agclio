package com.agclio.domain.model

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.util.Locale
import kotlin.math.roundToInt

/**
 * One plan-limit window as the pickers show it: share left (0..1) and when it resets. [oneDecimal]: the server sends
 * more than whole percents (Antigravity: 0.4881588), so it is shown as "48.8%"; Claude's are whole percents.
 */
data class QuotaWindowUi(
    val label: String,
    val remaining: Float,
    val resetIso: String? = null,
    val countdown: String? = null,
    val oneDecimal: Boolean = false,
    /** The last Rust account-window change, in percentage points, not a turn charge. */
    val accountDeltaUsedPercent: Double? = null,
    /** Native receipt timestamp, not when this card happened to open. */
    val observedAtMs: Long? = null,
)

/** "48.8%" / "49%" for a share left; the model picker and the chat pill both use this, so they always match. */
/**
 * Models that share the same plan limits: one of Antigravity's quota groups, or Claude's plan-wide / per-model limits.
 * [weekly] lists every weekly limit the group counts against, its own first (Fable: its share, then all models).
 */
data class QuotaGroup(
    val id: String,
    val title: String,
    val fiveHour: QuotaWindowUi? = null,
    val weekly: List<QuotaWindowUi> = emptyList(),
    val description: String = ""
) {
    /** The weekly limit that runs out first. */
    val tightestWeekly: QuotaWindowUi? get() = weekly.minByOrNull { it.remaining }

    /** The windows a section header shows: 5h, then the group's own weekly limit. */
    val headerWindows: List<QuotaWindowUi> get() = listOfNotNull(fiveHour, weekly.firstOrNull())

    /** The window the chat pill shows: 5h when asked for and the group has one, otherwise the tightest weekly limit. */
    fun pillWindow(pref: QuotaPillWindow): QuotaWindowUi? =
        if (pref == QuotaPillWindow.FIVE_HOUR) fiveHour ?: tightestWeekly else tightestWeekly ?: fiveHour

    /** The quota of [modelId] in this group, as the chat pill reads it. */
    fun toModelQuota(modelId: String, pref: QuotaPillWindow): ModelQuota {
        val week = tightestWeekly
        val pill = pillWindow(pref)
        return ModelQuota(
            modelId = modelId,
            remainingFraction = fiveHour?.remaining,
            resetTime = fiveHour?.resetIso,
            usedPercentage = fiveHour?.let { usedPct(it.remaining) },
            resetCountdown = fiveHour?.countdown,
            weeklyRemainingFraction = week?.remaining,
            weeklyUsedPercentage = week?.let { usedPct(it.remaining) },
            weeklyResetCountdown = week?.countdown,
            pillFraction = pill?.remaining,
            pillIsWeekly = pill != null && pill !== fiveHour,
            pillOneDecimal = pill?.oneDecimal == true
        )
    }

    private fun usedPct(remaining: Float) = String.format(Locale.US, "%.1f%%", (1f - remaining) * 100f)
}

/** Which limit the model pill in the chat shows. */
enum class QuotaPillWindow { FIVE_HOUR, WEEKLY }

enum class QuotaAgent(val prefKey: String) { AGY("agy"), CLAUDE("claude") }

/**
 * The user's choices, kept on this device: which group each model counts against (wins over the automatic one, so a
 * wrong guess or a renamed model can be fixed without an app update) and which window the chat pill shows.
 */
object ModelGroupPrefs {
    private const val FILE = "model_quota_groups"

    @Volatile
    private var prefs: SharedPreferences? = null
    private val overrideFlows = QuotaAgent.entries.associateWith { MutableStateFlow<Map<String, String>>(emptyMap()) }
    private val pillFlows = QuotaAgent.entries.associateWith { MutableStateFlow(QuotaPillWindow.FIVE_HOUR) }
    private val overrideViews = overrideFlows.mapValues { it.value.asStateFlow() }
    private val pillViews = pillFlows.mapValues { it.value.asStateFlow() }

    fun init(context: Context) {
        if (prefs != null) return
        synchronized(this) {
            if (prefs != null) return
            val p = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            QuotaAgent.entries.forEach { agent ->
                overrideFlows.getValue(agent).value = parse(p.getString("overrides_${agent.prefKey}", null))
                pillFlows.getValue(agent).value = p.getString("pill_${agent.prefKey}", null)
                    ?.let { runCatching { QuotaPillWindow.valueOf(it) }.getOrNull() } ?: QuotaPillWindow.FIVE_HOUR
            }
            prefs = p
        }
    }

    /** Model key → group id, for the models the user moved. */
    fun overrides(agent: QuotaAgent): StateFlow<Map<String, String>> = overrideViews.getValue(agent)

    fun pillWindow(agent: QuotaAgent): StateFlow<QuotaPillWindow> = pillViews.getValue(agent)

    /** Puts [modelKey] in group [groupId]; null puts it back in its automatic group. */
    fun setGroup(agent: QuotaAgent, modelKey: String, groupId: String?) {
        val flow = overrideFlows.getValue(agent)
        flow.value = if (groupId == null) flow.value - modelKey else flow.value + (modelKey to groupId)
        prefs?.edit()?.putString("overrides_${agent.prefKey}", JSONObject(flow.value).toString())?.apply()
    }

    fun setPillWindow(agent: QuotaAgent, window: QuotaPillWindow) {
        pillFlows.getValue(agent).value = window
        prefs?.edit()?.putString("pill_${agent.prefKey}", window.name)?.apply()
    }

    private fun parse(json: String?): Map<String, String> = runCatching {
        val o = JSONObject(json ?: return emptyMap())
        o.keys().asSequence().associateWith { o.getString(it) }
    }.getOrDefault(emptyMap())
}

/** The group a model counts against: the user's choice while that group still exists, otherwise [auto]. */
fun resolveQuotaGroup(groups: List<QuotaGroup>, modelKey: String, overrides: Map<String, String>, auto: () -> QuotaGroup?): QuotaGroup? =
    overrides[modelKey]?.let { id -> groups.firstOrNull { it.id == id } } ?: auto()

/** Antigravity's quota groups (RetrieveUserQuotaSummary) and which group each model falls in. */
object AgyQuotaGroups {
    fun modelKey(m: AiModel): String = agyModelKey(m)

    fun groups(summary: QuotaSummaryResponse?): List<QuotaGroup> = summary?.groups.orEmpty().map { g ->
        QuotaGroup(
            id = g.groupId.ifBlank { g.groupName.lowercase(Locale.ROOT).replace(" ", "_") },
            title = g.groupName.ifBlank { g.groupId },
            fiveHour = g.fiveHour?.toUi("5h"),
            // a bucket the old parser could not place keeps its own label
            weekly = listOfNotNull(g.weekly?.toUi("7d")),
            description = g.description
        )
    }

    fun groupOf(m: AiModel, groups: List<QuotaGroup>, overrides: Map<String, String>): QuotaGroup? {
        val override = overrides[modelKey(m)]
        groups.singleOrNull { it.id == override }?.let { return it }
        // Older AGY receipts collapsed families into these IDs. Migrate only
        // when the new authentic group catalog still has one matching bucket.
        if (override in setOf("gemini", "argon", "claude_gpt")) {
            groups.filter { group ->
                val title = words(group.title)
                when (override) {
                    "gemini" -> "gemini" in title && "argon" !in title
                    "argon" -> "argon" in title
                    "claude_gpt" -> "claude" in title || "gpt" in title
                    else -> false
                }
            }.singleOrNull()?.let { return it }
        }
        return autoGroup(m, groups)
    }

    /** Match the native model identity to an unambiguous reported group's title or listed models.
     * A legacy single family bucket remains usable; an unrelated or ambiguous bucket never supplies a ring.
     */
    fun autoGroup(m: AiModel, groups: List<QuotaGroup>): QuotaGroup? {
        if (groups.isEmpty()) return null
        val modelWords = words(listOf(m.baseName, agyModelDisplayTitle(m.displayName), m.key, m.id).joinToString(" "))
        val titles = groups.map { it to words(it.title) }
            .filter { (_, title) -> title.isNotEmpty() && modelWords.containsAll(title) }
        val specific = titles.filter { (_, title) -> title.size >= 2 }
        if (specific.isNotEmpty()) {
            val size = specific.maxOf { it.second.size }
            return specific.filter { it.second.size == size }.singleOrNull()?.first
        }
        val listed = groups.filter { g ->
            g.description.contains("within this group", ignoreCase = true) &&
                g.description.substringAfter(':').split(',').any { item ->
                    words(item).let { it.isNotEmpty() && modelWords.containsAll(it) }
                }
        }
        if (listed.isNotEmpty()) return listed.singleOrNull()
        if (titles.isNotEmpty()) return titles.singleOrNull()?.first

        // The historic quota API returned one bucket per family, using these IDs.
        // Only an explicit generic bucket ID or title is a match, never another named model.
        return when {
            "argon" in modelWords -> groups.singleOrNull { it.id.equals("argon", true) && "argon" in words(it.title) }
            "claude" in modelWords || "gpt" in modelWords ->
                groups.singleOrNull { it.id == "claude_gpt" && words(it.title).any { word -> word == "claude" || word == "gpt" } }
            "gemini" in modelWords ->
                groups.singleOrNull { (it.id == "gemini" || words(it.title) == setOf("gemini")) && words(it.title) == setOf("gemini") }
            else -> null
        }
    }

    private fun words(s: String): Set<String> =
        s.lowercase(Locale.ROOT).split(Regex("[^a-z0-9.]+")).filter {
            it.isNotBlank() && it !in setOf("model", "models", "and", "low", "medium", "high", "xhigh", "thinking")
        }.toSet()

    private fun QuotaWindowInfo.toUi(label: String) =
        QuotaWindowUi(label, remainingFraction, resetTime, countdown.ifBlank { null }, oneDecimal = true)
}
