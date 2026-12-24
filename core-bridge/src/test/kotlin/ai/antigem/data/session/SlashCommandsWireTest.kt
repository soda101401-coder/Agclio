package ai.antigem.data.session
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.Protocol
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Test

class SlashCommandsWireTest {
    @Test fun nativeDtoKeepsPluginSkillAndScopeInSaveAndAcknowledgement() = runBlocking {
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            assertEquals("/api/v2/prompts/slash", req.url.encodedPath)
            assertEquals("work", req.header(AgclioV2ServicesClient.PROFILE_HEADER))
            if (req.method == "POST") {
                val bytes = Buffer().also { req.body!!.writeTo(it) }.readUtf8()
                val body = SessionRuntimeJson.parseToJsonElement(bytes).jsonObject
                assertEquals("old", body["previous_name"]!!.jsonPrimitive.contentOrNull)
                val encoded = body["save_command"]!!.jsonObject
                assertEquals("plugins/tool", encoded["plugin_id"]!!.jsonPrimitive.contentOrNull)
                assertEquals("deploy", encoded["skill"]!!.jsonPrimitive.contentOrNull)
            }
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"success":true,"profile":"work","commands":[{"name":"go","template":"","plugin_id":"plugins/tool","skill":"deploy","provider_scope":"agy"}]}""".toResponseBody()).build()
        }.build()
        val req = SlashCommandEntryDto("go", template = "", pluginId = "plugins/tool", skill = "deploy", providerScope = "agy")
        val client = AgclioV2ServicesClient({ "http://localhost" }, httpClient = http)
        val result = client.postSlashMutation(buildJsonObject {
            put("save_command", SessionRuntimeJson.encodeToJsonElement(req))
            put("previous_name", "old")
        }, "work").getOrThrow()
        assertEquals("work", result.profile)
        assertEquals(req, result.commands.single())
        assertEquals(req, client.getSlashCommands("work").getOrThrow().commands.single())
    }
}
