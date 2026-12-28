package com.agclio.data.remote.services

import android.util.Log
import com.agclio.data.preferences.AuthPreferences
import com.agclio.domain.model.AiModel
import com.agclio.domain.model.ModelFamily
import com.agclio.domain.model.NativeModelContextOption
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * Dedicated RPC service for AI models and user quota telemetry.
 * Uses framed gRPC-Web JSON transport without generated protobuf stubs.
 */
class AgyModelService {
    companion object {
        private const val TAG = "AgyModelService"
        val instance by lazy { AgyModelService() }

        private const val MODEL_UNSPECIFIED = "MODEL_UNSPECIFIED"
        private val PLACEHOLDER_MODEL_REGEX = Regex("^MODEL_PLACEHOLDER_M(\\d+)$")

        private val NAMED_MODEL_NUMBERS = mapOf(
            "MODEL_UNSPECIFIED" to 0,
            "MODEL_CHAT_20706" to 235,
            "MODEL_GOOGLE_GEMINI_2_5_PRO" to 246,
            "MODEL_CHAT_23310" to 269,
            "MODEL_CLAUDE_4_SONNET" to 281,
            "MODEL_CLAUDE_4_SONNET_THINKING" to 282,
            "MODEL_CLAUDE_4_OPUS" to 290,
            "MODEL_CLAUDE_4_OPUS_THINKING" to 291,
            "MODEL_GOOGLE_GEMINI_2_5_FLASH" to 312,
            "MODEL_GOOGLE_GEMINI_2_5_FLASH_THINKING" to 313,
            "MODEL_GOOGLE_GEMINI_TRAINING_POLICY" to 323,
            "MODEL_GOOGLE_GEMINI_INTERNAL_BYOM" to 326,
            "MODEL_GOOGLE_GEMINI_FOR_GOOGLE_2_5_PRO" to 327,
            "MODEL_GOOGLE_GEMINI_NEMOSREEF" to 328,
            "MODEL_GOOGLE_GEMINI_2_5_FLASH_THINKING_TOOLS" to 329,
            "MODEL_GOOGLE_GEMINI_2_5_FLASH_LITE" to 330,
            "MODEL_GOOGLE_GEMINI_2_5_PRO_EVAL" to 331,
            "MODEL_GOOGLE_GEMINI_2_5_FLASH_IMAGE_PREVIEW" to 332,
            "MODEL_CLAUDE_4_5_SONNET" to 333,
            "MODEL_CLAUDE_4_5_SONNET_THINKING" to 334,
            "MODEL_GOOGLE_GEMINI_COMPUTER_USE_EXPERIMENTAL" to 335,
            "MODEL_GOOGLE_GEMINI_HORIZONDAWN" to 336,
            "MODEL_GOOGLE_GEMINI_PUREPRISM" to 337,
            "MODEL_GOOGLE_GEMINI_GENTLEISLAND" to 338,
            "MODEL_GOOGLE_GEMINI_RAINSONG" to 339,
            "MODEL_CLAUDE_4_5_HAIKU" to 340,
            "MODEL_CLAUDE_4_5_HAIKU_THINKING" to 341,
            "MODEL_OPENAI_GPT_OSS_120B_MEDIUM" to 342,
            "MODEL_GOOGLE_GEMINI_ORIONFIRE" to 343,
            "MODEL_GOOGLE_GEMINI_INTERNAL_TAB_FLASH_LITE" to 344,
            "MODEL_GOOGLE_GEMINI_INTERNAL_TAB_JUMP_FLASH_LITE" to 345,
            "MODEL_GOOGLE_JARVIS_PROXY" to 346,
            "MODEL_GOOGLE_GEMINI_COSMICFORGE" to 347,
            "MODEL_GOOGLE_GEMINI_RIFTRUNNER" to 348,
            "MODEL_GOOGLE_JARVIS_V4S" to 349,
            "MODEL_GOOGLE_GEMINI_INFINITYJET" to 350,
            "MODEL_GOOGLE_GEMINI_INFINITYBLOOM" to 351,
            "MODEL_GOOGLE_GEMINI_RIFTRUNNER_THINKING_LOW" to 352,
            "MODEL_GOOGLE_GEMINI_RIFTRUNNER_THINKING_HIGH" to 353,
            "MODEL_GOOGLE_GEMINI_EXAMPLE_GEMAX_SAMPLER" to 354,
        )

        private val NAMED_MODEL_BY_NUMBER = NAMED_MODEL_NUMBERS.entries.associate { (k, v) -> v to k }

        private val keyToModelEnum = ConcurrentHashMap<String, String>()
        private val slugToModelEnum = ConcurrentHashMap<String, String>()

        /** "Gemini 4 Argon (Medium)" → "gemini-4-argon-medium": how cloud chats name the model of a reply. */
        fun modelSlug(name: String): String =
            name.lowercase().replace(Regex("[^a-z0-9.]+"), "-").trim('-')

        fun updateModelRegistry(models: List<AiModel>) {
            if (models.isEmpty()) return
            models.forEach { m ->
                if (m.key.isNotBlank()) {
                    keyToModelEnum[m.key.lowercase()] = m.id
                }
                keyToModelEnum[m.displayName.lowercase()] = m.id
                slugToModelEnum[modelSlug(m.displayName)] = m.id
            }
        }

        fun resolveModelEnum(rawInput: String?): String {
            val model = rawInput.orEmpty().trim()
            if (model.isEmpty() || model.startsWith("MODEL_")) return model
            return keyToModelEnum[model.lowercase()] ?: model
        }

        fun resolveModelNumber(rawInput: String?): Int {
            val name = resolveModelEnum(rawInput)
            if (name.isEmpty()) return 0
            NAMED_MODEL_NUMBERS[name]?.let { return it }
            PLACEHOLDER_MODEL_REGEX.matchEntire(name)?.groupValues?.get(1)?.toIntOrNull()?.let { n ->
                return 1000 + n
            }
            return 0
        }

        internal fun modelNameForNumber(number: Int): String =
            NAMED_MODEL_BY_NUMBER[number]
                ?: if (number >= 1000) "MODEL_PLACEHOLDER_M${number - 1000}" else MODEL_UNSPECIFIED

        private fun resolveJsonModelEnum(obj: JSONObject?, key: String): String {
            val raw = obj?.opt(key) ?: return MODEL_UNSPECIFIED
            if (raw === JSONObject.NULL) return MODEL_UNSPECIFIED
            return when (raw) {
                is Number -> modelNameForNumber(raw.toInt())
                is String -> raw.trim().let { text ->
                    if (text.isEmpty()) MODEL_UNSPECIFIED
                    else text.toIntOrNull()?.let(::modelNameForNumber) ?: text
                }
                else -> MODEL_UNSPECIFIED
            }
        }
    }

    /**
     * Fetches all available models from daemon via framed gRPC-Web JSON and maps them to AiModel.
     */
    suspend fun getAvailableModels(
        forceRefresh: Boolean = false,
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Result<List<AiModel>> = withContext(Dispatchers.IO) {
        try {
            val req = JSONObject().put("forceRefresh", forceRefresh)
            val operation = kotlinx.coroutines.currentCoroutineContext()[AgyHubPinnedOperation]
                ?: AgyHubPinnedOperation.capture()
            val (response, configs) = withContext(operation) {
                withAgyHubJsonAccount(hubUrl) { client ->
                    val available = checkNotNull(
                        client.unary("GetAvailableModels", req, requireBody = true).optJSONObject("response")
                    ) {
                        "Empty models response from server"
                    }
                    // Capability enrichment is optional: old Hub versions can
                    // still supply their original model list. No prompt probing.
                    val native = try {
                        client.unary(
                            method = "GetCascadeModelConfigs",
                            body = JSONObject().put("metadata", JSONObject()).put("filter", true),
                        )
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    }
                    available to native
                }.getOrThrow()
            }
            operation.verify()

            val modelsObj = response.optJSONObject("models") ?: JSONObject()
            val agentSorts = response.optJSONArray("agentModelSorts").mapObjects { it }
            val sorts = agentSorts.ifEmpty { response.optJSONArray("battleModeModelSorts").mapObjects { it } }
            val sortedIds = mutableListOf<String>()

            for (sort in sorts) {
                for (grp in sort.optJSONArray("groups").mapObjects { it }) {
                    for (mid in grp.protoStringList("modelIds")) {
                        if (mid.isNotBlank() && !sortedIds.contains(mid)) {
                            sortedIds.add(mid)
                        }
                    }
                }
            }

            val keysToProcess = if (sortedIds.isNotEmpty()) {
                sortedIds
            } else {
                buildList {
                    val keys = modelsObj.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        val details = modelsObj.optJSONObject(key) ?: continue
                        if (!details.protoBool("isInternal") && !details.protoBool("disabled") &&
                            details.protoString("displayName").isNotBlank()
                        ) {
                            add(key)
                        }
                    }
                }
            }

            val clientModelConfigs = configs?.optJSONArray("clientModelConfigs").mapObjects { it }
            val defaultAgentModelId = response.protoString("defaultAgentModelId")
            val resultList = mutableListOf<AiModel>()

            for (key in keysToProcess) {
                val details = modelsObj.optJSONObject(key) ?: continue
                if (details.protoBool("disabled")) continue
                if (details.protoBool("isInternal")) continue

                val displayName = details.protoString("displayName").ifBlank { key }
                val modelEnum = resolveJsonModelEnum(details, "model")
                val modelEnumName = if (modelEnum != MODEL_UNSPECIFIED) modelEnum else key
                val supportsThinking = details.protoBool("supportsThinking")

                // Never merge model aliases or infer identities from labels.
                val config = clientModelConfigs.singleOrNull { cfg ->
                    val cfgModel = resolveJsonModelEnum(cfg.optJSONObject("modelOrAlias"), "model")
                    cfg.protoString("modelId") == key && !cfg.protoBool("disabled") &&
                        (cfgModel == MODEL_UNSPECIFIED || cfgModel == modelEnum)
                }
                val contextOptions = config?.optJSONArray("contextWindowOptions").mapObjects { opt ->
                    NativeModelContextOption(
                        name = opt.protoString("name"),
                        description = opt.protoString("description"),
                        expensive = opt.protoBool("expensive"),
                    )
                }.filter { it.name.isNotBlank() }.distinctBy { it.name }

                var baseName = displayName
                var tier: String? = null
                val tierMatch =
                    Regex("^(.*?)\\s*\\((Extra Low|Extra High|XHigh|Extra|Max|High|Medium|Low|Med|Thinking)\\)$", RegexOption.IGNORE_CASE).find(baseName)
                if (tierMatch != null) {
                    baseName = tierMatch.groupValues[1].trim()
                    tier = tierMatch.groupValues[2].replaceFirstChar {
                        if (it.isLowerCase()) it.titlecase() else it.toString()
                    }
                }

                val family = when {
                    displayName.contains("claude", ignoreCase = true) || key.contains("claude", ignoreCase = true) -> ModelFamily.CLAUDE
                    displayName.contains("gemini", ignoreCase = true) || key.contains("gemini", ignoreCase = true) -> ModelFamily.GEMINI
                    else -> ModelFamily.OTHER
                }

                resultList.add(
                    AiModel(
                        id = modelEnumName,
                        displayName = displayName,
                        family = family,
                        supportsThinking = supportsThinking,
                        description = details.protoString("description"),
                        key = key,
                        baseName = baseName,
                        tier = tier,
                        isDefault = defaultAgentModelId == key,
                        supportsImages = true.takeIf {
                            details.protoBool("supportsImages") || config?.protoBool("supportsImages") == true
                        },
                        nativeMaxTokens = details.protoInt("maxTokens").takeIf { it > 0 },
                        nativeMaxOutputTokens = details.protoInt("maxOutputTokens").takeIf { it > 0 },
                        nativeContextOptions = contextOptions,
                    )
                )
            }

            operation.verify()
            Result.success(resultList)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Log.e(TAG, "getAvailableModels failed: ${e.javaClass.simpleName}")
            Result.failure(e)
        }
    }
}

