package com.agclio.core.video

import com.agclio.data.backup.remote.RemoteBackupItem
import com.agclio.data.backup.remote.RemoteBackupProfile
import org.junit.Assert.*
import org.junit.Test

class VideoRemoteDraftSelectionTest {
    @Test fun duplicateNamesRetainNativeIdentityAndDeleteOnlySelectedRow() {
        val profile = RemoteBackupProfile(endpoint = "https://one.invalid", bucket = "backups",
            usernameOrAccessKey = "fixture-access", passwordOrSecretKey = "fixture-secret")
        val sameName = "vstudio_plan_full.agclio-video.zip.agclbk"
        val a = RemoteBackupItem(sameName, 100, 10, "id-a")
        val b = RemoteBackupItem(sameName, 100, 10, "id-b")
        val first = VideoDraftCloudSync.RemoteDraftItem(a, "plan", "full", profile)
        val selected = VideoDraftCloudSync.RemoteDraftItem(b, "plan", "full", profile)
        assertSame(b, selected.itemFor(profile.copy()))
        assertNotEquals(first.remoteId, selected.remoteId)
        assertEquals(listOf(first), listOf(first, selected).filterNot { it.sameSelection(selected) })
        assertFalse(selected.toString().contains("fixture-secret"))

        val changed = profile.copy(endpoint = "https://two.invalid")
        val switched = VideoDraftCloudSync.RemoteDraftItem(b, "plan", "full", changed)
        assertFalse(switched.sameSelection(selected))
        assertTrue(runCatching { selected.itemFor(changed) }.isFailure)
        assertTrue(runCatching { selected.itemFor(profile.copy(passwordOrSecretKey="other")) }.isFailure)
    }
}
