package com.agclio.data.session

import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.AgentRunSnapshot
import com.agclio.domain.model.AgentRunPhase
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class LinkedVoiceOperationTest {
    private val host = SessionRunHost("local", "bridge-2")
    private val sourceKey = SessionKey("work", ProviderId.CODEX, "main")
    private val source = SessionSnapshot(sourceKey, bridgeEpoch = 11,
        canonicalMeta = SessionCanonicalMeta(runtimeId = "runtime"))
    private fun worker(
        id: String = "worker", purpose: String = "operation", phase: String = "running",
        transaction: String = "txn", submittedAt: Long = 1, generation: Int = 8,
        sourceId: String = "main", sourceRuntime: String = "runtime", sourceEpoch: Long = 11,
        profile: String = "work", account: Int = 2,
    ): SessionSnapshot {
        val ext = buildJsonObject {
            put("codexOwner", buildJsonObject { put("runtimeId", "runtime"); put("generation", generation) })
            put("voiceWorker", buildJsonObject {
                put("purpose", purpose)
                put("runtimeId", "runtime")
                put("generation", generation)
                put("bridgeEpoch", 11)
                put("accountEpoch", account)
                put("source", buildJsonObject {
                    put("runtimeId", sourceRuntime)
                    put("key", buildJsonObject {
                        put("profile", profile); put("provider", "codex"); put("conversationId", sourceId)
                    })
                })
            })
            put("voiceOperation", buildJsonObject {
                put("transactionId", transaction); put("operationName", "Open an app")
                put("phase", phase); put("workerTurnId", "native-turn")
                put("sourceEpoch", sourceEpoch); put("sourceRevision", 12)
                put("submittedAtMs", submittedAt)
                put("lastStep", buildJsonObject {
                    put("id", "step"); put("name", "device_action"); put("status", "SUCCESS"); put("result", "Opened")
                })
                put("artifacts", buildJsonArray {
                    add(buildJsonObject {
                        put("messageId", "message"); put("name", "report.pdf"); put("path", "/work/report.pdf")
                        put("requiresWorkspaceVerification", true)
                    })
                    add(buildJsonObject {
                        put("messageId", "bad"); put("name", "not verified"); put("path", "/other")
                        put("requiresWorkspaceVerification", false)
                    })
                })
                if (phase == "completed") put("result", "Done")
            })
        }
        return SessionSnapshot(SessionKey(profile, ProviderId.CODEX, id), bridgeEpoch = 11,
            canonicalMeta = SessionCanonicalMeta(runtimeId = "runtime", ownerGeneration = generation.toString()), nativeExt = ext)
    }

    private fun row(snapshot: SessionSnapshot, revision: Long = 1) =
        ScopedSessionRun(SessionRunOwner(snapshot.key, host),
            AgentRunSnapshot(conversationId = snapshot.key.conversationId, agent = AgentKind.CODEX, phase = AgentRunPhase.GENERATING),
            revision, snapshot.bridgeEpoch, snapshot.toLinkedVoiceOperation())

    private fun directory(vararg rows: ScopedSessionRun) =
        SessionRunDirectory("work", mapOf(ProviderId.CODEX to host), rows.toList())

    @Test fun exactSourceAndLatestAdmissionOnly() {
        val older = worker(id = "old", submittedAt = 10)
        val newer = worker(id = "new", submittedAt = 20)
        val other = worker(id = "other", submittedAt = 90, sourceId = "elsewhere")
        val talk = worker(id = "talk", purpose = "voiceTalk", submittedAt = 100)
        val d = directory(row(older, 100), row(newer), row(other), row(talk))
        assertEquals(newer.key, d.linkedOperation(source)?.worker)
        assertNull(d.linkedOperation(source.copy(key = sourceKey.copy(profile = "personal"))))
        assertNull(d.linkedOperation(source.copy(canonicalMeta = SessionCanonicalMeta(runtimeId = "other"))))
        assertNull(d.linkedOperation(source.copy(bridgeEpoch = 12)))
    }

    @Test fun actualDirectoryRevisionChangesOneCardAndFilesAreOnlyReferences() {
        val pending = worker()
        val done = worker(phase = "completed")
        val d = directory(row(pending, 1), row(done, 2))
        val card = requireNotNull(d.linkedOperation(source))
        assertFalse(card.active)
        assertEquals("Done", card.result)
        assertEquals("Opened", card.lastStep?.result)
        assertEquals(listOf("report.pdf"), card.artifacts.map { it.name })
        assertTrue(card.owns(done))
        assertFalse(card.owns(worker(generation = 9)))
        assertFalse(card.owns(worker(account = 3)))
        assertFalse(card.owns(worker(transaction = "other")))
    }

    @Test fun changedHostDisconnectAndUnattestedSourceDoNotLeakCard() {
        val row = row(worker())
        assertNull(directory().linkedOperation(source))
        assertNull(SessionRunDirectory("work", mapOf(ProviderId.CODEX to host.copy(generation = "new")),
            listOf(row)).linkedOperation(source))
        assertNull(directory(row(worker(sourceRuntime = "wrong"))).linkedOperation(source))
        assertNull(directory(row(worker(sourceEpoch = 9))).linkedOperation(source))
        assertNull(worker(purpose = "voiceTalk").toLinkedVoiceOperation())
    }
}
