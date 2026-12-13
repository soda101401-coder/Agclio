package ai.antigem.data.agent.dsh

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class DshHistoryImageTest {
    private val ref = DshHistoryImage("sha256:abc", "image/png", "a.png", 82, 8, 7)

    @Test fun completeRefUsesTypedDimensionsAndLengthWithoutLosingId() {
        val json = Json.parseToJsonElement("""{"attachmentId":"sha256:abc","mediaType":"image/png","name":"a.png",
            "bytes":82,"width":8,"height":7}""").jsonObject
        assertTrue(ref.complete)
        assertEquals(json, ref.attachment())
        assertTrue(ref.admissible())
        assertTrue(ref.matches(82, "image/png", 8, 7))
    }

    @Test fun legacyRefsNeverInventDimensions() {
        val old = DshHistoryImage("a", "image/png", null)
        assertFalse(old.complete)
        assertEquals(Json.parseToJsonElement("""{"attachmentId":"a","mediaType":"image/png"}"""), old.attachment())
        assertTrue(old.matches(82, "image/png", 8, 7))
        assertFalse(old.matches(82, "image/svg+xml", 8, 7))
    }

    @Test fun badSizesTypesAndMismatchedHeadersAreNotCached() {
        assertFalse(ref.copy(bytes = Long.MAX_VALUE).admissible())
        assertFalse(ref.copy(width = -1).admissible())
        assertFalse(ref.copy(width = 8192, height = 8192).admissible())
        assertFalse(ref.copy(mediaType = "text/html").admissible())
        assertFalse(ref.matches(82, "image/jpeg", 8, 7))
        assertFalse(ref.matches(83, "image/png", 8, 7))
        assertFalse(ref.matches(82, "image/png", 8, 6))
        assertFalse(ref.matches(82, "image/png", 0, 0))
    }
}
