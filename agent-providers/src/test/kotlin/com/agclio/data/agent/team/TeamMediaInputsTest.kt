package com.agclio.data.agent.team

import com.agclio.domain.model.ChatAttachment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class TeamMediaInputsTest {
    @Test fun nativeMediaKeepsOriginalFileReferenceAndPayloadWithoutDuplicatingImages() {
        val image = ChatAttachment(id="image", name="cover.png", path="/work/cover.png", isImage=true, mimeType="image/png")
        val audio = ChatAttachment(id="audio", name="voice.wav", path="/work/voice.wav", mimeType="audio/wav",
            base64="UklGRg==", reference=true)
        val video = ChatAttachment(id="video", name="clip.mp4", path="/work/clip.mp4", mimeType="video/mp4", reference=true)
        val pdf = ChatAttachment(id="pdf", name="brief.pdf", path="/work/brief.pdf", mimeType="application/pdf")
        val inputs = listOf(image,audio,video,pdf).teamNativeMediaInputs()
        assertEquals(listOf("audio","video","pdf"), inputs.map { it.id })
        assertEquals(audio.path, inputs.first().path)
        assertEquals(audio.base64, inputs.first().base64)
        assertEquals(true, inputs.first().reference)
        assertEquals(video.path, inputs[1].path)
        assertEquals("video/mp4", inputs[1].mimeType)
        assertFalse(image.isTeamNativeMedia())
    }
}
