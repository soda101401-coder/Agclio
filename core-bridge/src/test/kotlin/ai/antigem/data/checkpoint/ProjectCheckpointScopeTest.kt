package ai.antigem.data.checkpoint

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class ProjectCheckpointScopeTest {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Test
    fun sharedRootIsNotAnAutomaticProjectOnlyForLocalChats() {
        val root = "/opt/agclio/projects"
        fun auto(path: String, scope: String) =
            ProjectCheckpoints.autoProjectPath("file://$path/", scope) { it == root }
        for (scope in listOf("local:current", "session:local:owned")) {
            assertNull(auto(root, scope))
            assertEquals("$root/repo", auto("$root/repo", scope))
            assertEquals("$root/projects", auto("$root/projects", scope))
            assertEquals("/private/projects", auto("/private/projects", scope))
        }
        assertEquals(root, auto(root, "remote:server"))
        assertEquals(root, ProjectCheckpoints.pathOf("file://$root/"))
    }

    @Test
    fun existingSnapshotFormatRemainsCompatible() {
        val original = json.decodeFromString<CheckpointSummary>(
            """{"id":"old-snapshot","chat_id":"chat","kind":"pre-restore"}"""
        )
        assertEquals("old-snapshot", original.id)
        assertEquals("chat", original.chatId)
        assertNull(original.storageScope)
        val bound = original.copy(storageScope = "local:test:termux:true:1:2")
        assertEquals(original, json.decodeFromString<CheckpointSummary>(json.encodeToString(CheckpointSummary.serializer(), bound)))
        assertFalse(json.encodeToString(CheckpointSummary.serializer(), bound).contains("local:test"))
    }

    @Test
    fun storageIdentityCannotBeSuppliedByRemoteResponse() {
        val snapshot = json.decodeFromString<CheckpointSummary>(
            """{"id":"snapshot","storageScope":"remote:untrusted","storage_scope":"remote:untrusted"}"""
        )
        assertNull(snapshot.storageScope)
        assertEquals("local:bound", snapshot.copy(storageScope = "local:bound").storageScope)
    }

    @Test
    fun partialRestoreRetainsRealUndoIdentity() {
        val result = json.decodeFromString<CheckpointPreview>(
            """{"errors":["conflicting file"],"undo_id":"undo-snapshot"}"""
        )
        assertFalse(result.errors.isEmpty())
        assertEquals("undo-snapshot", result.undoId)
    }
}
