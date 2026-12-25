package ai.antigem.data.session

import kotlinx.serialization.Serializable

@Serializable
data class ComparisonCheck(val label: String, val argv: List<String>, val timeoutSeconds: Int = 90)

@Serializable
data class ComparisonPlan(
    val project: String,
    val repositoryId: String,
    val baseSha: String,
    val task: String,
    val checks: List<ComparisonCheck>,
    val dispatchMode: String = "serial",
)

@Serializable
data class ComparisonCheckResult(
    val label: String,
    val head: String,
    val exitCode: Int? = null,
    val elapsedMs: Long? = null,
    val output: String = "",
    val outputTruncated: Boolean = false,
    val error: String? = null,
)

@Serializable
data class ComparisonVerification(
    val requestId: String,
    val state: String,
    val results: List<ComparisonCheckResult> = emptyList(),
    val usage: UsageSummary? = null,
    val passCount: Int,
    val checkCount: Int,
    val elapsedMs: Long? = null,
)

@Serializable
data class ComparisonAlternative(
    val branch: String,
    val path: String? = null,
    val worktreeId: String? = null,
    val key: SessionKey? = null,
    val dispatch: String,
    val nativeSessionBound: Boolean = false,
    val nativeTaskComplete: Boolean = false,
    val clientTxnId: String,
    val nativeTurnId: String? = null,
    val verification: ComparisonVerification? = null,
)

@Serializable
data class WorkspaceComparison(
    val id: String,
    val profile: String,
    val runtimeId: String? = null,
    val plan: ComparisonPlan,
    val alternatives: List<ComparisonAlternative>,
    val selected: Int? = null,
    val parallelDispatchSupported: Boolean = false,
) {
    val prepared: Boolean get() = alternatives.size == 2 && alternatives.all { !it.path.isNullOrBlank() && !it.worktreeId.isNullOrBlank() }
    val completed: Boolean get() = alternatives.size == 2 && alternatives.all { it.nativeTaskComplete }
    val verified: Boolean get() = completed && alternatives.all { it.verification?.state == "complete" }
}

@Serializable
data class ComparisonCapabilities(val parallelDispatchSupported: Boolean = false, val paseoFreshCreateSupported: Boolean = false)
