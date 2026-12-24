package ai.antigem.data.files

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceFolderProjectionTest {
    private val directoryBody = JSONObject("""
        {
          "currentPath": "/projects/work",
          "parentPath": "/projects",
          "homePath": "/projects",
          "items": [
            {"name":"folder","path":"/projects/work/folder","isDir":true},
            {"name":"file","path":"/projects/work/file","isDir":false}
          ]
        }
    """.trimIndent())

    @Test fun pickerUsesAuthoritativeDirectoriesWhenPresent() {
        val listing = FileExplorerApi.decodeListing(JSONObject("""
            {"currentPath":"/projects/work", "parentPath":"/projects", "homePath":"/projects",
             "directories":[{"name":"a git folder","path":"/projects/work/a git folder"}],
             "items":[{"name":"not selected","path":"/projects/work/not selected","isDir":true}]}
        """.trimIndent()), workspacePicker = true)
        assertEquals("/projects/work", listing.path)
        assertEquals("/projects", listing.parent)
        assertEquals("/projects", listing.home)
        assertEquals("/projects/work/a git folder", listing.entries.single().path)
        assertTrue(listing.entries.single().isDir)
    }

    @Test fun pickerFiltersFilesWhenBridgeReturnsOnlyItems() {
        val listing = FileExplorerApi.decodeListing(directoryBody, workspacePicker = true)
        assertEquals(listOf("folder"), listing.entries.map { it.name })
    }

    @Test fun fileExplorerKeepsFilesAndWireOrdering() {
        val listing = FileExplorerApi.decodeListing(directoryBody, workspacePicker = false)
        assertEquals(listOf("folder", "file"), listing.entries.map { it.name })
    }
}
