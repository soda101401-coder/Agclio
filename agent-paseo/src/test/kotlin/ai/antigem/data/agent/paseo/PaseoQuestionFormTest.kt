package ai.antigem.data.agent.paseo

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PaseoQuestionFormTest {
    @Test
    fun preservesOriginalInputAndNativeAnswerHeaders() {
        val request = JSONObject("""{"kind":"question","title":"Pick","input":{"questions":[
            {"header":"A","question":"Choose","options":[{"label":"Kotlin","description":"Native"}]},
            {"header":"B","question":"Choose","multiSelect":true,"allowOther":true,"options":[{"label":"Rust"}]}
        ],"extra":"native"}}""")
        val form = checkNotNull(PaseoQuestionForm.parse(request))
        val response = checkNotNull(form.answerResponse(mapOf("A" to listOf("Kotlin"), "B" to listOf("Rust", "Custom"))))
        assertEquals("allow", response.getString("behavior"))
        val input = response.getJSONObject("updatedInput")
        assertEquals("native", input.getString("extra"))
        assertEquals(2, input.getJSONArray("questions").length())
        assertEquals("Kotlin", input.getJSONObject("answers").getString("A"))
        assertEquals("Rust, Custom", input.getJSONObject("answers").getString("B"))
        assertNull(form.answerResponse(mapOf("A" to listOf("unknown"), "B" to listOf("Rust"))))
        assertNull(form.answerResponse(mapOf("A" to listOf("Kotlin"))))
        assertEquals("deny", form.dismissResponse().getString("behavior"))
    }

    @Test
    fun optionalChoiceWithCustomInputMayBeOmitted() {
        val form = checkNotNull(PaseoQuestionForm.parse(JSONObject(
            """{"kind":"question","input":{"questions":[{"header":"A","question":"Optional","allowOther":true,"allowEmpty":true,"options":[{"label":"Yes"}]}]}}"""
        )))
        assertTrue(form.questionnaire.questions.single().allowEmpty)
        val response = checkNotNull(form.answerResponse(mapOf("A" to emptyList())))
        assertFalse(response.getJSONObject("updatedInput").getJSONObject("answers").has("A"))
        assertEquals("deny", form.dismissResponse().getString("behavior"))
    }

    @Test
    fun optionalEmptyTextAndDuplicateHeaders() {
        val form = checkNotNull(PaseoQuestionForm.parse(JSONObject(
            """{"kind":"question","input":{"questions":[{"header":"A","question":"Note","options":[],"allowEmpty":true}]}}"""
        )))
        assertEquals("", form.dismissResponse().getJSONObject("updatedInput").getJSONObject("answers").getString("A"))
        assertNull(PaseoQuestionForm.parse(JSONObject("""{"kind":"question","input":{"questions":[
            {"header":"A","question":"One","options":[]},{"header":"A","question":"Two","options":[]}
        ]}}""")))
    }
}
