package ai.antigem.data.session

/**
 * Declarative per-provider behavioral profile for [RustAgentChatBackend].
 *
 * Replaces scattered `provider == ProviderId.*` checks across session transport,
 * draft lifecycle, control mutations, and snapshot projection with named capability
 * flags. Any new provider automatically inherits safe generic defaults without
 * modifying core session-runtime orchestration or adding allowlists.
 */
internal enum class ModelMutationStrategy {
    /** Generic `setConfig({ "model": modelId })` with optimistic model state update. */
    DIRECT_CONFIG,
    /** Selects the negotiated ACP `MODEL` config option via `selectOption`. */
    ACP_OPTION,
    /** Mutates the focused Claude session via `configureClaude`. */
    CLAUDE_CONFIGURE,
    /** Mutates DSH via native owner-verified `dshModelMutation` without optimistic overwrite. */
    DSH_OWNER,
}

internal data class RustProviderSessionPolicy(
    // Transport & route scoping
    val directRoutePrefix: String? = null,
    val preserveExtraHeadersOnSession: Boolean = false,
    val omitSelectedRuntimeIntentForDraft: Boolean = false,
    val attachStreamAfterResume: Boolean = false,
    val readCachedSnapshotLocally: Boolean = false,
    val resumeEnsuresConnected: Boolean = false,
    val refreshCapabilitiesAfterResumeOrCreate: Boolean = false,
    val capabilitiesScopedToFocusedSession: Boolean = false,

    // Draft & model / control projection
    val defaultDraftCwd: String? = null,
    val previewDraftViaCreateSession: Boolean = false,
    val projectDraftCatalogFromProviders: Boolean = false,
    val clearModelsOnProjectionReset: Boolean = false,
    val resetSelectedModelOnNewDraft: Boolean = false,
    val commitModelOnScopedDraftControl: Boolean = false,
    val clearCloudProjectOnLocalWorkspaceSelect: Boolean = false,
    val supportsDraftOptionsMap: Boolean = false,
    val useNativeExtSelectedModel: Boolean = false,
    val modelMutationStrategy: ModelMutationStrategy = ModelMutationStrategy.DIRECT_CONFIG,
    val useAcpSessionOptions: Boolean = false,
    val useAcpPermissionReply: Boolean = false,
    val guardReasoningEffortWithObservedModel: Boolean = false,

    // Turn submission & snapshot projection
    val rejectCloudSendMessage: String? = null,
    val ignoreDraftIdAsExplicitKey: Boolean = false,
    val attachComposerWorkspaceFields: Boolean = false,
    val syncCloudSnapshotFromNativeExt: Boolean = false,
    val createSessionDispatchesInitialTurn: Boolean = false,
    val useDraftOptionsForTurnParams: Boolean = false,
    val requireFocusedSessionOnImplicitSend: Boolean = false,
    val trackSettledTurnIdChanges: Boolean = false,
    val reprojectTranscriptOnApprovalChange: Boolean = false,
    val attachAcpDraftReceiptOnCreate: Boolean = false,
) {
    fun isDirectRoute(routeScope: String): Boolean =
        directRoutePrefix != null && routeScope.startsWith(directRoutePrefix)

    companion object {
        val DEFAULT = RustProviderSessionPolicy()

        private val BY_PROVIDER: Map<ProviderId, RustProviderSessionPolicy> = mapOf(
            ProviderId.AGY to RustProviderSessionPolicy(
                attachComposerWorkspaceFields = true,
                syncCloudSnapshotFromNativeExt = true,
                reprojectTranscriptOnApprovalChange = true,
            ),
            ProviderId.CLAUDE to RustProviderSessionPolicy(
                resetSelectedModelOnNewDraft = true,
                supportsDraftOptionsMap = true,
                modelMutationStrategy = ModelMutationStrategy.CLAUDE_CONFIGURE,
                useDraftOptionsForTurnParams = true,
            ),
            ProviderId.CODEX to RustProviderSessionPolicy(
                attachComposerWorkspaceFields = true,
                syncCloudSnapshotFromNativeExt = true,
                clearCloudProjectOnLocalWorkspaceSelect = true,
                requireFocusedSessionOnImplicitSend = true,
            ),
            ProviderId.OPENCODE to DEFAULT,
            ProviderId.DSH to RustProviderSessionPolicy(
                directRoutePrefix = "dsh-direct:",
                attachStreamAfterResume = true,
                resetSelectedModelOnNewDraft = true,
                commitModelOnScopedDraftControl = true,
                useNativeExtSelectedModel = true,
                modelMutationStrategy = ModelMutationStrategy.DSH_OWNER,
                guardReasoningEffortWithObservedModel = true,
            ),
            ProviderId.ACP to RustProviderSessionPolicy(
                preserveExtraHeadersOnSession = true,
                omitSelectedRuntimeIntentForDraft = true,
                readCachedSnapshotLocally = true,
                resumeEnsuresConnected = true,
                refreshCapabilitiesAfterResumeOrCreate = true,
                capabilitiesScopedToFocusedSession = true,
                defaultDraftCwd = "/",
                previewDraftViaCreateSession = true,
                clearModelsOnProjectionReset = true,
                modelMutationStrategy = ModelMutationStrategy.ACP_OPTION,
                useAcpSessionOptions = true,
                useAcpPermissionReply = true,
                ignoreDraftIdAsExplicitKey = true,
                attachAcpDraftReceiptOnCreate = true,
            ),
            ProviderId.PASEO to RustProviderSessionPolicy(
                projectDraftCatalogFromProviders = true,
                clearModelsOnProjectionReset = true,
                createSessionDispatchesInitialTurn = true,
                trackSettledTurnIdChanges = true,
            ),
        )

        fun forProvider(provider: ProviderId): RustProviderSessionPolicy =
            BY_PROVIDER[provider] ?: DEFAULT
    }
}
