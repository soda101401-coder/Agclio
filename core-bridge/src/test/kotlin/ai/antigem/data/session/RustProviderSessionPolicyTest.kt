package ai.antigem.data.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RustProviderSessionPolicyTest {
    @Test
    fun openCodeUsesPureDefaultPolicy() {
        assertEquals(RustProviderSessionPolicy.DEFAULT, RustProviderSessionPolicy.forProvider(ProviderId.OPENCODE))
    }

    @Test
    fun dshPolicyOwnsDirectRouteAndNativeModelSemantics() {
        val dsh = RustProviderSessionPolicy.forProvider(ProviderId.DSH)
        assertTrue(dsh.isDirectRoute("dsh-direct:https://example.test"))
        assertFalse(dsh.isDirectRoute("local:default"))
        assertTrue(dsh.attachStreamAfterResume)
        assertTrue(dsh.resetSelectedModelOnNewDraft)
        assertTrue(dsh.commitModelOnScopedDraftControl)
        assertTrue(dsh.useNativeExtSelectedModel)
        assertTrue(dsh.guardReasoningEffortWithObservedModel)
        assertEquals(ModelMutationStrategy.DSH_OWNER, dsh.modelMutationStrategy)
    }

    @Test
    fun acpPolicyCapturesNegotiatedDraftAndOptionSemantics() {
        val acp = RustProviderSessionPolicy.forProvider(ProviderId.ACP)
        assertTrue(acp.preserveExtraHeadersOnSession)
        assertTrue(acp.omitSelectedRuntimeIntentForDraft)
        assertTrue(acp.readCachedSnapshotLocally)
        assertTrue(acp.resumeEnsuresConnected)
        assertTrue(acp.refreshCapabilitiesAfterResumeOrCreate)
        assertTrue(acp.capabilitiesScopedToFocusedSession)
        assertEquals("/", acp.defaultDraftCwd)
        assertTrue(acp.previewDraftViaCreateSession)
        assertTrue(acp.clearModelsOnProjectionReset)
        assertEquals(ModelMutationStrategy.ACP_OPTION, acp.modelMutationStrategy)
        assertTrue(acp.useAcpSessionOptions)
        assertTrue(acp.useAcpPermissionReply)
        assertTrue(acp.ignoreDraftIdAsExplicitKey)
        assertTrue(acp.attachAcpDraftReceiptOnCreate)
    }

    @Test
    fun claudeCodexAgyAndPaseoPoliciesMatchExpectedContracts() {
        val claude = RustProviderSessionPolicy.forProvider(ProviderId.CLAUDE)
        assertTrue(claude.supportsDraftOptionsMap)
        assertTrue(claude.useDraftOptionsForTurnParams)
        assertTrue(claude.resetSelectedModelOnNewDraft)
        assertEquals(ModelMutationStrategy.CLAUDE_CONFIGURE, claude.modelMutationStrategy)

        val codex = RustProviderSessionPolicy.forProvider(ProviderId.CODEX)
        assertTrue(codex.attachComposerWorkspaceFields)
        assertTrue(codex.syncCloudSnapshotFromNativeExt)
        assertTrue(codex.clearCloudProjectOnLocalWorkspaceSelect)
        assertNull(codex.rejectCloudSendMessage)
        assertTrue(codex.requireFocusedSessionOnImplicitSend)
        assertEquals(ModelMutationStrategy.DIRECT_CONFIG, codex.modelMutationStrategy)

        val agy = RustProviderSessionPolicy.forProvider(ProviderId.AGY)
        assertTrue(agy.attachComposerWorkspaceFields)
        assertTrue(agy.reprojectTranscriptOnApprovalChange)
        assertNull(agy.directRoutePrefix)

        val paseo = RustProviderSessionPolicy.forProvider(ProviderId.PASEO)
        assertTrue(paseo.projectDraftCatalogFromProviders)
        assertTrue(paseo.clearModelsOnProjectionReset)
        assertTrue(paseo.createSessionDispatchesInitialTurn)
        assertTrue(paseo.trackSettledTurnIdChanges)
    }

    @Test
    fun everyProviderResolvesCleanlyWithNoMissingPolicy() {
        for (provider in ProviderId.entries) {
            val policy = RustProviderSessionPolicy.forProvider(provider)
            assertFalse(policy.isDirectRoute("shared:default"))
        }
    }
}
