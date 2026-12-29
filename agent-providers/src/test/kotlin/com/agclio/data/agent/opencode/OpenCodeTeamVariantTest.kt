package com.agclio.data.agent.opencode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OpenCodeTeamVariantTest {
    @Test fun providerDefaultIsNoVariantNotLiteralDefault() {
        assertNull(nativeOpenCodeTeamVariant("default"))
        assertNull(nativeOpenCodeTeamVariant("default-model-variant"))
        assertNull(nativeOpenCodeTeamVariant(null))
    }

    @Test fun actualNativeVariantIdsArePreserved() {
        assertEquals("high", nativeOpenCodeTeamVariant("high"))
        assertEquals("custom-depth", nativeOpenCodeTeamVariant("custom-depth"))
    }
}
