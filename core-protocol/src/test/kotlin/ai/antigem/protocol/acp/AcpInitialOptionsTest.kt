package ai.antigem.protocol.acp

import java.io.IOException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AcpInitialOptionsTest {
    @Test fun advertisedQueryIsReadOnlyAndUsesExactWorkspace() = runBlocking {
        Fixture(options = true, load = true).use { fixture ->
            val client = AcpClient.initialize(fixture.connection)
            assertTrue(client.canGetSessionOptions)
            assertEquals(JsonArray(emptyList()), client.sessionOptions("/guest/project")["configOptions"])
            assertEquals(JsonArray(emptyList()), client.sessionOptions("/guest/project", "session-7")["configOptions"])
            assertEquals(listOf("initialize", "session/options", "session/options"), fixture.methods)
            assertEquals(Json.parseToJsonElement("""{"cwd":"/guest/project"}"""), fixture.requests[1]["params"])
            assertEquals(Json.parseToJsonElement("""{"cwd":"/guest/project","sessionId":"session-7"}"""),
                fixture.requests[2]["params"])
        }
    }

    @Test fun unadvertisedAndIneligibleQueriesDoNotReachAgent() = runBlocking {
        Fixture().use { fixture ->
            val client = AcpClient.initialize(fixture.connection)
            assertFalse(client.canGetSessionOptions)
            assertTrue(runCatching { client.sessionOptions("/work") }.exceptionOrNull() is IllegalArgumentException)
            assertTrue(runCatching {
                client.newSession("/work", initialConfig = listOf(AcpInitialConfigValue("model", JsonPrimitive("other"))))
            }.exceptionOrNull() is IllegalArgumentException)
            client.newSession("/work")
            assertEquals(listOf("initialize", "session/new"), fixture.methods)
            assertFalse(fixture.requests.last().getValue("params").jsonObject.containsKey("configOptions"))
        }
        Fixture(options = true).use { fixture ->
            val client = AcpClient.initialize(fixture.connection)
            assertTrue(runCatching { client.sessionOptions("/work", "existing") }.exceptionOrNull() is IllegalArgumentException)
            assertTrue(runCatching { client.sessionOptions("relative") }.exceptionOrNull() is IllegalArgumentException)
            assertEquals(listOf("initialize"), fixture.methods)
        }
    }

    @Test fun malformedReadResponseIsNotAnEmptyCatalog() = runBlocking {
        val malformed = Json.parseToJsonElement("""{"configOptions":[null]}""").jsonObject
        Fixture(options = true, catalogue = malformed).use { fixture ->
            val client = AcpClient.initialize(fixture.connection)
            assertTrue(runCatching { client.sessionOptions("/work") }.exceptionOrNull() is IOException)
        }
    }

    @Test fun supportedSetupMethodsSerializeOnlyExplicitConfigInOrder() = runBlocking {
        val values = listOf(AcpInitialConfigValue("model", JsonPrimitive("user-model")),
            AcpInitialConfigValue("fast", JsonPrimitive(false)))
        val expected = Json.parseToJsonElement(
            """[{"configId":"model","value":"user-model"},{"configId":"fast","type":"boolean","value":false}]""")
        for (load in listOf(true, false)) {
            Fixture(options = true, load = load, resume = !load).use { fixture ->
                val client = AcpClient.initialize(fixture.connection)
                client.newSession("/work", initialConfig = values)
                client.restoreSession("original", "/work", initialConfig = values)
                assertEquals(listOf("initialize", "session/new", if (load) "session/load" else "session/resume"),
                    fixture.methods)
                assertEquals(expected, fixture.requests[1].getValue("params").jsonObject["configOptions"])
                val restore = fixture.requests[2].getValue("params").jsonObject
                assertEquals(expected, restore["configOptions"])
                assertEquals(JsonPrimitive("original"), restore["sessionId"])
            }
        }
    }

    @Test fun invalidOrDuplicateEntriesNeverReachSetup() = runBlocking {
        Fixture(options = true).use { fixture ->
            val client = AcpClient.initialize(fixture.connection)
            val choice = AcpInitialConfigValue("model", JsonPrimitive("user-model"))
            assertTrue(runCatching { client.newSession("/work", initialConfig = listOf(choice, choice)) }
                .exceptionOrNull() is IllegalArgumentException)
            assertTrue(runCatching { AcpInitialConfigValue("model", JsonPrimitive(17)) }
                .exceptionOrNull() is IllegalArgumentException)
            assertEquals(listOf("initialize"), fixture.methods)
        }
    }

    private class Fixture(
        options: Boolean = false,
        load: Boolean = false,
        resume: Boolean = false,
        catalogue: JsonObject = buildJsonObject { put("configOptions", JsonArray(emptyList())) },
    ) : AutoCloseable {
        val requests = mutableListOf<JsonObject>()
        val methods get() = requests.map { (it["method"] as JsonPrimitive).content }
        private val replies = Channel<String>(Channel.UNLIMITED)
        val connection = AcpConnection(object : AcpConnection.Transport {
            override val isOpen: Boolean get() = !closed
            private var closed = false

            override fun send(message: String) {
                val request = Json.parseToJsonElement(message).jsonObject
                requests += request
                val result = when (methods.last()) {
                    "initialize" -> buildJsonObject {
                        put("protocolVersion", 1)
                        put("agentCapabilities", buildJsonObject {
                            put("loadSession", load)
                            put("sessionCapabilities", buildJsonObject {
                                if (options) put("options", buildJsonObject {})
                                if (resume) put("resume", buildJsonObject {})
                            })
                        })
                    }
                    "session/options" -> catalogue
                    else -> buildJsonObject { put("sessionId", "original") }
                }
                replies.trySend(buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", request.getValue("id"))
                    put("result", result)
                }.toString()).getOrThrow()
            }

            override suspend fun receive(onMessage: suspend (String) -> Unit, onDiagnostic: (String) -> Unit): String? {
                for (reply in replies) onMessage(reply)
                return null
            }

            override fun close(force: Boolean) {
                closed = true
                replies.close()
            }
        }, onNotification = {}, onPermission = { error("unexpected permission") }, onDiagnostic = {})

        override fun close() = connection.close()
    }
}
