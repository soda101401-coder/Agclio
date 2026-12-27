package ai.antigem.data.session

import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class NativeVoiceConversationPreparationTest {
    @Test fun mutableProjectionDoesNotChangeNativeVoiceOwner() {
        val original = Conversation(id = "thread", agent = AgentKind.CODEX, workspaceUri = "/work")
        assertTrue(nativeVoiceConversationMatches(original,
            original.copy(title = "hydrated", updatedAt = 42, isRunning = true), false))
        assertFalse(nativeVoiceConversationMatches(original, original.copy(id = "other"), false))
        assertFalse(nativeVoiceConversationMatches(original, original.copy(agent = AgentKind.AGY), false))
        assertFalse(nativeVoiceConversationMatches(original, original.copy(readOnly = true), false))
        assertFalse(nativeVoiceConversationMatches(original, original.copy(acpProvider = "acp"), false))
        assertFalse(nativeVoiceConversationMatches(original, original.copy(workspaceUri = "/other"), true))
    }

    @Test fun blankCodexDraftPromotesOneRustCreateReceiptWithoutSendingText() = runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val count = AtomicInteger()
        val request = AtomicReference<String>()
        val moved = AtomicBoolean(false)
        val allow = AtomicBoolean(true)
        val runtime = "app:linux:ubuntu"
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v2/sessions/command") { exchange ->
            val n = count.incrementAndGet()
            request.set(exchange.requestBody.bufferedReader().use { it.readText() })
            val snapshot = SessionSnapshot(
                key = SessionKey("default", ProviderId.CODEX, "thread-$n"),
                canonicalMeta = SessionCanonicalMeta(runtimeId = runtime),
            )
            if (moved.get()) allow.set(false)
            val body = ("{\"success\":true,\"snapshot\":" + SessionRuntimeJson.encodeToString(snapshot) + "}")
                .toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val backend = RustAgentChatBackend(
                provider = ProviderId.CODEX,
                client = AgclioSessionClient(baseUrlProvider = { "http://127.0.0.1:${server.address.port}" }),
                parentScope = scope,
                connectionIdentity = { "shared:default" to "gen-1" },
                selectedRuntimeIntent = { runtime },
            )
            backend.startNewDraft(workspace = "/work")
            val draft = backend.currentConversation.value!!.id
            var callback: String? = null
            val native = backend.prepareCodexVoiceConversation(draft, runtime, { true }) {
                callback = it
                assertEquals(it, backend.currentConversation.value?.id)
            }
            assertEquals("thread-1", native)
            assertEquals(native, callback)
            assertEquals(native, backend.currentConversation.value?.id)
            assertTrue(backend.ownsKnownSession(native))
            assertEquals(runtime, backend.sessionRuntimeId(native))
            assertFalse(backend.isDraft(native))
            assertTrue(backend.messages.value.isEmpty())
            val body = SessionRuntimeJson.parseToJsonElement(request.get()).jsonObject
            assertEquals("create", body["command"]?.jsonPrimitive?.content)
            assertFalse(body.containsKey("input"))
            assertEquals(native, backend.prepareCodexVoiceConversation(native, runtime, { true }) { error("already native") })
            assertEquals(1, count.get())

            backend.startNewDraft(workspace = "/work")
            val second = backend.currentConversation.value!!.id
            moved.set(true)
            assertTrue(runCatching {
                backend.prepareCodexVoiceConversation(second, runtime, { allow.get() }) { error("left owner") }
            }.isFailure)
            assertEquals(second, backend.currentConversation.value?.id)
            assertTrue(backend.ownsKnownSession("thread-2")) // genuine receipt, not a new focus
            assertEquals(2, count.get())
        } finally {
            scope.cancel()
            server.stop(0)
            Dispatchers.resetMain()
        }
    }
}
