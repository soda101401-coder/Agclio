package ai.antigem.data.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptExpansionTest {
    private val catalogue = mutableListOf<CustomSlashCommand>()
    private fun expand(text: String, native: List<String> = emptyList()) =
        PromptExpansion.expand(text, native, findCommand = { name -> catalogue.firstOrNull { it.name.equals(name, true) } })


    @Test fun customCommandExpandsAndCollapsesBack() {
        catalogue.add(CustomSlashCommand("review", expansion = "Review the diff carefully."))
        val sent = expand("/review then summarize")
        assertTrue(sent.contains("Review the diff carefully."))
        assertEquals("/review then summarize", PromptExpansion.collapse(sent))
    }

    @Test fun argumentsAreConsumedAndShownWithTheCommand() {
        catalogue.add(CustomSlashCommand("fix", expansion = "Fix this bug: \$ARGUMENTS"))
        val sent = expand("please /fix the \"login\" <crash>")
        assertTrue(sent.contains("Fix this bug: the \"login\" <crash>"))
        assertEquals("please /fix the \"login\" <crash>", PromptExpansion.collapse(sent))
    }

    @Test fun compactTemplateKeepsRuntimeAndFileFormats() {
        val template = ai.antigem.data.context.GlobalContext.defaultBuiltInTemplate()
        assertTrue(template.length < 400)
        listOf("{{runtime_notes}}", ".png", ".mp4", "[file]", "question tool", "pnpm", "package-lock.json")
            .forEach { assertTrue(template.contains(it)) }
    }

    @Test fun scopedLegacyRulesStayOutOfEveryMessage() {
        val gc = ai.antigem.data.context.GlobalContext
        val entry = ai.antigem.data.context.GlobalContext.Entry(
            title = "legacy", text = "project-only", everyMessage = true, workspaceUri = "/tmp/legacy"
        )
        gc.upsert(entry)
        try {
            assertEquals(null, gc.everyMessageBody(workspaceUri = entry.workspaceUri))
        } finally { gc.delete(entry.id) }
    }

    @Test fun contextPreparationDoesNotMarkDeliveryAndKeepsUserText() {
        val gc = ai.antigem.data.context.GlobalContext
        val entry = ai.antigem.data.context.GlobalContext.Entry(title = "test rule", text = "public test instruction")
        val every = ai.antigem.data.context.GlobalContext.Entry(title = "every turn", text = "standing test instruction", everyMessage = true)
        val key = "test-context:" + java.util.UUID.randomUUID()
        gc.upsert(entry)
        gc.upsert(every)
        try {
            val (prompt, fp) = gc.prepare(key, true, "hello", includeBuiltIn = false)
            assertTrue(prompt.contains(entry.text))
            assertTrue(prompt.contains(every.text))
            assertTrue(!prompt.contains("Share one absolute path"))
            assertEquals("hello", PromptExpansion.collapse(prompt))
            assertEquals(fp, gc.prepare(key, true, "hello", includeBuiltIn = false).second)
            gc.markSent(key, checkNotNull(fp))
            val next = gc.prepare(key, true, "next", includeBuiltIn = false)
            assertEquals(null, next.second)
            assertTrue(!next.first.contains(entry.text))
            assertTrue(next.first.contains(every.text))
            gc.upsert(entry.copy(text = "updated test instruction"))
            assertTrue(gc.prepare(key, true, "next", includeBuiltIn = false).first.contains("updated test instruction"))
        } finally {
            gc.delete(entry.id)
            gc.delete(every.id)
            gc.forget(key)
        }
    }

    @Test fun withdrawingLastFirstMessageInstructionIsAcknowledgedOnce() {
        val gc = ai.antigem.data.context.GlobalContext
        val key = "withdraw-test:" + java.util.UUID.randomUUID()
        val entry = ai.antigem.data.context.GlobalContext.Entry(title = "temporary", text = "temporary app rule")
        gc.upsert(entry)
        try {
            val before = checkNotNull(gc.prepare(key, true, "hello", includeBuiltIn = false).second)
            gc.markAccepted(key, before, includeBuiltIn = false)
            gc.delete(entry.id)
            val withdrawn = gc.prepare(key, true, "next", includeBuiltIn = false)
            assertTrue(withdrawn.first.contains("Agclio app context cleared"))
            assertEquals("next", PromptExpansion.collapse(withdrawn.first))
            assertTrue(!withdrawn.first.contains(entry.text))
            val revision = checkNotNull(withdrawn.second)
            assertEquals(revision, gc.prepare(key, true, "next", includeBuiltIn = false).second)
            gc.markAccepted(key, revision, includeBuiltIn = false)
            assertEquals(null, gc.prepare(key, true, "next", includeBuiltIn = false).second)
        } finally { gc.delete(entry.id); gc.forget(key) }
    }

    @Test fun outdatedReceiptCannotMarkNewInstructionsDelivered() {
        val gc = ai.antigem.data.context.GlobalContext
        val entry = ai.antigem.data.context.GlobalContext.Entry(title = "receipt", text = "old receipt")
        val key = "receipt-test:" + java.util.UUID.randomUUID()
        gc.upsert(entry)
        try {
            val old = checkNotNull(gc.prepare(key, true, "first", includeBuiltIn = false).second)
            gc.upsert(entry.copy(text = "new receipt"))
            gc.markAccepted(key, old, includeBuiltIn = false)
            val current = gc.prepare(key, true, "next", includeBuiltIn = false)
            assertTrue(current.first.contains("new receipt"))
            gc.markAccepted(key, checkNotNull(current.second), includeBuiltIn = false)
            assertEquals(null, gc.prepare(key, true, "next", includeBuiltIn = false).second)
        } finally { gc.delete(entry.id); gc.forget(key) }
    }

    @Test fun nativeInstructionsAreNotInjectedIntoAppMessages() {
        val gc = ai.antigem.data.context.GlobalContext
        val native = ai.antigem.data.context.GlobalContext.Entry(title = "native", text = "native-file-only-test", nativeOnly = true)
        gc.upsert(native)
        try {
            assertTrue(gc.nativeEntries().any { it.id == native.id })
            assertTrue(!gc.prepare("native-only-test", false, "hello", includeBuiltIn = false).first.contains(native.text))
        } finally { gc.delete(native.id) }
    }

    @Test fun unknownCommandsAndPathsAreLeftAlone() {
        catalogue.add(CustomSlashCommand("usr", expansion = "x"))
        listOf("/compact", "see /usr/bin", "a/usr").forEach { assertEquals(it, expand(it)) }
    }
    @Test fun advertisedNativeCommandKeepsOriginalArgumentsDespiteCustomCollision() {
        catalogue.add(CustomSlashCommand("compact", expansion = "custom compact"))
        catalogue.add(CustomSlashCommand("fix", expansion = "custom fix: \$ARGUMENTS"))
        val text = "/compact /fix keep these arguments"
        assertEquals(text, expand(text, listOf("compact")))
        assertEquals(text, expand(text, listOf("/compact")))
        assertEquals("/COMPACT /fix keep these arguments", expand("/COMPACT /fix keep these arguments", listOf("/compact")))
        assertTrue(expand("/fix login", listOf("compact")).contains("custom fix: login"))
    }

}
