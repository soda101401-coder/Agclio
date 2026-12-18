package ai.antigem.data.agent.dsh

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DshFileLinkOriginsTest {
    private fun event(type: String, data: String = "{}") =
        Json.parseToJsonElement("""{"type":"$type","data":$data}""").jsonObject

    @Test fun matchedLiveReplyDoesNotInheritTheNewDefaultRuntimeOrDirectory() {
        val a = Any()
        val b = Any()
        val sources = DshFileLinkOrigins("/work/a")
        val assistant = event("assistant/message")
        sources.sent("request-a", "A", a)
        sources.observe(1, event("turn/start"), "A", a)
        sources.observe(2, event("user/message", """{"source":{"rpcId":"request-a"}}"""), "A", a)
        sources.observe(3, assistant, "A", a)
        val sameGuestPath = mapOf("A" to "file from A", "B" to "different file from B")
        sources.observe(4, event("turn/start"), "B", b)
        val source = sources.forMessage("dsh-a-3")
        assertEquals(DshFileLinkOrigin("A", "/work/a"), source)
        assertEquals(DshFileLinkOrigin("A", "/work/a"), sources.forMessage("dsh-turn-1"))
        assertEquals("file from A", sameGuestPath[source?.runtimeId])
        assertNull(sources.forMessage("dsh-a-4"))
        assertNull(sources.forMessage("dsh-turn-4"))
    }

    @Test fun oldReplayForeignPromptAndReconnectAreNotOriginProof() {
        val a = Any()
        val b = Any()
        val assistant = event("assistant/message")
        val sources = DshFileLinkOrigins("/work")
        sources.snapshot(mapOf(3 to assistant), "/work")
        assertNull(sources.forMessage("dsh-a-3"))

        sources.sent("request-a", "A", a)
        sources.observe(4, event("turn/start"), "A", a)
        sources.observe(5, event("user/message", """{"source":{"rpcId":"foreign"}}"""), "A", a)
        sources.observe(6, event("user/message", """{"source":{"rpcId":"request-a"}}"""), "A", a)
        sources.observe(7, assistant, "A", a)
        assertNull(sources.forMessage("dsh-a-7"))

        sources.sent("request-b", "A", a)
        sources.observe(8, event("turn/start"), "A", a)
        sources.observe(9, event("user/message", """{"source":{"rpcId":"request-b"}}"""), "A", a)
        sources.observe(10, assistant, "A", b)
        assertNull(sources.forMessage("dsh-a-10"))
    }

    @Test fun nativeDirectoryChangeBelongsOnlyToLaterReplies() {
        val connection = Any()
        val sources = DshFileLinkOrigins("/old")
        val assistant = event("assistant/message")
        sources.sent("request", "A", connection)
        sources.observe(1, event("turn/start"), "A", connection)
        sources.observe(2, event("user/message", """{"source":{"rpcId":"request"}}"""), "A", connection)
        sources.observe(3, assistant, "A", connection)
        sources.observe(4, event("working-directory/change", """{"cwd":"/new"}"""), "A", connection)
        sources.observe(5, assistant, "A", connection)
        sources.snapshot(mapOf(3 to assistant, 5 to assistant), "/new")
        assertEquals("/old", sources.forMessage("dsh-a-3")?.directory)
        assertEquals("/new", sources.forMessage("dsh-a-5")?.directory)
    }
}
