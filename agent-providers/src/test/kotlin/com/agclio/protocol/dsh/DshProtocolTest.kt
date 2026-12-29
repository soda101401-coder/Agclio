package com.agclio.protocol.dsh

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DshProtocolTest {
    @Test
    fun mcpProbeConsumesRustProjection() {
        fun decode(json: String) =
            DshExtensionsProtocol.decodeMcpProbeResult(DshProtocol.json.parseToJsonElement(json))
        val native = decode("""{"ok":true,"serverName":"test","serverVersion":"1","toolNames":["lookup","ping"]}""")
        assertEquals(listOf("lookup", "ping"), native.toolNames)
        assertEquals("test", native.serverName)
        assertTrue(native.ok)
        assertEquals(emptyList<String>(), decode("""{"ok":true,"toolNames":[]}""").toolNames)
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
            DshProtocol.json.parseToJsonElement("[$direct]")
        ).single())
        assertNull(DshExtensionsProtocol.decodeSettingsNamespace(buildJsonObject {}))
    }

    @Test
    fun settingsDescribeConsumesRustWritability() {
        val entries = """
            [{"ns":"agent-loop","value":{"maxParallelToolCalls":10},"writable":false},
             {"ns":"web","value":{},"writable":true},
             {"ns":"subagent","value":{},"writable":false}]
        """.trimIndent()
        assertEquals(listOf(false, true, false), DshExtensionsProtocol.decodeSettingsNamespaces(
            DshProtocol.json.parseToJsonElement(entries)
        ).map { it.writable })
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
    fun accountWalletAndProfileConsumeCanonicalRustValues() {
        val balance = DshProtocol.decodeAccountBalance(DshProtocol.json.parseToJsonElement(
            """{"recharge":[{"currency":"CNY","balance":"12.34"}],"bonus":[{"currency":"CNY","balance":"1.50"}]}"""
        ))
        assertEquals("12.34", balance?.recharge?.single()?.balance)
        assertEquals("1.50", balance?.bonus?.single()?.balance)
        val profile = DshProtocol.decodeAccountProfile(DshProtocol.json.parseToJsonElement(
            """{"id":"user","name":"Demo","contact":null,"avatarUrl":null}"""
        ))
        assertEquals("Demo", profile?.name)
        assertNull(DshProtocol.decodeAccountBalance(buildJsonObject {}))
    }

    @Test
    fun decodeModelCatalogConsumesCanonicalRustProjection() {
        val raw = DshProtocol.json.parseToJsonElement(
            """{
              "providers": [
                {"id":"deepseek-account","name":"DeepSeek 账号","available":true,"models":[
                  {"providerId":"deepseek-account","providerName":"DeepSeek 账号","modelId":"deepseek-flash","displayName":"DeepSeek-V4.1-Flash","contextWindow":1048576,"maxOutputTokens":393216,"reasoningEfforts":["off","low","medium","high"],"defaultReasoningEffort":"medium","supportsImages":true},
                  {"providerId":"deepseek-account","providerName":"DeepSeek 账号","modelId":"deepseek-v4-pro","displayName":"DeepSeek-V4-Pro","reasoningEfforts":["off","low","medium","high"],"supportsImages":null},
                  {"providerId":"deepseek-account","providerName":"DeepSeek 账号","modelId":"deepseek-text-only","displayName":"DeepSeek-Text-Only","supportsImages":false}
                ]},
                {"id":"offline","name":"Unavailable","available":false,"models":[]}
              ],
              "defaultSelection":{"provider":"deepseek-account","model":"deepseek-flash","reasoningEffort":"medium"},
              "failedModelProviders":["offline"]
            }"""
        )
        val catalog = DshProtocol.decodeModelCatalog(raw)
        assertEquals(2, catalog.providers.size)
        assertEquals(false, catalog.providers.last().available)
        assertEquals("deepseek-account:deepseek-flash", catalog.defaultSelection?.compositeId)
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
}
