package com.agclio.data.session

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DshSessionControlWireTest {
    private fun objectFrom(text: String) = Json.parseToJsonElement(text).jsonObject

    @Test
    fun hostedModelMutationKeepsTheOriginalRuntimeAndGeneration() {
        val owner = DshControlOwner(kind = "hosted", runtimeId = "debian", generation = "original")
        assertEquals(
            objectFrom("""{"model":"deepseek:model:variant","runtimeId":"debian","generation":"original"}"""),
            dshModelMutation("deepseek:model:variant", owner),
        )
    }

    @Test
    fun directModelMutationLetsTheAuthenticatedEndpointCarryItsGeneration() {
        val owner = DshControlOwner(kind = "direct", runtimeId = null, generation = "dsh-remote-original")
        assertEquals(objectFrom("""{"model":"deepseek:model"}"""), dshModelMutation("deepseek:model", owner))
    }

    @Test
    fun unobservedNativeOwnersCannotCreateALiveMutation() {
        assertNull(dshModelMutation("p:m", null))
        assertNull(dshModelMutation("p:m", DshControlOwner(kind = "hosted", runtimeId = "debian", generation = "")))
        assertNull(dshModelMutation("p:m", DshControlOwner(kind = "hosted", runtimeId = null, generation = "original")))
        assertNull(dshModelMutation("p:m", DshControlOwner(kind = "direct", runtimeId = null, generation = "")))
        assertNull(dshModelMutation("p:m", DshControlOwner(kind = "legacy", runtimeId = null, generation = "original")))
        assertNull(dshModelMutation(" ", DshControlOwner(kind = "direct", runtimeId = null, generation = "original")))
    }
}
