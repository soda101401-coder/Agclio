package com.agclio.data.session

import com.agclio.domain.model.StructuredBlock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NativePresentedFilesTest {
    @Test fun explicitAgyFilesUseTheExistingVerifiedWorkspaceDeliveryBlock() {
        val wire = """{"id":"step:12","role":"assistant","text":"","meta":{"stepIndex":12,"notifyUser":true,
            "presentedFiles":[{"path":"/work/report final.txt","name":"report final.txt"},{"path":"/work/result.zip","name":"result.zip"}]}}"""
        val message = SessionRuntimeJson.decodeFromString(SessionMessage.serializer(), wire)
        val blocks = message.toChatMessage("chat", provider=ProviderId.AGY).structuredBlocks
            .filterIsInstance<StructuredBlock.ArtifactDelivery>()
        assertEquals(listOf("/work/report final.txt","/work/result.zip"), blocks.map { it.uri })
        assertTrue(blocks.all { it.requiresWorkspaceVerification && it.nativeAttachment == null })
        assertTrue(message.copy(streaming=true).toChatMessage("chat",provider=ProviderId.AGY).structuredBlocks.isEmpty())
        assertTrue(message.copy(role="user").toChatMessage("chat",provider=ProviderId.AGY).structuredBlocks.isEmpty())
    }
}
