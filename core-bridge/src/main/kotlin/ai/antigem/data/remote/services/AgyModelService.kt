package ai.antigem.data.remote.services

import android.util.Log
import ai.antigem.data.preferences.AuthPreferences

import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ModelFamily
import ai.antigem.domain.model.ModelQuotaGroup
import ai.antigem.domain.model.QuotaSummaryResponse
import ai.antigem.domain.model.QuotaWindowInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet

import exa.language_server_pb.GetAvailableModelsRequest
import exa.language_server_pb.GetCascadeModelConfigsRequest
import ai.antigem.domain.model.NativeModelContextOption
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.remote.AgyAccounts
import kotlinx.coroutines.CancellationException
import exa.language_server_pb.Model
import exa.language_server_pb.RetrieveUserQuotaSummaryRequest

/**
 * Dedicated RPC service for AI models and user quota telemetry.
 */
class AgyModelService {
    companion object {
        private const val TAG = "AgyModelService"
        val instance by lazy { AgyModelService() }

        private val ISO_FORMAT = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }

        private val keyToModelEnum = ConcurrentHashMap<String, String>()
        private val nameToModelEnum = ConcurrentHashMap<String, String>()
        private val slugToModelEnum = ConcurrentHashMap<String, String>()
        private val allValidEnums = CopyOnWriteArraySet<String>()

        @Volatile
        private var defaultModelEnum: String = ""

        /** "Gemini 4 Argon (Medium)" → "gemini-4-argon-medium": how cloud chats name the model of a reply. */
        fun modelSlug(name: String): String =
            name.lowercase().replace(Regex("[^a-z0-9.]+"), "-").trim('-')

        /**
         * The model enum of a cloud chat reply's model name (its `model_info`, e.g. "gemini-4-argon-medium"), or null
         * when no listed model has that name.
         */
        fun modelEnumForCloudName(name: String?): String? =
            name?.takeIf { it.isNotBlank() }?.let { slugToModelEnum[modelSlug(it)] }

        fun updateModelRegistry(models: List<AiModel>) {
            if (models.isEmpty()) return
            models.forEach { m ->
                allValidEnums.add(m.id)
                if (m.key.isNotBlank()) {
                    keyToModelEnum[m.key.lowercase()] = m.id
                }
                keyToModelEnum[m.displayName.lowercase()] = m.id
                slugToModelEnum[modelSlug(m.displayName)] = m.id
                if (m.baseName.isNotBlank()) {
                    nameToModelEnum[m.baseName.lowercase()] = m.id
                }
            }
            if (defaultModelEnum.isBlank() || !allValidEnums.contains(defaultModelEnum)) {
                defaultModelEnum = models.firstOrNull {
                    it.displayName.contains("flash", ignoreCase = true) || it.key.contains("flash", ignoreCase = true)
                }?.id ?: models.first().id
            }
        }

        fun resolveModelEnum(rawInput: String?): String {
            if (rawInput.isNullOrBlank()) return defaultModelEnum.ifBlank { "MODEL_PLACEHOLDER_M319" }
            if (allValidEnums.contains(rawInput)) return rawInput

            val lower = rawInput.lowercase().trim()
            keyToModelEnum[lower]?.let { return it }
            nameToModelEnum[lower]?.let { return it }

            for ((k, v) in keyToModelEnum) {
                if (lower.contains(k) || k.contains(lower)) return v
            }

            if (rawInput.startsWith("MODEL_")) return rawInput
            return defaultModelEnum.ifBlank { rawInput }
        }

        fun formatQuotaResetCountdown(isoString: String?): String {
            if (isoString.isNullOrBlank()) return ""
            return try {
                val cleanIso = if (isoString.length > 19) isoString.substring(0, 19) else isoString
                val targetTime = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("UTC")
                }.parse(cleanIso)?.time ?: return ""

                val now = System.currentTimeMillis()
                val diffMs = targetTime - now
                if (diffMs <= 0) return "Resetting soon"

                val hours = (diffMs / (1000 * 60 * 60)).toInt()
                val mins = ((diffMs % (1000 * 60 * 60)) / (1000 * 60)).toInt()
                val parts = mutableListOf<String>()
                if (hours > 0) parts.add("${hours}h")
                if (mins > 0 || hours == 0) parts.add("${mins}m")
                "Resets in " + parts.joinToString(" ")
            } catch (e: Exception) {
                ""
            }
        }
    }

    /**
     * Fetches all available models from daemon via typed AgyLanguageService and maps them to AiModel.
     */
    suspend fun getAvailableModels(
        forceRefresh: Boolean = false,
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Result<List<AiModel>> = withContext(Dispatchers.IO) {
        try {
            val req = GetAvailableModelsRequest(force_refresh = forceRefresh)
            val identity = LocalServerManager.agyHubPreviewStatus.value
            val account = AgyAccounts.executionGeneration
            val (response, configs) = withAgyHub(hubUrl) { client ->
                val available = checkNotNull(client.GetAvailableModels().execute(req).response) {
                    "Empty models response from server"
                }
                // Capability enrichment is optional: old Hub versions can
                // still supply their original model list. No prompt probing.
                val native = try {
                    client.GetCascadeModelConfigs().execute(GetCascadeModelConfigsRequest(filter = true))
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { null }
                available to native
            }.getOrThrow()
            fun verifyIdentity() {
                val current = LocalServerManager.agyHubPreviewStatus.value
                check(AuthPreferences.currentHubUrl == hubUrl &&
                    identity.hostGeneration == current.hostGeneration && identity.generation == current.generation &&
                    identity.accountRevision == current.accountRevision && account == AgyAccounts.executionGeneration) {
                    "Hub model account or instance changed"
                }
            }
            verifyIdentity()

            val modelsMap = response.models
            val sorts = response.agent_model_sorts.ifEmpty { response.battle_mode_model_sorts }
            val sortedIds = mutableListOf<String>()

            for (sort in sorts) {
                for (grp in sort.groups) {
                    for (mid in grp.model_ids) {
                        if (mid.isNotBlank() && !sortedIds.contains(mid)) {
                            sortedIds.add(mid)
                        }
                    }
                }
            }

            val keysToProcess = if (sortedIds.isNotEmpty()) {
                sortedIds
            } else {
                response.models.mapNotNull { (key, details) ->
                    if (!details.is_internal && !details.disabled && details.display_name.isNotBlank()) {
                        key
                    } else null
                }
            }

            val resultList = mutableListOf<AiModel>()
            for (key in keysToProcess) {
                val details = modelsMap[key] ?: continue
                if (details.disabled) continue
                if (details.is_internal) continue

                val displayName = details.display_name.ifBlank { key }
                val modelEnum = details.model
                val modelEnumName = if (modelEnum != Model.MODEL_UNSPECIFIED) {
                    modelEnum.name
                } else {
                    key
                }
                val supportsThinking = details.supports_thinking
                // Never merge model aliases or infer identities from labels.
                val config = configs?.client_model_configs?.singleOrNull {
                    it.model_id == key && !it.disabled &&
                        (it.model_or_alias?.model == null ||
                         it.model_or_alias?.model == Model.MODEL_UNSPECIFIED ||
                         it.model_or_alias?.model == modelEnum)
                }
                val contextOptions = config?.context_window_options.orEmpty()
                    .filter { it.name.isNotBlank() }.distinctBy { it.name }
                    .map { NativeModelContextOption(it.name, it.description, it.expensive) }

                var baseName = displayName
                var tier: String? = null
                val tierMatch =
                    Regex("^(.*?)\\s*\\((High|Medium|Low|Med|Thinking)\\)$", RegexOption.IGNORE_CASE).find(baseName)
                if (tierMatch != null) {
                    baseName = tierMatch.groupValues[1].trim()
                    tier =
                        tierMatch.groupValues[2].replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
                }

                val family = when {
                    displayName.contains("claude", ignoreCase = true) || key.contains(
                        "claude",
                        ignoreCase = true
                    ) -> ModelFamily.CLAUDE

                    else -> ModelFamily.GEMINI
                }

                resultList.add(
                    AiModel(
                        id = modelEnumName,
                        displayName = displayName,
                        family = family,
                        supportsThinking = supportsThinking,
                        description = details.description,
                        key = key,
                        baseName = baseName,
                        tier = tier,
                        isDefault = response.default_agent_model_id == key,
                        supportsImages = true.takeIf { details.supports_images || config?.supports_images == true },
                        nativeMaxTokens = details.max_tokens.takeIf { it > 0 },
                        nativeMaxOutputTokens = details.max_output_tokens.takeIf { it > 0 },
                        nativeContextOptions = contextOptions
                    )
                )
            }

            verifyIdentity()
            updateModelRegistry(resultList)
            Result.success(resultList)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (e: Exception) {
            Log.e(TAG, "getAvailableModels failed: ${e.javaClass.simpleName}")
            Result.failure(e)
        }
    }

    /**
     * Fetches user quota summary (5-hour and weekly buckets) from RetrieveUserQuotaSummary via typed AgyLanguageService
     */
    suspend fun retrieveUserQuotaSummary(
        forceRefresh: Boolean = false,
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Result<QuotaSummaryResponse> = withContext(Dispatchers.IO) {
        try {
            val req = RetrieveUserQuotaSummaryRequest(force_refresh = forceRefresh)
            val identity = LocalServerManager.agyHubPreviewStatus.value
            val account = AgyAccounts.executionGeneration
            val quotaResp = withAgyHub(hubUrl) { client ->
                checkNotNull(client.RetrieveUserQuotaSummary().execute(req).response) {
                    "Empty quota response from server"
                }
            }.getOrThrow()
            val groupsList = mutableListOf<ModelQuotaGroup>()

            if (quotaResp != null) {
                for (grp in quotaResp.groups) {
                    val dispName = grp.display_name
                    val desc = grp.description
                    val buckets = grp.buckets

                    var fiveHourInfo: QuotaWindowInfo? = null
                    var weeklyInfo: QuotaWindowInfo? = null

                    for (b in buckets) {
                        val window = b.window
                        val remFraction = b.remaining_fraction
                        if (!remFraction.isFinite() || remFraction !in 0f..1f) continue
                        val remPct = String.format(Locale.US, "%.1f%%", remFraction * 100f)
                        val usedPct = String.format(Locale.US, "%.1f%%", (1.0f - remFraction) * 100f)
                        val resetTime = b.reset_time?.let { ts ->
                            val epochMs = ts.seconds * 1000L + (ts.nanos / 1_000_000L)
                            ISO_FORMAT.format(Date(epochMs))
                        }
                        val bDesc = b.description
                        val countdown = formatQuotaResetCountdown(resetTime)

                        val windowInfo = QuotaWindowInfo(
                            window = window,
                            displayName = b.display_name.ifBlank { window },
                            remainingFraction = remFraction,
                            remainingPct = remPct,
                            usedPct = usedPct,
                            resetTime = resetTime,
                            countdown = countdown,
                            description = bDesc
                        )

                        if (window.contains("5h", ignoreCase = true)) {
                            fiveHourInfo = windowInfo
                        } else if (window.contains("week", ignoreCase = true) || window.contains(
                                "7d",
                                ignoreCase = true
                            )
                        ) {
                            weeklyInfo = windowInfo
                        }
                    }

                    val gId = when {
                        dispName.contains("argon", ignoreCase = true) -> "argon"
                        dispName.contains("claude", ignoreCase = true) || dispName.contains(
                            "gpt",
                            ignoreCase = true
                        ) -> "claude_gpt"
                        dispName.contains("gemini", ignoreCase = true) -> "gemini"

                        else -> dispName.lowercase().replace(" ", "_")
                    }

                    groupsList.add(
                        ModelQuotaGroup(
                            groupId = gId,
                            groupName = dispName,
                            description = desc,
                            fiveHour = fiveHourInfo,
                            weekly = weeklyInfo
                        )
                    )
                }
            }

            val current = LocalServerManager.agyHubPreviewStatus.value
            check(AuthPreferences.currentHubUrl == hubUrl &&
                identity.hostGeneration == current.hostGeneration && identity.generation == current.generation &&
                identity.accountRevision == current.accountRevision && account == AgyAccounts.executionGeneration) {
                "Hub quota account or instance changed"
            }
            Result.success(
                QuotaSummaryResponse(
                    groups = groupsList,
                    lastUpdated = ISO_FORMAT.format(Date())
                )
            )
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (e: Exception) {
            Log.e(TAG, "retrieveUserQuotaSummary failed: ${e.javaClass.simpleName}")
            Result.failure(e)
        }
    }
}

