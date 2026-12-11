package ai.antigem.data.agent.codex

import ai.antigem.domain.model.StructuredBlock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class CodexMessagePhaseTest {
    private fun obj(raw: String) = Json.parseToJsonElement(raw).jsonObject
    private fun text(thread: CodexTranscript) =
        thread.toChatMessages("chat", emptySet(), null).flatMap { it.structuredBlocks }.filterIsInstance<StructuredBlock.Text>()

    @Test
    fun snapshotsWithoutPhaseRetainTheNativePhaseByItemId() {
        val thread = CodexTranscript("chat")
        val stored = obj("""{"id":"turn","status":"completed","items":[{"id":"note","type":"agentMessage","text":"Checking context"},{"id":"answer","type":"agentMessage","text":"最终答复"}]}""")
        thread.loadHistory(listOf(obj("""{"id":"turn","status":"completed","items":[{"id":"note","type":"agentMessage","phase":"commentary","text":"Checking context"},{"id":"answer","type":"agentMessage","phase":"final_answer","text":"最终答复"}]}""")), false)
        assertTrue(thread.mergeCompletedTurn(stored))
        for (round in 0..1) {
            val blocks = text(thread)
            assertTrue(blocks[0].isIntermediate)
            assertFalse(blocks[0].foldAsProcess)
            assertTrue(blocks[1].isFinal)
            if (round == 0) thread.loadHistory(listOf(stored), false)
        }
    }

    @Test
    fun keepsCommentaryAndOnlyOneCopyOfAnExactAdjacentAnswer() {
        val thread = CodexTranscript("chat")
        val answer = "你好！很高兴见到你。今天想一起做点什么？"
        thread.loadHistory(listOf(obj("""{"id":"turn","status":"completed","items":[{"id":"note","type":"agentMessage","phase":"commentary","text":"Checking context.$answer"},{"id":"answer","type":"agentMessage","phase":"final_answer","text":"$answer"}]}""")), false)
        val blocks = text(thread)
        assertEquals(listOf("Checking context.", answer), blocks.map { it.markdown })
        assertFalse(blocks[0].foldAsProcess)
    }

    @Test
    fun legacyRepeatedTailDoesNotReclassifyUnknownEnglishAsProcess() {
        val thread = CodexTranscript("chat")
        val answer = "你好！很高兴见到你。今天想一起做点什么？"
        thread.loadHistory(listOf(obj("""{"id":"turn","status":"completed","items":[{"id":"note","type":"agentMessage","text":"Checking context.$answer"},{"id":"answer","type":"agentMessage","text":"$answer"}]}""")), false)
        val blocks = text(thread)
        assertEquals(listOf("Checking context.", answer), blocks.map { it.markdown })
        assertFalse(blocks[0].foldAsProcess)
    }

    @Test
    fun keepsDistinctPartialAnswersAndUnclassifiedProse() {
        val thread = CodexTranscript("chat")
        thread.loadHistory(listOf(obj("""{"id":"turn","status":"completed","items":[{"id":"partial","type":"agentMessage","phase":"partial_answer","text":"First answer fragment."},{"id":"unknown","type":"agentMessage","text":"English documentation is valid output."},{"id":"answer","type":"agentMessage","phase":"final_answer","text":"最终答复"}]}""")), false)
        val blocks = text(thread)
        assertEquals(3, blocks.size)
        assertTrue(blocks.none { it.isIntermediate || it.foldAsProcess })
        assertTrue(blocks.last().isFinal)
    }
}
