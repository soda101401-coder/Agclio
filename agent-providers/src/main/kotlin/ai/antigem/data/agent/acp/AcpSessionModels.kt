package ai.antigem.data.agent.acp

data class AcpCatalogResult(
    val catalog: List<AcpCatalogEntry>,
    val registryAvailable: Boolean,
)

data class AgyAcpAccount(
    val runtimeId: String,
    val state: String?,
    val email: String?,
    val offersGoogleLogin: Boolean,
    val canLogout: Boolean,
    val version: String?,
    val verifiedSession: Boolean = false,
    val verificationError: String? = null,
    val offersEnterpriseLogin: Boolean = false,
)
