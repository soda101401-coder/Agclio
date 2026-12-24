package ai.antigem.data.local

import java.io.File
import ai.antigem.data.local.SharedTools.Binding

/** Historic host-copy fixture only; production inventory/PATH are Rust-owned. */
internal fun SharedTools.binding(root: File, distro: LinuxTerminalRuntime, policy: LinuxExecPolicy,
    nativeTools: Map<SharedTool, String> = emptyMap(), guestRoot: File? = null): Binding {
    if (distro.libc != RuntimeLibc.GLIBC) return Binding(emptyList(), nativeTools = nativeTools)
    val localTools = guestRoot?.let { root -> SharedTool.entries.mapNotNull { tool ->
        localPortableRelease(root,tool)?.let { tool to "/opt/agclio/kernel-tools/${tool.id}/${it.name}" }
    }.toMap() }.orEmpty()
    val sdk = guestRoot?.let(SharedAndroidSdk::localLayout)
    return Binding(emptyList(), sdk = sdk, privateTools = localTools, nativeTools = nativeTools)
}
