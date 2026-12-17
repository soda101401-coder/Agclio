# Optional Root Linux companion

Root Linux is for already-rooted devices and is separate from independent Linux, Termux, and Agent execution. The Agclio APK does not request Root and includes no privileged driver. Onboarding lists the Root-only option without probing; it opens setup only when there is a trusted companion on the same Android profile.

## Client boundary

The Linux settings row opens only the setup screen of the expected separately installed companion package. Agclio checks the signing identity, different application UID, and signature-only permission owned by the companion. Opening setup is not permission and is not a session-start receipt. The setup intent carries no shell commands, paths, files, or environment variables. Existing rootless runtimes and their data are unchanged.

An actual companion must authenticate the caller independently and record a fresh user approval inside its own UI for one registered instance and generation. It must keep its files and authority separate from Agclio, other runtimes, and Agents. Revocation blocks starts, but the owner still cleans up its previously owned session.

## Lifecycle contract

The separate `:root-terminal-contract` module is pure Kotlin and is not an Agclio runtime dependency. It persists pending start and stop states through a companion-provided compare-and-set store under an exclusive per-volume owner lock. Observations must match the exact operation or live receipt. Only positive proof that the owned process exited and its private mount is gone clears a pending record. Observing or restarting never dispatches another process.

The contract includes a private file-backed snapshot store and per-instance OS lock. Its JVM tests cover reopening and competing processes. The Android companion must confirm its app-private storage supports atomic publication and directory sync; failing that, it must not start a session. A concrete companion remains required for authenticated registration, an independently authorized fixed-operation driver, and a terminal running with an unprivileged identity. No endpoint may accept arbitrary privileged programs, paths, arguments, or environment variables. Keep the feature unavailable until those guarantees are implemented. Test missing and revoked permission as well as launch, reopen, cancellation and cleanup on an already-rooted test device before calling the runtime usable.

On an explicit local open, current authorization is checked before observing an existing session. The lifecycle returns the existing receipt only after the driver confirms the same running process and private mount; it never starts a second worker on unconfirmed, starting, or stopping state. The concrete companion must validate the same receipt when attaching its terminal.

## Community references

[Tessera's chroot backend](https://github.com/daryan044/tessera-linux/blob/v0.9.0/app/src/main/java/com/daryan/tessera/container/ChrootBackend.kt) demonstrates a separate opt-in rooted option and private mount layout. [Chroot-Distro's session registry](https://github.com/sabamdarif/chroot-distro/blob/v3.4.3/src/chroot_distro/helpers/session_registry.py) and [stop logic](https://github.com/sabamdarif/chroot-distro/blob/v3.4.3/src/chroot_distro/helpers/session_stop.py) track process identity and reconcile cleanup. The contract uses those design ideas; it does not import or execute their scripts or the former Agclio Root launcher.

## Optional companion source

The companion is excluded from normal Agclio builds. The release operator may opt into the separate module with `-PincludeRootUbuntuCompanion=true`; use the installed Agclio release certificate and the same release signing variables. It does not share the main app's UID and is not included in its APK or automatic release job.

The main App shares its identity only when explicitly opening this component. The companion checks the package and UID supplied by Android, the Android profile and the signature. It ignores intent data. The actual local Start button asks the existing Root manager; Linux permission probes never run just from looking at the list. The companion does not expose an Agent command or a Binder method.

The native ARM64 target validates Canonical's pinned 24.04.5 Ubuntu Base, accepts only its own fixed operations and assigns the worker a private PID and mount namespace. The ordinary guest uses a dedicated non-Root UID, no retained capabilities and no host directory mounts. Supervisor-only READY and CLEAN frames identify the exact worker and are never interpreted from guest PTY output. Unknown owner state is not reclaimed automatically.

The companion still requires a separately authorized build and an already-rooted ARM64 phone check of permission denial, install, terminal, exit and reopen before distributing it. No hidden fallback uses the ordinary Linux executors or changes their data.
