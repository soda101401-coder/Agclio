//! Zero-allocation guest <-> host path normalization and mount translation.

use crate::domain::{normalize_android_data_alias, path_under_prefix, MountKind, MAX_MOUNTS};

pub const PATH_MAX: usize = 4096;

#[derive(Copy, Clone)]
pub struct BindSpec {
    pub guest: [u8; 256],
    pub guest_len: usize,
    pub host: [u8; 512],
    pub host_len: usize,
    pub kind: MountKind,
    pub id: u16,
}

impl BindSpec {
    pub const fn empty() -> Self {
        Self {
            guest: [0; 256],
            guest_len: 0,
            host: [0; 512],
            host_len: 0,
            kind: MountKind::PersistentBind,
            id: 0,
        }
    }

    pub fn guest_bytes(&self) -> &[u8] {
        &self.guest[..self.guest_len]
    }

    pub fn host_bytes(&self) -> &[u8] {
        &self.host[..self.host_len]
    }
}

pub struct RuntimeConfig {
    pub root: [u8; 512],
    pub root_len: usize,
    pub binds: [BindSpec; MAX_MOUNTS],
    pub bind_count: usize,
    pub fake_root: bool,
    pub deny_linkat_for_test: bool,
    pub lazy_rewrite: bool,
    pub pagesz: u64,
}

impl RuntimeConfig {
    pub const fn new() -> Self {
        Self {
            root: [0; 512],
            root_len: 0,
            binds: [BindSpec::empty(); MAX_MOUNTS],
            bind_count: 0,
            fake_root: false,
            deny_linkat_for_test: false,
            lazy_rewrite: true,
            pagesz: 4096,
        }
    }

    pub fn root_bytes(&self) -> &[u8] {
        &self.root[..self.root_len]
    }

    pub fn set_root(&mut self, raw: &[u8]) -> bool {
        let mut norm = [0u8; 512];
        let Some(mut n) = normalize_android_data_alias(raw, &mut norm) else {
            return false;
        };
        while n > 1 && norm[n - 1] == b'/' {
            n -= 1;
        }
        self.root[..n].copy_from_slice(&norm[..n]);
        self.root_len = n;
        true
    }

    pub fn add_bind(&mut self, host: &[u8], guest: &[u8], kind: MountKind) -> bool {
        if self.bind_count >= MAX_MOUNTS || guest.is_empty() || host.is_empty() {
            return false;
        }
        let mut hnorm = [0u8; 512];
        let Some(mut hlen) = normalize_android_data_alias(host, &mut hnorm) else {
            return false;
        };
        while hlen > 1 && hnorm[hlen - 1] == b'/' {
            hlen -= 1;
        }
        let mut glen = guest.len();
        while glen > 1 && guest[glen - 1] == b'/' {
            glen -= 1;
        }
        if glen > 256 {
            return false;
        }
        let slot = &mut self.binds[self.bind_count];
        slot.host[..hlen].copy_from_slice(&hnorm[..hlen]);
        slot.host_len = hlen;
        slot.guest[..glen].copy_from_slice(&guest[..glen]);
        slot.guest_len = glen;
        slot.kind = kind;
        slot.id = (self.bind_count + 1) as u16;
        self.bind_count += 1;
        true
    }
}

/// Normalize a guest path (`input`) relative to `cwd` into `out` (NUL-terminated).
/// Clamps `..` at `/` so guest paths can never escape the guest root.
/// Returns byte length excluding trailing NUL, or `None` on overflow.
pub fn normalize_guest_path(cwd: &[u8], input: &[u8], out: &mut [u8]) -> Option<usize> {
    if out.len() < 2 {
        return None;
    }
    let mut len = 0usize;
    if input.first() != Some(&b'/') {
        let mut i = 0;
        while i < cwd.len() {
            if len + 1 >= out.len() {
                return None;
            }
            out[len] = cwd[i];
            len += 1;
            i += 1;
        }
        if len == 0 {
            out[0] = b'/';
            len = 1;
        }
    } else {
        out[0] = b'/';
        len = 1;
    }

    let mut pos = 0;
    while pos < input.len() {
        while pos < input.len() && input[pos] == b'/' {
            pos += 1;
        }
        if pos >= input.len() {
            break;
        }
        let start = pos;
        while pos < input.len() && input[pos] != b'/' {
            pos += 1;
        }
        let comp = &input[start..pos];
        if comp == b"." {
            continue;
        }
        if comp == b".." {
            if len > 1 {
                while len > 1 && out[len - 1] != b'/' {
                    len -= 1;
                }
                if len > 1 {
                    len -= 1;
                }
            }
            continue;
        }
        if len > 1 {
            if len + 1 >= out.len() {
                return None;
            }
            out[len] = b'/';
            len += 1;
        }
        if len + comp.len() >= out.len() {
            return None;
        }
        out[len..len + comp.len()].copy_from_slice(comp);
        len += comp.len();
    }

    if len == 0 {
        out[0] = b'/';
        len = 1;
    }
    out[len] = 0;
    Some(len)
}

#[derive(Copy, Clone, Debug, Eq, PartialEq)]
pub struct TranslatedPath {
    pub host_len: usize,
    pub mount_id: u16,
    pub kind: MountKind,
}

/// Translate a normalized absolute guest path to a NUL-terminated host path in `out`.
pub fn guest_to_host(
    cfg: &RuntimeConfig,
    guest_abs: &[u8],
    out: &mut [u8],
) -> Option<TranslatedPath> {
    let mut best_idx: Option<usize> = None;
    let mut best_len = 0usize;
    for i in 0..cfg.bind_count {
        let g = cfg.binds[i].guest_bytes();
        if path_under_prefix(guest_abs, g) && g.len() > best_len {
            best_len = g.len();
            best_idx = Some(i);
        }
    }

    let (host_prefix, suffix, mount_id, kind) = if let Some(idx) = best_idx {
        let b = &cfg.binds[idx];
        let suffix = &guest_abs[b.guest_len..];
        (b.host_bytes(), suffix, b.id, b.kind)
    } else {
        let suffix = if guest_abs == b"/" { b"" } else { guest_abs };
        (cfg.root_bytes(), suffix, 0u16, MountKind::Rootfs)
    };

    let total = host_prefix.len() + suffix.len();
    if total == 0 {
        if out.len() < 2 {
            return None;
        }
        out[0] = b'/';
        out[1] = 0;
        return Some(TranslatedPath {
            host_len: 1,
            mount_id,
            kind,
        });
    }
    if total + 1 > out.len() {
        return None;
    }
    out[..host_prefix.len()].copy_from_slice(host_prefix);
    out[host_prefix.len()..total].copy_from_slice(suffix);
    out[total] = 0;
    Some(TranslatedPath {
        host_len: total,
        mount_id,
        kind,
    })
}

/// Reverse-translate a host absolute path back into a NUL-terminated guest path in `out`,
/// using a caller-supplied scratch buffer so signal handlers avoid 4 KiB stack frames.
pub fn host_to_guest_exact_with_buf(
    cfg: &RuntimeConfig,
    host_abs: &[u8],
    out: &mut [u8],
    hbuf: &mut [u8; PATH_MAX],
) -> Option<usize> {
    let hlen = normalize_android_data_alias(host_abs, hbuf)?;
    let host = &hbuf[..hlen];

    // Check binds first (longest host prefix wins).
    let mut best_idx: Option<usize> = None;
    let mut best_len = 0usize;
    for i in 0..cfg.bind_count {
        let h = cfg.binds[i].host_bytes();
        if path_under_prefix(host, h) && h.len() > best_len {
            best_len = h.len();
            best_idx = Some(i);
        }
    }

    if let Some(idx) = best_idx {
        let b = &cfg.binds[idx];
        let suffix = &host[b.host_len..];
        let total = b.guest_len + suffix.len();
        if total + 1 > out.len() {
            return None;
        }
        out[..b.guest_len].copy_from_slice(b.guest_bytes());
        out[b.guest_len..total].copy_from_slice(suffix);
        out[total] = 0;
        return Some(total);
    }

    let root = cfg.root_bytes();
    if path_under_prefix(host, root) {
        let suffix = &host[root.len()..];
        if suffix.is_empty() {
            if out.len() < 2 {
                return None;
            }
            out[0] = b'/';
            out[1] = 0;
            return Some(1);
        }
        if suffix.len() + 1 > out.len() {
            return None;
        }
        out[..suffix.len()].copy_from_slice(suffix);
        out[suffix.len()] = 0;
        return Some(suffix.len());
    }

    None
}

/// Reverse-translate a host absolute path back into a NUL-terminated guest path in `out`.
/// Returns `None` if the host path is outside rootfs and all configured binds (no clamping).
pub fn host_to_guest_exact(cfg: &RuntimeConfig, host_abs: &[u8], out: &mut [u8]) -> Option<usize> {
    let mut hbuf = [0u8; PATH_MAX];
    host_to_guest_exact_with_buf(cfg, host_abs, out, &mut hbuf)
}

/// Reverse-translate a host absolute path back into a NUL-terminated guest path in `out`,
/// clamping paths outside rootfs/binds to `/` without allocating a 4 KiB stack buffer.
pub fn host_to_guest_with_buf(
    cfg: &RuntimeConfig,
    host_abs: &[u8],
    out: &mut [u8],
    hbuf: &mut [u8; PATH_MAX],
) -> Option<usize> {
    if let Some(n) = host_to_guest_exact_with_buf(cfg, host_abs, out, hbuf) {
        return Some(n);
    }
    // Outside rootfs/binds: clamp to `/`.
    if out.len() < 2 {
        return None;
    }
    out[0] = b'/';
    out[1] = 0;
    Some(1)
}

/// Reverse-translate a host absolute path back into a NUL-terminated guest path in `out`.
pub fn host_to_guest(cfg: &RuntimeConfig, host_abs: &[u8], out: &mut [u8]) -> Option<usize> {
    let mut hbuf = [0u8; PATH_MAX];
    host_to_guest_with_buf(cfg, host_abs, out, &mut hbuf)
}

/// Extract `<ino>` from an emulated Rootfs hardlink symlink target `"/.agclio-l2s/<ino>"`.
pub fn l2s_target_ino(target: &[u8]) -> Option<&[u8]> {
    const PREFIX: &[u8] = b"/.agclio-l2s/";
    if target.len() <= PREFIX.len() || !target.starts_with(PREFIX) {
        return None;
    }
    let rest = &target[PREFIX.len()..];
    if rest.contains(&b'/') {
        return None;
    }
    Some(rest)
}

/// Parse an ASCII unsigned decimal integer (ignoring leading/trailing whitespace).
pub fn parse_decimal_u64(bytes: &[u8]) -> Option<u64> {
    let mut start = 0usize;
    while start < bytes.len() && matches!(bytes[start], b' ' | b'\t' | b'\r' | b'\n' | 0) {
        start += 1;
    }
    let mut end = bytes.len();
    while end > start && matches!(bytes[end - 1], b' ' | b'\t' | b'\r' | b'\n' | 0) {
        end -= 1;
    }
    if start == end {
        return None;
    }
    let mut acc = 0u64;
    for &b in &bytes[start..end] {
        if !b.is_ascii_digit() {
            return None;
        }
        acc = acc.checked_mul(10)?.checked_add((b - b'0') as u64)?;
    }
    Some(acc)
}

/// Format `val` as an 8-byte zero-padded ASCII decimal string (for `.cnt` sidecars).
pub fn format_fixed8_u64(mut val: u64, out: &mut [u8; 8]) -> &[u8] {
    let mut i = 8usize;
    while i > 0 {
        i -= 1;
        out[i] = b'0' + (val % 10) as u8;
        val /= 10;
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn normalizes_paths_and_clamps_dotdot() {
        let mut out = [0u8; 256];
        let n = normalize_guest_path(b"/home/user", b"../../etc//./passwd", &mut out).unwrap();
        assert_eq!(&out[..n], b"/etc/passwd");

        let n2 = normalize_guest_path(b"/", b"../../../../../../tmp/a", &mut out).unwrap();
        assert_eq!(&out[..n2], b"/tmp/a");

        let n3 = normalize_guest_path(b"/var/tmp", b"foo/bar/..", &mut out).unwrap();
        assert_eq!(&out[..n3], b"/var/tmp/foo");
    }

    #[test]
    fn translates_guest_and_host_with_binds_and_aliases() {
        let mut cfg = RuntimeConfig::new();
        assert!(cfg.set_root(b"/data/user/0/com.agclio/files/rootfs/"));
        assert!(cfg.add_bind(b"/proc", b"/proc", MountKind::VirtualProcSys));
        assert!(cfg.add_bind(
            b"/data/user/0/com.agclio/files/agent-data",
            b"/opt/agclio/agent-data",
            MountKind::PersistentBind
        ));

        let mut out = [0u8; 512];
        let t1 = guest_to_host(&cfg, b"/usr/bin/env", &mut out).unwrap();
        assert_eq!(t1.kind, MountKind::Rootfs);
        assert_eq!(&out[..t1.host_len], b"/data/data/com.agclio/files/rootfs/usr/bin/env");

        let t2 = guest_to_host(&cfg, b"/opt/agclio/agent-data/dsh/s.json", &mut out).unwrap();
        assert_eq!(t2.kind, MountKind::PersistentBind);
        assert_eq!(&out[..t2.host_len], b"/data/data/com.agclio/files/agent-data/dsh/s.json");

        let mut gout = [0u8; 512];
        let g1 = host_to_guest(&cfg, b"/data/user/0/com.agclio/files/rootfs/etc/hosts", &mut gout).unwrap();
        assert_eq!(&gout[..g1], b"/etc/hosts");

        let g2 = host_to_guest(&cfg, b"/data/data/com.agclio/files/agent-data/dsh", &mut gout).unwrap();
        assert_eq!(&gout[..g2], b"/opt/agclio/agent-data/dsh");

        assert_eq!(host_to_guest_exact(&cfg, b"/unmapped/external/sock", &mut gout), None);
        let clamped = host_to_guest(&cfg, b"/unmapped/external/sock", &mut gout).unwrap();
        assert_eq!(&gout[..clamped], b"/");
    }

    #[test]
    fn parses_l2s_targets_and_refcount_sidecars() {
        assert_eq!(l2s_target_ino(b"/.agclio-l2s/123456"), Some(&b"123456"[..]));
        assert_eq!(l2s_target_ino(b"/.agclio-l2s/"), None);
        assert_eq!(l2s_target_ino(b"/.agclio-l2s/a/b"), None);
        assert_eq!(l2s_target_ino(b"/tmp/foo"), None);

        let mut buf = [0u8; 8];
        assert_eq!(format_fixed8_u64(2, &mut buf), b"00000002");
        assert_eq!(parse_decimal_u64(&buf), Some(2));
        assert_eq!(parse_decimal_u64(b" 00000042\n"), Some(42));
        assert_eq!(parse_decimal_u64(b"abc"), None);
    }
}
