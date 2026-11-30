package ai.antigem.data.remote.services

import ai.antigem.data.preferences.AuthPreferences
import exa.language_server_pb.GetMcpServerTemplatesRequest
import exa.language_server_pb.GetRemoteControlInfoRequest
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Read-only discovery of capabilities reported by the selected native Hub.
 * The catalog is not a trusted executable installer or a credential source.
 */
object AgyHubDiscovery {
    data class Variable(val name: String, val title: String, val description: String)
    data class Variant(val platform: String, val executable: String, val arguments: List<String>,
        val environmentKeys: List<String>, val variables: List<Variable>)
    data class Template(val id: String, val title: String, val description: String,
        val documentation: String?, val variants: List<Variant>)
    data class Catalog(val templates: List<Template>, val omitted: Int)
    data class RemoteControl(val enabled: Boolean, val hasInstance: Boolean)

    private fun https(value: String): String? {
        val uri = value.takeIf { it.length in 1..2048 }?.toHttpUrlOrNull() ?: return null
        return value.takeIf { uri.isHttps && uri.username.isEmpty() && uri.password.isEmpty() &&
            uri.query == null && uri.fragment == null }
    }

    suspend fun templates(hubUrl: String = AuthPreferences.currentHubUrl): Result<Catalog> =
        withAgyHubAccount(hubUrl) { client ->
            val response = client.GetMcpServerTemplates().execute(GetMcpServerTemplatesRequest())
            val unique = response.templates.groupBy { it.id }.values
                .mapNotNull { it.singleOrNull() }.filter { it.id.isNotBlank() }
            val templates = unique.take(200).map { template ->
                Template(template.id.take(256), template.title.ifBlank { template.id }.take(256),
                    template.description.take(4000), https(template.link),
                    template.commands.entries.take(16).map { (platform, command) ->
                        val body = command.template
                        Variant(platform.take(100), body?.command.orEmpty().take(512),
                            body?.args.orEmpty().take(64).map { it.take(512) },
                            body?.env.orEmpty().keys.take(64).sorted(),
                            command.variables.take(64).map {
                                Variable(it.name.take(256), it.title.take(256), it.description.take(1000))
                            })
                    })
            }
            Catalog(templates, response.templates.size - templates.size)
        }

    suspend fun remoteControl(hubUrl: String = AuthPreferences.currentHubUrl): Result<RemoteControl> =
        withAgyHubAccount(hubUrl) { client ->
            val response = client.GetRemoteControlInfo().execute(GetRemoteControlInfoRequest())
            // Do not expose instance identifiers or automatically trust a
            // dynamic companion_origin URL as a navigation destination.
            RemoteControl(response.enabled, response.instance_id.isNotBlank())
        }
}
