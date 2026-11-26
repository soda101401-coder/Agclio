package ai.antigem.data.agent.paseo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PaseoProtocolTest {
    @Test
    fun hostCrudUsesOfficialConnectedHostsEnvelope() {
        val add = PaseoProtocol.hostAdd(
            PaseoHostInput(
                connection = "ssh://builder.example",
                label = "Builder",
                metadata = mapOf("region" to "cn-east"),
                sourceKey = "antigem-builder"
            )
        )

        assertEquals("hosts.add.request", add.type)
        assertEquals("hosts.add.response", add.expectedResponseType)
        assertEquals(
            mapOf(
                "connection" to "ssh://builder.example",
                "label" to "Builder",
                "metadata" to mapOf("region" to "cn-east"),
                "sourceKey" to "antigem-builder"
            ),
            add.fields["input"]
        )
        assertEquals("hosts.list.request", PaseoProtocol.hostList(observe = true).type)
        assertEquals("hosts.update.request", PaseoProtocol.hostUpdate("host-1", enabled = false).type)
        assertEquals("hosts.remove.request", PaseoProtocol.hostRemove("host-1").type)
    }

    @Test
    fun workspaceRequestsUseOfficialCreationTitleAndArchiveRpcs() {
        val create = PaseoProtocol.workspaceCreate(
            PaseoWorkspaceCreate(
                source = PaseoWorkspaceSource.Worktree(
                    cwd = "/repo",
                    action = "branch-off",
                    branchName = "codex/paseo-child",
                    baseBranch = "main"
                ),
                title = "Protocol work",
                firstPrompt = "Inspect the protocol",
                idempotencyKey = "workspace-1"
            )
        )

        assertEquals("workspace.create.request", create.type)
        assertEquals("workspace.create.response", create.expectedResponseType)
        assertEquals(
            mapOf(
                "kind" to "worktree",
                "cwd" to "/repo",
                "action" to "branch-off",
                "baseBranch" to "main",
                "branchName" to "codex/paseo-child"
            ),
            create.fields["source"]
        )
        assertEquals(mapOf("prompt" to "Inspect the protocol"), create.fields["firstAgentContext"])
        assertEquals("fetch_workspaces_request", PaseoProtocol.workspaceList().type)
        assertEquals("workspace.title.set.request", PaseoProtocol.workspaceRename("wks_1", "New title").type)
        assertEquals("archive_workspace_request", PaseoProtocol.workspaceArchive("wks_1").type)
    }

    @Test
    fun agentCreationCarriesExplicitPromptAndSelectedSettingsWithoutHardcodedProvider() {
        val request = PaseoProtocol.agentCreate(
            PaseoAgentCreate(
                title = "Review child",
                cwd = "/repo/worktree",
                workspaceId = "wks_1",
                prompt = "Review Task 2",
                settings = PaseoAgentSettings(
                    provider = "codex",
                    model = "gpt-5.4",
                    modeId = "read-only",
                    thinkingOptionId = "high",
                    features = mapOf("fast_mode" to true)
                ),
                parentAgentId = "agt_parent",
                idempotencyKey = "child-1",
                background = true,
                subscribe = false
            )
        )

        @Suppress("UNCHECKED_CAST")
        val config = request.fields["config"] as Map<String, Any?>
        assertEquals("agent.create.request", request.type)
        assertEquals("Review Task 2", request.fields["initialPrompt"])
        assertEquals("agt_parent", request.fields["callerAgentId"])
        assertEquals("child-1", request.fields["idempotencyKey"])
        assertEquals(true, request.fields["background"])
        assertEquals(false, request.fields["subscribe"])
        assertEquals("codex", config["provider"])
        assertEquals("gpt-5.4", config["model"])
        assertEquals("read-only", config["modeId"])
        assertEquals("high", config["thinkingOptionId"])
        assertEquals(mapOf("fast_mode" to true), config["providerOptions"])
        assertFalse(config.values.any { it == "claude" })
    }

    @Test
    fun fileUploadFramesMatchPaseoBinaryWireFormat() {
        val begin = paseoFileFrame(0x10, "r", byteArrayOf(113, 114))
        val chunk = paseoFileFrame(0x11, "r", byteArrayOf(1, 2, 3), length = 2)
        val end = paseoFileFrame(0x12, "r")
        assertEquals(listOf(16, 1, 114, 0, 2, 113, 114), begin.map(Byte::toInt))
        assertEquals(listOf(17, 1, 114, 1, 2), chunk.map(Byte::toInt))
        assertEquals(listOf(18, 1, 114), end.map(Byte::toInt))
        val files = listOf(mapOf("type" to "uploaded_file", "path" to "/host/uploads/file.txt"))
        assertEquals(files, PaseoProtocol.sendPrompt("agent", "", attachments = files).fields["attachments"])
        assertEquals(files, PaseoProtocol.agentCreate(PaseoAgentCreate(
            title = "File", cwd = "/repo", workspaceId = "workspace", prompt = "",
            settings = PaseoAgentSettings("codex"), attachments = files
        )).fields["attachments"])
    }

    @Test
    fun imageAndSteeringUseOfficialMessageFields() {
        val images = listOf(mapOf("data" to "AQID", "mimeType" to "image/png"))
        val sent = PaseoProtocol.sendPrompt("agt_1", "补充说明", "msg_1", "steer", images = images)
        assertEquals(images, sent.fields["images"])
        assertEquals("steer", sent.fields["activeTurnBehavior"])
        assertEquals("msg_1", sent.fields["messageId"])
        val created = PaseoProtocol.agentCreate(PaseoAgentCreate(
            title = "Image", cwd = "/repo", workspaceId = "wks_1", prompt = "",
            settings = PaseoAgentSettings(provider = "codex"), images = images, clientMessageId = "first_1"
        ))
        assertEquals(images, created.fields["images"])
        assertEquals("", created.fields["initialPrompt"])
        assertEquals("first_1", created.fields["clientMessageId"])
    }

    @Test
    fun profileExpandsIntoOfficialAgentSettingsAndPreservesNotes() {
        val profile = PaseoAgentProfile(
            id = "review",
            name = "Reviewer",
            provider = "opencode",
            model = "kimi-k2",
            modeId = "plan",
            thinkingOptionId = "medium",
            options = mapOf("temperature" to 0.2),
            notes = "Use for independent review"
        )

        val settings = profile.toAgentSettings()

        assertEquals("opencode", settings.provider)
        assertEquals("kimi-k2", settings.model)
        assertEquals("plan", settings.modeId)
        assertEquals(mapOf("temperature" to 0.2), settings.features)
        assertEquals("Use for independent review", profile.notes)
    }

    @Test
    fun statusActivityPromptUpdateDetachAndKillUseOfficialRpcs() {
        assertEquals("fetch_agent_request", PaseoProtocol.agentStatus("agt_1").type)
        assertEquals("fetch_agent_timeline_request", PaseoProtocol.agentActivity("agt_1", 25).type)
        assertEquals("send_agent_message_request", PaseoProtocol.sendPrompt("agt_1", "Continue").type)

        val update = PaseoProtocol.agentUpdate(
            agentId = "agt_1",
            name = "Renamed",
            labels = mapOf("team" to "review"),
            settings = PaseoAgentSettings(provider = "codex", model = "gpt-5.4", modeId = "plan")
        )
        assertEquals(listOf("update_agent_request", "agent.config.apply.request"), update.map { it.type })
        @Suppress("UNCHECKED_CAST")
        val config = update.last().fields["config"] as Map<String, Any?>
        assertEquals("gpt-5.4", config["modelId"])
        assertEquals("plan", config["modeId"])

        assertEquals("agent.detach.request", PaseoProtocol.agentDetach("agt_1").type)
        assertEquals("delete_agent_request", PaseoProtocol.agentKill("agt_1").type)
    }

    @Test
    fun profilesProviderInspectionAndDiagnosticsHaveVerifiableCoreRequests() {
        assertEquals("get_daemon_config_request", PaseoProtocol.profileList().type)
        assertEquals(
            listOf(
                "get_providers_snapshot_request",
                "list_provider_features_request",
                "provider.controls.list.request",
                "provider_diagnostic_request"
            ),
            PaseoProtocol.providerInspection(
                PaseoAgentSettings(provider = "codex", model = "gpt-5.4"),
                cwd = "/repo"
            ).map { it.type }
        )
        assertEquals(
            listOf("daemon.get_status.request", "diagnostics.request", "get_daemon_config_request"),
            PaseoProtocol.diagnostics().map { it.type }
        )
    }

    @Test
    fun legacySupportIsExplicitInsteadOfSilentlySendingUnknownOperations() {
        assertEquals(PaseoLegacySupport.LEGACY_COMPATIBLE, PaseoProtocol.legacySupport("create_agent_request"))
        assertEquals(PaseoLegacySupport.LEGACY_COMPATIBLE, PaseoProtocol.legacySupport("agent.create.request"))
        assertEquals(PaseoLegacySupport.UNSUPPORTED, PaseoProtocol.legacySupport("hosts.add.request"))
        assertEquals(PaseoLegacySupport.UNSUPPORTED, PaseoProtocol.legacySupport("agent.detach.request"))
        assertEquals(PaseoLegacySupport.OFFICIAL, PaseoProtocol.legacySupport("fetch_agent_request"))
        assertNull(PaseoProtocol.unsupportedLegacyReason("fetch_agent_request"))
        assertTrue(PaseoProtocol.unsupportedLegacyReason("hosts.add.request")!!.contains("Host"))
    }
}
