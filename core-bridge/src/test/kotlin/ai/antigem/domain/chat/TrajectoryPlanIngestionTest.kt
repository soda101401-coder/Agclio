package ai.antigem.domain.chat

import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.domain.model.ToolType
import exa.language_server_pb.BrainEntry
import exa.language_server_pb.BrainEntryDelta
import exa.language_server_pb.BrainEntryDeltaSummary
import exa.language_server_pb.BrainEntryType
import exa.language_server_pb.CortexStepBrainUpdate
import exa.language_server_pb.CortexStepGeneric
import exa.language_server_pb.CortexStepMetadata
import exa.language_server_pb.CortexStepStatus
import exa.language_server_pb.CortexStepTaskBoundary
import exa.language_server_pb.CortexStepType
import exa.language_server_pb.CortexStepUserInput
import exa.language_server_pb.CortexStepWriteToFile
import exa.language_server_pb.Step
import exa.language_server_pb.TaskDelta
import exa.language_server_pb.TaskDeltaType
import exa.language_server_pb.TaskEntryDeltaSummary
import exa.language_server_pb.TaskStatus
import exa.language_server_pb.ChatToolCall
import exa.language_server_pb.GenericStepResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TrajectoryPlanIngestionTest {

    private fun userStep(text: String) = Step(
        type = CortexStepType.CORTEX_STEP_TYPE_USER_INPUT,
        status = CortexStepStatus.CORTEX_STEP_STATUS_DONE,
        user_input = CortexStepUserInput(query = text)
    )

    @Test
    fun brainUpdateMarkdownChecklistProducesPlanProgress() {
        val engine = TrajectoryEngine()
        val steps = listOf(
            userStep("Implement plan capsule"),
            Step(
                type = CortexStepType.CORTEX_STEP_TYPE_BRAIN_UPDATE,
                status = CortexStepStatus.CORTEX_STEP_STATUS_DONE,
                brain_update = CortexStepBrainUpdate(
                    entry_type = BrainEntryType.BRAIN_ENTRY_TYPE_TASK,
                    deltas = listOf(
                        BrainEntryDelta(
                            after = BrainEntry(
                                id = "task-1",
                                type = BrainEntryType.BRAIN_ENTRY_TYPE_TASK,
                                content = """
                                    # Wire AGY Plan Capsule
                                    - [x] Inspect proto definitions <!-- id: 0 -->
                                    - [/] Update TrajectoryEngine <!-- id: 1 -->
                                    - [ ] Add unit tests <!-- id: 2 -->
                                """.trimIndent()
                            )
                        )
                    )
                )
            )
        )

        val msgs = engine.ingestStepsDirect(steps, "conv-brain-md")
        val asst = msgs.firstOrNull { it.role == MessageRole.ASSISTANT }
        assertNotNull(asst)
        val plan = asst!!.structuredBlocks.filterIsInstance<StructuredBlock.PlanProgress>().lastOrNull()
        assertNotNull(plan)
        assertEquals("Wire AGY Plan Capsule", plan!!.title)
        assertEquals(3, plan.steps.size)
        assertEquals(1, plan.completedCount)
        assertEquals("Inspect proto definitions", plan.steps[0].text)
        assertEquals(ExecutionState.SUCCESS, plan.steps[0].executionState)
        assertEquals("Update TrajectoryEngine", plan.steps[1].text)
        assertEquals(ExecutionState.RUNNING, plan.steps[1].executionState)
        assertEquals(ExecutionState.QUEUED, plan.steps[2].executionState)
        assertEquals(ExecutionState.RUNNING, plan.status)
    }

    @Test
    fun brainUpdateTaskDeltasAreNotReplacedByTaskBoundary() {
        val engine = TrajectoryEngine()
        val steps = listOf(
            userStep("Run delta plan"),
            Step(
                type = CortexStepType.CORTEX_STEP_TYPE_BRAIN_UPDATE,
                status = CortexStepStatus.CORTEX_STEP_STATUS_DONE,
                brain_update = CortexStepBrainUpdate(
                    entry_type = BrainEntryType.BRAIN_ENTRY_TYPE_TASK,
                    deltas = listOf(
                        BrainEntryDelta(
                            summary = BrainEntryDeltaSummary(
                                task = TaskEntryDeltaSummary(
                                    deltas = listOf(
                                        TaskDelta(
                                            type = TaskDeltaType.TASK_DELTA_TYPE_ADD,
                                            id = "1",
                                            content = "Check CLI",
                                            status = TaskStatus.TASK_STATUS_DONE
                                        ),
                                        TaskDelta(
                                            type = TaskDeltaType.TASK_DELTA_TYPE_ADD,
                                            id = "2",
                                            content = "Wire capsule",
                                            status = TaskStatus.TASK_STATUS_IN_PROGRESS
                                        )
                                    )
                                )
                            )
                        )
                    )
                )
            ),
            Step(
                type = CortexStepType.CORTEX_STEP_TYPE_TASK_BOUNDARY,
                status = CortexStepStatus.CORTEX_STEP_STATUS_RUNNING,
                task_boundary = CortexStepTaskBoundary(
                    task_name = "AGY Todo Wiring",
                    task_status = "Wiring TrajectoryEngine",
                    task_summary = "Connecting task steps to composer capsule"
                )
            )
        )

        val msgs = engine.ingestStepsDirect(steps, "conv-brain-delta")
        val asst = msgs.first { it.role == MessageRole.ASSISTANT }
        val plan = asst.structuredBlocks.filterIsInstance<StructuredBlock.PlanProgress>().last()
        assertEquals("", plan.title)
        assertEquals(2, plan.steps.size)
        assertEquals(1, plan.completedCount)
        assertEquals("", plan.markdownSummary)
    }

    @Test
    fun readFileAliasKeepsReadOperationAndPath() {
        val step = Step(
            type = CortexStepType.CORTEX_STEP_TYPE_GENERIC,
            status = CortexStepStatus.CORTEX_STEP_STATUS_DONE,
            metadata = CortexStepMetadata(tool_call = ChatToolCall(name = "read_file")),
            generic = CortexStepGeneric(args = mapOf("path" to "/workspace/README.md"))
        )
        val tool = requireNotNull(TrajectoryEngine().extractToolCallFromStep(step, 1))

        assertEquals(ToolType.VIEW_FILE, tool.toolType)
        assertEquals(listOf("/workspace/README.md"), tool.filePaths)
    }

    @Test
    fun ordinaryTaskMarkdownRemainsAToolCall() {
        val engine = TrajectoryEngine()
        val steps = listOf(
            userStep("Track work in task.md"),
            Step(
                type = CortexStepType.CORTEX_STEP_TYPE_GENERIC,
                status = CortexStepStatus.CORTEX_STEP_STATUS_DONE,
                write_to_file = CortexStepWriteToFile(
                    target_file_uri = "file:///brain/task.md",
                    code_content = listOf(
                        "# Delivery Checklist",
                        "- [x] Step A",
                        "- [/] Step B"
                    )
                )
            ),
            Step(
                type = CortexStepType.CORTEX_STEP_TYPE_GENERIC,
                status = CortexStepStatus.CORTEX_STEP_STATUS_DONE,
                metadata = CortexStepMetadata(
                    tool_call = ChatToolCall(name = "replace_file_content")
                ),
                generic = CortexStepGeneric(
                    args = mapOf(
                        "TargetFile" to "/brain/task.md",
                        "ReplacementContent" to "- [x] Step B"
                    )
                )
            )
        )

        val msgs = engine.ingestStepsDirect(steps, "conv-task-md")
        val asst = msgs.first { it.role == MessageRole.ASSISTANT }
        assertTrue(asst.structuredBlocks.any { it is StructuredBlock.ToolExecution })
        assertTrue(asst.structuredBlocks.none { it is StructuredBlock.PlanProgress })
    }
    @Test
    fun taskStatusAndProseDoNotCreateATaskList() {
        val steps = listOf(
            userStep("Use regular tools"),
            Step(
                type = CortexStepType.CORTEX_STEP_TYPE_BRAIN_UPDATE,
                status = CortexStepStatus.CORTEX_STEP_STATUS_DONE,
                brain_update = CortexStepBrainUpdate(
                    entry_type = BrainEntryType.BRAIN_ENTRY_TYPE_PLAN,
                    deltas = listOf(BrainEntryDelta(after = BrainEntry(
                        id = "plan-1",
                        type = BrainEntryType.BRAIN_ENTRY_TYPE_PLAN,
                        content = "# A title only\nInspecting the project"
                    )))
                )
            ),
            Step(
                type = CortexStepType.CORTEX_STEP_TYPE_TASK_BOUNDARY,
                status = CortexStepStatus.CORTEX_STEP_STATUS_RUNNING,
                task_boundary = CortexStepTaskBoundary(task_name = "Inspect", task_status = "Running tool")
            )
        )
        assertTrue(TrajectoryEngine().ingestStepsDirect(steps, "conv-status").none { message ->
            message.structuredBlocks.any { it is StructuredBlock.PlanProgress }
        })
    }
    @Test
    fun nativeUpdatesUseTaskIdRatherThanDisplayedText() {
        fun update(vararg changes: TaskDelta) = Step(
            type = CortexStepType.CORTEX_STEP_TYPE_BRAIN_UPDATE,
            status = CortexStepStatus.CORTEX_STEP_STATUS_DONE,
            brain_update = CortexStepBrainUpdate(
                entry_type = BrainEntryType.BRAIN_ENTRY_TYPE_TASK,
                deltas = listOf(BrainEntryDelta(summary = BrainEntryDeltaSummary(
                    task = TaskEntryDeltaSummary(deltas = changes.toList())
                )))
            )
        )
        val steps = listOf(
            userStep("Track tasks"),
            update(
                TaskDelta(type = TaskDeltaType.TASK_DELTA_TYPE_ADD, id = "a", content = "Review"),
                TaskDelta(type = TaskDeltaType.TASK_DELTA_TYPE_ADD, id = "b", content = "Review")
            ),
            update(TaskDelta(
                type = TaskDeltaType.TASK_DELTA_TYPE_UPDATE, id = "b",
                content = "Review Android UI", status = TaskStatus.TASK_STATUS_DONE
            )),
            update(TaskDelta(type = TaskDeltaType.TASK_DELTA_TYPE_DELETE, id = "a"))
        )
        val plans = TrajectoryEngine().ingestStepsDirect(steps, "conv-task-ids")
            .flatMap { it.structuredBlocks.filterIsInstance<StructuredBlock.PlanProgress>() }
        assertEquals(listOf("Review", "Review Android UI"), plans[1].steps.map { it.text })
        assertEquals(listOf("Review Android UI"), plans.last().steps.map { it.text })
        assertEquals(1, plans.last().completedCount)
    }

    @Test
    fun explicitEmptyNativeSnapshotClearsTheChecklist() {
        val entry = BrainEntry(id = "native", type = BrainEntryType.BRAIN_ENTRY_TYPE_TASK, content = "- [ ] A")
        fun snapshot(delta: BrainEntryDelta) = Step(
            type = CortexStepType.CORTEX_STEP_TYPE_BRAIN_UPDATE,
            status = CortexStepStatus.CORTEX_STEP_STATUS_DONE,
            brain_update = CortexStepBrainUpdate(entry_type = BrainEntryType.BRAIN_ENTRY_TYPE_TASK, deltas = listOf(delta))
        )
        val plans = TrajectoryEngine().ingestStepsDirect(listOf(
            userStep("Check"),
            snapshot(BrainEntryDelta(after = entry)),
            snapshot(BrainEntryDelta(before = entry, after = entry.copy(content = "")))
        ), "conv-clear").flatMap { it.structuredBlocks.filterIsInstance<StructuredBlock.PlanProgress>() }
        assertEquals(2, plans.size)
        assertEquals(listOf("A"), plans.first().steps.map { it.text })
        assertTrue(plans.last().steps.isEmpty())
        assertEquals("", plans.last().markdownSummary)
    }

    @Test
    fun updateStepsToolProducesPlanProgress() {
        val step = Step(
            type = CortexStepType.CORTEX_STEP_TYPE_GENERIC,
            status = CortexStepStatus.CORTEX_STEP_STATUS_DONE,
            metadata = CortexStepMetadata(
                tool_call = ChatToolCall(
                    name = "update_steps",
                    arguments_json = """{"steps":[{"title":"Inspect","status":"done"},{"title":"Patch","status":"in_progress"}]}""",
                )
            ),
        )
        val plans = TrajectoryEngine().ingestStepsDirect(listOf(userStep("Plan"), step), "conv-steps")
            .flatMap { it.structuredBlocks.filterIsInstance<StructuredBlock.PlanProgress>() }
        assertEquals(1, plans.size)
        assertEquals(ExecutionState.RUNNING, plans.single().status)
        assertEquals(listOf("Inspect", "Patch"), plans.single().steps.map { it.text })
        assertEquals(1, plans.single().completedCount)
    }

    @Test
    fun invokeSubagentProducesSubagentActivity() {
        val step = Step(
            type = CortexStepType.CORTEX_STEP_TYPE_GENERIC,
            status = CortexStepStatus.CORTEX_STEP_STATUS_DONE,
            metadata = CortexStepMetadata(
                tool_call = ChatToolCall(
                    name = "invoke_subagent",
                    arguments_json = """{"Role":"UI Auditor","TypeName":"research","Prompt":"Check layout"}""",
                )
            ),
            generic = CortexStepGeneric(
                result = GenericStepResult(result = """{"conversationId":"child-42"}"""),
            ),
        )
        val subagents = TrajectoryEngine().ingestStepsDirect(listOf(userStep("Delegate"), step), "conv-sub")
            .flatMap { it.structuredBlocks.filterIsInstance<StructuredBlock.SubagentActivity>() }
        assertEquals(1, subagents.size)
        assertEquals("child-42", subagents.single().childConversationId)
        assertEquals("UI Auditor", subagents.single().role)
        assertEquals("research", subagents.single().agentType)
    }
}
