package ai.antigem.domain.chat

import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.StructuredBlock
import exa.language_server_pb.ActionResult
import exa.language_server_pb.ActionResultEdit
import exa.language_server_pb.ActionSpec
import exa.language_server_pb.ActionSpecCommand
import exa.language_server_pb.ChatToolCall
import exa.language_server_pb.CortexStepCodeAction
import exa.language_server_pb.CortexStepMetadata
import exa.language_server_pb.CortexStepStatus
import exa.language_server_pb.CortexStepType
import exa.language_server_pb.CortexStepUserInput
import exa.language_server_pb.CortexStepWriteToFile
import exa.language_server_pb.DiffStats
import exa.language_server_pb.PathScopeItem
import exa.language_server_pb.ReplacementChunk
import exa.language_server_pb.ReplacementChunkInfo
import exa.language_server_pb.Step
import exa.language_server_pb.TextOrScopeItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TrajectoryFileDiffExtractionTest {
    private fun userStep(text: String) = Step(
        type = CortexStepType.CORTEX_STEP_TYPE_USER_INPUT,
        status = CortexStepStatus.CORTEX_STEP_STATUS_DONE,
        user_input = CortexStepUserInput(items = listOf(TextOrScopeItem(text = text)))
    )

    @Test
    fun codeActionWithDiffStatsEmitsFileDiffEvenWithoutUnifiedDiffLines() {
        val engine = TrajectoryEngine()
        val steps = listOf(
            userStep("Fix Main.kt"),
            Step(
                type = CortexStepType.CORTEX_STEP_TYPE_CODE_ACTION,
                status = CortexStepStatus.CORTEX_STEP_STATUS_DONE,
                code_action = CortexStepCodeAction(
                    action_spec = ActionSpec(
                        command = ActionSpecCommand(
                            file_ = PathScopeItem(absolute_uri = "file:///workspace/Main.kt")
                        )
                    ),
                    action_result = ActionResult(
                        edit = ActionResultEdit(absolute_uri = "file:///workspace/Main.kt")
                    ),
                    diff_stats = DiffStats(additions = 14, deletions = 6)
                )
            )
        )
        val asst = engine.ingestStepsDirect(steps, "conv-diff-stats").first { it.role == MessageRole.ASSISTANT }
        val diff = asst.structuredBlocks.filterIsInstance<StructuredBlock.FileDiff>().single()
        val entry = diff.entries.single()
        assertEquals("/workspace/Main.kt", entry.path)
        assertEquals("modify", entry.changeType)
        assertEquals(14, entry.addedLines)
        assertEquals(6, entry.removedLines)
    }

    @Test
    fun writeToFileStepEmitsFileDiffWithPathAndAddedLines() {
        val engine = TrajectoryEngine()
        val steps = listOf(
            userStep("Create Helper.kt"),
            Step(
                type = CortexStepType.CORTEX_STEP_TYPE_GENERIC,
                status = CortexStepStatus.CORTEX_STEP_STATUS_DONE,
                write_to_file = CortexStepWriteToFile(
                    target_file_uri = "file:///workspace/Helper.kt",
                    code_content = listOf("package demo", "fun ok() = true"),
                    file_created = true
                )
            )
        )
        val asst = engine.ingestStepsDirect(steps, "conv-write-file").first { it.role == MessageRole.ASSISTANT }
        val diff = asst.structuredBlocks.filterIsInstance<StructuredBlock.FileDiff>().single()
        val entry = diff.entries.single()
        assertEquals("/workspace/Helper.kt", entry.path)
        assertEquals("add", entry.changeType)
        assertEquals(2, entry.addedLines)
        assertEquals(0, entry.removedLines)
        assertTrue(entry.diffPreview.contains("+fun ok() = true"))
    }

    @Test
    fun codeActionReplacementInfosProvideDiffPreviewAndCounts() {
        val engine = TrajectoryEngine()
        val steps = listOf(
            userStep("Update config"),
            Step(
                type = CortexStepType.CORTEX_STEP_TYPE_CODE_ACTION,
                status = CortexStepStatus.CORTEX_STEP_STATUS_DONE,
                metadata = CortexStepMetadata(
                    tool_call = ChatToolCall(
                        name = "multi_replace_file_content",
                        arguments_json = """{"TargetFile":"/workspace/Config.kt"}"""
                    )
                ),
                code_action = CortexStepCodeAction(
                    replacement_infos = listOf(
                        ReplacementChunkInfo(
                            original_chunk = ReplacementChunk(
                                target_content = "val a = 1\nval b = 2",
                                replacement_content = "val a = 10\nval b = 20\nval c = 30",
                                start_line = 1,
                                end_line = 2
                            )
                        )
                    )
                )
            )
        )
        val asst = engine.ingestStepsDirect(steps, "conv-chunks").first { it.role == MessageRole.ASSISTANT }
        val diff = asst.structuredBlocks.filterIsInstance<StructuredBlock.FileDiff>().single()
        val entry = diff.entries.single()
        assertEquals("/workspace/Config.kt", entry.path)
        assertEquals(3, entry.addedLines)
        assertEquals(2, entry.removedLines)
        assertTrue(entry.diffPreview.contains("-val a = 1"))
        assertTrue(entry.diffPreview.contains("+val c = 30"))
    }
}
