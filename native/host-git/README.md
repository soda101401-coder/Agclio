# APK-local checkpoint Git

The independent executable is Git v2.56.1 (official pin in the native executor lock, GPLv2-only).
This is a local Git object/index/checkpoint tool, also used for narrowly scoped raw committed blobs and object reachability of ordinary physical shared repositories. It is not the shared project's working-tree mutation, network Git or gh.
The host's shared component store still holds Linux portable artifacts for the guest.
Do not run portable GLIBC/MUSL or Termux-prefix executables in Android Native mode.

The existing native bundle builds and verifies the ARM64 Bionic PIE at
`app/build/host-git/jniLibs/arm64-v8a/libagclio_git.so` and packages it as an
APK-owned executable in the installed `nativeLibraryDir`. No executable is copied to
app-private writable storage, and explicit subprocesses of Git use its kernel
`/proc/self/exe` identity rather than looking for a writable PATH alias.
The NDK build lacks pthread cancellation; use upstream NO_PTHREADS and no optional
Rust-only, cURL, TLS, XML, i18n or extra script-tool dependencies. This build cannot
replace an actual HTTP/SSH Git client, credential helper or gh.

## Build and reproduce

```sh
cargo xtask native-executors build --component host-git --ndk "$ANDROID_NDK_HOME"
```

The native builder also emits `host-git-source.tar.gz` containing the precise
Git upstream source archive, patch, COPYing and real build script. The identical source
archive travels alongside APK output and formal releases, not inside the APK.
To rebuild from it, unpack this archive, extract `git-upstream.tar.gz`, apply
`patches/0001-android-native-self-exec.patch` in the resulting Git source tree,
and execute `sh build.sh "$PWD/git" "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin"`.
No third-party version/library may be silently substituted.

Run the isolated `core-platform/src/test/resources/linux/guest-host-git-probe.sh`
against the actual built executable on its supported Android app-UID/ARM64 host
through the existing authorized runtime test harness. It clears PATH and exercises
index/tree/commit/ref, content read and gc self-exec. A Linux-host build of the same
source and patch can verify the local Git contract, but does not establish that the
Android Bionic executable runs. No network/credential behavior is asserted.
