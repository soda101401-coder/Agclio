package com.agclio.ui.team

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class DotHistorySqliteTest {
    private fun withDirectory(test: (File) -> Unit) {
        val context=ApplicationProvider.getApplicationContext<Context>()
        val directory=File(context.cacheDir, "dot-offline-test-${java.util.UUID.randomUUID()}")
        directory.mkdirs()
        try { test(directory) } finally { directory.deleteRecursively() }
    }

    private fun upsert(id:String)=JSONObject().put("kind","upsert")
        .put("item",JSONObject().put("id",id).put("type","user").put("text",id))

    @Test fun pendingWriterAndSequenceSurviveReopenAndPartialAcknowledgement()=withDirectory { root ->
        val file=File(root,"threads/alpha.json")
        val writer=DotHistoryJournal(root).use { journal ->
            journal.stage(file,false,listOf(upsert("first"),upsert("second")))
            journal.capture(file,false).writer
        }
        DotHistoryJournal(root).use { journal ->
            val batch=journal.capture(file,false)
            assertEquals(writer,batch.writer)
            assertEquals(2,batch.changes.length())
            journal.stage(file,false,listOf(upsert("third")))
            val canonical=JSONArray().put(JSONObject().put("id","first"))
            val ack=journal.acknowledge(file,writer,1,canonical)!!
            assertTrue(ack.more)
            assertEquals(3,(ack.value as JSONArray).length())
        }
        DotHistoryJournal(root).use { journal ->
            val pending=journal.capture(file,false)
            assertEquals(writer,pending.writer)
            assertEquals(2,pending.changes.length())
            assertEquals(2L,pending.changes.getJSONObject(0).getLong("seq"))
            assertEquals(3L,pending.changes.getJSONObject(1).getLong("seq"))
        }
    }

    @Test fun legacyBackupIsNeverReimportedAndRoomDeleteCannotResurrect()=withDirectory { root ->
        val file=File(root,"threads/alpha.json").apply { parentFile!!.mkdirs() }
        val legacy="""[{"id":"old","type":"user"}]"""
        file.writeText(legacy)
        DotHistoryJournal(root).use { journal ->
            val capture=journal.capture(file,false)
            assertEquals("import",capture.changes.getJSONObject(0).getString("kind"))
            journal.acknowledge(file,capture.writer,1,JSONArray())
            assertEquals(legacy,file.readText())
        }
        DotHistoryJournal(root).use { journal ->
            assertEquals(0,(journal.cached(file) as JSONArray).length())
            journal.acceptRoomDeletion(File(root,"threads_index.json"),
                JSONObject().put("deletedRoomIds",JSONArray().put("alpha")).put("threads",JSONArray()),file)
            assertFalse(file.exists())
            journal.stage(file,false,listOf(upsert("stale")))
        }
        DotHistoryJournal(root).use { journal ->
            assertEquals(0,(journal.cached(file) as JSONArray).length())
            assertEquals(0,journal.capture(file,false).changes.length())
            assertEquals("alpha",(journal.cached(File(root,"threads_index.json")) as JSONObject)
                .getJSONArray("deletedRoomIds").getString(0))
        }
    }
}
