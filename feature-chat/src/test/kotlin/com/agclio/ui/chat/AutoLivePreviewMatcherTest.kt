package com.agclio.ui.chat

import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.ExecutionState
import com.agclio.domain.model.FileDiffEntry
import com.agclio.domain.model.MessageRole
import com.agclio.domain.model.StructuredBlock
import com.agclio.domain.model.ToolCall
import com.agclio.domain.model.ToolSemanticCategory
import com.agclio.domain.model.ToolType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AutoLivePreviewMatcherTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun resolveMessagePreview(message: ChatMessage, workspace: String) =
        resolveAutoLivePreview(ChatFeedItem.AssistantFooter(message).previewPaths, workspace)

    @Test
    fun typedCurrentPreviewPathsNeverReuseRawStaleDeletedOrFailedToolPaths() {
        fun change(id: String, path: String, status: String = "SUCCESS", kind: String = "modify") =
            com.agclio.domain.model.CanonicalToolFileChange("m", id, status,
                listOf(com.agclio.domain.model.CanonicalToolFilePath(path, kind)))
        val msg = ChatMessage(id = "m", conversationId = "chat", role = MessageRole.ASSISTANT, content = "done",
            structuredBlocks = listOf(StructuredBlock.FileDiff("old", entries = listOf(FileDiffEntry("old.html")))),
            nativeToolFileChanges = listOf(change("1", "first.html"), change("2", "gone.html", kind = "delete"),
                change("3", "failed.html", status = "FAILED"), change("4", "last.js")))
        assertEquals(listOf("first.html", "last.js"), modifiedPreviewPaths(msg))
        assertEquals(emptyList<String>(), modifiedPreviewPaths(msg.copy(nativeToolFileChanges = emptyList())))
        assertEquals(listOf("old.html"), modifiedPreviewPaths(msg.copy(nativeToolFileChanges = null)))
        assertEquals(listOf("first.html", "last.js"), modifiedPreviewPaths(msg.copy(structuredBlocks = emptyList())))
    }

    @Test
    fun footerHoldsOnlyEligiblePreviewCandidatesWithoutReadingFiles() {
        val message = ChatMessage(
            id = "footer", conversationId = "chat", role = MessageRole.ASSISTANT, content = "done",
            structuredBlocks = listOf(StructuredBlock.FileDiff(
                id = "diff", entries = listOf(FileDiffEntry(path = "src/index.html", changeType = "modify")),
            )),
        )
        val footer = ChatFeedItem.AssistantFooter(message)
        assertEquals(listOf("src/index.html"), footer.previewPaths)
        assertEquals(emptyList<String>(), footer.copy(message = message.copy(isReplyFragment = true)).previewPaths)
        assertEquals(emptyList<String>(), footer.copy(message = message.copy(content = "```live_preview\n```")).previewPaths)
        assertEquals(emptyList<String>(), footer.copy(message = message.copy(structuredBlocks = emptyList())).previewPaths)
    }

    @Test
    fun scopedPresentedPathCannotTriggerUnscopedAutoPreview() {
        val workspace = tempFolder.newFolder("presented")
        val page = File(workspace, "page.html").apply { writeText("<html></html>") }
        val artifact = StructuredBlock.ArtifactDelivery(id = "file", name = "page.html", uri = page.absolutePath)
        val row = ChatMessage(
            id = "m", conversationId = "chat", role = MessageRole.ASSISTANT, content = "",
            structuredBlocks = listOf(artifact.copy(requiresWorkspaceVerification = true)),
        )
        assertNull(resolveMessagePreview(row, workspace.absolutePath))
        assertNotNull(resolveMessagePreview(row.copy(structuredBlocks = listOf(artifact)), workspace.absolutePath))
    }

    @Test
    fun matchesDirectModifiedHtmlFromFileDiff() {
        val workspace = tempFolder.newFolder("demo_site")
        val page = File(workspace, "pricing.html").apply { writeText("<html><body>Pricing</body></html>") }
        val msg = ChatMessage(
            id = "m1",
            conversationId = "conv1",
            role = MessageRole.ASSISTANT,
            content = "已更新价格页样式。",
            structuredBlocks = listOf(
                StructuredBlock.FileDiff(
                    id = "d1",
                    entries = listOf(FileDiffEntry(path = "pricing.html", changeType = "modify"))
                )
            )
        )

        val match = resolveMessagePreview(msg, "file://${workspace.absolutePath}")
        assertNotNull(match)
        assertEquals(page.canonicalPath, match!!.htmlFilePath)
        assertEquals("pricing.html", match.title)
    }

    @Test
    fun matchesSiblingIndexHtmlWhenCssInSubfolderEdited() {
        val workspace = tempFolder.newFolder("landing")
        val index = File(workspace, "index.html").apply { writeText("<html><body>Home</body></html>") }
        val stylesDir = File(workspace, "styles").apply { mkdirs() }
        val css = File(stylesDir, "main.css").apply { writeText("body { color: #111; }") }

        val msg = ChatMessage(
            id = "m2",
            conversationId = "conv1",
            role = MessageRole.ASSISTANT,
            content = "已调整主样式表。",
            structuredBlocks = listOf(
                StructuredBlock.ToolExecution(
                    id = "t1",
                    status = ExecutionState.SUCCESS,
                    toolCallId = "tc1",
                    toolCall = ToolCall(
                        id = "tc1",
                        name = "edit_file",
                        toolType = ToolType.EDIT_FILE,
                        command = "edit styles/main.css",
                        status = "SUCCESS",
                        filePaths = listOf(css.absolutePath)
                    ),
                    category = ToolSemanticCategory.EDIT_FILE
                )
            )
        )

        val match = resolveMessagePreview(msg, workspace.absolutePath)
        assertNotNull(match)
        assertEquals(index.canonicalPath, match!!.htmlFilePath)
        assertEquals("landing/index.html", match.title)
        assertEquals(css.canonicalPath, match.triggerFilePath)
    }

    @Test
    fun matchesUniqueHtmlWhenNoIndexHtmlExists() {
        val workspace = tempFolder.newFolder("prototype")
        val dashboard = File(workspace, "dashboard.html").apply { writeText("<html><body>Dash</body></html>") }
        val script = File(workspace, "app.js").apply { writeText("console.log('ok');") }

        val msg = ChatMessage(
            id = "m3",
            conversationId = "conv1",
            role = MessageRole.ASSISTANT,
            content = "已更新脚本逻辑。",
            toolCalls = listOf(
                ToolCall(
                    id = "tc2",
                    name = "write_file",
                    toolType = ToolType.EDIT_FILE,
                    command = "write app.js",
                    status = "SUCCESS",
                    filePaths = listOf(script.absolutePath)
                )
            )
        )

        val match = resolveMessagePreview(msg, workspace.absolutePath)
        assertNotNull(match)
        assertEquals(dashboard.canonicalPath, match!!.htmlFilePath)
        assertEquals("dashboard.html", match.title)
    }

    @Test
    fun ignoresDeletedFilesAndMultipleAmbiguousHtmlSiblings() {
        val workspace = tempFolder.newFolder("multi")
        File(workspace, "a.html").writeText("<html>A</html>")
        File(workspace, "b.html").writeText("<html>B</html>")
        val js = File(workspace, "app.js").apply { writeText("console.log(1);") }
        val deleted = File(workspace, "old.html").apply { writeText("<html>Old</html>") }

        val msg = ChatMessage(
            id = "m4",
            conversationId = "conv1",
            role = MessageRole.ASSISTANT,
            content = "清理旧页面并更新脚本。",
            structuredBlocks = listOf(
                StructuredBlock.FileDiff(
                    id = "d2",
                    entries = listOf(
                        FileDiffEntry(path = deleted.absolutePath, changeType = "delete"),
                        FileDiffEntry(path = js.absolutePath, changeType = "modify")
                    )
                )
            )
        )

        val match = resolveMessagePreview(msg, workspace.absolutePath)
        assertNull(match)
    }

    @Test
    fun skipsWhenMessageAlreadyContainsExplicitLivePreviewFence() {
        val workspace = tempFolder.newFolder("explicit")
        File(workspace, "index.html").writeText("<html><body>Hi</body></html>")
        val msg = ChatMessage(
            id = "m5",
            conversationId = "conv1",
            role = MessageRole.ASSISTANT,
            content = "预览如下：\n```live_preview\nfile: ${workspace.absolutePath}/index.html\n```",
            structuredBlocks = listOf(
                StructuredBlock.FileDiff(
                    id = "d3",
                    entries = listOf(FileDiffEntry(path = "index.html", changeType = "modify"))
                )
            )
        )

        assertNull(resolveMessagePreview(msg, workspace.absolutePath))
    }

    @Test
    fun prefersLatestDirectHtmlOverEarlierCss() {
        val workspace = tempFolder.newFolder("order")
        File(workspace, "index.html").writeText("<html>Index</html>")
        val sub = File(workspace, "preview.html").apply { writeText("<html>Preview</html>") }
        File(workspace, "style.css").writeText("body {}")

        val msg = ChatMessage(
            id = "m6",
            conversationId = "conv1",
            role = MessageRole.ASSISTANT,
            content = "同时改了样式和预览页。",
            structuredBlocks = listOf(
                StructuredBlock.FileDiff(
                    id = "d4",
                    entries = listOf(
                        FileDiffEntry(path = "style.css", changeType = "modify"),
                        FileDiffEntry(path = "index.html", changeType = "modify"),
                        FileDiffEntry(path = "preview.html", changeType = "modify")
                    )
                )
            )
        )

        val match = resolveMessagePreview(msg, workspace.absolutePath)
        assertNotNull(match)
        assertEquals(sub.canonicalPath, match!!.htmlFilePath)
        assertEquals("preview.html", match.title)
    }
}
