package com.agclio.data.session

import com.agclio.data.preferences.ChatDisplayPrefs
import com.agclio.data.preferences.QuickControlPersistenceMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class DraftProviderDefaultsReceiptTest {
    @Test fun coldCatalogRestoresSavedChoiceAndDirectPickerUsesExistingDefaultReceipt() = runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val original = ChatDisplayPrefs.quickControlPersistence.value
        ChatDisplayPrefs.setQuickControlPersistence(QuickControlPersistenceMode.PERSIST_DEFAULTS)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val writes = LinkedBlockingQueue<String>()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val body = if (request.method == "POST") {
                val buffer = Buffer()
                request.body!!.writeTo(buffer)
                writes.add(buffer.readUtf8())
                """{"success":true}"""
            } else """{"success":true,"profile":"work","catalog":{"provider":"codex","configOptions":[
                {"id":"model","category":"model","label":"Model","value":"saved",
                 "choices":[{"id":"other","label":"Other"},{"id":"saved","label":"Saved"}]}
                ]},"source":"atRestCached"}"""
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()
        try {
            val backend = RustAgentChatBackend(
                provider = ProviderId.CODEX, client = AgclioSessionClient({"http://localhost"}, httpClient = http),
                parentScope = scope, profileProvider = {"work"}, connectionIdentity = {"shared:work" to "gen"},
                selectedRuntimeIntent = {"rt1"},
            )
            backend.startNewDraft("/work")
            val draft = backend.currentConversation.value!!.id
            backend.readProviderControls(draft, "rt1", allowWake = false, cacheOnly = true).getOrThrow()
            assertEquals("saved", backend.selectedModelId.value)
            assertEquals("saved", backend.currentConversation.value!!.modelId)
            assertEquals(listOf("other","saved"), backend.availableModels.value.map { it.id })
            assertTrue(writes.isEmpty()) // cold read is not an explicit write
            backend.selectModel(draft, "other")
            assertEquals("other", backend.selectedModelId.value)
            val write = withTimeout(5000) {
                while (writes.isEmpty()) kotlinx.coroutines.delay(10)
                SessionRuntimeJson.parseToJsonElement(writes.remove()).jsonObject
            }
            assertEquals("work", write["profile"]?.jsonPrimitive?.content)
            assertEquals("rt1", write["runtimeId"]?.jsonPrimitive?.content)
            assertEquals("model", write["configId"]?.jsonPrimitive?.content)
            assertEquals(JsonPrimitive("other"), write["value"])
            // A cached, earlier selection may return while the explicit new choice is pending.
            backend.readProviderControls(draft, "rt1", allowWake = false, cacheOnly = true).getOrThrow()
            assertEquals("other", backend.selectedModelId.value)
            assertEquals("other", backend.currentConversation.value!!.modelId)
        } finally {
            scope.cancel()
            ChatDisplayPrefs.setQuickControlPersistence(original)
            Dispatchers.resetMain()
        }
    }
}
