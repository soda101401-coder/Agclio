package com.agclio.data.session

import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.AgentRunPhase
import com.agclio.domain.model.MessageRole
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionSnapshotMapperTest {
    @Test
    fun explicitNativeCompactionTerminalReceiptsMapWithoutReclassifyingOrdinarySummaries() {
        fun acp(status: String, role: String = "system", rowId: String = "acp-compaction:c") = SessionMessage(
            rowId, role, "Context compaction: $status",
            blocks = listOf(MessageBlock.Text("Context compaction: $status")),
            meta = buildJsonObject {
                put("nativeEventId", JsonPrimitive("c"))
                put("acpCompaction", buildJsonObject {
                    put("compactionId", JsonPrimitive("c"))
                    put("status", JsonPrimitive(status))
                    put("summary", if (status == "completed") kotlinx.serialization.json.JsonNull else
                        kotlinx.serialization.json.JsonArray(listOf(buildJsonObject {
                            put("type", JsonPrimitive("text"))
                            put("text", JsonPrimitive("private partial context"))
                        })))
                })
            },
        )
        for ((status, expected) in listOf(
            "completed" to com.agclio.domain.model.ExecutionState.SUCCESS,
            "failed" to com.agclio.domain.model.ExecutionState.FAILED,
            "cancelled" to com.agclio.domain.model.ExecutionState.CANCELED,
        )) {
            val message = acp(status).toChatMessage("c", provider = ProviderId.ACP)
            val receipt = message.structuredBlocks.single() as com.agclio.domain.model.StructuredBlock.CompactionEvent
            assertEquals(MessageRole.SYSTEM, message.role)
            assertEquals(expected, receipt.status)
            assertEquals("c", receipt.nativeEventId)
            assertEquals("", receipt.summary)
        }
        for (row in listOf(acp("unknown"), acp("failed", rowId = "other"), acp("completed", role = "summary"),
            acp("failed").copy(streaming = true))) {
            assertTrue(row.toChatMessage("c", provider = ProviderId.ACP).structuredBlocks.none {
                it is com.agclio.domain.model.StructuredBlock.CompactionEvent
            })
        }
        assertTrue(acp("failed").toChatMessage("c", provider = ProviderId.CODEX).structuredBlocks.none {
            it is com.agclio.domain.model.StructuredBlock.CompactionEvent
        })
    }

    @Test
    fun failedDshCheckpointUsesNativeFailureNotOldSuccessText() {
        val row = SessionMessage(
            "dsh-compact-c", "summary", "Context compacted",
            blocks = listOf(MessageBlock.Text("Context compacted")),
            meta = buildJsonObject {
                put("itemType", JsonPrimitive("compaction"))
                put("compactionId", JsonPrimitive("c"))
                put("status", JsonPrimitive("failed"))
                put("error", JsonPrimitive("native failure"))
            },
        )
        val receipt = row.toChatMessage("c", provider = ProviderId.DSH).structuredBlocks.single()
            as com.agclio.domain.model.StructuredBlock.CompactionEvent
        assertEquals(com.agclio.domain.model.ExecutionState.FAILED, receipt.status)
        assertEquals("native failure", receipt.summary)
        val completed = row.copy(meta = buildJsonObject {
            put("itemType", JsonPrimitive("compaction"))
            put("compactionId", JsonPrimitive("c"))
            put("status", JsonPrimitive("completed"))
        })
        assertTrue(completed.toChatMessage("c", provider = ProviderId.DSH).structuredBlocks.none {
            it is com.agclio.domain.model.StructuredBlock.CompactionEvent
        })
    }

    @Test
    fun realtimeDelegationDisplaysOnlyNativeProvenInputAndKeepsRawHistory() {
        val raw = "<realtime_delegation><input>你好</input><transcript_delta>private</transcript_delta></realtime_delegation>"
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
            .joinToString("") { "%02x".format(it) }
        val typed = SessionMessage("native", "user", raw)
        val proven = typed.copy(meta = buildJsonObject {
            put("codexRealtimePresentation", buildJsonObject {
                put("source", JsonPrimitive("rolloutReceipt"))
                put("displayText", JsonPrimitive("你好"))
                put("rawDigest", JsonPrimitive(digest))
            })
        })
        assertEquals(raw, typed.toChatMessage("c", provider = ProviderId.CODEX).content)
        assertEquals("你好", proven.toChatMessage("c", provider = ProviderId.CODEX).content)
        assertEquals(raw, proven.toChatMessage("c", provider = ProviderId.CODEX).sentContent)
        assertEquals(raw, proven.toChatMessage("c", provider = ProviderId.DSH).content)
        assertEquals(raw + "!", proven.copy(text = raw + "!").toChatMessage("c", provider = ProviderId.CODEX).content)
    }

    @Test
    fun focusedAcpReceiptRestoresColdProviderWithoutReclassifyingNativeAgy() {
        val nativeKey = SessionKey("default", ProviderId.AGY, "same")
        val acpKey = nativeKey.copy(provider = ProviderId.ACP)
        val agy = com.agclio.domain.model.Conversation(id = "same", agent = AgentKind.AGY)
        val unresolved = agy.copy(acpProvider = "acp")
        val receipt = SessionProviderPresentation(acpProvider = "agy", acpProviderName = "Antigravity")
        val restored = unresolved.withConfirmedAcpIdentity(acpKey, receipt)
        assertEquals("agy", restored.acpProvider)
        assertEquals("Antigravity", restored.acpProviderName)
        assertEquals(ProviderId.ACP, restored.toProviderId())
        assertEquals(agy, agy.withConfirmedAcpIdentity(acpKey, receipt))
        assertEquals(agy, agy.withConfirmedAcpIdentity(nativeKey, receipt))
        assertEquals(unresolved, unresolved.withConfirmedAcpIdentity(nativeKey, receipt))
        assertEquals(unresolved, unresolved.withConfirmedAcpIdentity(acpKey.copy(conversationId = "other"), receipt))
        assertEquals(unresolved, unresolved.withConfirmedAcpIdentity(acpKey, SessionProviderPresentation()))
    }

    @Test
    fun cancellingRemainsActiveUntilTheNativeTurnActuallyStops() {
        val key = SessionKey("default", ProviderId.CODEX, "c")
        val snapshot = SessionSnapshot(key = key, runState = RunState(phase = RunPhase.CANCELLING))
        val run = snapshot.toAgentRunSnapshot()
        assertTrue(run.phase.isActive)
        assertTrue(run.isCanceling)
        assertEquals(false, run.terminalConfirmed)
        val stopped = snapshot.copy(runState = RunState(phase = RunPhase.IDLE)).toAgentRunSnapshot()
        assertEquals(false, stopped.phase.isActive)
        assertEquals(false, stopped.isCanceling)
        assertEquals(false, stopped.terminalConfirmed)
        assertEquals(null, stopped.nativeTerminalReceipt)
    }

    @Test
    fun nativeTerminalReceiptUsesCanonicalMetaAndIgnoresLegacyRawNativeExt() {
        val legacyExt = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"codexOwner":{"runtimeId":"r","generation":7},"teamTurnReceipt":{"runtimeId":"r","generation":"7","turnId":"turn","status":"COMPLETED"}}"""
        )
        val legacyOnly = SessionSnapshot(key = SessionKey("default", ProviderId.CODEX, "c"),
            runState = RunState(phase = RunPhase.IDLE), nativeExt = legacyExt)
        assertEquals(null, legacyOnly.toAgentRunSnapshot().nativeTerminalReceipt)

        val canonical = legacyOnly.copy(
            canonicalMeta = SessionCanonicalMeta(
                terminalReceipt = CanonicalTerminalReceipt(
                    identity = "1:r|1:7|0:|4:turn",
                    turnId = "turn",
                    phase = "COMPLETED",
                ),
            ),
        )
        assertEquals(AgentRunPhase.COMPLETED, canonical.toAgentRunSnapshot().nativeTerminalReceipt?.phase)
        assertEquals("turn", canonical.toAgentRunSnapshot().nativeTerminalReceipt?.turnId)

        val agy = SessionSnapshot(
            key = SessionKey("default", ProviderId.AGY, "c"),
            canonicalMeta = SessionCanonicalMeta(
                runProjection = CanonicalRunProjection(
                    phase = "GENERATING",
                    foregroundActive = false,
                    allTasksIdle = false,
                ),
            ),
        )
        assertTrue(agy.toAgentRunSnapshot().phase.isActive)
        assertEquals(false, agy.toAgentRunSnapshot().foregroundActive)
    }

    @Test
    fun nativeEchoRetainsTheUserIdentityAndSteeringAcrossSnapshots() {
        val wire = """{"id":"step:4","role":"user","text":"continue","meta":{"stepIndex":4,"clientMessageId":"client-4","tags":["client_msg:client-4","agclio:steer"]}}"""
        val message = SessionRuntimeJson.decodeFromString(SessionMessage.serializer(), wire).toChatMessage("chat")
        assertEquals("step:4", message.id)
        assertEquals("client-4", message.renderClientId)
        assertEquals(4, message.stepIndex)
        assertTrue(message.isSupplement)
        val tagsOnly = SessionRuntimeJson.decodeFromString(SessionMessage.serializer(),
            """{"id":"step:5","role":"user","text":"next","meta":{"tags":["client_msg:client-5"]}}"""
        ).toChatMessage("chat")
        assertEquals("client-5", tagsOnly.renderClientId)
        assertEquals(false, tagsOnly.isSupplement)
    }

    @Test
    fun nativeAttachmentDescriptorsSurviveReconnectWithoutInventedLocalFiles() {
        val wire = """{"id":"u","role":"user","text":"","meta":{"attachments":[{"type":"image","mediaType":"image/png"},{"type":"document","title":"report.pdf","mediaType":"application/pdf"},{"type":"uploaded_file","path":"/daemon/files/build.log","fileName":"build.log","mimeType":"text/plain","size":42}]}}"""
        val decoded = SessionRuntimeJson.decodeFromString(SessionMessage.serializer(), wire)
        val attachments = decoded.toChatMessage("chat").attachments
        assertEquals(3, attachments.size)
        assertEquals(listOf("image/png", "application/pdf", "text/plain"), attachments.map { it.mimeType })
        assertEquals(listOf("report.pdf","build.log"), attachments.drop(1).map { it.name })
        assertEquals(42L, attachments[2].size)
        assertEquals(attachments, decoded.toChatMessage("chat").attachments)
        assertTrue(attachments.all { it.path.isEmpty() && it.localUri == null && it.url == null })
        assertTrue(attachments[0].isImage)
    }

    @Test
    fun modelAttachmentsCarryOnlyOpaqueRustResourceIds() {
        val id = "a".repeat(64)
        val message = SessionRuntimeJson.decodeFromString(SessionMessage.serializer(),
            """{"id":"b","role":"assistant","text":"","meta":{"attachments":[{"type":"audio","name":"clip.wav","resourceId":"$id","mimeType":"audio/wav","path":"/native/private.wav","url":"http://untrusted/"},{"type":"image","resourceId":"../invalid"}]}}"""
        ).toChatMessage("chat")
        assertEquals(2,message.attachments.size)
        assertEquals(id,message.attachments[0].rustResourceId)
        assertTrue(message.attachments[0].isAudio)
        assertEquals(null,message.attachments[1].rustResourceId)
        assertTrue(message.attachments.all { it.path.isEmpty() && it.url == null && it.localUri == null })
    }

    @Test
    fun onlyCompletedDshPresentedFilesBecomeWorkspaceDeliveryBlocks() {
        val wire = """{"id":"dsh-delivery-9","role":"assistant","text":"","meta":{"dshPresentedFiles":[{"path":"/workspace/report.pdf","name":"report.pdf","summary":"Quarterly report"}]}}"""
        val message = SessionRuntimeJson.decodeFromString(SessionMessage.serializer(), wire)
        val block = message.toChatMessage("chat", provider = ProviderId.DSH).structuredBlocks.single()
            as com.agclio.domain.model.StructuredBlock.ArtifactDelivery
        assertEquals("/workspace/report.pdf", block.uri)
        assertEquals("report.pdf", block.name)
        assertTrue(block.requiresWorkspaceVerification)
        assertTrue(message.toChatMessage("chat", provider = ProviderId.CODEX).structuredBlocks.isEmpty())
        assertTrue(message.copy(streaming = true).toChatMessage("chat", provider = ProviderId.DSH).structuredBlocks.isEmpty())
        assertTrue(message.copy(id = "ordinary").toChatMessage("chat", provider = ProviderId.DSH).structuredBlocks.isEmpty())
    }

    @Test
    fun mapsSnapshotToDomainModelsPreservingTelemetryAndRunPhase() {
        val key = SessionKey("work", ProviderId.DSH, "dsh-42")
        val snap = SessionSnapshot(
            key = key,
            revision = 9L,
            messages = listOf(
                SessionMessage("m1", "user", "hi", updatedAtMs = 100L),
                SessionMessage("m2", "assistant", "hello", turnId = "t1", streaming = true, updatedAtMs = 101L),
            ),
            runState = RunState(
                phase = RunPhase.WAITING_APPROVAL,
                activeTurnId = "t1",
                statusText = "Needs approval",
            ),
            contextState = ContextWindowState(usedTokens = 4000, maxTokens = 200000, percent = 2f),
            usage = UsageSummary(inputTokens = 3000, outputTokens = 1000, cachedInputTokens = 500, totalTokens = 4000),
            pendingApprovals = listOf(ApprovalItem("req-1", "dsh_permission", "Allow tool")),
            nativeExt = buildJsonObject { put("planMode", JsonPrimitive("active")) },
            updatedAtMs = 101L,
        )

        val msgs = snap.messages.map { it.toChatMessage(key.conversationId) }
        assertEquals(MessageRole.USER, msgs[0].role)
        assertEquals(MessageRole.ASSISTANT, msgs[1].role)
        assertTrue(msgs[1].isStreaming)

        val run = snap.toAgentRunSnapshot()
        assertEquals(AgentKind.DSH, run.agent)
        assertEquals(AgentRunPhase.WAITING_APPROVAL, run.phase)
        assertEquals(1, run.pendingApprovalCount)
        assertEquals("t1", run.turnId)

        val ctx = snap.toContextWindowState()
        assertEquals(4000, ctx.currentTokens.value)
        assertEquals(200000, ctx.maxContextTokens.value)
        assertEquals(2f, ctx.reportedUsagePercent ?: -1f, 0.0001f)

        val percentOnlyCtx = snap.copy(
            contextState = ContextWindowState(usedTokens = 0L, maxTokens = 0L, percent = 42.5f),
        ).toContextWindowState()
        assertTrue(percentOnlyCtx.hasAnyData)
        assertEquals(0.425f, percentOnlyCtx.usageFraction ?: -1f, 0.0001f)

        val usage = snap.toSessionUsageSummary()
        assertEquals(3000L, usage.totalInputTokens)
        assertEquals(1000L, usage.totalOutputTokens)
        assertEquals(500L, usage.totalCacheReadTokens)
    }

    @Test
    fun preservesAcpIdentityAndToolMetaInsteadOfCollapsingIntoAgy() {
        val acpSummary = SessionSummary(
            key = SessionKey("default", ProviderId.ACP, "acp-1"),
            title = "ACP Task",
            canonicalMeta = SessionCanonicalMeta(
                providerPresentation = SessionProviderPresentation(
                    acpProvider = "gemini-cli",
                    acpProviderName = "Gemini CLI",
                ),
            ),
        )
        val acpConv = acpSummary.toConversation()
        assertEquals("gemini-cli", acpConv.acpProvider)
        assertEquals("Gemini CLI", acpConv.acpProviderName)
        assertEquals(ProviderId.ACP, acpConv.toProviderId())

        val tool = ToolRecord(
            id = "t1",
            kind = "bash",
            name = "bash",
            status = "SUCCESS",
            command = "ls",
            meta = buildJsonObject {
                put("actionTitle", JsonPrimitive("List files"))
                put("durationMs", JsonPrimitive(42L))
                put("path", JsonPrimitive("/tmp/a.txt"))
            },
        ).toToolCall()
        assertEquals("List files", tool.actionTitle)
        assertEquals(42L, tool.durationMs)
        assertEquals(listOf("/tmp/a.txt"), tool.filePaths)
    }

    @Test
    fun nativeSummaryDoesNotMakeHistoricalConversationNewOnRead() {
        val old = SessionSummary(
            key = SessionKey("default", ProviderId.CODEX, "old"),
            title = "Historical",
            cwd = "/root/private",
            updatedAtMs = 1700000000200L,
            canonicalMeta = SessionCanonicalMeta(
                summaryMeta = CanonicalSummaryMeta(createdAtMs = 1700000000000L),
            ),
        )
        val mapped = old.toConversation()
        assertEquals(1700000000000L, mapped.createdAt)
        assertEquals(1700000000200L, mapped.updatedAt)
        assertEquals("/root/private", mapped.workingDirectory)
        assertEquals(old.updatedAtMs, old.copy(canonicalMeta = SessionCanonicalMeta()).toConversation().createdAt)
    }

    @Test
    fun coldNativeCatalogMetadataIsDisplayedWithoutInventingWorkingDirectoryOrRunState() {
        val row = SessionSummary(
            key = SessionKey("default", ProviderId.CODEX, "cold"),
            title = "Native history",
            updatedAtMs = 1700000000000L,
            canonicalMeta = SessionCanonicalMeta(
                archived = true,
                summaryMeta = CanonicalSummaryMeta(
                    workspaceUri = "file:///opt/agclio/projects/known",
                    preview = "Recovered native preview",
                    pinned = true,
                    hideFromConversationList = true,
                ),
            ),
        ).toConversation()
        assertEquals("file:///opt/agclio/projects/known", row.workspaceUri)
        assertNull(row.workingDirectory)
        assertEquals("Recovered native preview", row.summary)
        assertTrue(row.pinned && row.archived && row.hideFromConversationList)
        assertFalse(row.isRunning)
    }

    @Test
    fun mapsWaitingApprovalPhaseAndPendingApprovalCountOnSessionSummary() {
        val waitingWithCount = SessionSummary(
            key = SessionKey("work", ProviderId.CODEX, "codex-wait"),
            title = "Needs Approval",
            phase = RunPhase.WAITING_APPROVAL,
            pendingApprovalCount = 2,
        ).toConversation()
        assertTrue(waitingWithCount.awaitingApproval)
        assertEquals(2, waitingWithCount.waitingStepCount)
        assertEquals(AgentRunPhase.WAITING_APPROVAL, waitingWithCount.runPhase)

        val waitingPhaseOnly = SessionSummary(
            key = SessionKey("work", ProviderId.ACP, "acp-wait"),
            title = "ACP Approval",
            phase = RunPhase.WAITING_APPROVAL,
        ).toConversation()
        assertTrue(waitingPhaseOnly.awaitingApproval)
        assertEquals(1, waitingPhaseOnly.waitingStepCount)
    }

    @Test
    fun resolvesCustomApprovalRejectOptionIdWithoutApprovalKind() {
        val approval = ApprovalItem(
            requestId = "req-acp-1",
            kind = "acp_permission",
            title = "Run shell command",
            options = listOf(
                ApprovalOption(id = "allow_once", label = "Allow once"),
                ApprovalOption(id = "reject_once", label = "Reject once"),
            ),
        ).toAgentApproval()
        assertEquals("reject_once", approval.denyId)
    }
    @Test
    fun unknownOptionsCannotBecomeTheCancelButton() {
        val approval = ApprovalItem(
            requestId = "req-acp-2",
            kind = "acp_permission",
            title = "Run shell command",
            options = listOf(
                ApprovalOption(id = "numeric-choice", label = "Do not reject: proceed"),
                ApprovalOption(id = "allow_always", label = "Reject once", kind = "allow_always"),
            ),
        ).toAgentApproval()
        assertEquals(null, approval.denyId)
    }

    @Test
    fun orderedMessageBlocksProjectToStructuredBlocksWithLegacyFallback() {
        val tool1 = ToolRecord(id = "t1", kind = "shell", name = "Bash", status = "completed", command = "ls")
        val tool2 = ToolRecord(id = "t2", kind = "file", name = "Read", status = "running")
        val msg = SessionMessage(
            id = "m-ordered",
            role = "assistant",
            text = "mid\ndone",
            thought = "think",
            toolCalls = listOf(tool1, tool2),
            blocks = listOf(
                MessageBlock.Reasoning("think"),
                MessageBlock.ToolCall("t1"),
                MessageBlock.Text("mid"),
                MessageBlock.ToolCall("missing-id"),
                MessageBlock.Text("done"),
            ),
            streaming = false,
            updatedAtMs = 100L,
        )
        val mapped = msg.toChatMessage("conv-1")
        assertEquals(5, mapped.structuredBlocks.size)
        assertTrue(mapped.structuredBlocks[0] is com.agclio.domain.model.StructuredBlock.Thinking)
        assertTrue(mapped.structuredBlocks[1] is com.agclio.domain.model.StructuredBlock.ToolExecution)
        val midText = mapped.structuredBlocks[2] as com.agclio.domain.model.StructuredBlock.Text
        assertTrue(midText.isIntermediate)
        val finalText = mapped.structuredBlocks[3] as com.agclio.domain.model.StructuredBlock.Text
        assertTrue(finalText.isFinal)
        val trailingTool = mapped.structuredBlocks[4] as com.agclio.domain.model.StructuredBlock.ToolExecution
        assertEquals("t2", trailingTool.toolCallId)

        val legacy = msg.copy(blocks = emptyList()).toChatMessage("conv-1")
        assertTrue(legacy.structuredBlocks.isEmpty())
    }

    @Test
    fun acpCostProjectionAndIncrementalBlockDeltas() {
        val rawOnly = SessionSnapshot(
            key = SessionKey(profile = "default", provider = ProviderId.ACP, conversationId = "conv-cost"),
            messages = listOf(
                SessionMessage(
                    id = "m1",
                    role = "assistant",
                    text = "Hi",
                    blocks = listOf(MessageBlock.Text("Hi")),
                    contentRev = 1uL,
                    streaming = true,
                )
            ),
            nativeExt = kotlinx.serialization.json.buildJsonObject {
                put(
                    "cost",
                    kotlinx.serialization.json.buildJsonObject {
                        put("amount", kotlinx.serialization.json.JsonPrimitive(0.25))
                        put("currency", kotlinx.serialization.json.JsonPrimitive("USD"))
                    },
                )
            },
            updatedAtMs = 200L,
        )
        // The legacy provider payload is not authoritative usage after Rust ownership migration.
        assertEquals(null, rawOnly.toSessionUsageSummary().totalCostUsd)
        assertEquals(null, rawOnly.toSessionUsageSummary().costCurrency)
        val base = rawOnly.copy(usage = UsageSummary(costUsd = 0.25, costCurrency = "USD"))
        val usageWithCost = base.toSessionUsageSummary()
        assertEquals(0.25, usageWithCost.totalCostUsd!!, 1e-6)
        assertEquals("USD", usageWithCost.costCurrency)

        val rawCleared = base.applyEnvelope(
            SessionEventEnvelope(
                key = base.key,
                revision = 2L,
                tsMs = 210L,
                delta = SessionDelta.NativeExtPatched(
                    patch = kotlinx.serialization.json.buildJsonObject {
                        put("cost", kotlinx.serialization.json.JsonNull)
                    },
                ),
            )
        )
        assertEquals(0.25, rawCleared.toSessionUsageSummary().totalCostUsd!!, 1e-6)
        val cleared = base.applyEnvelope(
            SessionEventEnvelope(
                key = base.key,
                revision = 2L,
                tsMs = 210L,
                delta = SessionDelta.UsageUpdated(UsageSummary()),
            )
        )
        // A stale raw cost may remain, but it must not resurrect cleared Rust usage.
        assertEquals(null, cleared.toSessionUsageSummary().totalCostUsd)
        assertEquals(null, cleared.toSessionUsageSummary().costCurrency)

        val appended = base.applyEnvelope(
            SessionEventEnvelope(
                key = base.key,
                revision = 3L,
                tsMs = 220L,
                delta = SessionDelta.MessageAppend(messageId = "m1", role = "assistant", delta = " there"),
            )
        )
        assertEquals(2uL, appended.messages.single().contentRev)
        assertEquals(listOf(MessageBlock.Text("Hi there")), appended.messages.single().blocks)
    }

    @Test
    fun wave26CumulativeUsageAndMcpProgressProjection() {
        val acpSnap = SessionSnapshot(
            key = SessionKey(profile = "default", provider = ProviderId.ACP, conversationId = "acp-cum"),
            usage = UsageSummary(inputTokens = 0L, outputTokens = 0L, cachedInputTokens = 0L, totalTokens = 4200L),
        )
        val summary = acpSnap.toSessionUsageSummary()
        assertEquals(4200L, summary.totalTokens)
        assertEquals(0L, summary.totalInputTokens)
        assertEquals(true, summary.hasAnyData)
        assertEquals(null, summary.cacheHitFraction)

        val codexSnap = SessionSnapshot(
            key = SessionKey(profile = "default", provider = ProviderId.CODEX, conversationId = "codex-mcp"),
            canonicalMeta = SessionCanonicalMeta(
                mcpToolProgress = listOf(
                    CanonicalMcpToolProgress(itemId = "call-1", message = "Fetching schema…", turnId = "t-9"),
                ),
            ),
        )
        val progress = codexSnap.mcpToolProgress()
        assertEquals(1, progress.size)
        assertEquals("Fetching schema…", progress["call-1"]?.message)
        assertEquals("t-9", progress["call-1"]?.turnId)
    }

    @Test
    fun wave27OpenCodeQuotaAndAcpTitleProjection() {
        val openCodeSnap = SessionSnapshot(
            key = SessionKey(profile = "default", provider = ProviderId.OPENCODE, conversationId = "oc-27"),
            canonicalMeta = SessionCanonicalMeta(
                providerPresentation = SessionProviderPresentation(
                    lastErrorCode = -32003,
                    quotaExhausted = true,
                ),
            ),
        )
        assertEquals(-32003, openCodeSnap.openCodeLastErrorCode())
        assertEquals(true, openCodeSnap.openCodeQuotaExhausted())

        val acpSnap = SessionSnapshot(
            key = SessionKey(profile = "default", provider = ProviderId.ACP, conversationId = "acp-27"),
            canonicalMeta = SessionCanonicalMeta(title = "Refactor bridge"),
        )
        assertEquals("Refactor bridge", acpSnap.acpSessionTitle())
    }

    @Test
    fun wave28AcpNoticeOpenCodeShellRevertAndClaudeHookProjection() {
        val acpSnap = SessionSnapshot(
            key = SessionKey(profile = "default", provider = ProviderId.ACP, conversationId = "acp-28"),
            canonicalMeta = SessionCanonicalMeta(
                providerPresentation = SessionProviderPresentation(sessionNotice = "Workspace indexed"),
            ),
        )
        assertEquals("Workspace indexed", acpSnap.acpSessionNotice())

        val ocSnap = SessionSnapshot(
            key = SessionKey(profile = "default", provider = ProviderId.OPENCODE, conversationId = "oc-28"),
            canonicalMeta = SessionCanonicalMeta(
                providerPresentation = SessionProviderPresentation(shellActive = true, revertStaged = true),
            ),
        )
        assertEquals(true, ocSnap.openCodeShellActive())
        assertEquals(true, ocSnap.openCodeRevertStaged())

        val claudeRunningHook = SessionSnapshot(
            key = SessionKey(profile = "default", provider = ProviderId.CLAUDE, conversationId = "cl-28"),
            canonicalMeta = SessionCanonicalMeta(
                providerPresentation = SessionProviderPresentation(activeHookNotice = "lint-check"),
            ),
        )
        assertEquals("lint-check", claudeRunningHook.claudeActiveHookNotice())

        val claudeFinishedHook = claudeRunningHook.copy(
            canonicalMeta = SessionCanonicalMeta(providerPresentation = SessionProviderPresentation()),
        )
        assertEquals(null, claudeFinishedHook.claudeActiveHookNotice())
    }

    @Test
    fun codexFooterUsesRustReplyFinalMarkerDirectly() {
        val key = SessionKey("default", ProviderId.CODEX, "c")
        val note = SessionMessage("n", "assistant", "checking", turnId = "t",
            meta = SessionRuntimeJson.parseToJsonElement("""{"phase":"commentary","replyFinal":false}"""))
        val answer = SessionMessage("a", "assistant", "done", turnId = "t",
            meta = SessionRuntimeJson.parseToJsonElement("""{"replyFinal":true,"responseDurationMs":4210}"""))
        val tools = SessionMessage("tools", "assistant", "", turnId = "t",
            toolCalls = listOf(ToolRecord("cmd", "commandExecution", "shell", "completed")),
            meta = SessionRuntimeJson.parseToJsonElement("""{"replyFinal":false}"""))
        val done = SessionSnapshot(key, messages = listOf(note, tools, answer)).projectChatMessages()
        assertEquals(listOf("checking", "", "done"), done.map { it.content })
        assertEquals("cmd", done[1].toolCalls.single().id)
        assertTrue((done.first().structuredBlocks.single() as com.agclio.domain.model.StructuredBlock.Text).isIntermediate)
        assertEquals("a", done.single { !it.isReplyFragment }.id)
        assertEquals(4210L, done.single { !it.isReplyFragment }.replyDurationMs)
    }

    @Test
    fun codexPartialAnswerRemainsVisibleAndNonterminalDuringAContinuingTurn() {
        val key = SessionKey("default", ProviderId.CODEX, "c")
        val partial = SessionMessage("partial", "assistant", "First result", turnId = "t",
            meta = SessionRuntimeJson.parseToJsonElement("""{"phase":"partial_answer","replyFinal":false}"""))
        val snapshot = SessionSnapshot(key, messages = listOf(partial), runState = RunState(RunPhase.RUNNING, "t"))
        val row = snapshot.projectChatMessages().single()
        val text = row.structuredBlocks.single() as com.agclio.domain.model.StructuredBlock.Text
        assertEquals("First result", text.markdown)
        assertFalse("Partial answer is substantive answer text, not optional commentary", text.isIntermediate)
        assertFalse(text.isFinal)
        assertTrue(row.isReplyFragment)
    }

    @Test
    fun elapsedTimeNeedsBothRunBoundariesInTheSameBridgeEpoch() {
        val key = SessionKey("default", ProviderId.CODEX, "c")
        val start = SessionDelta.RunStateChanged(RunState(RunPhase.RUNNING, "t"))
        val finish = SessionDelta.RunStateChanged(RunState())
        val answer = SessionDelta.MessageUpsert(SessionMessage("a", "assistant", "done", turnId = "t"))
        val active = SessionSnapshot(key)
            .applyEnvelope(SessionEventEnvelope(key, 1, 1, 1000, start))
            .applyEnvelope(SessionEventEnvelope(key, 1, 2, 1500, start))
            .applyEnvelope(SessionEventEnvelope(key, 1, 3, 2000, answer))
        val stop = SessionEventEnvelope(key, 1, 4, 3400, finish)
        assertEquals(null, active.projectChatMessages().single().replyDurationMs)
        assertEquals(2400L, active.applyEnvelope(stop).projectChatMessages().single().replyDurationMs)
        val reset = active.applyEnvelope(SessionEventEnvelope(key, 2, 1, 2100, answer))
        assertEquals(null, reset.applyEnvelope(stop.copy(bridgeEpoch = 2)).projectChatMessages().single().replyDurationMs)
        val late = SessionSnapshot(key, messages = active.messages, runState = active.runState)
        assertEquals(null, late.applyEnvelope(stop).projectChatMessages().single().replyDurationMs)
    }

    @Test
    fun providerPresentationReadsCanonicalMetaOnlyAndIgnoresRawNativeExt() {
        val rawOc = SessionSnapshot(
            key = SessionKey("default", ProviderId.OPENCODE, "oc-display"),
            nativeExt = kotlinx.serialization.json.Json.parseToJsonElement("""{"quotaExhausted":true,"shellActive":true,"revertStaged":true,"lastErrorCode":-32003}"""),
        )
        assertEquals(false, rawOc.openCodeQuotaExhausted())
        assertEquals(false, rawOc.openCodeShellActive())
        assertEquals(false, rawOc.openCodeRevertStaged())
        assertEquals(null, rawOc.openCodeLastErrorCode())

        val rawAcp = SessionSnapshot(
            key = SessionKey("default", ProviderId.ACP, "acp-display"),
            nativeExt = kotlinx.serialization.json.Json.parseToJsonElement("""{"title":"Old","lastNotice":{"message":"old"},"promptSuggestions":["old"]}"""),
        )
        assertEquals(null, rawAcp.acpSessionTitle())
        assertEquals(null, rawAcp.acpSessionNotice())
        assertEquals(emptyList<String>(), rawAcp.acpPromptSuggestions())

        val newAcp = rawAcp.copy(canonicalMeta = SessionCanonicalMeta(
            title = "Canonical",
            providerPresentation = SessionProviderPresentation(sessionNotice = "new", promptSuggestions = listOf("new")),
        ))
        assertEquals("Canonical", newAcp.acpSessionTitle())
        assertEquals("new", newAcp.acpSessionNotice())
        assertEquals(listOf("new"), newAcp.acpPromptSuggestions())
        assertEquals(null, newAcp.copy(key = SessionKey("default", ProviderId.CODEX, "wrong-provider")).acpSessionNotice())

        val rawClaude = SessionSnapshot(
            key = SessionKey("default", ProviderId.CLAUDE, "hook-display"),
            nativeExt = kotlinx.serialization.json.Json.parseToJsonElement("""{"lastHookEvent":{"subtype":"hook_started","hookName":"old"}}"""),
        )
        assertEquals(null, rawClaude.claudeActiveHookNotice())
        assertEquals("new", rawClaude.copy(canonicalMeta = SessionCanonicalMeta(providerPresentation = SessionProviderPresentation(activeHookNotice = "new"))).claudeActiveHookNotice())
    }

    @Test
    fun canonicalRunProjectionAndMcpToolProgressIgnoreRawLegacyNativeExt() {
        val snap = SessionSnapshot(
            key = SessionKey("default", ProviderId.DSH, "dsh-proj"),
            runState = RunState(phase = RunPhase.IDLE),
            nativeExt = kotlinx.serialization.json.Json.parseToJsonElement(
                """{"mcpToolProgress":{"legacy":{"message":"stale","turnId":"t0"}}}"""
            ),
            canonicalMeta = SessionCanonicalMeta(
                runProjection = CanonicalRunProjection(
                    phase = "WAITING_INPUT",
                    foregroundActive = true,
                    allTasksIdle = false,
                    pendingApprovalCount = 0,
                    pendingInputCount = 2,
                    attentionRequestIds = listOf("0:|0:|0:|0:|12:dsh_question|3:q-1"),
                ),
                mcpToolProgress = listOf(
                    CanonicalMcpToolProgress(itemId = "item-9", message = "Running query", turnId = "t9"),
                ),
            ),
        )
        val run = snap.toAgentRunSnapshot()
        assertEquals(AgentRunPhase.WAITING_INPUT, run.phase)
        assertEquals(true, run.foregroundActive)
        assertEquals(false, run.allTasksIdle)
        assertEquals(0, run.pendingApprovalCount)
        assertEquals(2, run.pendingInputCount)
        assertEquals(listOf("0:|0:|0:|0:|12:dsh_question|3:q-1"), run.attentionRequestIds)

        val progress = snap.mcpToolProgress()
        assertEquals(1, progress.size)
        assertEquals("Running query", progress["item-9"]?.message)
        assertEquals("t9", progress["item-9"]?.turnId)

        assertEquals(
            emptyMap<String, McpToolProgress>(),
            snap.copy(canonicalMeta = snap.canonicalMeta.copy(mcpToolProgress = null)).mcpToolProgress(),
        )
    }

    @Test
    fun extendedProviderPresentationReadsCanonicalMetaOnly() {
        val rawAgy = SessionSnapshot(
            key = SessionKey("default", ProviderId.AGY, "agy-ext"),
            runState = RunState(phase = RunPhase.IDLE),
            nativeExt = kotlinx.serialization.json.Json.parseToJsonElement(
                """{"fullyIdle":false,"cloud":true,"cloudProjectId":"old-proj"}""",
            ),
        )
        assertEquals(false, rawAgy.agyHasBackgroundActivity())
        assertEquals(false, rawAgy.hasAgyCloudPresentation())
        val updatedAgy = rawAgy.copy(
            canonicalMeta = SessionCanonicalMeta(
                providerPresentation = SessionProviderPresentation(
                    backgroundActivity = true,
                    cloudProjectId = "new-proj",
                ),
            ),
        )
        assertTrue(updatedAgy.agyHasBackgroundActivity())
        assertTrue(updatedAgy.hasAgyCloudPresentation())
    }
}
