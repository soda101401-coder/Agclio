package ai.antigem.ui.codex

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CodexPluginCatalogTest {
    @Test fun discoverRequestsCuratedSeparatelyFromDefault() = runBlocking {
        val queries = mutableListOf<JsonObject>()
        val result = loadCodexPluginMarket(
            requestCatalog = { request ->
                queries += request
                Result.success(catalog(if ("marketplaceKinds" in request) "openai-curated-remote" else "local"))
            },
            curatedError = { "Curated unavailable" },
        ).getOrThrow()

        assertEquals(setOf("{}", """{"marketplaceKinds":["vertical"]}"""), queries.map { it.toString() }.toSet())
        assertEquals(listOf("local", "openai-curated-remote"), result.marketplaces.map { it.name })
        assertEquals("sample@openai-curated-remote", result.all.last().id)
    }

    @Test fun curatedFailureKeepsLocalPluginsAndShowsFailure() = runBlocking {
        val result = loadCodexPluginMarket(
            requestCatalog = { request ->
                if ("marketplaceKinds" in request) Result.failure(IllegalStateException("sign-in required"))
                else Result.success(catalog("local"))
            },
            curatedError = { "Curated: ${it.message}" },
        ).getOrThrow()

        assertEquals(listOf("local"), result.marketplaces.map { it.name })
        assertEquals(listOf("Curated: sign-in required"), result.loadErrors)
    }

    @Test fun defaultFailureKeepsCuratedCatalogAndShowsFailure() = runBlocking {
        val result = loadCodexPluginMarket(
            requestCatalog = { request ->
                if ("marketplaceKinds" in request) Result.success(catalog("openai-curated-remote"))
                else Result.failure(IllegalStateException("native backend unavailable"))
            },
            curatedError = { "Curated unavailable" },
        ).getOrThrow()

        assertEquals(listOf("openai-curated-remote"), result.marketplaces.map { it.name })
        assertEquals(listOf("native backend unavailable"), result.loadErrors)
    }

    @Test fun bothRequestsFailRatherThanReturningEmptyCatalog() = runBlocking {
        val result = loadCodexPluginMarket(
            requestCatalog = { Result.failure(IllegalStateException("native backend unavailable")) },
            curatedError = { "Curated unavailable" },
        )
        assertTrue(result.isFailure)
    }

    @Test fun repeatedCatalogDoesNotDuplicateNativePluginIdentity() = runBlocking {
        val result = loadCodexPluginMarket(
            requestCatalog = { Result.success(catalog("local")) },
            curatedError = { "Curated unavailable" },
        ).getOrThrow()
        assertEquals(listOf("sample@local"), result.all.map { it.id })
    }

    @Test fun localRowsCanAppearWhileCuratedCatalogIsLoading() = runBlocking {
        val visible = CompletableDeferred<CxPluginData>()
        val curatedResponse = CompletableDeferred<CxPluginData>()
        val running = async {
            loadCodexPluginMarket(
                requestCatalog = { request ->
                    Result.success(if ("marketplaceKinds" in request) curatedResponse.await() else catalog("local"))
                },
                curatedError = { "Curated unavailable" },
                showPartial = { visible.complete(it) },
            ).getOrThrow()
        }
        // Run the request continuations; the curated response remains intentionally blocked.
        repeat(10) { yield() }
        assertTrue(visible.isCompleted)
        assertFalse(running.isCompleted)
        assertEquals(listOf("local"), visible.await().marketplaces.map { it.name })
        curatedResponse.complete(catalog("openai-curated-remote"))
        assertEquals(listOf("local", "openai-curated-remote"), running.await().marketplaces.map { it.name })
    }

    @Test fun curatedRowsCanAppearWhileDefaultCatalogIsLoading() = runBlocking {
        val visible = CompletableDeferred<CxPluginData>()
        val defaultResponse = CompletableDeferred<CxPluginData>()
        val running = async {
            loadCodexPluginMarket(
                requestCatalog = { request ->
                    Result.success(if ("marketplaceKinds" in request) catalog("openai-curated-remote") else defaultResponse.await())
                },
                curatedError = { "Curated unavailable" },
                showPartial = { visible.complete(it) },
            ).getOrThrow()
        }
        repeat(10) { yield() }
        assertTrue(visible.isCompleted)
        assertFalse(running.isCompleted)
        assertEquals(listOf("openai-curated-remote"), visible.await().marketplaces.map { it.name })
        defaultResponse.complete(catalog("local"))
        assertEquals(listOf("local", "openai-curated-remote"), running.await().marketplaces.map { it.name })
    }

    @Test fun sourceDraftCannotCrossRuntimeOrRemoteEndpoint() {
        val local = CodexPluginEntry.Source("openai/plugins", "linux-1", false, "")
        assertTrue(local.matches("linux-1", false, ""))
        assertFalse(local.matches("linux-2", false, ""))
        assertFalse(local.matches("linux-1", true, ""))

        val remote = CodexPluginEntry.Source("openai/plugins", "linux-1", true, "https://agent.example")
        assertTrue(remote.matches("linux-1", true, "https://agent.example"))
        assertFalse(remote.matches("linux-1", true, "https://different.example"))
        assertFalse(remote.matches("linux-1", false, "https://agent.example"))
    }

    @Test fun nativePluginOperationsUseCatalogIdentityForTheirOwnSource() {
        val result = parsePluginList(
            Json.parseToJsonElement(
                """{"marketplaces":[
                    {"name":"openai-curated-remote","plugins":[{"name":"docs","remotePluginId":"plugin_42"},{"name":"old"}]},
                    {"name":"local","path":"/plugins/marketplace.json","plugins":[{"name":"docs"}]}
                ]}""",
            ),
            "Invalid response",
            "Missing marketplaces",
        )

        assertEquals(
            listOf(
                """{"pluginName":"plugin_42","remoteMarketplaceName":"openai-curated-remote"}""",
                """{"pluginName":"old","remoteMarketplaceName":"openai-curated-remote"}""",
                """{"pluginName":"docs","marketplacePath":"/plugins/marketplace.json"}""",
            ),
            result.all.map { it.targetParams().toString() },
        )
    }

    private fun catalog(name: String): CxPluginData = parsePluginList(
        Json.parseToJsonElement("""{"marketplaces":[{"name":"$name","plugins":[{"name":"sample","id":"sample@$name"}]}]}"""),
        "Invalid response",
        "Missing marketplaces",
    )
}
