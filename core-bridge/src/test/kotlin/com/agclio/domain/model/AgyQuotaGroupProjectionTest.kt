package com.agclio.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AgyQuotaGroupProjectionTest {
    @Test fun exactNativeModelIdentitySelectsItsOwnBucketAndRendersPreferredWindow() {
        val neon = AiModel("MODEL_PLACEHOLDER_M37", "Gemini Neon", key = "gemini-4-neon-xhigh")
        val groups = listOf(
            QuotaGroup("argon", "Gemini 4 Argon", fiveHour = QuotaWindowUi("5h", .75f)),
            QuotaGroup("neon", "Gemini 4 Neon", fiveHour = QuotaWindowUi("5h", .41f), weekly = listOf(QuotaWindowUi("7d", .25f))),
            QuotaGroup("gemini", "Gemini Models", fiveHour = QuotaWindowUi("5h", .90f)),
        )
        val bucket = AgyQuotaGroups.groupOf(neon, groups, emptyMap())!!
        assertEquals("neon", bucket.id)
        assertEquals(.41f, bucket.toModelQuota(neon.id, QuotaPillWindow.FIVE_HOUR).pillRemaining!!, .001f)
        assertEquals(.25f, bucket.toModelQuota(neon.id, QuotaPillWindow.WEEKLY).pillRemaining!!, .001f)
        assertEquals(neon.id, bucket.toModelQuota(neon.id, QuotaPillWindow.WEEKLY).modelId)
    }

    @Test fun ambiguousOrUnknownModelNeverBorrowsAnotherBucket() {
        val neon = AiModel("MODEL_PLACEHOLDER_M37", "Gemini Neon")
        val buckets = listOf(QuotaGroup("a", "Gemini 4 Neon"), QuotaGroup("b", "Gemini 4 Neon"))
        assertNull(AgyQuotaGroups.groupOf(neon, buckets, emptyMap()))
        assertNull(AgyQuotaGroups.groupOf(AiModel("unknown", "Unreported"), buckets, emptyMap()))
        assertNull(AgyQuotaGroups.groupOf(neon, listOf(QuotaGroup("argon", "Gemini 4 Argon")), emptyMap()))
        assertEquals("gemini", AgyQuotaGroups.groupOf(neon, listOf(QuotaGroup("gemini", "Gemini Models")), emptyMap())!!.id)
        val overrides = mapOf(AgyQuotaGroups.modelKey(neon) to "b")
        assertEquals("b", AgyQuotaGroups.groupOf(neon, buckets, overrides)!!.id)
    }

    @Test fun officialNeonAliasIsDisplayOnly() {
        assertEquals("Gemini 4 Neon (XHigh)", agyModelDisplayTitle("Gemini Neon (XHigh)"))
        assertEquals("Gemini 4 Neon", agyModelDisplayTitle("Gemini 4 Neon"))
        assertEquals("Gemini Flash", agyModelDisplayTitle("Gemini Flash"))
        assertEquals("Gemini Neon Preview", agyModelDisplayTitle("Gemini Neon Preview"))
    }

    @Test fun legacyOverrideMigratesOnlyWhenItsFamilyIsUnambiguous() {
        val model = AiModel("unknown", "Unreported")
        val overrides = mapOf(AgyQuotaGroups.modelKey(model) to "gemini")
        val neon = QuotaGroup("native-neon", "Gemini 4 Neon")
        val flash = QuotaGroup("native-flash", "Gemini 3 Flash")
        assertEquals(neon.id, AgyQuotaGroups.groupOf(model, listOf(neon), overrides)!!.id)
        assertNull(AgyQuotaGroups.groupOf(model, listOf(neon, flash), overrides))
    }

    @Test fun fullModelPickerNameKeepsExistingGroupKey() {
        val model = AiModel("MODEL_PLACEHOLDER_M37", "Gemini Neon (High)", key = "gemini-4-neon-high",
            baseName = "Gemini Neon", tier = "High")
        val group = groupModelsByBaseName(listOf(model)).single()
        assertEquals("Gemini 4 Neon (High)", group.baseName)
        assertEquals(agyModelKey(model), group.baseId)
        assertEquals(model.id, group.variants.single().model.id)
    }
}
