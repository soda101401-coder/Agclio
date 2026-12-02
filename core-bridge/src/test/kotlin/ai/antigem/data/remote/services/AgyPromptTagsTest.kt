package ai.antigem.data.remote.services

import org.junit.Assert.assertEquals
import org.junit.Test

class AgyPromptTagsTest {
    @Test fun ordinaryAndQueuedPromptsCarryOnlyTheirClientIdentity() {
        assertEquals(listOf("client_msg:message-1"), AgyChatService.promptTags("message-1", false))
        assertEquals(emptyList<String>(), AgyChatService.promptTags(null, false))
    }

    @Test fun explicitSupplementCarriesSteeringTag() {
        assertEquals(
            listOf("client_msg:message-2", AgyChatService.STEERING_TAG),
            AgyChatService.promptTags("message-2", true)
        )
    }
}
