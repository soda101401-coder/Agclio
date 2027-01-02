package com.agclio.data.agent.agy

import com.agclio.data.session.ProviderControlCatalog
import com.agclio.data.session.ProviderControlCatalogResponse
import com.agclio.data.session.ProviderId
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AgyTeamModelCatalogTest {
    private fun receipt(source: String, profile: String = "work", provider: ProviderId = ProviderId.AGY, freshness: String = "fresh") =
        ProviderControlCatalogResponse(true, profile, ProviderControlCatalog(provider,
            nativeExt = Json.parseToJsonElement("""{"models":[{"id":"MODEL_PLACEHOLDER_M556","displayName":"Gemini Helium (High)"},{"id":"MODEL_PLACEHOLDER_M401","displayName":"Claude Opus 5.5 (Medium)"}]}""")), source, freshness = freshness)

    @Test fun scopedCachePreservesOpaqueNativeIdsWithoutLiveRead() = runBlocking {
        val reads = mutableListOf<Boolean>()
        val rows = readScopedAgyTeamModels("work", { true }) { cache ->
            reads += cache
            check(cache)
            receipt("atRestCached")
        }
        assertEquals(listOf(true), reads)
        assertEquals(listOf("MODEL_PLACEHOLDER_M556", "MODEL_PLACEHOLDER_M401"), rows?.map { it.id })
    }

    @Test fun genuineMissOrWrongOwnerReadsLiveCatalog() = runBlocking {
        for (bad in listOf(receipt("atRestMiss"), receipt("atRestCached", "other"),
            receipt("atRestCached", provider = ProviderId.CODEX), receipt("atRestCached", freshness = "cached"))) {
            val reads = mutableListOf<Boolean>()
            val rows = readScopedAgyTeamModels("work", { true }) { cache ->
                reads += cache
                if (cache) bad else receipt("native")
            }
            assertEquals(listOf(true, false), reads)
            assertEquals("MODEL_PLACEHOLDER_M556", rows?.first()?.id)
        }
    }

    @Test fun ownerChangeDiscardsResponseAndNeverReadsOtherAccount() = runBlocking {
        var current = true
        val rows = readScopedAgyTeamModels("work", { current }) { cache ->
            check(cache)
            current = false
            receipt("atRestCached")
        }
        assertNull(rows)
    }

    @Test fun freshCacheMissingExactModelRefreshesSameOwner() = runBlocking {
        val reads = mutableListOf<Boolean>()
        val rows = readScopedAgyTeamModels("work", { true }, requiredModelId = "MODEL_PLACEHOLDER_M401") { cache ->
            reads += cache
            if (cache) partialReceipt("atRestCached") else receipt("native")
        }
        assertEquals(listOf(true, false), reads)
        assertEquals("MODEL_PLACEHOLDER_M401", rows?.last()?.id)
    }

    @Test fun freshCacheExactHitDoesNotRefresh() = runBlocking {
        val reads = mutableListOf<Boolean>()
        val rows = readScopedAgyTeamModels("work", { true }, requiredModelId = "MODEL_PLACEHOLDER_M556") { cache ->
            reads += cache
            check(cache)
            partialReceipt("atRestCached")
        }
        assertEquals(listOf(true), reads)
        assertEquals("MODEL_PLACEHOLDER_M556", rows?.single()?.id)
    }

    @Test fun confirmedNativeAbsenceIsDistinctFromCatalogFailure() = runBlocking {
        suspend fun readWith(live: ProviderControlCatalogResponse?) =
            readScopedAgyTeamModels("work", { true }, requiredModelId = "MODEL_PLACEHOLDER_M401") { cache ->
                if (cache) partialReceipt("atRestCached") else live ?: error("transport failure")
            }
        assertEquals(listOf("MODEL_PLACEHOLDER_M556"), readWith(partialReceipt("native"))?.map { it.id })
        assertNull(readWith(partialReceipt("atRestCached").copy(catalogError = "transport failure")))
        assertNull(readWith(null))
    }

    @Test fun ownerChangeDuringRequiredModelRefreshDiscardsNativeResult() = runBlocking {
        var current = true
        val reads = mutableListOf<Boolean>()
        val rows = readScopedAgyTeamModels("work", { current }, requiredModelId = "MODEL_PLACEHOLDER_M401") { cache ->
            reads += cache
            if (cache) partialReceipt("atRestCached") else { current = false; receipt("native") }
        }
        assertEquals(listOf(true, false), reads)
        assertNull(rows)
    }

    private fun partialReceipt(source: String) =
        receipt(source).let { it.copy(catalog = it.catalog.copy(nativeExt = Json.parseToJsonElement(
            """{"models":[{"id":"MODEL_PLACEHOLDER_M556","displayName":"Gemini Helium (High)"}]}"""
        ))) }
}
