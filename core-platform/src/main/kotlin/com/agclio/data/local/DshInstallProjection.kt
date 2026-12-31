package com.agclio.data.local

/** The component task owns install progress; a daemon observation owns only
 * its lifecycle/inventory. In particular RUNNING/STOPPED cannot terminate an
 * accepted install, even while it is waiting for the daemon lifecycle lock. */
internal fun projectDshInstallStatus(
    observed: DshLocalRuntime.Status,
    install: DshLocalRuntime.InstallProgress?,
): DshLocalRuntime.Status {
    if (install == null || install.finished) return observed
    val sameRuntime = observed.runtimeId == install.runtimeId
    val ownerStatus = if (sameRuntime) observed else DshLocalRuntime.Status(runtimeId = install.runtimeId)
    return ownerStatus.copy(
        phase = DshLocalRuntime.Phase.INSTALLING,
        missingExecutable = false,
        error = null,
    )
}
