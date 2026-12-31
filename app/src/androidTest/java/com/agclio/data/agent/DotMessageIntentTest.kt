package com.agclio.data.agent

import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DotMessageIntentTest {
    @Test fun roomTargetsHaveIndependentPendingIntentIdentityAndExactRoom() {
        val a = Intent().also { ChatRunNotification.bindDotRoom(it, "room-a") }
        val b = Intent().also { ChatRunNotification.bindDotRoom(it, "room-b") }
        assertFalse(a.filterEquals(b))
        assertEquals("room-a", ChatRunNotification.dotRoomTarget(a))
        assertEquals("room-b", ChatRunNotification.dotRoomTarget(b))
        b.putExtra(ChatRunNotification.EXTRA_DOT_ROOM, "room-a")
        assertNull(ChatRunNotification.dotRoomTarget(b))
        assertNull(ChatRunNotification.dotRoomTarget(Intent(ChatRunNotification.OPEN_ACTION)))
    }
}
