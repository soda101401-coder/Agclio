# PRoot candidate acceptance (manual, not executed by builds)

The ARM64 APK uses the locked PRoot source bundle. The old deb extraction
builder has been retired; historical deb comparisons use their original checkout.

After explicit authorization, use a **new external output** for each build:
```sh
python3 scripts/build-proot-source.py /absolute/experiments/upstream --ndk "$ANDROID_NDK_HOME" --profile upstream
python3 scripts/build-proot-source.py /absolute/experiments/enhanced --ndk "$ANDROID_NDK_HOME" --profile enhanced
python3 scripts/build-proot-source.py /absolute/experiments/enhanced-hardlink --ndk "$ANDROID_NDK_HOME" --profile enhanced-hardlink
python3 scripts/build-proot-source.py /absolute/experiments/hardlink-review --ndk "$ANDROID_NDK_HOME" --profile hardlink-review
python3 scripts/build-proot-source.py /absolute/experiments/socket-review --ndk "$ANDROID_NDK_HOME" --profile socket-review
python3 scripts/build-proot-source.py /absolute/experiments/legacy --ndk "$ANDROID_NDK_HOME" --profile legacy-upstream
python3 scripts/build-proot-source.py /absolute/experiments/p0002 --ndk "$ANDROID_NDK_HOME" --profile selected --patch 0002
python3 scripts/build-proot-source.py /absolute/experiments/combined --ndk "$ANDROID_NDK_HOME" --profile combined
python3 scripts/build-proot-source.py /absolute/experiments/l2s --ndk "$ANDROID_NDK_HOME" --profile hardlink
```

Use --archives to point at a local directory containing the exact locked
archive names; do not download anything in local mode. Repeat each profile
in two independent work directories, with matching NDK and host tools;
compare all four ELF hashes and retain provenance. Do not infer reproducibility
from SOURCE_DATE_EPOCH alone. "upstream" now pins Termux commit c0b2d098469a64a88c0a7e240b1a1dc252988cdb (2026-11-24), no local PRoot patches. The enhanced, enhanced-hardlink, hardlink-review and socket-review profiles also use c0b2d09. The legacy-upstream/selected/combined/hardlink profiles use the separately locked 52d65a4dc140ca554d241a1438ddd4f6b00c9813 baseline. The shmem packaging adapter remains common. No legacy candidate is implicitly applied to the new tree. For the new source archive, verify the pinned Git tree (path, mode, link and blob content), then record its actual SHA-256 as source material; old archives retain their fixed SHA-256.

For each device trial: create a disposable rootfs (Ubuntu 24.04 first);
record rootfs digest and device/API/kernel/page size, exact four binary hashes,
origin (termux-deb or source), patches, flags, launcher identity and bindings.
Set host PROOT_LOADER, PROOT_TMP_DIR (existing private directory), and
LD_LIBRARY_PATH to that same candidate's files. Do not use a normal workspace,
active rootfs, or mix loaders/dependencies between versions. Preserve stdout,
stderr and real outer tracer exit status. On timeout use the existing supervisor
to terminate the entire owned process tree; check for remaining children and
scratch resources. No automatic installation, launch, test, or promotion.

| Fixture | Observation |
| --- | --- |
| guest-process-probe.c (guest cc -pthread) | default, exit31, thread-exec, signal, helper-exit separately: outer exit expected 0/31/31/143/23; compare both seccomp modes |
| guest-filesystem-probe.c | raw errno, flags, missing paths, guest _apt UID/GID, chmod/ownership via independent Android host stat |
| guest-ipc-probe.c | individual available/unavailable, seal, maps, two linkat routes, named fallback, keyed cross-tracer separately |
| guest-hardlink-probe.sh | isolated disposable rootfs only; contents, inode/count, rename, tar extraction and concurrent behavior |
| guest-hardlink-boundary.c | separate caller-provisioned root and external bind dirs; host lstat independently, EXDEV, no existing files |

Fixtures are in core-platform/src/test/resources/linux. Guest compilers must
already be installed. Consult each fixture's argument contract before running.
0001 is experimental even with a successful compile; its transaction/lease
gaps prohibit activation in a shared rootfs or project. For 0004/0006 compare
without and with their opt-in environment variables; 0007 needs the optional
ashmem extension and actual fallback validation. Do not use a version string
or env var as proof that the binary includes the patch.

Result JSON per run (record real values, not example success):
```json
{
  "schema": "agclio-proot-acceptance-v1",
  "artifact_sha256": {},
  "provenance_sha256": null,
  "origin": "source",
  "profile": "combined",
  "patches": [],
  "device": {"api": null, "kernel": null, "page_size": null, "abi": "arm64-v8a"},
  "rootfs": {"distro": "ubuntu", "version": "24.04", "sha256": null},
  "runtime_flags": [],
  "checks": [{"fixture": "", "case": "", "status": "not-run", "exit_code": null,
              "errno": null, "stdout": "", "stderr": "", "host_effects": null, "resource_cleanup": null}],
  "decision": "not-accepted"
}
```

Allowed status: pass, fail, unavailable, not-run. No aggregation to accepted
unless the exact artifact set and required matrix have been reviewed. A
provenance file is build evidence, not authorization or a signature. Android system overview compares the installed four-file hashes against the packaged manifest; this is diagnostic evidence only. Formal promotion still requires a trusted separate acceptance record bound to the exact artifact set.
For APK copy verification call verify_elf.py with the matching role/SONAME and
APK positional argument for each file. Current Gradle uses extracted libraries;
stored/aligned packaging would require a separate zipalign check.

Independent bundle consistency: python3 scripts/verify-proot-bundle.py /absolute/experiments/combined (optionally --apk PATH). It compares the four ELF files, locked source/patch archives, material, profile, license hashes and source-lock digest. It always reports consistent-not-accepted, not authorization. The stable Termux deb path remains identified by packages.tsv and SHA256SUMS; compare its package digests against the stable script and retain trusted acquisition evidence. Do not rename a deb manifest into source provenance.

## Additional syscall candidates (0008–0009; selected only)

Reviewed against Termux PRoot 52d65a4dc140ca554d241a1438ddd4f6b00c9813 and DroidDeck a9e8a01bb6bb700d93edd1a5a53651ef73c4231f (0019, 0024, 0026, 0027, 0016, 0006). Upstream already reserves the low 336 GiB ARM64 address range and has child-event recovery; do not transplant DroidDeck's older fixed address layout or lost-fork patch. Its robust-list cache is not kernel robust-futex registration, and seccomp trap data alone is not a general filter provenance guarantee; neither is adopted. clone3 exit_signal decoding remains a separate audit item.

0008: existing normal and SIGSYS openat2 paths both silently discard resolve flags and truncate the input struct. Reject unsupported constraints, flags, modes and extended struct sizes instead of weakening them; preserve the existing translated openat path for supported requests. Deliberate conservative errno, not a full openat2 emulation or security boundary. 0009: absolute execveat with flags zero ignores dirfd as Linux does; reject nonzero flags rather than dropping AT_EMPTY_PATH or AT_SYMLINK_NOFOLLOW. Relative dirfd other than AT_FDCWD remains unsupported. No default profile change; test each alone before any combination with 0003/0004/0005. Verify no host path escape, raw errno, no file creation on rejected requests, successful absolute exec and unchanged process exit status. Compare accelerated and non-accelerated PRoot, glibc and musl. No build/test/activation performed.

## Child event classification (0010; selected only)

DroidDeck [0003](https://github.com/Droid-Deck/DroidDeck/blob/a9e8a01bb6bb700d93edd1a5a53651ef73c4231f/tools/proot/patches/0003-clone3-flags-read-guard.patch) and [0006](https://github.com/Droid-Deck/DroidDeck/blob/a9e8a01bb6bb700d93edd1a5a53651ef73c4231f/tools/proot/patches/0006-clone3-exit-signal.patch) guard clone3 flag reads and reconstruct legacy exit-signal bits. Fixed Termux PRoot already recovers lost child events (issues [397](https://github.com/termux/proot/issues/397) and [408](https://github.com/termux/proot/issues/408)); this candidate instead passes the kernel FORK/VFORK/CLONE event directly through new_child, pending registration and attach_child for nested ptrace option selection. Reads fixed-width clone3 flags with length/error checks and preserves the known VFORK property. Does not synthesize robust-futex state, strip additional flags or replace the existing PID recovery algorithm. Flags read failure retains only event-derived fallback, not proof of complete resource sharing. Validate guest-process-probe.c modes clone3-trace-fork and clone3-trace-clone with selective trace options; exit 77 means unavailable, not pass. Run existing regular fork/vfork/thread-exec cases, compare acceleration modes and lost-event devices, check no surviving tracees. Default profile unchanged; combined compatibility with 0002 not validated. No build or device test run. DroidDeck fast path remains separate research (issue [1980](https://github.com/Droid-Deck/DroidDeck/issues/1980)); no performance patch included.

## Proc magic links and thread identity (investigation; no runtime patch)

Compare Termux 52d65a4dc140ca554d241a1438ddd4f6b00c9813 src/path/{proc,canon,path}.c, src/syscall/{enter,exit}.c against DroidDeck a9e8a01bb6bb700d93edd1a5a53651ef73c4231f patches 0007/0028/0029/0027. Upstream uses the tracee TID for `/proc/self`, has no thread-self special case, and already normalizes `/proc/self/fd` bind aliases and notifies link2symlink on fd readlink. Do not regress those paths or blindly change all PID references to TGID; thread-specific descriptors and task paths need separate handling. `readlink_proc2` currently dispatches PATH1_IS_PREFIX; relative proc link targets bypass detranslate_path, so direct readlink and path traversal must be tested separately. `root` uses get_root(known_tracee), potentially exposing a host path in readback; resolving it to guest `/` also affects cross-tracee roots/binds. No security isolation claim.

Relevant reproductions: [OpenClaw #171385](https://github.com/openclaw/openclaw/issues/171385) namespace readlink/stat mismatch; [typescript-go #4718](https://github.com/microsoft/typescript-go/issues/4718) executable identity with l2s; [PRoot #418](https://github.com/proot-me/PRoot/issues/418) scandir/lstat mismatch. DroidDeck fchdir fast path is linked to its own binding and cwd assumptions; upstream already acknowledges multiple bind aliases; do not import without fd identity and rename/delete checks. Guest seccomp trap data is not universal filter provenance, and robust-list cache does not implement kernel owner-death recovery.

New manual `guest-proc-probe.c` (guest cc -pthread, pass absolute guest executable path): main/worker TID vs TGID symlink targets, self/status inode, pid namespace readlink vs stat/open/fstat, guest root link, executable inode. Record each output; nonzero includes unavailable, and zero is not full acceptance. Run plain, both acceleration modes and l2s separately; compare native baseline, verify `/dev/fd` and thread-self/fd, short readlink buffers, thread exec, known/unknown PID, multiple binds and namespace permissions in subsequent dedicated fixtures. No new candidate, build, runtime test or profile change in this audit.

## Current upstream integration

[Termux comparison](https://github.com/termux/proot/compare/52d65a4dc140ca554d241a1438ddd4f6b00c9813...c0b2d098469a64a88c0a7e240b1a1dc252988cdb): 46 upstream commits. In particular 4efb79f (namespace bindings), 4d8b3f3 (bubblewrap 0.12 fd mounts), 95286f9 (second pivot_root), 2d26e34 (removed bind source), d200dae/a52967c/0055b1f (long Unix sockets and rename), 48c903d (close syscall optimization), 4f19ecf (signal exit status). Upstream test notes include Android 14/15, not Agclio Android 17. The active source profile contains all these commits; no selection of individual old patches. Legacy 0001/0002/0003/0004/0006/0007/0008/0009/0010 require a fresh semantic rebase and acceptance before use; 0005 overlaps upstream socket implementation and must not be reapplied mechanically. In particular upstream user-space namespace emulation does not provide a kernel sandbox. Test Bubblewrap 0.12 FD mounts, pivot_root, long socket bind/connect/rename, Agent tool calls and cleanup before promoting any source artifact. Current packaged deb remains unchanged. No source build, archive download, or device test performed in this change.

## Rebased supplemental profiles (current upstream)

| Profile | Patches | Purpose |
| --- | --- | --- |
| upstream | none | Exact upstream control |
| enhanced | 0002, 0003, 0004, 0006, 0007, 0008, 0009, 0010, 0011 | Selected formal source build; not device accepted |
| hardlink-review | 0001 | Isolated scoped hardlink experiment |
| enhanced-hardlink | 0001 plus enhanced | Complete non-socket candidate, explicit opt-in experimental hardlinks |
| socket-review | 0005 | Archived comparison: redundant for reviewed Linux pathname semantics; not recommended |
| legacy-upstream / selected / combined / hardlink | legacy lock | Historical reproduction only |

0002 records the initial guest exit status and preserves upstream's tracer-wide fatal-signal exception. 0010 propagates actual child events through immediate and delayed registration without replacing namespace inheritance or lost-event recovery. 0008 preserves upstream IN_ROOT/fd tracking by default; AGCLIO_STRICT_OPENAT2 explicitly opts into conservative refusal of unsupported resolution, flags and struct size in both entry paths (not a sandbox). 0003, 0004, 0006, 0007 and 0009 preserve earlier activation conditions. 0001 is adapted to the new chain reader: require canonical non-overlapping root/backing, keep locks and binding-domain checks, reject backing paths outside the dedicated directory, and suppress automatic moved-chain scanning only in scoped mode. Preserve upstream repair behavior elsewhere. Transaction/crash/lifetime-lease constraints remain; never enable scoped hardlinks on a normal project/rootfs before acceptance. 0005 is retained for historical A/B comparison only, excluded from both enhanced profiles. Source review: upstream `read_sockaddr_un` skips abstract/unnamed addresses; `push_sockaddr_un` copies a translated pathname using zero-padding `strncpy`, so shorter paths have a NUL within `sun_path`. Android common kernel [`unix_mkname_bsd`, `unix_bind_bsd`, `unix_find_bsd`](https://android.googlesource.com/kernel/common/+/5eb4573ea63d0c83bf58fb7c243fc2c2b6966c02/net/unix/af_unix.c) normalize pathname lengths before bind/lookup; a full 108-byte pathname uses the same input length in either implementation. [unix(7)](https://www.man7.org/linux/man-pages/man7/unix.7.html) explicitly permits full struct length. The translated destination of sendto/sendmsg/sendmmsg follows the same pathname lookup; 0005 does not change long-path aliasing, pending bind or rename logic. No demonstrated independent compatibility gain, so prefer upstream. Reopen only for a reproducible target-kernel or policy-dependent length failure. Vendor-specific kernel/BPF/LSM behavior and actual device execution are not verified.

All ten original patches and hashes remain in source-lock-legacy.json. Rebased candidates target c0b2d09; they have not been compiled or executed. The enhanced-hardlink profile is an explicit combined source experiment, not approval of scoped emulation, and the retired deb build can only be reproduced from its historical checkout; the current formal ARM64 release selects enhanced. No sandbox isolation claim. Use distinct new external output directories for all profiles and compare provenance and device results.

## Rootless Debian/Ubuntu package transaction acceptance

The native executor must handle dpkg's status database checkpoint and package
payload hardlinks, not merely execute `dpkg --version`. Run the same offline
fixture (`native/proot/guest-package-transaction.sh`) inside a disposable
Debian/Ubuntu guest using the packaged PRoot with its guest root identity.
It builds two small local .deb files, installs, configures, upgrades and
purges them using an isolated `dpkg --root` directory. No network, system
package database, project or installed user package is modified. The marker
`agclio-dpkg=ready` requires the entire transaction and hardlink inode/count
checks to pass. A host-only execution exercises the fixture, not Android
compatibility.

Compare the formal enhanced executor with upstream hardlink emulation in
isolated test storage; record the actual Android build, ABI, executor profile
and logs. Explicit executor diagnostics may probe simulated links in a fresh
private /tmp bind when real links fail; this does not authorize managed
backing on a live environment. The scoped candidate currently holds an
exclusive writer lease per tracer (not per package transaction); launching
two independent tracers against one backing is a required negative/acceptance
test. Before live activation, require concurrent terminal/CLI execution,
persistent reads after restart, no project bind mutation, and a lossless
backup/restore path. Do not remove the existing metadata admission guards
or force-enable the experimental profile merely because the isolated dpkg
fixture succeeds.

## Formal ARM64 source integration

The user selected the locked enhanced source profile for the formal APK. The build
workflow and local build wrapper build a fresh external bundle, pass the profile and
exact provenance SHA-256 to Gradle, and verify the bundle before native/asset
merging and every actual PRoot ELF and provenance/license asset after packaging.
No isolated-preview requirement or disabled release variant; no fallback to the
stable deb. The same package/signing contract is retained. Corresponding source
materials and licenses are retained as a release attachment; distribution still
requires licensing review. Source selection and static consistency are not device
acceptance; status remains not-run.

0011: the pinned PRoot sequential file mapping cannot safely load incongruent
PT_LOAD pages or conflicting overlapping pages. The new locked guard validates
the actual host page size, file bounds, nonempty mappings, corrected end rounding,
BSS and overlap before execve handoff, for both executable and PT_INTERP. Only
identical file backing/protection without zero-fill may overlap. Explicit ENOEXEC
diagnostics include page size, guest path and cause. This intentionally rejects
some otherwise valid ELF layouts that need a different loading strategy. It does
not implement general 4KiB-on-16KiB or check subsequent DSO loading by guest ld.so.
Compare 4KiB/16KiB hosts, regular Ubuntu/CLI startup, BSS-only and partial BSS,
exact-page boundary, overlapping segments, incompatible interpreter and exit status
using existing guest-page-probe.c, guest-page-fixture.c and guest-process-probe.c
plus deliberately incompatible ELF fixtures during authorized acceptance. Do not
mark rejected or untested cases as pass. No build or test performed.

See [current Linux contract](../../docs/linux-terminal-runtime.md).
