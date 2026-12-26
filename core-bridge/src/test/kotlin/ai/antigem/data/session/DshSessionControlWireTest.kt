package ai.antigem.data.session

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DshSessionControlWireTest {
    private fun objectFrom(text: String) = Json.parseToJsonElement(text).jsonObject

    @Test
    fun hostedModelMutationKeepsTheOriginalRuntimeAndGeneration() {
        val owner = objectFrom("""{"kind":"hosted","runtimeId":"debian","generation":"original"}""")
        assertEquals(
            objectFrom("""{"model":"deepseek:model:variant","runtimeId":"debian","generation":"original"}"""),
            dshModelMutation("deepseek:model:variant", owner),
        )
    }

    @Test
    fun directModelMutationLetsTheAuthenticatedEndpointCarryItsGeneration() {
        val owner = objectFrom("""{"kind":"direct","generation":"dsh-remote-original"}""")
        assertEquals(objectFrom("""{"model":"deepseek:model"}"""), dshModelMutation("deepseek:model", owner))
    }

    @Test
    fun unobservedNativeOwnersCannotCreateALiveMutation() {
        assertNull(dshModelMutation("p:m", null))
        assertNull(dshModelMutation("p:m", objectFrom("""{"kind":"hosted","runtimeId":"debian"}""")))
        assertNull(dshModelMutation("p:m", objectFrom("""{"kind":"hosted","generation":"original"}""")))
        assertNull(dshModelMutation("p:m", objectFrom("""{"kind":"direct"}""")))
        assertNull(dshModelMutation("p:m", objectFrom("""{"kind":"legacy","generation":"original"}""")))
        assertNull(dshModelMutation(" ", objectFrom("""{"kind":"direct","generation":"original"}""")))
    }
}
