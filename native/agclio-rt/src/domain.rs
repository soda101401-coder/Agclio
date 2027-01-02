//! Two-domain storage policy for non-root Android `app_data_file` execution.
//!
//! Domain 1 (`Rootfs`):
//!   Uses an inode-keyed central store (`<rootfs>/.agclio-l2s/<ino>`) with fixed-width
//!   atomically replaced `.cnt` sidecars and store-directory `flock` locking. Never uses PRoot's `.0001-.0999`
//!   filename suffix scheme.
//!
//! Domain 2 (`PersistentBind`, e.g. `DSH_HOME`, `/opt/agclio/projects`, `/workspace`):
//!   Never plants `.l2s` or token symlinks at final host paths (which would violate Agclio
//!   host-side `O_NOFOLLOW` / `meta.is_file() && meta.nlink() == 1` checks in `dsh_vault.rs`,
//!   `dsh_usage_follow.rs`, and `AgentPersistentStorageIo.kt`).
//!   Same-directory `linkat(src, dst)` on `EACCES`/`EPERM` uses inverted atomic publish:
//!   `renameat2(src, dst, RENAME_NOREPLACE)` + plain symlink at `src` pointing to `dst`.
//!   Once the caller unlinks `src`, `dst` is a 100% regular host file (`nlink == 1`).

pub const MAX_MOUNTS: usize = 64;

/// Linux `O_TMPFILE` on AArch64 (`0o20000000 | O_DIRECTORY(0o40000)` = `0x404000` in octal:
/// `__O_TMPFILE` = `020000000` = `0x0040_0000`, `O_DIRECTORY` = `00040000` = `0x0000_4000` on AArch64!).
///
/// NOTE: On AArch64 (`asm-generic/fcntl.h` vs `arch/arm64/include/uapi/asm/fcntl.h`),
/// `O_DIRECTORY` is `0o40000` (`0x4000`) and `__O_TMPFILE` is `0o20000000` (`0x400000`).
pub const AARCH64_O_DIRECTORY: u32 = 0x0000_4000;
pub const AARCH64_O_TMPFILE: u32 = 0x0040_0000 | AARCH64_O_DIRECTORY;
pub const AARCH64_O_EXCL: u32 = 0x0000_0080;

#[derive(Copy, Clone, Debug, Eq, PartialEq)]
pub enum MountKind {
    Rootfs,
    PersistentBind,
    ReadOnlyBind,
    VirtualProcSys,
}

#[derive(Copy, Clone, Debug, Eq, PartialEq)]
pub struct MountEntry<'a> {
    pub id: u16,
    pub guest_prefix: &'a [u8],
    pub kind: MountKind,
}

#[derive(Copy, Clone, Debug, Eq, PartialEq)]
pub enum LinkDisposition {
    /// Emulate via `<rootfs>/.agclio-l2s/<ino>` central inode store.
    RootfsInodeStore,
    /// Same-mount, same-directory persistent bind:
    /// `renameat2(src, dst, RENAME_NOREPLACE)` + temp symlink at `src`.
    PersistentBindInvertRename,
    /// Different mounts, or cross-directory inside a persistent bind: return `-EXDEV`.
    CrossMountOrDirExdev,
    /// Destination resides on a read-only bind mount: return `-EROFS`.
    ReadOnlyErofs,
    /// Virtual `/proc`, `/sys`, `/dev`: pass through / reject as `-EPERM`.
    VirtualRejectEperm,
}

#[derive(Copy, Clone, Debug, Eq, PartialEq)]
pub enum TmpfileDisposition {
    /// Normal open (not `O_TMPFILE`).
    NotTmpfile,
    /// `O_TMPFILE | O_EXCL`: pass through directly; never linkable.
    ExclPassthrough,
    /// Non-`O_EXCL` `O_TMPFILE`: allocate named backing file in `<store>/tmp/<ino>`
    /// so subsequent `linkat(AT_EMPTY_PATH)` or `/proc/self/fd/N` becomes atomic `renameat2`.
    BackedNamedTmp,
    /// Target mount is read-only: return `-EROFS`.
    ReadOnlyErofs,
}

/// Match a guest absolute path against the longest matching mount prefix.
pub fn match_mount<'a>(mounts: &'a [MountEntry<'a>], guest_path: &[u8]) -> Option<MountEntry<'a>> {
    match_mount_iter(mounts.iter().copied(), guest_path)
}

fn match_mount_iter<'a>(mounts: impl Iterator<Item=MountEntry<'a>>, guest_path: &[u8]) -> Option<MountEntry<'a>> {
    let mut best: Option<MountEntry<'a>> = None;
    for m in mounts {
        if path_under_prefix(guest_path, m.guest_prefix) {
            match best {
                None => best = Some(m),
                Some(prev) if m.guest_prefix.len() > prev.guest_prefix.len() => best = Some(m),
                _ => {}
            }
        }
    }
    best
}

/// Return true if `path` equals `prefix` or is strictly beneath `prefix/`.
pub fn path_under_prefix(path: &[u8], prefix: &[u8]) -> bool {
    if prefix == b"/" {
        return !path.is_empty() && path[0] == b'/';
    }
    if path.len() < prefix.len() {
        return false;
    }
    if &path[..prefix.len()] != prefix {
        return false;
    }
    path.len() == prefix.len() || path[prefix.len()] == b'/'
}

/// Classify an explicit bind. System subtrees are virtual only when the
/// host and guest paths name the same real subtree, never an unrelated
/// external bind that merely targets /dev, /proc or /sys.
pub fn classify_bind_kind(host: &[u8], guest: &[u8], readonly: bool) -> MountKind {
    if readonly {
        return MountKind::ReadOnlyBind;
    }
    if host == guest
        && [b"/proc".as_slice(), b"/sys", b"/dev"]
            .iter()
            .any(|prefix| path_under_prefix(guest, prefix))
        && !guest.split(|&b| b == b'/').any(|component| component == b"." || component == b"..")
    {
        MountKind::VirtualProcSys
    } else {
        MountKind::PersistentBind
    }
}

/// Return the parent directory slice of a normalized absolute path.
pub fn parent_dir(path: &[u8]) -> &[u8] {
    let mut end = path.len();
    while end > 1 && path[end - 1] == b'/' {
        end -= 1;
    }
    let mut i = end;
    while i > 0 {
        i -= 1;
        if path[i] == b'/' {
            return if i == 0 { b"/" } else { &path[..i] };
        }
    }
    b"/"
}

/// Decide how `linkat(src_guest, dst_guest)` must be handled when native `linkat` returns `EACCES`/`EPERM`.
pub fn classify_linkat(
    mounts: &[MountEntry<'_>],
    src_guest: &[u8],
    dst_guest: &[u8],
) -> LinkDisposition {
    classify_linkat_iter(mounts.iter().copied(), src_guest, dst_guest)
}

/// Apply the same longest-prefix and first-wins policy to a streamed mount
/// table, avoiding a second materialized table on the syscall handler stack.
pub(crate) fn classify_linkat_iter<'a>(
    mounts: impl Iterator<Item=MountEntry<'a>> + Clone,
    src_guest: &[u8],
    dst_guest: &[u8],
) -> LinkDisposition {
    let src_m = match match_mount_iter(mounts.clone(), src_guest) {
        Some(m) => m,
        None => return LinkDisposition::CrossMountOrDirExdev,
    };
    let dst_m = match match_mount_iter(mounts, dst_guest) {
        Some(m) => m,
        None => return LinkDisposition::CrossMountOrDirExdev,
    };

    if dst_m.kind == MountKind::ReadOnlyBind {
        return LinkDisposition::ReadOnlyErofs;
    }
    if src_m.kind == MountKind::VirtualProcSys || dst_m.kind == MountKind::VirtualProcSys {
        return LinkDisposition::VirtualRejectEperm;
    }
    if src_m.id != dst_m.id {
        return LinkDisposition::CrossMountOrDirExdev;
    }

    match src_m.kind {
        MountKind::Rootfs => LinkDisposition::RootfsInodeStore,
        MountKind::PersistentBind => {
            if parent_dir(src_guest) == parent_dir(dst_guest) {
                LinkDisposition::PersistentBindInvertRename
            } else {
                LinkDisposition::CrossMountOrDirExdev
            }
        }
        MountKind::ReadOnlyBind => LinkDisposition::ReadOnlyErofs,
        MountKind::VirtualProcSys => LinkDisposition::VirtualRejectEperm,
    }
}

/// Decide how `openat(..., flags)` handles `O_TMPFILE` on AArch64.
pub fn classify_openat_tmpfile(mount_kind: MountKind, flags: u32) -> TmpfileDisposition {
    if (flags & AARCH64_O_TMPFILE) != AARCH64_O_TMPFILE {
        return TmpfileDisposition::NotTmpfile;
    }
    if mount_kind == MountKind::ReadOnlyBind {
        return TmpfileDisposition::ReadOnlyErofs;
    }
    if (flags & AARCH64_O_EXCL) != 0 {
        TmpfileDisposition::ExclPassthrough
    } else {
        TmpfileDisposition::BackedNamedTmp
    }
}

/// Normalize Android `/data/user/0/<rest>` alias to canonical `/data/data/<rest>` into `out`.
/// Returns `Some(len)` on success, or `None` if `out` is too small.
pub fn normalize_android_data_alias(path: &[u8], out: &mut [u8]) -> Option<usize> {
    const USER0_PREFIX: &[u8] = b"/data/user/0/";
    const DATA_PREFIX: &[u8] = b"/data/data/";
    if path.len() >= USER0_PREFIX.len() && &path[..USER0_PREFIX.len()] == USER0_PREFIX {
        let rest = &path[USER0_PREFIX.len()..];
        let total = DATA_PREFIX.len() + rest.len();
        if total > out.len() {
            return None;
        }
        out[..DATA_PREFIX.len()].copy_from_slice(DATA_PREFIX);
        out[DATA_PREFIX.len()..total].copy_from_slice(rest);
        Some(total)
    } else {
        if path.len() > out.len() {
            return None;
        }
        out[..path.len()].copy_from_slice(path);
        Some(path.len())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn system_subtree_bind_requires_identity_and_component_boundary() {
        for path in [
            b"/dev".as_slice(), b"/dev/null", b"/dev/zero", b"/dev/random",
            b"/dev/urandom", b"/dev/tty", b"/dev/ptmx", b"/dev/pts",
            b"/proc", b"/proc/self/fd", b"/sys", b"/sys/class",
        ] {
            assert_eq!(classify_bind_kind(path, path, false), MountKind::VirtualProcSys);
            assert_eq!(classify_bind_kind(path, path, true), MountKind::ReadOnlyBind);
        }
        for path in [
            b"/devish".as_slice(), b"/process", b"/system", b"/dev/../data",
            b"/proc/./self", b"/sysroot",
        ] {
            assert_eq!(classify_bind_kind(path, path, false), MountKind::PersistentBind);
        }
        assert_eq!(classify_bind_kind(b"/workspace/file", b"/dev/null", false), MountKind::PersistentBind);
        assert_eq!(classify_bind_kind(b"/workspace", b"/dev", false), MountKind::PersistentBind);
        assert_eq!(classify_bind_kind(b"/dev/null", b"/workspace/null", false), MountKind::PersistentBind);
        assert_eq!(classify_bind_kind(b"/workspace/file", b"/dev/null", true), MountKind::ReadOnlyBind);
    }

    #[test]
    fn streamed_linkat_preserves_root_order_and_longest_bind() {
        let entries=[
            MountEntry{id:0,guest_prefix:b"/",kind:MountKind::Rootfs},
            MountEntry{id:1,guest_prefix:b"/",kind:MountKind::ReadOnlyBind},
            MountEntry{id:2,guest_prefix:b"/work",kind:MountKind::PersistentBind},
            MountEntry{id:3,guest_prefix:b"/work",kind:MountKind::ReadOnlyBind},
            MountEntry{id:4,guest_prefix:b"/work/nested",kind:MountKind::ReadOnlyBind},
            MountEntry{id:5,guest_prefix:b"/dev",kind:MountKind::VirtualProcSys},
        ];
        let cases:&[(&[u8],&[u8],LinkDisposition)]=&[
            (b"/a",b"/b",LinkDisposition::RootfsInodeStore),
            (b"/work/a",b"/work/b",LinkDisposition::PersistentBindInvertRename),
            (b"/work/a",b"/work/other/b",LinkDisposition::CrossMountOrDirExdev),
            (b"/work/a",b"/work/nested/b",LinkDisposition::ReadOnlyErofs),
            (b"/work/a",b"/workish/b",LinkDisposition::CrossMountOrDirExdev),
            (b"/dev/a",b"/b",LinkDisposition::VirtualRejectEperm),
            (b"relative",b"/b",LinkDisposition::CrossMountOrDirExdev),
        ];
        for &(src,dst,expected) in cases {
            assert_eq!(classify_linkat_iter(entries.iter().copied(),src,dst),expected);
            assert_eq!(classify_linkat(&entries,src,dst),expected);
        }
    }

    fn agclio_mounts() -> [MountEntry<'static>; 6] {
        [
            MountEntry { id: 0, guest_prefix: b"/", kind: MountKind::Rootfs },
            MountEntry { id: 1, guest_prefix: b"/opt/agclio/agent-data", kind: MountKind::PersistentBind },
            MountEntry { id: 2, guest_prefix: b"/opt/agclio/projects", kind: MountKind::PersistentBind },
            MountEntry { id: 3, guest_prefix: b"/workspace", kind: MountKind::PersistentBind },
            MountEntry { id: 4, guest_prefix: b"/opt/agclio/ro-tools", kind: MountKind::ReadOnlyBind },
            MountEntry { id: 5, guest_prefix: b"/proc", kind: MountKind::VirtualProcSys },
        ]
    }

    #[test]
    fn dsh_home_same_dir_publish_uses_inverted_rename() {
        let m = agclio_mounts();
        let src = b"/opt/agclio/agent-data/profiles/default/dsh/.session.tmp.123";
        let dst = b"/opt/agclio/agent-data/profiles/default/dsh/session.json";
        assert_eq!(
            classify_linkat(&m, src, dst),
            LinkDisposition::PersistentBindInvertRename
        );
    }

    #[test]
    fn dsh_home_cross_dir_and_cross_mount_return_exdev() {
        let m = agclio_mounts();
        assert_eq!(
            classify_linkat(
                &m,
                b"/opt/agclio/agent-data/profiles/default/dsh/a/tmp",
                b"/opt/agclio/agent-data/profiles/default/dsh/b/final"
            ),
            LinkDisposition::CrossMountOrDirExdev
        );
        assert_eq!(
            classify_linkat(
                &m,
                b"/tmp/staged",
                b"/opt/agclio/agent-data/profiles/default/dsh/final"
            ),
            LinkDisposition::CrossMountOrDirExdev
        );
        assert_eq!(
            classify_linkat(
                &m,
                b"/opt/agclio/projects/repo/a",
                b"/workspace/a"
            ),
            LinkDisposition::CrossMountOrDirExdev
        );
    }

    #[test]
    fn rootfs_cross_dir_uses_central_inode_store() {
        let m = agclio_mounts();
        assert_eq!(
            classify_linkat(&m, b"/var/lib/dpkg/tmp.ci/foo", b"/usr/bin/foo"),
            LinkDisposition::RootfsInodeStore
        );
    }

    #[test]
    fn readonly_mount_rejects_with_erofs() {
        let m = agclio_mounts();
        assert_eq!(
            classify_linkat(&m, b"/tmp/a", b"/opt/agclio/ro-tools/a"),
            LinkDisposition::ReadOnlyErofs
        );
        assert_eq!(
            classify_openat_tmpfile(MountKind::ReadOnlyBind, AARCH64_O_TMPFILE),
            TmpfileDisposition::ReadOnlyErofs
        );
    }

    #[test]
    fn tmpfile_distinguishes_excl_vs_linkable() {
        assert_eq!(
            classify_openat_tmpfile(MountKind::PersistentBind, AARCH64_O_TMPFILE),
            TmpfileDisposition::BackedNamedTmp
        );
        assert_eq!(
            classify_openat_tmpfile(MountKind::PersistentBind, AARCH64_O_TMPFILE | AARCH64_O_EXCL),
            TmpfileDisposition::ExclPassthrough
        );
        assert_eq!(
            classify_openat_tmpfile(MountKind::Rootfs, AARCH64_O_DIRECTORY),
            TmpfileDisposition::NotTmpfile
        );
    }

    #[test]
    fn normalizes_android_user0_alias() {
        let mut out = [0u8; 128];
        let n = normalize_android_data_alias(
            b"/data/user/0/com.agclio.app/files/rootfs",
            &mut out,
        )
        .unwrap();
        assert_eq!(&out[..n], b"/data/data/com.agclio.app/files/rootfs");
    }
}
