package ai.antigem.data.remote.dto

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Top-level gRPC-Web state update frame streamed from:
 * /exa.language_server_pb.LanguageServerService/StreamAgentStateUpdates
 */
@Serializable
data class AgyStreamFrameDto(
    val update: AgyMainUpdateDto? = null,
    val mainTrajectoryUpdate: AgyMainTrajectoryUpdateDto? = null,
    val stepsUpdate: AgyStepsUpdateDto? = null,
    val steps: List<CortexStepDto>? = null,
    val artifactSnapshotsUpdate: ArtifactSnapshotsUpdateDto? = null,
    val lastStepError: CortexErrorDto? = null,
    val lastStepType: String = "",
    val conversationId: String = "",
    val trajectoryId: String = "",
    val status: String = "",
    val executableStatus: String = "",
    val executorLoopStatus: String = "",
    val fullyIdle: Boolean = false
)

@Serializable
data class AgyMainUpdateDto(
    val conversationId: String = "",
    val trajectoryId: String = "",
    val status: String = "",                    // CASCADE_RUN_STATUS_RUNNING, CASCADE_RUN_STATUS_IDLE
    val executableStatus: String = "",
    val executorLoopStatus: String = "",
    val mainTrajectoryUpdate: AgyMainTrajectoryUpdateDto? = null,
    val stepsUpdate: AgyStepsUpdateDto? = null,
    val artifactSnapshotsUpdate: ArtifactSnapshotsUpdateDto? = null,
    val lastStepError: CortexErrorDto? = null,
    val lastStepType: String = "",
    val fullyIdle: Boolean = false
)

@Serializable
data class AgyMainTrajectoryUpdateDto(
    val stepsUpdate: AgyStepsUpdateDto? = null,
    val artifactSnapshotsUpdate: ArtifactSnapshotsUpdateDto? = null,
    val trajectoryId: String = "",
    val lastStepError: CortexErrorDto? = null,
    val lastStepType: String = "",
    val generatorMetadatasUpdate: JsonObject? = null,
    val executorMetadatasUpdate: JsonObject? = null
)

@Serializable
data class ArtifactSnapshotsUpdateDto(
    val indices: List<Int> = emptyList(),
    val artifactSnapshots: List<ArtifactSnapshotDto> = emptyList()
)

@Serializable
data class ArtifactSnapshotDto(
    val artifactName: String = "",
    val artifactAbsoluteUri: String = "",
    val lastEdited: String = "",
    val artifactMetadata: ArtifactMetadataDto? = null
)

@Serializable
data class ArtifactMetadataDto(
    val summary: String? = null,
    val updatedAt: String? = null,
    val requestFeedback: Boolean = false,
    val userFacing: Boolean = false,
    @SerialName("Summary") val summaryPascal: String? = null,
    @SerialName("UpdatedAt") val updatedAtPascal: String? = null,
    @SerialName("RequestFeedback") val requestFeedbackPascal: Boolean? = null,
    @SerialName("UserFacing") val userFacingPascal: Boolean? = null
) {
    val effectiveSummary: String get() = summary ?: summaryPascal ?: ""
    val effectiveUpdatedAt: String get() = updatedAt ?: updatedAtPascal ?: ""
    val effectiveRequestFeedback: Boolean get() = requestFeedback || (requestFeedbackPascal == true)
    val effectiveUserFacing: Boolean get() = userFacing || (userFacingPascal == true)
}

@Serializable
data class AgyStepsUpdateDto(
    val indices: List<Int> = emptyList(),
    val steps: List<CortexStepDto> = emptyList(),
    val totalLength: Int = 0,
    val pageBounds: StepPageBoundsDto? = null
)

@Serializable
data class StepPageBoundsDto(
    val startIndex: Int? = null,
    val endIndex: Int? = null
)

/**
 * Universal step representation in AGY 2.0 / Jetbox / Cortex.
 * Used by both StreamAgentStateUpdates and GetCascadeTrajectorySteps.
 */
@Serializable
data class CortexStepDto(
    val type: String = "",                      // CORTEX_STEP_TYPE_*
    val status: String = "",                    // CORTEX_STEP_STATUS_*
    val metadata: CortexStepMetadataDto? = null,
    val userInput: CortexUserInputDto? = null,
    val plannerResponse: CortexPlannerResponseDto? = null,
    val generic: AgyGenericStepDto? = null,
    val requestedInteraction: CortexRequestedInteractionDto? = null,
    val systemMessage: CortexSystemMessageDto? = null,
    val taskDetails: CortexTaskDetailsDto? = null,
    val completedInteractions: List<CompletedInteractionDto> = emptyList(),
    val permissions: JsonElement? = null,
    val errorMessage: CortexErrorMessageDto? = null,
    val error: CortexErrorDto? = null,

    // Direct step fields (when step.type != CORTEX_STEP_TYPE_GENERIC)
    val runCommand: RunCommandResultDto? = null,
    val codeAction: CodeActionResultDto? = null,
    val viewFile: ViewFileResultDto? = null,
    val listDirectory: ListDirectoryResultDto? = null,
    val searchWeb: SearchWebResultDto? = null,
    val grepSearch: GrepSearchResultDto? = null,
    val find: FindResultDto? = null,
    val readUrlContent: ReadUrlContentResultDto? = null,
    val generateImage: GenerateImageResultDto? = null,
    val mcpTool: McpToolResultDto? = null,
    val invokeSubagent: InvokeSubagentResultDto? = null,
    val askQuestion: AskQuestionResultDto? = null
)

@Serializable
data class CortexStepMetadataDto(
    val createdAt: String = "",
    val viewableAt: String = "",
    val finishedGeneratingAt: String = "",
    val startedAt: String = "",
    val completedAt: String = "",
    val source: String = "",                    // CORTEX_STEP_SOURCE_MODEL, USER_EXPLICIT, SYSTEM
    val executionId: String = "",
    val generatorModel: String = "",
    val toolAction: String = "",
    val toolSummary: String = "",
    val toolCall: AgyToolCallMetadataDto? = null,
    val sourceTrajectoryStepInfo: SourceTrajectoryStepInfoDto? = null,
    val modelUsage: CortexModelUsageDto? = null,
    val preToolHookResults: List<PreToolHookResultDto> = emptyList()
)

@Serializable
data class AgyToolCallMetadataDto(
    val id: String = "",                        // e.g. "call_758344"
    val name: String = "",                      // e.g. "run_command", "view_file"
    val argumentsJson: String = "",
    val thinkingSignature: String = ""
)

@Serializable
data class SourceTrajectoryStepInfoDto(
    val trajectoryId: String = "",
    val cascadeId: String = "",
    val stepIndex: Int = 0,
    val metadataIndex: Int = 0,
    val turnIndex: Int = 0
)

@Serializable
data class CortexModelUsageDto(
    val model: String = "",
    val inputTokens: String = "0",
    val outputTokens: String = "0",
    val thinkingOutputTokens: String = "0",
    val responseOutputTokens: String = "0",
    val cacheReadTokens: String = "0",
    val cacheCreationTokens: String = "0",
    val apiProvider: String = "",
    val messageId: String = "",
    val responseId: String = ""
)

@Serializable
data class PreToolHookResultDto(
    val decision: String = "allow"
)

@Serializable
data class CortexUserInputDto(
    val items: List<CascadeMessageItemDto> = emptyList(),
    val userResponse: String = "",
    val content: String = "",
    val media: List<MediaAttachmentDto> = emptyList()
)

@Serializable
data class CascadeMessageItemDto(
    val text: String = "",
    val media: MediaAttachmentDto? = null
)

@Serializable
data class MediaAttachmentDto(
    val mimeType: String = "",
    val mime_type: String = "",
    val data: String = "",                      // Base64 or URI
    val inlineData: String = "",
    val uri: String = "",
    val name: String = "",
    val description: String = "",
    val durationSeconds: Int = 0,
    val duration_seconds: Int = 0
)

@Serializable
data class CortexPlannerResponseDto(
    val response: String = "",                  // Full cumulative response text up to this chunk
    val thinking: String = "",                  // Full cumulative thinking text up to this chunk
    val modifiedResponse: String = "",
    val messageId: String = "",
    val thinkingDuration: String = "",
    val stopReason: String = ""
)

@Serializable
data class AgyGenericStepDto(
    val name: String = "",
    val args: JsonObject = JsonObject(emptyMap()),
    val result: AgyGenericResultDto? = null
)

@Serializable
data class AgyGenericResultDto(
    val fullOutputUri: String? = null,          // Local file uri e.g. file:///.../output.txt
    val payload: JsonObject? = null
)

@Serializable
data class CortexSystemMessageDto(
    val content: String = "",
    val title: String = ""
)

@Serializable
data class CortexTaskDetailsDto(
    val description: String = "",
    val status: String = ""
)

@Serializable
data class CortexErrorDto(
    val shortError: String = "",
    val fullError: String = "",
    val message: String = "",
    val userErrorMessage: String = "",
    val modelErrorMessage: String = "",
    val code: Int? = null,
    val errorCode: Int? = null,
    val errorId: String = "",
    val details: String = "",
    val isBenign: Boolean = false,
    val structuredErrorParts: List<JsonObject> = emptyList()
)

@Serializable
data class CortexErrorMessageDto(
    val error: CortexErrorDto? = null,
    val shouldShowUser: Boolean = true
)

// ==========================================
// Tool-Specific Result & Payload DTOs
// ==========================================

@Serializable
data class RunCommandResultDto(
    val commandLine: String = "",
    val exitCode: Int? = null,
    val combinedOutput: CombinedOutputDto? = null,
    val output: String = "",
    val proposedCommandLine: String = ""
)

@Serializable
data class CombinedOutputDto(
    val full: String = ""
)

@Serializable
data class ListDirectoryResultDto(
    val directoryPathUri: String = "",
    val directoryPath: String = "",
    val results: List<DirectoryFileEntryDto> = emptyList(),
    val output: String = ""
)

@Serializable
data class DirectoryFileEntryDto(
    val name: String = "",
    val sizeBytes: String = "0",
    val isDir: Boolean = false
)

@Serializable
data class SearchWebResultDto(
    val query: String = "",
    val summary: String = "",
    val results: List<WebSearchResultItemDto> = emptyList(),
    val output: String = ""
)

@Serializable
data class WebSearchResultItemDto(
    val title: String = "",
    val url: String = "",
    val snippet: String = ""
)

@Serializable
data class ViewFileResultDto(
    val fileUri: String = "",
    val absolutePathUri: String = "",
    val absolutePath: String = "",
    val content: String = "",
    val totalLines: Int = 0,
    val numLines: Int = 0,
    val startLine: Int? = null,
    val endLine: Int? = null,
    val mediaData: MediaAttachmentDto? = null
)

@Serializable
data class CodeActionResultDto(
    val uri: String = "",
    val absolutePathUri: String = "",
    val diff: String = "",
    val patch: String = "",
    val status: String = "",
    val diffStats: DiffStatsDto? = null
)

@Serializable
data class DiffStatsDto(
    val additions: Int = 0,
    val deletions: Int = 0
)

@Serializable
data class McpToolResultDto(
    val serverName: String = "",
    val toolName: String = "",
    val toolCall: AgyToolCallMetadataDto? = null,
    val resultString: String = "",
    val result: JsonElement? = null,
    val response: JsonElement? = null,
    val output: JsonElement? = null,
    val error: String = ""
)

@Serializable
data class FindResultDto(
    val pattern: String = "",
    val searchDirectory: String = "",
    val matchedUris: List<String> = emptyList(),
    val truncatedOutput: String = "",
    val output: String = ""
)

@Serializable
data class GrepSearchResultDto(
    val query: String = "",
    val searchPath: String = "",
    val searchPathUri: String = "",
    val matchedLines: List<String> = emptyList(),
    val totalResults: Int = 0,
    val commandRun: String = "",
    val results: List<GrepMatchDto> = emptyList()
)

@Serializable
data class GrepMatchDto(
    val fileName: String = "",
    val lineNumber: Int = 0,
    val lineContent: String = ""
)

@Serializable
data class ReadUrlContentResultDto(
    val url: String = "",
    val content: String = "",
    val markdown: String = ""
)

@Serializable
data class InvokeSubagentResultDto(
    val subagentConversationId: String = "",
    val prompt: String = "",
    val finalResponse: String = ""
)

@Serializable
data class GenerateImageResultDto(
    val prompt: String = "",
    val imageUri: String = "",
    val uri: String = "",
    val generatedMedia: GeneratedMediaDto? = null
)

@Serializable
data class GeneratedMediaDto(
    val uri: String = "",
    val inlineData: String = "",
    val mimeType: String = ""
)

@Serializable
data class AskQuestionResultDto(
    val questions: List<AskQuestionItemDto> = emptyList(),
    val userAnswers: List<String> = emptyList()
)

@Serializable
data class AskQuestionItemDto(
    val question: String = "",
    val options: List<AskQuestionOptionDto> = emptyList(),
    val is_multi_select: Boolean = false,
    val isMultiSelect: Boolean = false,
    val IsMultiSelect: Boolean = false,
    val selectedOptionIds: List<String> = emptyList(),
    val writeInResponse: String? = null,
    val skipped: Boolean = false
)

