package ai.antigem.ui.chat

import ai.antigem.data.remote.dto.AskQuestionResponseItemDto
import ai.antigem.data.session.ApprovalItem
import ai.antigem.data.session.ApprovalOption
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UnifiedChatRequestsTest {

    @Test
    fun classify_standardApprovalMapsChoicesAndDenyId() {
        val raw = ApprovalItem(
            requestId = "req-1",
            kind = "command",
            title = "Run shell command",
            preview = "git status",
            options = listOf(
                ApprovalOption(id = "allow_once", label = "Allow once", kind = "allow_once"),
                ApprovalOption(id = "deny", label = "Deny", kind = "reject_once"),
            ),
        )

        val classified = UnifiedChatRequestMapper.classify(raw)
        assertTrue(classified is UnifiedChatRequest.Approval)
        val approval = (classified as UnifiedChatRequest.Approval).approval
        assertEquals("req-1", approval.id)
        assertEquals("Run shell command", approval.title)
        assertEquals("git status", approval.preview)
        assertEquals("deny", approval.denyId)
        assertEquals(2, approval.choices.size)
    }

    @Test
    fun classify_t3StyleUserInputQuestionMapsToChoiceQuestionnaire() {
        val payload = buildJsonObject {
            put("title", "Deployment Target")
            put("questions", buildJsonArray {
                add(buildJsonObject {
                    put("id", "env")
                    put("header", "Environment")
                    put("question", "Which environment should I deploy to?")
                    put("multiSelect", false)
                    put("allowCustomAnswer", true)
                    put("options", buildJsonArray {
                        add(buildJsonObject {
                            put("id", "staging")
                            put("label", "Staging")
                            put("description", "Safe pre-production cluster")
                        })
                        add(buildJsonObject {
                            put("id", "prod")
                            put("label", "Production")
                        })
                    })
                })
            })
        }
        val raw = ApprovalItem(
            requestId = "q-1",
            kind = "user_input",
            title = "Agent Question",
            payload = payload,
        )

        val classified = UnifiedChatRequestMapper.classify(raw)
        assertTrue(classified is UnifiedChatRequest.Question)
        val questionReq = classified as UnifiedChatRequest.Question
        assertEquals("Deployment Target", questionReq.questionnaire.title)
        assertEquals(1, questionReq.questionnaire.questions.size)
        val q = questionReq.questionnaire.questions.first()
        assertEquals("env", q.id)
        assertEquals("Which environment should I deploy to?", q.prompt)
        assertFalse(q.isMultiSelect)
        assertTrue(q.allowCustomAnswer)
        assertEquals(listOf("staging", "prod"), q.options.map { it.id })
    }

    @Test
    fun classify_zedStyleElicitationFormParsesSchema() {
        val payload = buildJsonObject {
            put("serverName", "github-mcp")
            put("message", "Configure repository settings")
            put("requestedSchema", buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject {
                    put("branch", buildJsonObject {
                        put("type", "string")
                        put("title", "Target Branch")
                    })
                    put("draft", buildJsonObject {
                        put("type", "boolean")
                        put("title", "Open as draft")
                    })
                })
                put("required", buildJsonArray { add(JsonPrimitive("branch")) })
            })
        }
        val raw = ApprovalItem(
            requestId = "elic-1",
            kind = "elicitation",
            title = "Repository Config",
            payload = payload,
        )

        val classified = UnifiedChatRequestMapper.classify(raw)
        assertTrue(classified is UnifiedChatRequest.ElicitationForm)
        val formReq = classified as UnifiedChatRequest.ElicitationForm
        assertEquals("github-mcp", formReq.attribution)
        assertEquals(2, formReq.form.fields.size)
        assertEquals(listOf("branch", "draft"), formReq.form.fields.map { it.id })
    }

    @Test
    fun classify_zedStyleUrlElicitationExtractsHostAndRejectsUnsafeSchemes() {
        val safeRaw = ApprovalItem(
            requestId = "url-1",
            kind = "elicitation",
            title = "Sign in to GitHub",
            payload = buildJsonObject {
                put("mode", "url")
                put("elicitationId", "url-1")
                put("url", "https://github.com/login/device")
                put("message", "Authorize the MCP server in your browser.")
            },
        )
        val safe = UnifiedChatRequestMapper.classify(safeRaw)
        assertTrue(safe is UnifiedChatRequest.ElicitationUrl)
        val urlReq = safe as UnifiedChatRequest.ElicitationUrl
        assertEquals("github.com", urlReq.host)
        assertFalse(urlReq.warning)

        val unsafeRaw = ApprovalItem(
            requestId = "url-2",
            kind = "elicitation",
            title = "Bad link",
            payload = buildJsonObject {
                put("mode", "url")
                put("elicitationId", "url-2")
                put("url", "javascript:alert(1)")
                put("message", "Should not be treated as URL elicitation")
            },
        )
        val unsafe = UnifiedChatRequestMapper.classify(unsafeRaw)
        assertTrue(unsafe is UnifiedChatRequest.Unsupported)
    }

    @Test
    fun classify_urlAndFormToolApprovalsStayStandardApprovals() {
        val fetchUrl = ApprovalItem(
            requestId = "tool-url-1",
            kind = "fetch_url",
            title = "Fetch remote URL",
            payload = buildJsonObject {
                put("url", "https://example.com/api")
            },
            options = listOf(
                ApprovalOption(id = "accept", label = "Accept", kind = "allow_once"),
                ApprovalOption(id = "deny", label = "Deny", kind = "reject_once"),
            ),
        )
        val submitForm = ApprovalItem(
            requestId = "tool-form-1",
            kind = "submit_form",
            title = "Submit form payload",
            payload = buildJsonObject {
                put("target", "https://example.com/form")
            },
            options = listOf(
                ApprovalOption(id = "allow", label = "Allow", kind = "allow_once"),
                ApprovalOption(id = "deny", label = "Deny", kind = "reject_once"),
            ),
        )

        assertTrue(UnifiedChatRequestMapper.classify(fetchUrl) is UnifiedChatRequest.Approval)
        assertTrue(UnifiedChatRequestMapper.classify(submitForm) is UnifiedChatRequest.Approval)
    }

    @Test
    fun payloads_questionAndElicitationBuildExpectedShapes() {
        val qReq = UnifiedChatRequestMapper.classify(
            ApprovalItem(
                requestId = "q-2",
                kind = "question",
                title = "Pick",
                payload = buildJsonObject {
                    put("questions", buildJsonArray {
                        add(buildJsonObject {
                            put("id", "q1")
                            put("question", "Choose tools")
                            put("multiSelect", true)
                            put("options", buildJsonArray {
                                add(JsonPrimitive("lint"))
                                add(JsonPrimitive("test"))
                            })
                        })
                    })
                },
            ),
        ) as UnifiedChatRequest.Question

        val result = UnifiedChatRequestPayloads.questionResult(
            qReq.questionnaire,
            listOf(
                AskQuestionResponseItemDto(
                    question = "Choose tools",
                    selectedOptionIds = listOf("lint"),
                    writeInResponse = "format",
                ),
            ),
        )
        val answers = result["answers"] as JsonObject
        val q1Answers = answers["q1"] as JsonArray
        assertEquals(listOf("lint", "format"), q1Answers.map { (it as JsonPrimitive).content })

        val accepted = UnifiedChatRequestPayloads.elicitationResult("accept", buildJsonObject { put("branch", "main") })
        assertEquals("accept", (accepted["action"] as JsonPrimitive).content)
        assertTrue(accepted["content"] is JsonObject)

        val declined = UnifiedChatRequestPayloads.elicitationResult("decline", buildJsonObject { put("branch", "main") })
        assertEquals("decline", (declined["action"] as JsonPrimitive).content)
        assertNull(declined["content"])
    }
}
