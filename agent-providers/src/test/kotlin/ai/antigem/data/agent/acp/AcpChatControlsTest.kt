package ai.antigem.data.agent.acp

import ai.antigem.data.agent.AgentConnection
import ai.antigem.data.agent.AgentControlCategory
import ai.antigem.data.agent.AgentControlPlacement
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.TokenUsage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AcpChatControlsTest {
    @Test
    fun agyQuotaUsesStandaloneCommandOnCurrentStableReleases() {
        assertEquals(listOf("usage", "--output-format", "json"), agyUsageArguments("1.5.24", JsonPrimitive(true)))
        assertEquals(listOf("usage", "--output-format", "json"), agyUsageArguments("1.5.22", null))
        assertEquals(listOf("-p", "/usage", "--output-format", "json"), agyUsageArguments("1.5.14", null))
        assertNull(agyUsageArguments("1.5.14", JsonPrimitive(true)))
        assertNull(agyUsageArguments("1.5.21", null))
        assertNull(agyUsageArguments("1.5.24-dev", null))
    }

    @Test
    fun agyUnusedQuotaWindowDoesNotAppearExpired() {
        val quota = AcpChatBackend.QuotaState(data = objectOf("""
            {"groups":[{"name":"Gemini","buckets":[
              {"id":"gemini-5h","name":"Five Hour Limit Remaining","window":"5h","remaining_fraction":1,"reset_time":"1970-01-01T00:00:00Z","reset_in_seconds":0},
              {"id":"gemini-weekly","name":"Weekly Limit Remaining","window":"weekly","remaining_fraction":0.9,"reset_time":"2026-12-13T18:24:53Z"}
            ]}]}
        """), observedAtMs = 1796000000000L).toChatQuota()
        assertEquals(1f, quota.nativeBuckets.first().remainingFraction)
        assertNull(quota.nativeBuckets.first().resetIso)
        assertEquals("Five Hour Limit Remaining", quota.nativeBuckets[0].label)
        assertEquals("Weekly Limit Remaining", quota.nativeBuckets[1].label)
        assertEquals(2, quota.groups.single().windows.size)
    }

    @Test
    fun agyAcpModelsClassifyGeminiAndClaudeFamilies() {
        val mapped = state("""
            {"configOptions":[
              {"id":"model","category":"model","currentValue":"gemini-4-neon","options":[
                {"value":"gemini-4-neon","name":"Gemini 4 Neon"},
                {"value":"gemini-pro-orchestrator-neon","name":"Orchestrator (Neon)"},
                {"value":"claude-opus-5-5","name":"Claude Opus 5.5"},
                {"value":"custom-model","name":"Custom"}
              ]}
            ]}
        """).mapControls(true).controls
        assertEquals(
            listOf(
                ai.antigem.domain.model.ModelFamily.GEMINI,
                ai.antigem.domain.model.ModelFamily.GEMINI,
                ai.antigem.domain.model.ModelFamily.CLAUDE,
                ai.antigem.domain.model.ModelFamily.OTHER,
            ),
            mapped.models.map { it.family }
        )
    }

    @Test
    fun mapsNegotiatedModelsThinkingModeAndBooleanOptions() {
        val state = state("""
            {"configOptions":[
              {"id":"engine","category":"model","currentValue":"m","options":[{"name":"Models","options":[{"value":"m","name":"Model M"}]}]},
              {"id":"effort","name":"Thinking","currentValue":"high","options":[{"value":"high","name":"High","description":"More reasoning"}]},
              {"id":"fast","currentValue":false}
            ],"modes":{"currentModeId":"plan","availableModes":[{"id":"plan","name":"Plan"}]}}
        """)
        val mapped = state.mapControls(connected = true)
        assertEquals(AgentConnection.READY, mapped.controls.connection)
        assertEquals("engine", mapped.modelOption)
        assertEquals("Model M", mapped.controls.models.single().displayName)
        assertEquals("Models", mapped.controls.models.single().description)
        assertEquals(ai.antigem.domain.model.ModelFamily.OTHER, mapped.controls.models.single().family)
        assertEquals("m", mapped.controls.modelId)
        assertEquals(listOf("effort", "fast", LEGACY_MODE), mapped.controls.options.map { it.id })
        assertEquals(JsonPrimitive(true), mapped.values.getValue("fast").getValue("true"))
        assertEquals(ai.antigem.data.agent.AgentControlType.TOGGLE, mapped.controls.options.first { it.id == "fast" }.type)
        assertEquals(ai.antigem.data.agent.AgentControlType.SELECT, mapped.controls.options.first { it.id == "effort" }.type)
        assertEquals("More reasoning", mapped.controls.options.first { it.id == "effort" }.choices.single().description)
        assertEquals(listOf(AgentControlCategory.REASONING, AgentControlCategory.SPEED, AgentControlCategory.MODE),
            mapped.controls.options.map { it.semantic })
    }

    @Test
    fun mapsAgyThinkingLevelWithoutChangingNativeIds() {
        val initial = state("""
            {"configOptions":[
              {"id":"thinking_level","currentValue":"high","options":[{"value":"high","name":"High"}]},
              {"id":"effort-v2","category":"thinking_level","currentValue":"low","options":[{"value":"low","name":"Low"}]}
            ]}
        """)
        val agy = initial.copy(transcript = initial.transcript.copy(provider = AcpProvider("agy", "AGY", listOf("agy", "acp"))))
        val mapped = agy.mapControls(true)
        assertEquals(listOf("thinking_level", "effort-v2"), mapped.controls.options.map { it.id })
        assertEquals(listOf(AgentControlCategory.REASONING, AgentControlCategory.REASONING), mapped.controls.options.map { it.semantic })
        assertEquals(JsonPrimitive("high"), mapped.values.getValue("thinking_level").getValue("high"))
        assertEquals(JsonPrimitive("low"), mapped.values.getValue("effort-v2").getValue("low"))
    }

    @Test
    fun respectsDeclaredCategoriesAndPreservesUnknownOptions() {
        val mapped = state("""
            {"configOptions":[
              {"id":"custom-speed","category":"speed","name":"Latency","currentValue":"fast","options":[{"value":"fast","name":"Fast"}]},
              {"id":"review-policy","category":"review","currentValue":"ask","options":[{"value":"ask","name":"Ask"}]},
              {"id":"permission","category":"vendor-custom","currentValue":"x","options":[{"value":"x","name":"Custom"}]},
              {"id":"unrecognized","name":"Permission and reasoning mode","currentValue":"a","options":[{"value":"a","name":"Auto"}]}
            ]}
        """).mapControls(true).controls
        assertEquals(listOf(AgentControlCategory.SPEED, AgentControlCategory.OTHER,
            AgentControlCategory.OTHER, AgentControlCategory.OTHER), mapped.options.map { it.semantic })
        assertEquals("ask", mapped.options[1].selectedId)
        assertEquals(listOf("custom-speed", "review-policy", "permission", "unrecognized"), mapped.options.map { it.id })
    }

    @Test
    fun respectsNativeModelPriorityAndPreservesAdditionalModelOptions() {
        val mapped = state("""
            {"configOptions":[
              {"id":"planner","category":"model","currentValue":"p","options":[{"value":"p","name":"Planner"}]},
              {"id":"model","category":"model","currentValue":"m","options":[{"value":"m","name":"Main"}]},
              {"id":"executor","category":"model","currentValue":"e","options":[{"value":"e","name":"Executor"}]}
            ]}
        """).mapControls(true)
        assertEquals("planner", mapped.modelOption)
        assertEquals("p", mapped.controls.modelId)
        assertEquals(listOf("model", "executor"), mapped.controls.options.map { it.id })
        assertEquals(JsonPrimitive("m"), mapped.values.getValue("model").getValue("m"))
        assertEquals(JsonPrimitive("e"), mapped.values.getValue("executor").getValue("e"))
    }

    @Test
    fun advertisedModeCategoryIsNotReclassifiedByProviderOrChoiceId() {
        val original = state("""
            {"configOptions":[
              {"id":"mode","category":"mode","type":"select","currentValue":"acceptEdits",
                "options":[{"value":"acceptEdits","name":"Accept edits"},{"value":"plan","name":"Plan"}]}
            ]}
        """)
        for (provider in listOf("claude", "codex", "future-agent")) {
            val session = original.copy(transcript = original.transcript.copy(
                provider = AcpProvider(provider, provider, listOf(provider))
            ))
            val mapped = session.mapControls(true)
            assertEquals(AgentControlCategory.MODE, mapped.controls.options.single().semantic)
            assertEquals("acceptEdits", mapped.controls.options.single().selectedId)
            assertEquals(JsonPrimitive("plan"), mapped.values.getValue("mode").getValue("plan"))
        }
    }

    @Test
    fun explicitCategoryOverridesLegacyModelAndModeIds() {
        val mapped = state("""
            {"configOptions":[
              {"id":"model","category":"vendor","currentValue":"x","options":[{"value":"x","name":"Other"}]},
              {"id":"engine","category":"model","currentValue":"m","options":[{"value":"m","name":"Main"}]},
              {"id":"mode","category":"speed","currentValue":"normal","options":[{"value":"normal","name":"Normal"}]}
            ],"modes":{"currentModeId":"plan","availableModes":[{"id":"plan","name":"Plan"}]}}
        """).mapControls(true)
        assertEquals("engine", mapped.modelOption)
        assertEquals("m", mapped.controls.modelId)
        assertEquals(listOf("model", "mode", LEGACY_MODE), mapped.controls.options.map { it.id })
        assertEquals(listOf(AgentControlCategory.OTHER, AgentControlCategory.SPEED, AgentControlCategory.MODE),
            mapped.controls.options.map { it.semantic })
    }

    @Test
    fun groupedModesUseTheSameChoicesForDisplayAndRestore() {
        val option = objectOf("""
            {"id":"execution","category":"mode","currentValue":"plan","options":[
              {"name":"Execution","options":[{"value":"build","name":"Build"},{"value":"plan","name":"Plan"}]}
            ]}
        """)
        val mapped = state("""{"configOptions":[$option]}""").mapControls(true)
        val entries = option.acpSelectEntries()
        assertEquals(listOf(JsonPrimitive("build"), JsonPrimitive("plan")), entries.map { it["value"] })
        assertEquals(listOf("build", "plan"), mapped.values.getValue("execution").keys.toList())
        assertEquals("plan", mapped.controls.options.single().selectedId)
        assertEquals(listOf("Execution", "Execution"), mapped.controls.options.single().choices.map { it.groupLabel })
        assertEquals(listOf("Execution · Build", "Execution · Plan"), mapped.controls.options.single().choices.map { it.displayLabel })
    }

    @Test
    fun mapsModelParametersAndUnknownBooleanStateWithoutInventingAValue() {
        val mapped = state("""
            {"configOptions":[
              {"id":"model","category":"model","type":"select","currentValue":"m","options":[{"value":"m","name":"Model"}]},
              {"id":"context_size","category":"model_config","type":"select","currentValue":"200k","options":[{"value":"200k","name":"200K"},{"value":"1m","name":"1M"}]},
              {"id":"fast","category":"speed","type":"boolean"},
              {"id":"unsupported","type":"slider","currentValue":"x","options":[{"value":"x","name":"X"}]},
              {"id":"vendor","category":"_vendor","type":"select","currentValue":"x","options":[{"value":"x","name":"X"}]}
            ]}
        """).mapControls(true)
        assertEquals(listOf("context_size", "fast", "vendor"), mapped.controls.options.map { it.id })
        assertEquals(AgentControlCategory.MODEL_CONFIG, mapped.controls.options.first().semantic)
        assertEquals(ai.antigem.data.agent.AgentControlPlacement.MORE, mapped.controls.options.first().placement)
        val fast = mapped.controls.options[1]
        assertEquals(ai.antigem.data.agent.AgentControlType.TOGGLE, fast.type)
        assertNull(fast.selectedId)
        assertEquals(JsonPrimitive(true), mapped.values.getValue("fast").getValue("true"))
        assertEquals(ai.antigem.data.agent.AgentControlPlacement.MORE, mapped.controls.options.last().placement)
    }

    @Test
    fun doesNotConfuseBooleanAndStringValuesOrReuseStaleLegacyModel() {
        val mapped = state("""
            {"configOptions":[
              {"id":"engine","category":"model","type":"select","currentValue":"removed","options":[{"value":"m","name":"Main"}]},
              {"id":"native-flag","type":"boolean","currentValue":"false"},
              {"id":"native-select","type":"select","currentValue":false,"options":[{"value":"false","name":"False"},{"value":"true","name":"True"}]},
              {"id":"bad-select","type":"select","currentValue":true,"options":[{"value":true,"name":"Not a string"}]}
            ],"models":{"currentModelId":"old","availableModels":[{"modelId":"old","name":"Old"}]}}
        """).mapControls(true)
        assertEquals("", mapped.controls.modelId)
        assertEquals(listOf("m"), mapped.controls.models.map { it.id })
        assertEquals(listOf("native-flag", "native-select"), mapped.controls.options.map { it.id })
        assertNull(mapped.controls.options[0].selectedId)
        assertNull(mapped.controls.options[1].selectedId)
        assertEquals(JsonPrimitive(false), mapped.values.getValue("native-flag").getValue("false"))
        assertEquals(JsonPrimitive("false"), mapped.values.getValue("native-select").getValue("false"))
    }

    @Test
    fun removedOrChangedOptionsDoNotRemainInTheNativeMapping() {
        val before = state("""
            {"configOptions":[{"id":"fast","type":"boolean","currentValue":true},
              {"id":"effort","type":"select","currentValue":"high","options":[{"value":"high","name":"High"}]}]}
        """).mapControls(true)
        val after = state("""
            {"configOptions":[{"id":"fast","type":"select","currentValue":"true","options":[{"value":"true","name":"Fast"}]}]}
        """).mapControls(true)
        assertEquals(JsonPrimitive(true), before.values.getValue("fast").getValue("true"))
        assertEquals(JsonPrimitive("true"), after.values.getValue("fast").getValue("true"))
        assertNull(after.values["effort"])
    }

    @Test
    fun exposesLegacyModelsAndOnlyAdvertisedCommandsAndContext() {
        val state = state(
            """{"models":{"currentModelId":"old","availableModels":[{"modelId":"old","name":"Legacy"}]}}""",
            listOf(
                """{"params":{"sessionId":"native","update":{"sessionUpdate":"usage_update","used":16,"size":128}}}""",
                """{"params":{"sessionId":"native","update":{"sessionUpdate":"available_commands_update","availableCommands":[{"name":"compact"}]}}}""",
                """{"params":{"sessionId":"foreign","update":{"sessionUpdate":"usage_update","used":999,"size":1000}}}""",
            ),
        ).copy(busy = true, connecting = true)
        val controls = state.mapControls(connected = false).controls
        assertEquals(AgentConnection.CONNECTING, controls.connection)
        assertEquals("old", controls.models.single().id)
        assertEquals(16L, controls.context?.used)
        assertEquals(128L, controls.context?.limit)
        assertEquals("/compact", controls.commands.single().label)
        assertNull(controls.approval)
    }

    @Test
    fun mapsApprovalUsingClientIdentityRatherThanReusedWireId() {
        val request = objectOf("""
            {"id":1,"params":{"toolCall":{"title":"Read file"},"options":[
              {"optionId":"allow","name":"Allow","kind":"allow_once"},
              {"optionId":"deny","name":"Deny","kind":"reject_once"},
              {"optionId":"allow-scope","name":"Allow for project","kind":"allow_always"},
              {"optionId":"deny-scope","name":"Never allow","kind":"reject_always"},
              {"optionId":"extension","name":"Custom choice","kind":"_extension"}
            ]}}
        """)
        val approval = AcpChatBackend.Approval(request, CompletableDeferred(), id = "client-request")
        val mapped = state("{}").copy(approvals = listOf(approval)).mapControls(true).controls.approval
        assertEquals("client-request", mapped?.id)
        assertEquals("deny", mapped?.denyId)
        assertEquals(listOf("allow", "deny", "allow-scope", "deny-scope", "extension"), mapped?.choices?.map { it.id })
        assertEquals(listOf("allow_once", "reject_once", "allow_always", "reject_always", "_extension"),
            mapped?.choices?.map { it.approvalKind })
    }

    @Test
    fun runSnapshotUsesSessionIdentityAndPreservesTerminalErrors() {
        val initial = state("{}")
        val executing = initial.copy(
            transcript = initial.transcript.copy(conversation = Conversation(id = "acp-session")),
            generating = true,
            turnPhase = AgentRunPhase.THINKING,
        )
        val approval = AcpChatBackend.Approval(objectOf("{}"), CompletableDeferred(), id = "request")
        assertEquals("acp-session", executing.runSnapshot().conversationId)
        assertEquals(AgentRunPhase.THINKING, executing.runSnapshot().phase)
        assertEquals(AgentRunPhase.WAITING_APPROVAL, executing.copy(approvals = listOf(approval)).runSnapshot().phase)
        val failed = executing.copy(generating = false, turnPhase = AgentRunPhase.FAILED, error = "protocol error").runSnapshot()
        assertEquals(AgentRunPhase.FAILED, failed.phase)
        assertEquals("protocol error", failed.notice)
    }

    @Test
    fun agyOnlyHidesSandboxDependentAutoMode() {
        val initial = state("""
            {"configOptions":[
              {"id":"mode","category":"mode","currentValue":"auto","options":[
                {"value":"auto","name":"Auto"},{"value":"default","name":"Default"},{"value":"plan","name":"Plan"}]},
              {"id":"other","currentValue":"auto","options":[{"value":"auto","name":"Auto"}]}
            ]}
        """)
        val agy = initial.copy(transcript = initial.transcript.copy(provider = AcpProvider("agy", "AGY", listOf("agy", "acp"))))
        val choices = agy.mapControls(true).controls.options
        assertEquals(listOf("default", "plan"), choices.first { it.id == "mode" }.choices.map { it.id })
        assertEquals(listOf("auto"), choices.first { it.id == "other" }.choices.map { it.id })
        assertEquals("default", agy.transcript.setup!!.agyNonSandboxMode())
        assertEquals(listOf("auto", "default", "plan"), initial.mapControls(true).controls.options.first { it.id == "mode" }.choices.map { it.id })
    }

    @Test
    fun genericAcpSessionUsageAggregatesTokensAndCostWithoutProviderWhitelist() {
        val base = state(
            "{}",
            listOf(
                """{"params":{"sessionId":"native","update":{"sessionUpdate":"usage_update","used":4200,"size":128000,"cost":{"amount":0.025,"currency":"USD"}}}}""",
                """{"params":{"sessionId":"native","update":{"sessionUpdate":"available_commands_update","availableCommands":[{"name":"/compact","description":"Compact context"}]}}}""",
            ),
        )
        val withReplies = base.copy(
            connected = true,
            transcript = base.transcript.copy(
                messages = listOf(
                    ChatMessage(
                        conversationId = base.transcript.conversation.id,
                        role = MessageRole.ASSISTANT,
                        content = "done",
                        responseDurationMs = 1500L,
                        tokenUsage = TokenUsage(
                            promptTokens = 1000,
                            outputTokens = 250,
                            cachedTokens = 400,
                            totalTokens = 1250,
                        ),
                    )
                )
            )
        )
        val usage = withReplies.sessionUsageSnapshot()
        assertEquals(600L, usage.totalInputTokens)
        assertEquals(250L, usage.totalOutputTokens)
        assertEquals(400L, usage.totalCacheReadTokens)
        assertEquals(1250L, usage.totalTokens)
        assertEquals(1, usage.totalRequests)
        assertEquals(1500L, usage.totalDurationMs)
        assertEquals(0.025, usage.totalCostUsd ?: 0.0, 1e-6)
        assertEquals("USD", usage.costCurrency)
        assertEquals("/compact", withReplies.mapControls(true).controls.commands.single().label)
    }

    @Test
    fun compactIsBoundToTheCurrentLiveCatalogAndExactNativeSession() {
        fun catalog(session: String, commands: String) =
            """{"method":"session/update","params":{"sessionId":"$session","update":{"sessionUpdate":"available_commands_update","availableCommands":[$commands]}}}"""
        val add = catalog("native", """{"name":"compact"}""")
        val remove = catalog("native", "")
        val child = catalog("child", """{"name":"/compact"}""")
        val usage = """{"params":{"sessionId":"native","update":{"sessionUpdate":"usage_update","used":9,"size":10}}}"""
        val base = state("{}", listOf(child)).transcript
        assertNull(base.compactCommand("native"))
        val active = state("{}", listOf(add, usage, catalog("child", ""))).transcript
        assertEquals("/compact", active.compactCommand("native"))
        assertEquals(Json.parseToJsonElement("""[{"type":"text","text":"/compact"}]"""), compactPromptBlocks())
        val hinted = catalog("native", """{"name":"compact","description":"Compact","input":{"hint":"focus"}}""")
        assertEquals("/compact", state("{}", listOf(hinted)).transcript.compactCommand("native"))
        assertNull(active.compactCommand("other"))
        assertNull(active.copy(continuationPending = true).compactCommand("native"))
        assertNull(active.copy(conversation = active.conversation.copy(readOnly = true)).compactCommand("native"))
        assertNull(state("{}", listOf(add, remove, child)).transcript.compactCommand("native"))
        assertNull(state("{}", listOf(catalog("native", """{"name":"compact-history"}"""))).transcript.compactCommand("native"))
        assertNull(state("{}", listOf(catalog("native", """{"name":"compact"},{"name":"/compact"}"""))).transcript.compactCommand("native"))
        assertEquals("/compact", state("{}", listOf(remove, catalog("native", """{"name":"/compact"}"""))).transcript.compactCommand("native"))
        val reconnected = active.withoutCommandCatalog()
        assertNull(reconnected.compactCommand("native"))
        assertEquals(listOf(objectOf(usage)), reconnected.updates)
    }

    @Test
    fun mixedModesAreNotPermissionPresetsEvenWhenLabelsChangeLanguage() {
        for (label in listOf("Never", "从不")) {
            val mixed = state("""{"configOptions":[{"id":"mode","name":"Workflow","currentValue":"plan",
                "options":[{"value":"n","name":"$label"},{"value":"plan","name":"Plan"}]}]}""")
            val control = mixed.mapControls(true).controls.options.single()
            assertEquals("Workflow", control.label)
            assertEquals(AgentControlPlacement.QUICK, control.placement)
            assertEquals(AgentControlCategory.MODE, control.semantic)
            assertEquals(listOf(label, "Plan"), control.choices.map { it.label })
        }
        val legacy = state("""{"modes":{"currentModeId":"plan","availableModes":[
            {"id":"acceptEdits","name":"Accept edits"},{"id":"plan","name":"Plan"}]}}""")
        assertEquals(AgentControlCategory.MODE, legacy.mapControls(true).controls.options.single().semantic)
    }

    @Test
    fun booleanAndVendorOptionsDoNotImplyReasoningOrPermission() {
        val result = state("""{"configOptions":[
            {"id":"thinking","type":"boolean","category":"thought_level","currentValue":true},
            {"id":"sandbox_mode","type":"select","currentValue":"a","options":[{"value":"a"}]},
            {"id":"permission","category":"_vendor","name":"Scope","currentValue":"unknown","options":[{"value":"all"}]},
            {"id":"effort","currentValue":"budget","options":[{"value":"budget"}]},
            {"id":"hidden","type":"slider","currentValue":"2","options":[{"value":"2"}]},
            {"id":"collision","type":"boolean","currentValue":false},
            {"id":"collision","type":"select","options":[{"value":"true"}]},
            {"id":"session/set_mode","type":"boolean","currentValue":true}
        ]}""").mapControls(true)
        assertEquals(4, result.controls.options.size)
        assertEquals(AgentControlPlacement.QUICK, result.controls.options.first().placement)
        assertEquals(AgentControlCategory.REASONING, result.controls.options.first().semantic)
        assertEquals(setOf(AgentControlPlacement.MORE), result.controls.options.drop(1).map { it.placement }.toSet())
        assertEquals(JsonPrimitive(true), result.values.getValue("thinking").getValue("true"))
        assertNull(result.controls.options.single { it.id == "permission" }.selectedId)
        assertNull(result.values["hidden"])
        assertNull(result.values["collision"])
        assertNull(result.values[LEGACY_MODE])
    }

    @Test
    fun preserveNativeTiersAndReplaceTheCatalogOnModelChange() {
        val before = state("""{"configOptions":[
            {"id":"engine","category":"model","currentValue":"one","options":[{"value":"one"}]},
            {"id":"level","category":"thought_level","currentValue":"max",
             "options":[{"value":"default"},{"value":"xhigh"},{"value":"max"}]},
            {"id":"second","category":"thought_level","currentValue":"auto","options":[{"value":"auto"}]},
            {"id":"speed","category":"speed","type":"boolean","currentValue":false}]}""")
        val mapped = before.mapControls(true)
        val first = mapped.controls.options.first()
        assertEquals(AgentControlPlacement.QUICK, first.placement)
        assertEquals(listOf("default", "xhigh", "max"), first.composerChoices().map { it.id })
        assertEquals("max", first.selectedId)
        assertEquals(AgentControlPlacement.MORE, mapped.controls.options[1].placement)
        assertEquals(AgentControlPlacement.QUICK, mapped.controls.options.last().placement)
        val replacement = objectOf("""{"configOptions":[
            {"id":"engine","category":"model","currentValue":"two","options":[{"value":"two"}]}]}""")
        val after = before.copy(transcript = before.transcript.copy(setup = replacement)).mapControls(true)
        assertEquals("two", after.controls.modelId)
        assertEquals(emptyList<String>(), after.controls.options.map { it.id })
        assertNull(after.values["level"])
    }

    @Test
    fun onlyAUsableModeSupersedesLegacyDisplayAndRestore() {
        val old = """"modes":{"currentModeId":"plan","availableModes":[{"id":"plan"},{"id":"build"}]}"""
        for (option in listOf(
            """{"id":"mode","type":"select","options":[]}""",
            """{"id":"mode","type":"slider","options":[{"value":"build"}]}""",
            """{"id":"mode","category":"mode","options":[{"value":true}]}"""
        )) {
            val session = state("""{$old,"configOptions":[$option]}""")
            assertEquals(LEGACY_MODE, session.mapControls(true).controls.options.single().id)
            assertEquals("plan", session.transcript.setup!!.nativeMode())
        }
        val session = state("""{$old,"configOptions":[{"id":"execution_mode","currentValue":"build",
            "options":[{"value":"build"},{"value":"plan"}]}]}""")
        assertEquals("execution_mode", session.mapControls(true).controls.options.single().id)
        assertEquals("build", session.transcript.setup!!.nativeMode())
    }

    @Test
    fun vendorCategoriesDoNotBecomePermissionsOrReasoningButStillUseNativeValues() {
        val mapped = state("""{"configOptions":[
            {"id":"permission","name":"Vendor scope","category":"permission","type":"select",
                "currentValue":"outside","options":[{"value":"outside","name":"Outside"}]},
            {"id":"reasoning","name":"Native budget","category":"reasoning","type":"select",
                "currentValue":"unlimited","options":[{"value":"unlimited","name":"Native Max"}]},
            {"id":"review","name":"Review profile","category":"review","type":"boolean","currentValue":true}
        ]}""").mapControls(true)
        assertEquals(
            listOf(AgentControlCategory.PERMISSION, AgentControlCategory.REASONING, AgentControlCategory.OTHER),
            mapped.controls.options.map { it.semantic }
        )
        assertEquals(List(3) { AgentControlPlacement.MORE }, mapped.controls.options.map { it.placement })
        assertEquals(listOf("outside", "unlimited", "true"), mapped.controls.options.map { it.selectedId })
        assertEquals(JsonPrimitive("outside"), mapped.values.getValue("permission").getValue("outside"))
        assertEquals(JsonPrimitive(true), mapped.values.getValue("review").getValue("true"))
    }

    @Test
    fun modelNamesDoNotDeclareThinkingCapability() {
        val mapped = state("""{"configOptions":[
            {"id":"model","category":"model","type":"select","currentValue":"high-speed-flash",
                "options":[{"value":"high-speed-flash","name":"Fast model"}]},
            {"id":"effort","category":"thought_level","type":"select","currentValue":"xhigh",
                "options":[{"value":"low","name":"Low"},{"value":"xhigh","name":"Extra high"}]}
        ]}""").mapControls(true)
        assertEquals(false, mapped.controls.models.single().supportsThinking)
        assertEquals(AgentControlCategory.REASONING, mapped.controls.options.single().semantic)
        assertEquals("xhigh", mapped.controls.options.single().selectedId)
    }

    @Test
    fun stableConfigCategoriesAndAgyAliasesDoNotLeakAcrossProviders() {
        val generic = state("""{"configOptions":[
            {"id":"fast","category":"speed","type":"boolean","currentValue":true},
            {"id":"thinking_level","category":"thinking_level","type":"select","currentValue":"deep",
                "options":[{"value":"deep","name":"Deep"},{"value":"full","name":"Full"}]},
            {"id":"cap","category":"model_config","type":"select","currentValue":"wide",
                "options":[{"value":"normal","name":"Normal"},{"value":"wide","name":"Wide"}]},
            {"id":"future","type":"slider","currentValue":2}
        ]}""")
        val agy = generic.copy(transcript = generic.transcript.copy(
            provider = AcpProvider("agy", "AGY", listOf("agy", "acp"))))
        val standard = generic.mapControls(true)
        val vendor = agy.mapControls(true)
        assertEquals(listOf(AgentControlCategory.SPEED, AgentControlCategory.OTHER, AgentControlCategory.MODEL_CONFIG),
            standard.controls.options.map { it.semantic })
        assertEquals(listOf(AgentControlCategory.SPEED, AgentControlCategory.REASONING, AgentControlCategory.MODEL_CONFIG),
            vendor.controls.options.map { it.semantic })
        assertEquals(standard.values, vendor.values)
        assertNull(vendor.values["future"])
    }

    @Test
    fun emptySnapshotRemovesNativeValuesWithoutConfusingMissingOrMalformedCatalogs() {
        val before = state("""{"configOptions":[{"id":"toggle","type":"boolean","currentValue":true}]}""")
        val current = before.transcript.setup
        for (unchanged in listOf("""{}""", """{"configOptions":null}""", """{"configOptions":{}}""")) {
            assertNull(current.updatedAcpConfigOptions(objectOf(unchanged)))
        }
        val empty = current.updatedAcpConfigOptions(objectOf("""{"configOptions":[]}"""))
        assertEquals(objectOf("""{"configOptions":[]}"""), empty)
        val cleared = before.copy(transcript = before.transcript.copy(setup = empty)).mapControls(true)
        assertEquals(emptyList<String>(), cleared.controls.options.map { it.id })
        assertEquals(emptyMap<String, Map<String, JsonPrimitive>>(), cleared.values)
    }

    @Test
    fun newlyRegisteredAcpProviderReusesNativeConfigurationAndCommandsWithoutAnAdapter() {
        val initial = state(
            setup = """{"configOptions":[
                {"id":"engine-id","name":"Model","category":"model","type":"select","currentValue":"aurora",
                    "options":[{"group":"lab","name":"Lab","options":[{"value":"aurora","name":"Aurora"}]}]},
                {"id":"speed-pref","name":"Fast","category":"speed","type":"boolean","currentValue":false},
                {"id":"quality","name":"Quality","category":"thought_level","type":"select","currentValue":"budget:512",
                    "options":[{"value":"budget:512","name":"Quick"},{"value":"budget:8192","name":"Careful"}]},
                {"id":"review","name":"Display preference","category":"_new_vendor","type":"select","currentValue":"default",
                    "options":[{"value":"default","name":"Default"}]},
                {"id":"new_action","name":"New action","type":"action","_meta":{"rpc":"_vendor/run"}}
            ]}""",
            updates = listOf("""{"method":"session/update","params":{"sessionId":"native","update":{
                "sessionUpdate":"available_commands_update","availableCommands":[{"name":"summarize",
                    "description":"Summarize findings","input":{"hint":"topic"}}]}}}"""),
        )
        val session = initial.copy(transcript = initial.transcript.copy(
            provider = AcpProvider("provider:new-test", "New ACP", listOf("new-acp"))))
        val before = session.mapControls(true)
        assertEquals("aurora", before.controls.modelId)
        assertEquals("Lab", before.controls.models.single().description)
        assertEquals(listOf("/summarize"), before.controls.commands.map { it.label })
        assertEquals("topic", before.controls.commands.single().argumentHint)
        assertEquals(AgentControlCategory.OTHER, before.controls.options.last().semantic)
        assertEquals(AgentControlPlacement.MORE, before.controls.options.last().placement)
        assertNull(before.values["new_action"])

        // These are the typed values setOptionImpl forwards to the known ACP setter.
        assertEquals(JsonPrimitive("budget:8192"), before.values.getValue("quality").getValue("budget:8192"))
        assertEquals(JsonPrimitive(true), before.values.getValue("speed-pref").getValue("true"))
        val actualReply = objectOf("""{"configOptions":[
            {"id":"quality","name":"Quality","category":"thought_level","type":"select","currentValue":"budget:8192",
                "options":[{"value":"budget:8192","name":"Careful"}]}
        ]}""")
        val newSetup = session.transcript.setup.updatedAcpConfigOptions(actualReply)
        val after = session.copy(transcript = session.transcript.copy(setup = newSetup)).mapControls(true)
        assertEquals("budget:8192", after.controls.options.single().selectedId)
        assertNull(after.values["speed-pref"])
        assertEquals(before.controls.commands, after.controls.commands)
    }

    private fun state(setup: String, updates: List<String> = emptyList()) = AcpChatBackend.SessionState(
        AcpChatBackend.Transcript(
            Conversation(sessionId = "native"),
            AcpProvider("test", "Test", listOf("test")),
            setup = objectOf(setup),
            updates = updates.map(::objectOf),
        ),
    )

    private fun objectOf(json: String): JsonObject = Json.parseToJsonElement(json).jsonObject

    @Test
    fun largeModeOptionSetMovesToMoreSettingsInsteadOfQuickPanel() {
        val mapped = state("""{"configOptions":[
            {"id":"mode","category":"mode","name":"Permission","currentValue":"ask","options":[
                {"value":"ask","name":"Always Ask"},
                {"value":"edit","name":"Accept Edits"},
                {"value":"plan","name":"Plan"},
                {"value":"auto","name":"Auto"},
                {"value":"dont_ask","name":"Don't Ask"},
                {"value":"bypass","name":"Bypass Permissions"},
                {"value":"full","name":"Full Access"}
            ]}
        ]}""").mapControls(true)
        val control = mapped.controls.options.single()
        assertEquals(AgentControlPlacement.MORE, control.placement)
        assertEquals(7, control.choices.size)
    }
    @Test
    fun newAdvertisedOptionUsesTheSameChoiceAndNativeSnapshotWithoutRegistration() {
        val initial = state("""{"configOptions":[{"id":"research-depth-2030","name":"Research Depth",
            "category":"thought_level","type":"select","currentValue":"quick",
            "options":[{"value":"quick","name":"Quick"},{"value":"audit","name":"Audit"}]}]}""")
        val mapped = initial.mapControls(true)
        val option = mapped.controls.options.single()
        assertEquals("quick", option.selectedId)
        assertEquals(AcpWireChoice(AcpConfigRoute.NATIVE_OPTION, JsonPrimitive("audit")),
            mapped.wireChoice(option.id, "audit", option.semantic))
        assertNull(mapped.wireChoice(option.id, "not-advertised", option.semantic))
        val reply = objectOf("""{"configOptions":[{"id":"research-depth-2030","name":"Research Depth",
            "category":"thought_level","type":"select","currentValue":"audit",
            "options":[{"value":"quick","name":"Quick"},{"value":"audit","name":"Audit"}]}]}""")
        val applied = initial.copy(transcript = initial.transcript.copy(
            setup = initial.transcript.setup.updatedAcpConfigOptions(reply))).mapControls(true)
        assertEquals("audit", applied.controls.options.single().selectedId)
        assertEquals("quick", option.selectedId)
    }


    @Test
    fun quickPanelPromotesCoreFourSlotsAndKeepsExtrasInMore() {
        val mapped = state("""{"configOptions":[
            {"id":"execution_mode","name":"Mode","currentValue":"plan",
                "options":[{"value":"plan","name":"Plan"},{"value":"code","name":"Code"}]},
            {"id":"approval_policy","name":"Approval Policy","currentValue":"ask",
                "options":[{"value":"ask","name":"Ask"},{"value":"auto","name":"Auto"},{"value":"never","name":"Never"}]},
            {"id":"auto_approve","name":"Auto Approve","type":"boolean","currentValue":false},
            {"id":"reasoning_effort","name":"Reasoning Effort","currentValue":"medium",
                "options":[{"value":"low","name":"Low"},{"value":"medium","name":"Medium"},{"value":"high","name":"High"}]},
            {"id":"fast_mode","name":"Fast","type":"boolean","currentValue":true},
            {"id":"sandbox_mode","name":"Sandbox","currentValue":"read_only",
                "options":[{"value":"read_only","name":"Read-only"},{"value":"full","name":"Full"}]},
            {"id":"debug_mode","name":"Debug Mode","currentValue":"off",
                "options":[{"value":"off","name":"Off"},{"value":"on","name":"On"}]},
            {"id":"approval_timeout","name":"Approval Timeout","currentValue":"30s",
                "options":[{"value":"30s","name":"30s"},{"value":"60s","name":"60s"}]}
        ]}""").mapControls(true)
        val byId = mapped.controls.options.associateBy { it.id }
        assertEquals(AgentControlPlacement.QUICK, byId.getValue("execution_mode").placement)
        assertEquals(AgentControlCategory.MODE, byId.getValue("execution_mode").semantic)
        assertEquals(AgentControlPlacement.QUICK, byId.getValue("approval_policy").placement)
        assertEquals(AgentControlCategory.PERMISSION, byId.getValue("approval_policy").semantic)
        assertEquals(AgentControlPlacement.MORE, byId.getValue("auto_approve").placement)
        assertEquals(AgentControlPlacement.QUICK, byId.getValue("reasoning_effort").placement)
        assertEquals(AgentControlCategory.REASONING, byId.getValue("reasoning_effort").semantic)
        assertEquals(AgentControlPlacement.QUICK, byId.getValue("fast_mode").placement)
        assertEquals(AgentControlCategory.SPEED, byId.getValue("fast_mode").semantic)
        assertEquals(AgentControlPlacement.MORE, byId.getValue("sandbox_mode").placement)
        assertEquals(AgentControlPlacement.MORE, byId.getValue("debug_mode").placement)
        assertEquals(AgentControlCategory.OTHER, byId.getValue("debug_mode").semantic)
        assertEquals(AgentControlPlacement.MORE, byId.getValue("approval_timeout").placement)
        assertEquals(AgentControlCategory.OTHER, byId.getValue("approval_timeout").semantic)
    }

}
