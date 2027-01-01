package com.agclio.data.local

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NativeServiceInventoryTest {
    @Test fun dshProjectsNativeOwnersWithoutTreatingBusyAsDead() {
        val inventory = JSONObject("""{
            "codex":{"instances":[]},
            "dsh":{"success":true,"instances":[
                {"runtimeId":"app:linux:debian","executionId":"run-a","generation":"g1","profile":"default","port":3000,"running":true,"reaped":false,"phase":"live"},
                {"runtimeId":"app:linux:ubuntu","running":false,"reaped":false},
                {"runtimeId":"app:linux:fedora","executionId":"run-b","generation":"g2","profile":"default","port":3001,"running":false,"reaped":false,"phase":"stopping"},
                {"runtimeId":"app:linux:arch","executionId":"run-c","generation":"g3","profile":"default","port":3002,"running":false,"reaped":true,"phase":"reaped"},
                {"runtimeId":"app:linux:alpine","executionId":"run-d","generation":"g4","profile":"default","port":3003,"running":false,"reaped":false,"phase":"failed"}
            ]}
        }""")
        val rows = NativeServiceInventoryReader.aggregated(inventory).filter { it.agent == RuntimeExecutionAgent.DSH }
        assertEquals(listOf(
            Triple("app:linux:debian", NativeServicePhase.LIVE, "run-a"),
            Triple("app:linux:ubuntu", NativeServicePhase.UNKNOWN, null),
            Triple("app:linux:fedora", NativeServicePhase.STOPPING, "run-b"),
            Triple("app:linux:arch", NativeServicePhase.REAPED, "run-c"),
            Triple("app:linux:alpine", NativeServicePhase.FAILED, "run-d"),
        ), rows.map { Triple(it.runtimeId, it.phase, it.sessionId) })
    }

    @Test fun dshDistinguishesEmptyInventoryFromUnavailableInventory() {
        fun dsh(source: String) = NativeServiceInventoryReader.aggregated(JSONObject(source))
            .single { it.agent == RuntimeExecutionAgent.DSH }
        assertEquals(NativeServicePhase.UNBOUND, dsh("""{"codex":{"instances":[]},"dsh":{"success":true,"instances":[]}}""").phase)
        assertEquals(NativeServicePhase.UNKNOWN, dsh("""{"codex":{"instances":[]},"dsh":{"success":false}}""").phase)
        assertEquals(NativeServicePhase.UNKNOWN, dsh("""{"codex":{"instances":[]}}""").phase)
        assertEquals(NativeServicePhase.UNKNOWN, dsh("""{"codex":{"instances":[]},"dsh":{"success":true,"instances":[{"runtimeId":null}]}}""").phase)
    }

    @Test fun claudeRetainsNativeRuntimeButNeverInventsOneForLegacyRows() {
        val inventory = JSONObject("""{"codex":{"instances":[]},"claude":{"success":true,"sessions":[
            {"id":"session-a","generation":12,"runtimeId":"app:linux:debian","profile":"default","live":true,"reaped":false,"stopping":false,"nativeInitialized":true,"pendingTurns":2,"exitCode":null},
            {"id":"session-b","generation":13,"runtimeId":null,"live":true,"nativeInitialized":false},
            {"id":"session-c","generation":14,"live":false,"reaped":true}
        ]}}""")
        val rows = NativeServiceInventoryReader.aggregated(inventory).filter { it.agent == RuntimeExecutionAgent.CLAUDE }
        assertEquals("app:linux:debian", rows[0].runtimeId)
        assertEquals(2, rows[0].pendingTurns)
        assertNull(rows[1].runtimeId)
        assertNull(rows[2].runtimeId)
    }
}
