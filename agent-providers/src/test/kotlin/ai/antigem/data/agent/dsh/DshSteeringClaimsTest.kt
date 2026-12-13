package ai.antigem.data.agent.dsh

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class DshSteeringClaimsTest {
    private fun obj(value: String) = Json.parseToJsonElement(value).jsonObject
    private fun item(id: String) = obj("""{"id":"$id","source":{"kind":"user"},"content":[{"type":"text","text":"same"}]}""")
    private fun user(id: String) = obj("""{"type":"user/message","data":${item(id)}}""")
    private fun splice(count: Int, inserted: String, outcome: String = "") =
        obj("""{"type":"agent/inbox/spliced","data":{"target":"next-step","start":0,"removedCount":$count,"inserted":[$inserted],"outcome":"$outcome"}}""")

    @Test fun onlyClaimedIdsAreSteeringAfterReplay() {
        val claims = DshSteeringClaims()
        val events = sortedMapOf(1 to splice(0, "${item("a")},${item("b")}"), 2 to splice(2, ""),
            3 to user("a"), 4 to user("other"), 5 to user("b"))
        claims.restore(events, emptyList())
        assertTrue(claims.matches(3, item("a")))
        assertFalse(claims.matches(4, item("other")))
        assertTrue(claims.matches(5, item("b")))
        claims.restore(emptyMap(), emptyList())
        assertFalse(claims.matches(3, item("a")))
    }

    @Test fun cancellationAndRequeueDoNotCreateReceipts() {
        val claims = DshSteeringClaims()
        claims.restore(emptyMap(), listOf(item("a"), item("b")))
        claims.observe(1, splice(1, "", "canceled"))
        claims.observe(2, splice(1, ""))
        claims.observe(3, splice(0, item("b").toString()))
        claims.observe(4, user("a"))
        claims.observe(5, user("b"))
        assertFalse(claims.matches(4, item("a")))
        assertFalse(claims.matches(5, item("b")))
        claims.observe(6, splice(1, ""))
        claims.observe(7, user("b"))
        assertTrue(claims.matches(7, item("b")))
    }
}
