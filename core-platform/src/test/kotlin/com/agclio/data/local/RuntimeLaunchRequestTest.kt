package com.agclio.data.local

import org.junit.Assert.*
import org.junit.Test

class RuntimeLaunchRequestTest {
    @Test fun requestRejectsInvalidEnvironmentAndDirectory() {
        assertTrue(runCatching { RuntimeLaunchRequest(listOf("sh"), environment = mapOf("A=B" to "x")) }.isFailure)
        assertTrue(runCatching { RuntimeLaunchRequest(listOf("sh"), "relative") }.isFailure)
        assertEquals("first\nsecond", RuntimeLaunchRequest(listOf("sh"), "/workspace",
            mapOf("TOKEN" to "first\nsecond")).environment["TOKEN"])
        assertEquals(RuntimeLibc.MUSL, LinuxTerminalRuntime.ALPINE.libc)
        assertEquals(RuntimeLibc.GLIBC, LinuxTerminalRuntime.DEBIAN.libc)
    }

    @Test fun sharedToolUserEnvRedirectsReadOnlyNodeAndPythonInstalls() {
        val mounted = SharedTools.Binding(
            mounts = listOf(
                SharedTools.Mount("/host/node", "/opt/agclio/tools/node"),
                SharedTools.Mount("/host/python", "/opt/agclio/tools/python"),
            )
        )
        val env = LinuxEnvironmentManager.sharedToolUserEnv(mounted)
        assertEquals("/root/.npm-global", env["NPM_CONFIG_PREFIX"])
        assertEquals("/root/.local", env["PYTHONUSERBASE"])
        assertNull(env["PIP_USER"])

        val portableNode = SharedTools.Binding(
            mounts = emptyList(),
            privateTools = mapOf(SharedTool.NODE to "/opt/agclio/kernel-tools/node/v24.11.0"),
        )
        assertEquals(mapOf("NPM_CONFIG_PREFIX" to "/root/.npm-global"),
            LinuxEnvironmentManager.sharedToolUserEnv(portableNode))

        val nativeOnly = SharedTools.Binding(
            mounts = emptyList(),
            nativeTools = mapOf(SharedTool.NODE to "/usr/bin/node", SharedTool.PYTHON to "/usr/bin/python3"),
        )
        assertTrue(LinuxEnvironmentManager.sharedToolUserEnv(nativeOnly).isEmpty())
    }
}
