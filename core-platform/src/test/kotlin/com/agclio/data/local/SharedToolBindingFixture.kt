package com.agclio.data.local

import java.io.File
import com.agclio.data.local.SharedTools.Binding

/** Historic host-copy fixture only; production inventory/PATH are Rust-owned. */
internal fun SharedTools.binding(root: File, distro: LinuxTerminalRuntime, policy: LinuxExecPolicy,
    nativeTools: Map<SharedTool, String> = emptyMap(), guestRoot: File? = null): Binding {
    if (distro.libc != RuntimeLibc.GLIBC) return Binding(emptyList(), nativeTools = nativeTools)
    val localTools = guestRoot?.let { guest -> SharedTool.entries.mapNotNull { tool ->
        localPortableRelease(guest, tool, root)?.let { tool to "/opt/agclio/kernel-tools/${tool.id}/${it.name}" }
    }.toMap() }.orEmpty()
    val sdk = guestRoot?.let { SharedAndroidSdk.localLayout(it, root) }
    val mounts = if (sdk != null) sdk.mounts else emptyList()
    return Binding(mounts, sdk = sdk, privateTools = localTools, nativeTools = nativeTools)
}
