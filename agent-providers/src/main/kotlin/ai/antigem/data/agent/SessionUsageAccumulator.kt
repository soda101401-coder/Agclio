package ai.antigem.data.agent

import ai.antigem.data.remote.UsageLedgerBridgeClient
import ai.antigem.domain.model.ContextCompactionRecord
import ai.antigem.domain.model.MetricSource
import ai.antigem.domain.model.ModelUsageRecord
import ai.antigem.domain.model.SessionUsageSummary
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Aggregates already-normalized native usage; protocol-specific interpretation stays in each transcript. */
internal class SessionUsageAccumulator(private var latestUpdated: Long = 0L) {
    private var input = 0L
    private var output = 0L
    private var reasoning = 0L
    private var cacheRead = 0L
    private var cacheWrite = 0L
    private var requests = 0
    private var duration = 0L
    private var cost = 0.0
    private var hasCost = false
    private val byModel = LinkedHashMap<String, ModelUsageRecord>()

    fun add(
        modelId: String, input: Long, output: Long, reasoning: Long, cacheRead: Long, cacheWrite: Long,
        requests: Int, duration: Long, costUsd: Double?, updatedAtMs: Long? = null,
        modelCostUsd: Double? = costUsd,
    ) {
        this.input += input
        this.output += output
        this.reasoning += reasoning
        this.cacheRead += cacheRead
        this.cacheWrite += cacheWrite
        this.requests += requests
        this.duration += duration
        costUsd?.let { cost += it; hasCost = true }
        updatedAtMs?.let { latestUpdated = maxOf(latestUpdated, it) }
        val previous = byModel[modelId] ?: ModelUsageRecord(modelId)
        byModel[modelId] = previous.copy(
            requestCount = previous.requestCount + requests,
            inputTokens = previous.inputTokens + input.toInt(),
            outputTokens = previous.outputTokens + output.toInt(),
            reasoningTokens = previous.reasoningTokens + reasoning.toInt(),
            cacheReadTokens = previous.cacheReadTokens + cacheRead.toInt(),
            cacheWriteTokens = previous.cacheWriteTokens + cacheWrite.toInt(),
            costUsd = if (previous.costUsd != null || costUsd != null)
                (previous.costUsd ?: 0.0) + (modelCostUsd ?: 0.0) else null,
        )
    }

    /**
     * Native cumulative totals can cover turns missing from the loaded transcript.
     * When [fallbackModelId] is supplied and the session has at most that single model,
     * attribute the unattributed remainder to it instead of falling into an "unknown" bucket.
     */
    fun preferLargerTotals(
        input: Long,
        output: Long,
        reasoning: Long,
        cacheRead: Long,
        cacheWrite: Long,
        fallbackModelId: String? = null,
    ) {
        if (input + output + reasoning + cacheRead + cacheWrite <= this.input + this.output + this.reasoning + this.cacheRead + this.cacheWrite) return
        this.input = input
        this.output = output
        this.reasoning = reasoning
        this.cacheRead = cacheRead
        this.cacheWrite = cacheWrite
        val targetModel = fallbackModelId?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val sumInput = byModel.values.sumOf { it.inputTokens.toLong() }
        val sumOutput = byModel.values.sumOf { it.outputTokens.toLong() }
        val sumReasoning = byModel.values.sumOf { it.reasoningTokens.toLong() }
        val sumCacheRead = byModel.values.sumOf { it.cacheReadTokens.toLong() }
        val sumCacheWrite = byModel.values.sumOf { it.cacheWriteTokens.toLong() }
        val deltaInput = (input - sumInput).coerceAtLeast(0L)
        val deltaOutput = (output - sumOutput).coerceAtLeast(0L)
        val deltaReasoning = (reasoning - sumReasoning).coerceAtLeast(0L)
        val deltaCacheRead = (cacheRead - sumCacheRead).coerceAtLeast(0L)
        val deltaCacheWrite = (cacheWrite - sumCacheWrite).coerceAtLeast(0L)
        if (deltaInput + deltaOutput + deltaReasoning + deltaCacheRead + deltaCacheWrite > 0L) {
            val prev = byModel[targetModel]
            byModel[targetModel] = ModelUsageRecord(
                modelId = targetModel,
                requestCount = prev?.requestCount ?: requests.coerceAtLeast(1),
                inputTokens = ((prev?.inputTokens?.toLong() ?: 0L) + deltaInput).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                outputTokens = ((prev?.outputTokens?.toLong() ?: 0L) + deltaOutput).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                reasoningTokens = ((prev?.reasoningTokens?.toLong() ?: 0L) + deltaReasoning).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                cacheReadTokens = ((prev?.cacheReadTokens?.toLong() ?: 0L) + deltaCacheRead).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                cacheWriteTokens = ((prev?.cacheWriteTokens?.toLong() ?: 0L) + deltaCacheWrite).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                costUsd = prev?.costUsd,
            )
        }
    }

    fun summary(conversationId: String, compactions: Collection<ContextCompactionRecord>, costOnlyIsData: Boolean = false): SessionUsageSummary {
        val hasData = input + output + reasoning + cacheRead + cacheWrite > 0L || requests > 0 || (costOnlyIsData && hasCost)
        val result = SessionUsageSummary(
            conversationId = conversationId,
            totalInputTokens = input,
            totalOutputTokens = output,
            totalReasoningTokens = reasoning,
            totalCacheReadTokens = cacheRead,
            totalCacheWriteTokens = cacheWrite,
            totalRequests = requests,
            totalDurationMs = duration,
            totalCostUsd = if (hasCost) cost else null,
            source = if (hasData) MetricSource.EXACT else MetricSource.UNKNOWN,
            modelRecords = byModel.values.toList(),
            compactionRecords = compactions.toList(),
            updatedAtMs = latestUpdated,
        )
        if (hasData) mirrorSummary(result, costOnlyIsData = costOnlyIsData)
        return result
    }

    companion object {
        private val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val pendingWrites = mutableMapOf<Pair<String, String>, Job>()

        // Keep replace and delete ordered for the same ledger entry while unrelated entries proceed.
        private fun enqueueWrite(scope: String, conversationId: String, write: suspend () -> Unit) {
            val key = scope to conversationId
            val job = synchronized(pendingWrites) {
                val previous = pendingWrites[key]
                syncScope.launch(start = CoroutineStart.LAZY) {
                    previous?.join()
                    write()
                }.also { next ->
                    pendingWrites[key] = next
                    next.invokeOnCompletion {
                        synchronized(pendingWrites) {
                            if (pendingWrites[key] === next) pendingWrites.remove(key)
                        }
                    }
                }
            }
            job.start()
        }

        fun mirrorSummary(
            summary: SessionUsageSummary,
            costOnlyIsData: Boolean = false,
            scope: String? = null,
        ): Boolean {
            if (summary.conversationId.isBlank() || !isBridgeAvailableSafe()) return false
            val targetScope = scope ?: UsageLedgerBridgeClient.storageScope()
            enqueueWrite(targetScope, summary.conversationId) {
                UsageLedgerBridgeClient.recordReplace(summary, costOnlyIsData, scope = targetScope)
            }
            return true
        }

        private fun isBridgeAvailableSafe(): Boolean =
            runCatching { UsageLedgerBridgeClient.isAvailable() }.getOrDefault(false)

        suspend fun loadSummaryPreferRust(
            conversationId: String,
            fallback: () -> SessionUsageSummary,
        ): SessionUsageSummary {
            if (conversationId.isNotBlank() && isBridgeAvailableSafe()) {
                val remote = runCatching {
                    UsageLedgerBridgeClient.get(conversationId).getOrNull()?.toDomain()
                }.getOrNull()
                if (remote != null) return remote
            }
            return fallback()
        }

        fun clearConversation(conversationId: String) {
            if (conversationId.isBlank() || !isBridgeAvailableSafe()) return
            val scope = UsageLedgerBridgeClient.storageScope()
            enqueueWrite(scope, conversationId) {
                UsageLedgerBridgeClient.delete(conversationId, scope = scope)
            }
        }
    }
}
