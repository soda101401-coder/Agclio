package com.agclio.data.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GuestNodeLauncherViewTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun portableNodeUsesNativeResolvedStorePathInsteadOfGuestAbsoluteSymlink() {
        val executable = folder.newFile("node").also {
            it.writeText("#!/bin/sh\nexit 0\n")
            check(it.setExecutable(true))
        }
        val path = "/opt/agclio/kernel-tools/node/v26/bin/node"
        val runtime = "app:linux:one"
        val status = SharedTools.EnvToolStatus(runtime, "node", true, path, "v26", true, true,
            executable.absolutePath)
        val binding = SharedTools.Binding(emptyList())
        val view = SharedEnvironmentView(runtime, listOf(status), binding)
        assertEquals(path, GuestNodeLauncher.nodeFromEnvironmentView(view, listOf(path.substringBeforeLast('/'), "/usr/bin")))
        assertNull(GuestNodeLauncher.nodeFromEnvironmentView(view, listOf("/usr/bin")))
        assertNull(GuestNodeLauncher.nodeFromEnvironmentView(view.copy(runtimeId = "app:linux:two"),
            listOf(path.substringBeforeLast('/'))))
        executable.delete()
        assertNull(GuestNodeLauncher.nodeFromEnvironmentView(view, listOf(path.substringBeforeLast('/'))))
    }
}
