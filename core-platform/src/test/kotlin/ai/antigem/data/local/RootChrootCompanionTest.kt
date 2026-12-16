package ai.antigem.data.local

import ai.antigem.data.local.RootChrootCompanion.Admission
import ai.antigem.data.local.RootChrootCompanion.ServiceEvidence
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RootChrootCompanionTest {
    private val companion = ServiceEvidence(
        ownerUid = 10112,
        companionUid = 10113,
        applicationUid = true,
        sameSigner = true,
        enabledAndExported = true,
        signaturePermissionOwnedByCompanion = true,
    )

    @Test
    fun discoveryRequiresLocalOptIn() {
        assertEquals(Admission.DISABLED, RootChrootCompanion.evaluate(false, true, companion))
        assertEquals(Admission.REMOTE_RUNTIME, RootChrootCompanion.evaluate(true, false, companion))
    }

    @Test
    fun rejectsSharedUidUnsignedAndUnprotectedComponents() {
        val untrusted = listOf(
            companion.copy(companionUid = companion.ownerUid),
            companion.copy(applicationUid = false),
            companion.copy(sameSigner = false),
            companion.copy(enabledAndExported = false),
            companion.copy(signaturePermissionOwnedByCompanion = false),
        )
        untrusted.forEach { assertEquals(Admission.UNTRUSTED, RootChrootCompanion.evaluate(true, true, it)) }
    }

    @Test
    fun matchingPackageIsNotAuthorization() {
        assertEquals(Admission.MISSING, RootChrootCompanion.evaluate(true, true, null))
        assertEquals(Admission.USER_AUTHORIZATION_REQUIRED, RootChrootCompanion.evaluate(true, true, companion))
    }

    @Test
    fun explicitCompanionSetupRequiresAttestedLocalEndpointAndSignaturePermission() {
        val trusted = Admission.USER_AUTHORIZATION_REQUIRED
        assertTrue(RootChrootCompanion.setupRequestAllowed(true, trusted, true, true))
        assertFalse(RootChrootCompanion.setupRequestAllowed(false, trusted, true, true))
        assertFalse(RootChrootCompanion.setupRequestAllowed(true, trusted, false, true))
        assertFalse(RootChrootCompanion.setupRequestAllowed(true, trusted, true, false))
        assertFalse(RootChrootCompanion.setupRequestAllowed(true, Admission.MISSING, true, true))
        assertFalse(RootChrootCompanion.setupRequestAllowed(true, Admission.UNTRUSTED, true, true))
    }
}
