package ai.antigem.data.agent.openai

import kotlinx.serialization.Serializable
import java.util.UUID

/** Logical, registration-scoped project. No native directory access or implicit chat retrieval. */
@Serializable
data class SiwcWorkProject(
    val id: String,
    val name: String,
    val instructions: String = "",
    val sources: List<SiwcWorkArtifact> = emptyList()
)
@Serializable
internal data class SiwcWorkProjectCatalog(val projects: List<SiwcWorkProject> = emptyList())

internal object SiwcProjectPolicy {
    const val MAX_PROJECTS = 16
    fun validate(projects: List<SiwcWorkProject>) {
        require(projects.size <= MAX_PROJECTS && projects.map { it.id }.distinct().size == projects.size)
        for (project in projects) {
            require(UUID.fromString(project.id).toString() == project.id)
            require(project.name == project.name.trim() && project.name.length in 1..80)
            require(project.instructions.length <= 12_000)
            require(project.sources.size <= SiwcWorkTools.MAX_FILES)
            require(project.sources.map { it.id }.distinct().size == project.sources.size)
            require(project.sources.all { it.byteSize in 1..SiwcWorkTools.MAX_BYTES })
            require(project.sources.sumOf { it.byteSize } <= SiwcWorkTools.MAX_TOTAL_BYTES)
        }
    }

    /** Keep project instructions and chat-specific overrides in the official stateless request. */
    fun instructions(project: SiwcWorkProject?, chat: String): String? =
        listOfNotNull(project?.instructions?.takeIf { it.isNotBlank() }?.let { "Project instructions:\n" + it },
            chat.takeIf { it.isNotBlank() }?.let { "Conversation instructions:\n" + it })
            .joinToString("\n\n").takeIf { it.isNotBlank() }

    /** A promoted source is an immutable copy, not a live reference to a conversation or filesystem path. */
    fun promote(project: SiwcWorkProject, artifact: SiwcWorkArtifact): SiwcWorkProject {
        require(project.sources.none { it.id == artifact.id })
        return project.copy(sources = project.sources + artifact).also { validate(listOf(it)) }
    }
}
