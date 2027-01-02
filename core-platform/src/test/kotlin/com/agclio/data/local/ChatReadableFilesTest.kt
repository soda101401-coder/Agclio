package com.agclio.data.local

import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class ChatReadableFilesTest {
    @Test fun onlyReadableUserFilesBelowDeclaredRoots() {
        val temp = Files.createTempDirectory("chat-files").toFile()
        try {
            val files = temp.resolve("files").apply { mkdirs() }
            val cache = temp.resolve("cache").apply { mkdirs() }
            fun readable(f: File) = isChatDirectFile(f, files, cache)
            val doc = files.resolve("chat_attachments/blobs/doc.pdf").apply { parentFile.mkdirs(); writeText("file") }
            assertTrue(readable(doc))
            assertTrue(readable(cache.resolve("claude-attachments/f/a.kt").apply { parentFile.mkdirs(); writeText("code") }))
            assertTrue(readable(cache.resolve("web-preview/browser-1.png").apply { parentFile.mkdirs(); writeText("png") }))
            assertFalse(readable(files.resolve("agent-data/profile").apply { parentFile.mkdirs(); writeText("private") }))
            assertFalse(readable(cache.resolve("config").apply { writeText("private") }))
            assertFalse(readable(files.resolve("chat_attachments/messages/record.json").apply { parentFile.mkdirs(); writeText("{}") }))
            assertFalse(readable(doc.parentFile))
            assertFalse(readable(File(doc.parentFile, "../blobs/doc.pdf")))
            val link = doc.parentFile.resolve("redirect")
            Files.createSymbolicLink(link.toPath(), files.resolve("agent-data/profile").toPath())
            assertFalse(readable(link))
        } finally { temp.deleteRecursively() }
    }
    @Test fun phoneDocumentsRequireAReadableLocationOrPicker() {
        val temp = Files.createTempDirectory("chat-phone").toFile()
        try {
            val storage = temp.resolve("storage").apply { mkdirs() }
            val alias = temp.resolve("sdcard")
            Files.createSymbolicLink(alias.toPath(), storage.toPath())
            val file = storage.resolve("A B.txt").apply { writeText("sample") }
            assertEquals(file.path, chatPhoneFile(file, storage, alias))
            assertEquals(file.path, chatPhoneFile(alias.resolve("A B.txt"), storage, alias))
            assertNull(chatPhoneFile(temp.resolve("storage-copy/A B.txt"), storage, alias))
            val unavailable = assertThrows(ChatDocumentRequired::class.java) {
                chatPhoneFile(storage.resolve("gone.pdf"), storage, alias)
            }
            assertEquals(storage.resolve("gone.pdf").path, unavailable.phonePath)
            val link = storage.resolve("redirect")
            Files.createSymbolicLink(link.toPath(), temp.toPath())
            val redirected = assertThrows(ChatDocumentRequired::class.java) { chatPhoneFile(link, storage, alias) }
            assertNull(redirected.phonePath)
        } finally { temp.deleteRecursively() }
    }
    @Test fun agentPrimaryStorageLinksOpenActualPhoneFileOrExistingPicker() {
        val temp = Files.createTempDirectory("chat-primary").toFile().canonicalFile
        try {
            val public = temp.resolve("storage").apply { mkdir() }
            val output = public.resolve("Download/final clip.mp4").apply { parentFile.mkdirs(); writeText("sample") }
            val guest = "/mnt/android/sdcard/Download/final clip.mp4"
            val mapping = PrimaryStorageMapping(public)
            assertEquals(output.path, chatPrimaryStorageFile(guest, mapping))
            assertEquals(output.parentFile.path, chatPrimaryStorageFile("/mnt/android/sdcard/Download", mapping))
            assertNull(assertThrows(ChatDocumentRequired::class.java) { chatPrimaryStorageFile(guest, null) }.phonePath)
            Files.createSymbolicLink(public.resolve("escape").toPath(), temp.toPath())
            assertNull(assertThrows(ChatDocumentRequired::class.java) {
                chatPrimaryStorageFile("/mnt/android/sdcard/escape", mapping)
            }.phonePath)
            Files.delete(public.resolve("escape").toPath())
            output.delete()
            assertEquals(output.path, assertThrows(ChatDocumentRequired::class.java) {
                chatPrimaryStorageFile(guest, mapping)
            }.phonePath)
        } finally { temp.deleteRecursively() }
    }
}
