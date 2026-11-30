package ai.antigem.data.agent.opencode

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import okio.ByteString.Companion.toByteString

class OpenCodeNativePtyProbeTest {
    private fun reply(status: String = "exited", code: JsonElement = JsonPrimitive(23)) = buildJsonObject {
        put("data", buildJsonObject {
            put("id", "pty_fixture")
            put("title", "fixture")
            put("command", "/bin/sh")
            put("status", status)
            put("exitCode", code)
        })
    }

    @Test fun validatesIdentityAndNativeExitCode() {
        assertEquals("pty_fixture", OpenCodeNativePtyProbe.identity(reply(), "fixture"))
        assertNull(OpenCodeNativePtyProbe.identity(reply(), "other"))
        assertEquals(23, OpenCodeNativePtyProbe.exit(reply(), "pty_fixture", "fixture"))
        assertNull(OpenCodeNativePtyProbe.exit(reply("running"), "pty_fixture", "fixture"))
        assertNull(OpenCodeNativePtyProbe.exit(reply(code = JsonPrimitive("23")), "pty_fixture", "fixture"))
        assertNull(OpenCodeNativePtyProbe.exit(reply(), "pty_other", "fixture"))
    }

    @Test fun nativeCursorMustBeTypedAndNonNegative() {
        fun frame(json: String) = (byteArrayOf(0) + json.toByteArray()).toByteString()
        assertEquals(42L, OpenCodeNativePtyTransport.cursor(frame("""{"cursor":42}""")))
        assertNull(OpenCodeNativePtyTransport.cursor(frame("""{"cursor":"42"}""")))
        assertNull(OpenCodeNativePtyTransport.cursor(frame("""{"cursor":-1}""")))
    }

    @Test fun interactiveFixtureIsTimeBound() {
        val p = OpenCodeNativePtyProbe.request("fixture", true)
        val args = p["args"] as JsonArray
        assertTrue((args[1] as JsonPrimitive).content.contains("timeout 25"))
        assertTrue((args.last() as JsonPrimitive).content.contains("stty -echo"))
    }

    @Test fun fixedFixtureDoesNotSupplyUserConfigOrSecrets() {
        val p = OpenCodeNativePtyProbe.request("fixture")
        assertEquals(JsonPrimitive("/bin/sh"), p["command"])
        assertEquals(JsonPrimitive("fixture"), p["title"])
        assertFalse(p.containsKey("env"))
        assertFalse(p.containsKey("cwd"))
    }
}
