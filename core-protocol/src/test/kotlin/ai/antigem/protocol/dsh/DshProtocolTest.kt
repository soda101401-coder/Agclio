package ai.antigem.protocol.dsh

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DshProtocolTest {
    @Test
    fun mcpProbeReadsNativeToolNamesAndKeepsLegacyFallback() {
        fun decode(json: String) =
            DshExtensionsProtocol.decodeMcpProbeResult(DshProtocol.json.parseToJsonElement(json))

        val native = decode(
            """{"ok":true,"serverInfo":{"name":"test","version":"1"},"toolNames":["lookup","ping"],"closeConfirmed":true}"""
        )
        assertEquals(listOf("lookup", "ping"), native.toolNames)
        assertEquals("test", native.serverName)
        assertTrue(native.ok)
        assertEquals(emptyList<String>(), decode("""{"ok":true,"toolNames":[],"tools":["old"]}""").toolNames)
        assertEquals(listOf("old", "legacy"), decode(
            """{"status":"ok","tools":["old",{"name":"legacy"}]}"""
        ).toolNames)
    }

    @Test
    fun providerSettingsMutationReceiptUsesItsOwnRevision() {
        val direct = DshProtocol.json.parseToJsonElement(
            """{"ns":"llm-pi-ai","revision":8,"value":{"providers":{"test":{"baseURL":"https://example.test"}}}}"""
        )
        val accepted = DshExtensionsProtocol.decodeSettingsNamespace(direct)
        assertEquals("llm-pi-ai", accepted?.ns)
        assertEquals(8, accepted?.revision)
        assertEquals(accepted, DshExtensionsProtocol.decodeSettingsNamespaces(
            DshProtocol.json.parseToJsonElement("""{"namespaces":[$direct]}""")
        ).single())
        assertNull(DshExtensionsProtocol.decodeSettingsNamespace(buildJsonObject {}))
    }

    @Test
    fun settingsDescribePreservesHostAndNamespaceWritability() {
        val entries = """
            {"ns":"agent-loop","value":{"maxParallelToolCalls":10}},
            {"ns":"web","value":{},"writable":true},
            {"ns":"subagent","value":{},"writable":false}
        """.trimIndent()
        fun flags(payload: String) = DshExtensionsProtocol.decodeSettingsNamespaces(
            DshProtocol.json.parseToJsonElement(payload)
        ).map { it.writable }

        assertEquals(listOf(false, false, false), flags("""{"writable":false,"namespaces":[$entries]}"""))
        assertEquals(listOf(true, true, false), flags("""{"writable":true,"namespaces":[$entries]}"""))
        assertEquals(listOf(true, true, false), flags("""{"namespaces":[$entries]}"""))
        assertEquals(listOf(false, false, false), flags("""{"writable":false,"items":[$entries]}"""))
        assertEquals(listOf(true, true, false), flags("[$entries]"))
    }

    @Test
    fun decodeConnectorAccountsAcceptsWrappedAndBareLists() {
        val wrapped = DshProtocol.json.parseToJsonElement("""{"accounts":[{"key":"demo"}]}""")
        val bare = DshProtocol.json.parseToJsonElement("""[{"key":"demo"}]""")
        val accounts = DshExtensionsProtocol.decodeConnectorAccounts(wrapped)
        assertEquals(listOf("demo"), accounts.map { it.key })
        assertEquals(accounts, DshExtensionsProtocol.decodeConnectorAccounts(bare))
    }

    @Test
    fun scheduleCleanupCountUsesNativeReceiptAndKeepsOlderFields() {
        fun receipt(field: String, count: Int) = buildJsonObject { put(field, JsonPrimitive(count)) }
        assertEquals(3, DshExtensionsProtocol.decodeScheduleCleanupCount(receipt("deleted", 3)))
        assertEquals(2, DshExtensionsProtocol.decodeScheduleCleanupCount(receipt("deletedCount", 2)))
        assertEquals(0, DshExtensionsProtocol.decodeScheduleCleanupCount(receipt("count", 0)))
        assertNull(DshExtensionsProtocol.decodeScheduleCleanupCount(receipt("deleted", -1)))
        assertNull(DshExtensionsProtocol.decodeScheduleCleanupCount(buildJsonObject {}))
    }

    @Test
    fun parseLaunchUrlExtractsBaseAuthorityAndToken() {
        val parsed = DshProtocol.parseLaunchUrl("dsh web: http://127.0.0.1:3080/?token=abc123_XYZ")
        assertNotNull(parsed)
        assertEquals("http://127.0.0.1:3080", parsed!!.baseUrl)
        assertEquals("127.0.0.1:3080", parsed.authority)
        assertEquals("abc123_XYZ", parsed.token)
    }

    @Test
    fun loopbackCallbackOriginAcceptsLoopbackWithPortOnly() {
        assertEquals("http://127.0.0.1:3080", DshProtocol.loopbackCallbackOrigin("http://127.0.0.1:3080/foo"))
        assertEquals("http://localhost:4123", DshProtocol.loopbackCallbackOrigin("http://localhost:4123"))
        assertNull(DshProtocol.loopbackCallbackOrigin("https://127.0.0.1:3080"))
        assertNull(DshProtocol.loopbackCallbackOrigin("http://192.168.1.10:3080"))
        assertNull(DshProtocol.loopbackCallbackOrigin("http://127.0.0.1"))
    }

    @Test
    fun encodeAndDecodeRpcEnvelope() {
        val req = DshProtocol.encodeRpcRequest(
            endpoint = "account/startSignIn",
            args = buildJsonObject {
                put("callbackOrigin", JsonPrimitive("http://127.0.0.1:3080"))
                put("loginSource", JsonPrimitive("web"))
            },
            rpcId = "rpc-1"
        )
        assertTrue(req.contains("\"type\":\"client-request\""))
        assertTrue(req.contains("\"method\":\"account/startSignIn\""))

        val ok = DshProtocol.decodeRpcResponse(
            """{"type":"server-response","rpcId":"rpc-1","result":{"ok":true,"value":{"status":"signed-out"}}}"""
        )
        assertTrue(ok is DshRpcOutcome.Ok)
        val view = DshProtocol.decodeAccountView((ok as DshRpcOutcome.Ok).value)
        assertEquals(DshAccountStatus.SIGNED_OUT, view.status)

        val err = DshProtocol.decodeRpcResponse(
            """{"type":"server-response","rpcId":"rpc-1","result":{"ok":false,"error":{"code":"gateway/bad-request","message":"bad"}}}"""
        )
        assertTrue(err is DshRpcOutcome.Error)
        assertEquals("gateway/bad-request", (err as DshRpcOutcome.Error).error.code)
    }

    @Test
    fun decodeAccountViewWithActiveBrowserAttempt() {
        val raw = DshProtocol.json.parseToJsonElement(
            """{
              "status": "signed-out",
              "links": {"usageUrl": "https://platform.deepseek.com/usage", "topUpUrl": "https://platform.deepseek.com/top_up"},
              "attempt": {
                "id": "att-1",
                "phase": "waiting-browser",
                "authorizeUrl": "https://platform.deepseek.com/oauth/authorize?code_challenge=xyz",
                "expiresAt": 1765300000000
              }
            }"""
        )
        val view = DshProtocol.decodeAccountView(raw)
        assertEquals(DshAccountStatus.SIGNED_OUT, view.status)
        assertEquals("att-1", view.attempt?.id)
        assertEquals(DshSignInPhase.WAITING_BROWSER, view.attempt?.phase)
        assertTrue(view.attempt?.phase?.isActive == true)
        assertEquals("https://platform.deepseek.com/oauth/authorize?code_challenge=xyz", view.attempt?.authorizeUrl)
    }

    @Test
    fun decodeMuxReadyAndWaterfallHostEvents() {
        val readyFrame = DshProtocol.decodeMuxFrame(
            """{"type":"item","streamId":"s-1","value":{"type":"ready","clientId":"c-42","host":{"home":"/root"}}}"""
        ) as DshMuxFrame.Item
        val ready = DshProtocol.decodeHostEvent(readyFrame.value) as DshHostEvent.Ready
        assertEquals("c-42", ready.clientId)
        assertEquals("/root", ready.hostHome)
    }

    @Test
    fun decodeModelCatalogHandlesOfficialGroupsAndNestedReasoning() {
        val raw = DshProtocol.json.parseToJsonElement(
            """{
              "default": {"provider": "deepseek-account", "model": "deepseek-flash", "reasoningEffort": "medium"},
              "groups": [
                {
                  "id": "deepseek-account",
                  "name": "DeepSeek 账号",
                  "models": [
                    {
                      "id": "deepseek-flash",
                      "name": "DeepSeek-V4.1-Flash",
                      "contextWindow": 1048576,
                      "maxOutputTokens": 393216,
                      "inputModalities": ["text", "image"],
                      "reasoning": {"efforts": ["off", "low", "medium", "high"], "defaultEffort": "medium"}
                    },
                    {
                      "id": "deepseek-v4-pro",
                      "name": "DeepSeek-V4-Pro",
                      "reasoning": {"efforts": ["off", "low", "medium", "high"]}
                    },
                    {
                      "id": "deepseek-text-only",
                      "name": "DeepSeek-Text-Only",
                      "inputModalities": ["text"]
                    }
                  ]
                }
              ]
            }"""
        )
        val catalog = DshProtocol.decodeModelCatalog(raw)
        assertEquals(1, catalog.providers.size)
        val models = catalog.providers.first().models
        assertEquals(3, models.size)
        assertEquals("deepseek-account:deepseek-flash", models[0].compositeId)
        assertEquals("DeepSeek-V4.1-Flash", models[0].displayName)
        assertEquals(listOf("off", "low", "medium", "high"), models[0].reasoningEfforts)
        assertEquals("medium", models[0].defaultReasoningEffort)
        assertEquals(true, models[0].supportsImages)
        assertEquals("DeepSeek-V4-Pro", models[1].displayName)
        assertNull(models[1].supportsImages)
        assertEquals(false, models[2].supportsImages)
    }

    @Test
    fun decodePermissionPresetsHandlesOfficialCatalogOptions() {
        val raw = DshProtocol.json.parseToJsonElement(
            """{
              "options": [
                {"value": "workspace-write", "name": "workspace-write", "description": "Write inside workspace"},
                {"value": "danger-full-access", "name": "danger-full-access", "description": "Full access"}
              ],
              "defaultPreset": "workspace-write"
            }"""
        )
        val presets = DshExtensionsProtocol.decodePermissionPresets(raw)
        assertEquals(2, presets.size)
        assertEquals("workspace-write", presets[0].id)
        assertEquals("danger-full-access", presets[1].id)
    }
}
