package ai.antigem.ui.codex

import ai.antigem.data.agent.opencode.a
import ai.antigem.data.agent.opencode.bool
import ai.antigem.data.agent.opencode.o
import ai.antigem.data.agent.opencode.str
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/** A navigation handoff from App discovery. Nothing is added until Codex settings confirms it. */
sealed interface CodexPluginEntry {
    data object Discover : CodexPluginEntry
    data class Source(val repo: String, val runtimeId: String, val remote: Boolean, val endpoint: String) : CodexPluginEntry {
        internal fun matches(runtimeId: String, remote: Boolean, endpoint: String): Boolean =
            this.remote == remote && (if (remote) this.endpoint == endpoint else this.runtimeId == runtimeId)
    }
}

/** One plugin of a marketplace, from Codex' `plugin/list`. */
internal data class CxPlugin(
    val id: String,
    val name: String,
    val title: String,
    val description: String,
    val category: String?,
    val version: String?,
    val installed: Boolean,
    val enabled: Boolean?,
    val installPolicy: String?,
    val availability: String?,
    val disabledReason: String?,
    val eligiblePlanTypes: List<String>,
    val marketplace: String,
    val marketplacePath: String?,
    val logoUrl: String? = null,
    val logoUrlDark: String? = null,
    val composerIconUrl: String? = null,
    val logoPath: String? = null,
    val logoPathDark: String? = null,
    val brandColor: String? = null,
) {
    val canInstall: Boolean get() = installPolicy != "NOT_AVAILABLE" && availability != "DISABLED_BY_ADMIN"
}

internal data class CxMarketplace(val name: String, val title: String, val path: String?, val plugins: List<CxPlugin>)

internal data class CxPluginData(val marketplaces: List<CxMarketplace>, val loadErrors: List<String>) {
    val all: List<CxPlugin> = marketplaces.flatMap { it.plugins }
}

internal fun parsePluginList(result: JsonElement, invalidCatalog: String, missingMarkets: String): CxPluginData {
    val o = result as? JsonObject ?: error(invalidCatalog)
    val entries = o.a("marketplaces") ?: error(missingMarkets)
    val markets = entries.mapNotNull { m ->
        val mo = m as? JsonObject ?: return@mapNotNull null
        val name = mo.str("name") ?: return@mapNotNull null
        val path = mo.str("path")
        val plugins = mo.a("plugins").orEmpty().mapNotNull { p ->
            val po = p as? JsonObject ?: return@mapNotNull null
            val ui = po.o("interface")
            val pName = po.str("name") ?: return@mapNotNull null
            CxPlugin(
                id = po.str("id") ?: "$pName@$name",
                name = pName,
                title = ui.str("displayName") ?: pName,
                description = ui.str("shortDescription") ?: ui.str("longDescription") ?: "",
                category = ui.str("category"),
                version = po.str("localVersion") ?: po.str("version"),
                installed = po.bool("installed") == true,
                enabled = po.bool("enabled"),
                installPolicy = po.str("installPolicy"),
                availability = po.str("availability"),
                disabledReason = po.str("disabledReason"),
                eligiblePlanTypes = po.a("eligiblePlanTypes").orEmpty().mapNotNull { (it as? JsonPrimitive)?.takeIf { value -> value.isString }?.content },
                marketplace = name,
                marketplacePath = path,
                logoUrl = ui.str("logoUrl"),
                logoUrlDark = ui.str("logoUrlDark"),
                composerIconUrl = ui.str("composerIconUrl"),
                logoPath = ui.str("logo"),
                logoPathDark = ui.str("logoDark"),
                brandColor = ui.str("brandColor"),
            )
        }
        CxMarketplace(name, mo.o("interface").str("displayName") ?: name, path, plugins)
    }
    val errors = o.a("marketplaceLoadErrors").orEmpty().mapNotNull { (it as? JsonObject)?.str("message") }
    return CxPluginData(markets, errors)
}

internal suspend fun loadCodexPluginMarket(
    requestCatalog: suspend (JsonObject) -> Result<CxPluginData>,
    curatedError: (Throwable) -> String,
    showStandard: (CxPluginData) -> Unit = {},
): Result<CxPluginData> = coroutineScope {
    val standard = async { requestCatalog(buildJsonObject { }) }
    // Matching the Codex CLI: a separate request retains default local/global catalog semantics.
    val curated = async {
        requestCatalog(buildJsonObject {
            put("marketplaceKinds", JsonArray(listOf(JsonPrimitive("vertical"))))
        })
    }
    val base = standard.await()
    if (base.isFailure) {
        curated.cancel()
        return@coroutineScope base
    }
    base.onSuccess(showStandard)
    val additional = curated.await()
    base.map { result ->
        additional.fold(
            onSuccess = { extra ->
                CxPluginData(
                    marketplaces = (result.marketplaces + extra.marketplaces)
                        .groupBy { it.name to it.path }
                        .values.map { entries ->
                            entries.first().copy(plugins = entries.flatMap { it.plugins }.distinctBy { it.id })
                        },
                    loadErrors = (result.loadErrors + extra.loadErrors).distinct(),
                )
            },
            onFailure = { error -> result.copy(loadErrors = (result.loadErrors + curatedError(error)).distinct()) }
        )
    }
}
