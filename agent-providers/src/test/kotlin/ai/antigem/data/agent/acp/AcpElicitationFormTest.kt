package ai.antigem.data.agent.acp

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class AcpElicitationFormTest {
    private fun objectOf(raw: String) = Json.parseToJsonElement(raw).jsonObject

    @Test
    fun titledChoiceAndOtherTextPreserveWireValues() {
        val form = checkNotNull(AcpElicitationForm.parse(objectOf("""
            {"mode":"form","message":"Choose a strategy","requestedSchema":{"type":"object","properties":{
              "q1":{"type":"string","oneOf":[{"const":"1","title":"Alpha"},{"const":"2","title":"Beta"}]},
              "q1_other":{"type":"string"}
            }}}
        """)))
        assertEquals("Alpha", form.fields.first().choices.first().title)
        assertTrue(form.accepts(objectOf("""{"q1":"1"}""")))
        assertTrue(form.accepts(objectOf("""{"q1_other":"Another option"}""")))
        assertFalse(form.accepts(objectOf("""{"q1":"Alpha"}""")))
        assertFalse(form.accepts(objectOf("""{"q1":1}""")))
        assertFalse(form.accepts(objectOf("""{"unknown":"1"}""")))
        assertEquals(objectOf("""{"action":"accept","content":{"q1":"1"}}"""),
            elicitationResult("accept", objectOf("""{"q1":"1"}""")))
        assertEquals(objectOf("""{"action":"cancel"}"""), elicitationResult("cancel"))
    }

    @Test
    fun typedValuesAndRequiredFieldsAreValidated() {
        val form = checkNotNull(AcpElicitationForm.parse(objectOf("""
            {"mode":"form","message":"Options","requestedSchema":{"type":"object","required":["port","enabled"],"properties":{
              "port":{"type":"integer","minimum":1,"maximum":65535},
              "enabled":{"type":"boolean","default":false},
              "features":{"type":"array","minItems":1,"maxItems":2,"items":{"anyOf":[{"const":"a","title":"A"},{"const":"b","title":"B"}]}}
            }}}
        """)))
        assertTrue(form.accepts(objectOf("""{"port":8080,"enabled":false,"features":["a"]}""")))
        assertFalse(form.accepts(objectOf("""{"port":"8080","enabled":false}""")))
        assertFalse(form.accepts(objectOf("""{"port":8080}""")))
        assertFalse(form.accepts(objectOf("""{"port":0,"enabled":true}""")))
        assertFalse(form.accepts(objectOf("""{"port":8080,"enabled":true,"features":["a","a"]}""")))
    }

    @Test
    fun preservesNativeFormMetadataAndRejectsUnknownItemTypes() {
        val form = checkNotNull(AcpElicitationForm.parse(objectOf("""
            {"mode":"form","message":"Choose settings","requestedSchema":{"type":"object",
              "title":"Build settings","description":"Configure this project","properties":{
                "features":{"type":"array","items":{"type":"string","enum":["a","b"]}}
              }}}
        """)))
        assertEquals("Build settings", form.title)
        assertEquals("Configure this project", form.description)
        assertEquals("Choose settings", form.message)
        assertEquals(listOf("a", "b"), form.fields.single().choices.map { it.value })
        assertNull(AcpElicitationForm.parse(objectOf("""
            {"mode":"form","message":"Choose settings","requestedSchema":{"type":"object","properties":{
              "features":{"type":"array","items":{"type":"_vendor","enum":["a"]}}
            }}}
        """)))
        assertNull(AcpElicitationForm.parse(objectOf("""
            {"mode":"form","message":"Continue","requestedSchema":{"type":"object","title":"Enter password","properties":{}}}
        """)))
    }

    @Test
    fun openCodeNativeFieldsRetainConditionsDefaultsCustomAndExternalAcknowledgement() {
        val fields = Json.parseToJsonElement("""[
          {"key":"enabled","type":"boolean","default":false},
          {"key":"port","type":"integer","required":true,"minimum":1,"maximum":10,"when":[{"key":"enabled","op":"eq","value":true}]},
          {"key":"tags","type":"multiselect","custom":true,"options":[{"value":"a","label":"Alpha"}],"maxItems":2},
          {"key":"link","type":"external","url":"https://example.com"}
        ]""").jsonArray.map { it.jsonObject }
        val form = checkNotNull(AcpElicitationForm.fromOpenCode("Native", fields))
        assertEquals(JsonPrimitive(false), form.fields[0].default)
        assertTrue(form.accepts(objectOf("""{"enabled":false,"link":true,"tags":["custom"]}""")))
        assertFalse(form.accepts(objectOf("""{"enabled":true,"link":true}""")))
        assertFalse(form.accepts(objectOf("""{"enabled":false,"port":2,"link":true}""")))
        assertFalse(form.accepts(objectOf("""{"enabled":true,"port":11,"link":true}""")))
        assertTrue(form.accepts(objectOf("""{"enabled":true,"port":5,"link":true}""")))
        assertFalse(form.accepts(objectOf("""{"enabled":false}""")))
        assertEquals(objectOf("""{"enabled":false,"link":true}"""),
            form.activeContent(objectOf("""{"enabled":false,"port":2,"link":true}""")))
    }

    @Test
    fun urlElicitationRetainsDestinationAndDoesNotReturnCredentials() {
        fun parse(url: String) = AcpUrlElicitation.parse(buildJsonObject {
            put("mode", "url")
            put("elicitationId", "auth")
            put("message", "Authorize")
            put("url", url)
        })
        val request = checkNotNull(parse("https://example.com/connect?request=1"))
        assertEquals("example.com", request.host)
        assertEquals("https://example.com/connect?request=1", request.url)
        assertFalse(request.warning)
        assertTrue(checkNotNull(parse("http://127.0.0.1:1455/connect")).warning)
        assertTrue(checkNotNull(parse("https://xn--bcher-kva.example/connect")).warning)
        assertNull(parse("javascript:alert(1)"))
        assertNull(parse("https://example.com@evil.example/connect"))
        assertNull(parse("file:///data/local/tmp/token"))
        assertNull(parse("https:///missing-host"))
        assertEquals(objectOf("""{"action":"accept"}"""), elicitationResult("accept"))
        assertEquals(objectOf("""{"action":"decline"}"""), elicitationResult("decline"))
        assertEquals(objectOf("""{"action":"cancel"}"""), elicitationResult("cancel"))
    }

    @Test
    fun unsupportedAndCredentialSchemasDoNotBecomeFormInputs() {
        assertNull(AcpElicitationForm.parse(objectOf("""{"mode":"url","message":"Open"}""")))
        assertNull(AcpElicitationForm.parse(objectOf("""{"mode":"form","message":"Enter password","requestedSchema":{"type":"object","properties":{}}}""")))
        assertNull(AcpElicitationForm.parse(objectOf("""{"mode":"form","message":"Name","requestedSchema":{"type":"object","properties":{"name":{"type":"string","pattern":"(a+)+"}}}}""")))
    }
}
