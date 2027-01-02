//! Lock-free, signal-safe, zero-heap path resolution caches in `.bss`.
//!
//! Three cohesive tiers share a single monotonic generation counter (`CACHE_GEN`),
//! bumped on any filesystem mutation (`unlinkat`, `symlinkat`, `renameat*`, L2S
//! `linkat`, or `execve`):
//! 1. `nonlink`: 2048-slot negative symlink cache (skips `readlinkat` on non-links).
//! 2. `symlink`: 32-slot positive symlink target cache (eliminates repeated
//!    `readlinkat` on usr-merge `/bin`, `/lib`, `/sbin`, `/var/run` in Ubuntu 26.04).
//! 3. `path`: 64-slot full `(base, raw, follow_last) -> (guest, host, MountKind)`
//!    translation cache (skips component walking, bind scans, and per-component hashing).
//!
//! Neither readers nor writers ever spin; contention simply degrades to a cache miss,
//! guaranteeing async-signal safety and fork safety.

use core::cell::UnsafeCell;
use core::sync::atomic::{fence, AtomicU64, Ordering};

use crate::domain::MountKind;

const NONLINK_SLOTS: usize = 2048;
const SYMLINK_SLOTS: usize = 32;
const PATH_SLOTS: usize = 64;

const SYMLINK_MAX_KEY: usize = 256;
const SYMLINK_MAX_TARGET: usize = 256;

const PATH_MAX_BASE: usize = 128;
const PATH_MAX_RAW: usize = 192;
const PATH_MAX_GUEST: usize = 256;
const PATH_MAX_HOST: usize = 384;

static CACHE_GEN: AtomicU64 = AtomicU64::new(1);
static NONLINK_CACHE: [AtomicU64; NONLINK_SLOTS] = [const { AtomicU64::new(0) }; NONLINK_SLOTS];

#[inline]
pub fn fnv1a_64(bytes: &[u8]) -> u64 {
    let mut h: u64 = 0xcbf2_9ce4_8422_2325;
    let mut i = 0usize;
    while i < bytes.len() {
        h ^= bytes[i] as u64;
        h = h.wrapping_mul(0x0000_0100_0000_01b3);
        i += 1;
    }
    h
}

#[inline]
fn fnv1a_extend(mut h: u64, bytes: &[u8]) -> u64 {
    let mut i = 0usize;
    while i < bytes.len() {
        h ^= bytes[i] as u64;
        h = h.wrapping_mul(0x0000_0100_0000_01b3);
        i += 1;
    }
    h
}

#[inline]
pub fn current_gen() -> u64 {
    CACHE_GEN.load(Ordering::Acquire)
}

#[inline]
pub fn invalidate_all() {
    CACHE_GEN.fetch_add(1, Ordering::AcqRel);
}

#[inline]
pub fn is_nonlink_cached(host_path: &[u8], epoch: u64) -> bool {
    let h = fnv1a_64(host_path);
    let slot = (h as usize) & (NONLINK_SLOTS - 1);
    let tag = (h ^ epoch.wrapping_mul(0x9e37_79b9_7f4a_7c15)) | 1;
    NONLINK_CACHE[slot].load(Ordering::Relaxed) == tag
}

#[inline]
pub fn record_nonlink(host_path: &[u8], epoch: u64) {
    let h = fnv1a_64(host_path);
    let slot = (h as usize) & (NONLINK_SLOTS - 1);
    let tag = (h ^ epoch.wrapping_mul(0x9e37_79b9_7f4a_7c15)) | 1;
    NONLINK_CACHE[slot].store(tag, Ordering::Relaxed);
}

#[inline]
fn kind_to_u8(kind: MountKind) -> u8 {
    match kind {
        MountKind::Rootfs => 0,
        MountKind::PersistentBind => 1,
        MountKind::ReadOnlyBind => 2,
        MountKind::VirtualProcSys => 3,
    }
}

#[inline]
fn u8_to_kind(v: u8) -> MountKind {
    match v {
        0 => MountKind::Rootfs,
        1 => MountKind::PersistentBind,
        2 => MountKind::ReadOnlyBind,
        _ => MountKind::VirtualProcSys,
    }
}

#[inline]
fn next_even_seq(cur_even: u64) -> u64 {
    let next = cur_even.wrapping_add(2);
    if next == 0 { 2 } else { next }
}

// ---------------------------------------------------------------------------
// Tier 2: Positive symlink cache (wait-free seqlock)
// ---------------------------------------------------------------------------

#[derive(Copy, Clone)]
struct SymlinkPayload {
    epoch: u64,
    hash: u64,
    key_len: u16,
    target_len: u16,
    key: [u8; SYMLINK_MAX_KEY],
    target: [u8; SYMLINK_MAX_TARGET],
}

impl SymlinkPayload {
    const fn empty() -> Self {
        Self {
            epoch: 0,
            hash: 0,
            key_len: 0,
            target_len: 0,
            key: [0; SYMLINK_MAX_KEY],
            target: [0; SYMLINK_MAX_TARGET],
        }
    }
}

struct SymlinkSlot {
    seq: AtomicU64,
    data: UnsafeCell<SymlinkPayload>,
}

// Safety: all access to `data` is synchronized by the `seq` seqlock; readers verify
// `seq` before and after copying, and writers acquire exclusive odd `seq` via CAS.
unsafe impl Sync for SymlinkSlot {}

impl SymlinkSlot {
    const fn empty() -> Self {
        Self {
            seq: AtomicU64::new(0),
            data: UnsafeCell::new(SymlinkPayload::empty()),
        }
    }
}

static SYMLINK_CACHE: [SymlinkSlot; SYMLINK_SLOTS] = [const { SymlinkSlot::empty() }; SYMLINK_SLOTS];

#[inline]
pub fn lookup_symlink(host_path: &[u8], epoch: u64, out: &mut [u8]) -> Option<usize> {
    if host_path.is_empty() || host_path.len() > SYMLINK_MAX_KEY {
        return None;
    }
    let h = fnv1a_64(host_path);
    let slot = &SYMLINK_CACHE[(h as usize) & (SYMLINK_SLOTS - 1)];
    let s1 = slot.seq.load(Ordering::Acquire);
    if s1 == 0 || (s1 & 1) != 0 {
        return None;
    }
    // Safety: seqlock reader validates `s1 == seq` after copying plain bytes.
    let p = unsafe { &*slot.data.get() };
    let e_epoch = unsafe { core::ptr::read_volatile(&p.epoch) };
    let e_hash = unsafe { core::ptr::read_volatile(&p.hash) };
    let e_klen = unsafe { core::ptr::read_volatile(&p.key_len) } as usize;
    let e_tlen = unsafe { core::ptr::read_volatile(&p.target_len) } as usize;
    if e_epoch != epoch || e_hash != h || e_klen != host_path.len() || e_tlen == 0 || e_tlen > SYMLINK_MAX_TARGET || e_tlen >= out.len() {
        return None;
    }
    if &p.key[..e_klen] != host_path {
        return None;
    }
    out[..e_tlen].copy_from_slice(&p.target[..e_tlen]);
    fence(Ordering::Acquire);
    if slot.seq.load(Ordering::Relaxed) != s1 {
        return None;
    }
    Some(e_tlen)
}

#[inline]
pub fn store_symlink(host_path: &[u8], target: &[u8], epoch: u64) {
    if host_path.is_empty()
        || host_path.len() > SYMLINK_MAX_KEY
        || target.is_empty()
        || target.len() > SYMLINK_MAX_TARGET
    {
        return;
    }
    let h = fnv1a_64(host_path);
    let slot = &SYMLINK_CACHE[(h as usize) & (SYMLINK_SLOTS - 1)];
    let s = slot.seq.load(Ordering::Relaxed);
    if (s & 1) != 0 {
        return;
    }
    if slot
        .seq
        .compare_exchange(s, s.wrapping_add(1), Ordering::Acquire, Ordering::Relaxed)
        .is_err()
    {
        return;
    }
    // Safety: exclusive odd seqlock held by this thread.
    let p = unsafe { &mut *slot.data.get() };
    p.epoch = epoch;
    p.hash = h;
    p.key_len = host_path.len() as u16;
    p.target_len = target.len() as u16;
    p.key[..host_path.len()].copy_from_slice(host_path);
    p.target[..target.len()].copy_from_slice(target);
    slot.seq.store(next_even_seq(s), Ordering::Release);
}

// ---------------------------------------------------------------------------
// Tier 3: Full resolved path translation cache (wait-free seqlock)
// ---------------------------------------------------------------------------

#[derive(Copy, Clone)]
struct PathPayload {
    epoch: u64,
    hash: u64,
    base_len: u16,
    raw_len: u16,
    guest_len: u16,
    host_len: u16,
    follow_last: u8,
    kind: u8,
    base: [u8; PATH_MAX_BASE],
    raw: [u8; PATH_MAX_RAW],
    guest: [u8; PATH_MAX_GUEST],
    host: [u8; PATH_MAX_HOST],
}

impl PathPayload {
    const fn empty() -> Self {
        Self {
            epoch: 0,
            hash: 0,
            base_len: 0,
            raw_len: 0,
            guest_len: 0,
            host_len: 0,
            follow_last: 0,
            kind: 0,
            base: [0; PATH_MAX_BASE],
            raw: [0; PATH_MAX_RAW],
            guest: [0; PATH_MAX_GUEST],
            host: [0; PATH_MAX_HOST],
        }
    }
}

struct PathSlot {
    seq: AtomicU64,
    data: UnsafeCell<PathPayload>,
}

unsafe impl Sync for PathSlot {}

impl PathSlot {
    const fn empty() -> Self {
        Self {
            seq: AtomicU64::new(0),
            data: UnsafeCell::new(PathPayload::empty()),
        }
    }
}

static PATH_CACHE: [PathSlot; PATH_SLOTS] = [const { PathSlot::empty() }; PATH_SLOTS];

#[inline]
fn is_proc_path(p: &[u8]) -> bool {
    p.len() >= 5 && &p[..5] == b"/proc" && (p.len() == 5 || p[5] == b'/')
}

#[inline]
fn path_key_hash(eff_base: &[u8], raw_path: &[u8], follow_last: bool) -> u64 {
    let mut h = fnv1a_64(raw_path);
    h = fnv1a_extend(h, &[0xff, follow_last as u8]);
    if !eff_base.is_empty() {
        h = fnv1a_extend(h, eff_base);
    }
    h
}

/// Look up a cached `(base_guest, raw_path, follow_last)` resolution.
/// Absolute `raw_path` ignores `base_guest` so entries survive `chdir`.
#[inline]
pub fn lookup_resolved_path(
    base_guest: &[u8],
    raw_path: &[u8],
    follow_last: bool,
    epoch: u64,
    guest_out: &mut [u8],
    host_out: &mut [u8],
) -> Option<(usize, usize, MountKind)> {
    if raw_path.is_empty() || raw_path.len() > PATH_MAX_RAW || is_proc_path(raw_path) {
        return None;
    }
    let eff_base: &[u8] = if raw_path[0] == b'/' {
        b""
    } else {
        if base_guest.len() > PATH_MAX_BASE || is_proc_path(base_guest) {
            return None;
        }
        base_guest
    };

    let h = path_key_hash(eff_base, raw_path, follow_last);
    let slot = &PATH_CACHE[(h as usize) & (PATH_SLOTS - 1)];
    let s1 = slot.seq.load(Ordering::Acquire);
    if s1 == 0 || (s1 & 1) != 0 {
        return None;
    }

    let p = unsafe { &*slot.data.get() };
    let e_epoch = unsafe { core::ptr::read_volatile(&p.epoch) };
    let e_hash = unsafe { core::ptr::read_volatile(&p.hash) };
    let e_blen = unsafe { core::ptr::read_volatile(&p.base_len) } as usize;
    let e_rlen = unsafe { core::ptr::read_volatile(&p.raw_len) } as usize;
    let e_fl = unsafe { core::ptr::read_volatile(&p.follow_last) };
    if e_epoch != epoch
        || e_hash != h
        || e_fl != (follow_last as u8)
        || e_blen != eff_base.len()
        || e_rlen != raw_path.len()
    {
        return None;
    }

    let e_glen = unsafe { core::ptr::read_volatile(&p.guest_len) } as usize;
    let e_hlen = unsafe { core::ptr::read_volatile(&p.host_len) } as usize;
    let e_kind = unsafe { core::ptr::read_volatile(&p.kind) };
    if e_glen == 0
        || e_hlen == 0
        || e_glen > PATH_MAX_GUEST
        || e_hlen > PATH_MAX_HOST
        || e_glen + 1 > guest_out.len()
        || e_hlen + 1 > host_out.len()
    {
        return None;
    }

    if &p.raw[..e_rlen] != raw_path || (e_blen != 0 && &p.base[..e_blen] != eff_base) {
        return None;
    }

    guest_out[..e_glen].copy_from_slice(&p.guest[..e_glen]);
    guest_out[e_glen] = 0;
    host_out[..e_hlen].copy_from_slice(&p.host[..e_hlen]);
    host_out[e_hlen] = 0;

    fence(Ordering::Acquire);
    if slot.seq.load(Ordering::Relaxed) != s1 {
        return None;
    }
    Some((e_glen, e_hlen, u8_to_kind(e_kind)))
}

#[inline]
pub fn store_resolved_path(
    base_guest: &[u8],
    raw_path: &[u8],
    follow_last: bool,
    epoch: u64,
    guest_abs: &[u8],
    host_abs: &[u8],
    kind: MountKind,
) {
    if kind == MountKind::VirtualProcSys
        || raw_path.is_empty()
        || raw_path.len() > PATH_MAX_RAW
        || guest_abs.is_empty()
        || guest_abs.len() > PATH_MAX_GUEST
        || host_abs.is_empty()
        || host_abs.len() > PATH_MAX_HOST
        || is_proc_path(raw_path)
        || is_proc_path(guest_abs)
    {
        return;
    }
    let eff_base: &[u8] = if raw_path[0] == b'/' {
        b""
    } else {
        if base_guest.len() > PATH_MAX_BASE || is_proc_path(base_guest) {
            return;
        }
        base_guest
    };

    let h = path_key_hash(eff_base, raw_path, follow_last);
    let slot = &PATH_CACHE[(h as usize) & (PATH_SLOTS - 1)];
    let s = slot.seq.load(Ordering::Relaxed);
    if (s & 1) != 0 {
        return;
    }
    if slot
        .seq
        .compare_exchange(s, s.wrapping_add(1), Ordering::Acquire, Ordering::Relaxed)
        .is_err()
    {
        return;
    }

    let p = unsafe { &mut *slot.data.get() };
    p.epoch = epoch;
    p.hash = h;
    p.base_len = eff_base.len() as u16;
    p.raw_len = raw_path.len() as u16;
    p.guest_len = guest_abs.len() as u16;
    p.host_len = host_abs.len() as u16;
    p.follow_last = follow_last as u8;
    p.kind = kind_to_u8(kind);
    if !eff_base.is_empty() {
        p.base[..eff_base.len()].copy_from_slice(eff_base);
    }
    p.raw[..raw_path.len()].copy_from_slice(raw_path);
    p.guest[..guest_abs.len()].copy_from_slice(guest_abs);
    p.host[..host_abs.len()].copy_from_slice(host_abs);
    slot.seq.store(next_even_seq(s), Ordering::Release);
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn nonlink_and_symlink_caches_respect_generation() {
        invalidate_all();
        let g = current_gen();
        let host = b"/data/rootfs/lib";
        assert!(!is_nonlink_cached(host, g));
        record_nonlink(host, g);
        assert!(is_nonlink_cached(host, g));

        let mut out = [0u8; 64];
        assert_eq!(lookup_symlink(host, g, &mut out), None);
        store_symlink(host, b"usr/lib", g);
        assert_eq!(lookup_symlink(host, g, &mut out), Some(7));
        assert_eq!(&out[..7], b"usr/lib");

        invalidate_all();
        let g2 = current_gen();
        assert!(!is_nonlink_cached(host, g2));
        assert_eq!(lookup_symlink(host, g2, &mut out), None);
    }

    #[test]
    fn resolved_path_cache_handles_absolute_relative_follow_and_proc() {
        invalidate_all();
        let g = current_gen();
        let mut gout = [0u8; 128];
        let mut hout = [0u8; 128];

        // Absolute path ignores base_guest (survives chdir).
        store_resolved_path(
            b"/work",
            b"/bin/node",
            true,
            g,
            b"/usr/bin/node",
            b"/data/rootfs/usr/bin/node",
            MountKind::Rootfs,
        );
        let hit = lookup_resolved_path(b"/other", b"/bin/node", true, g, &mut gout, &mut hout);
        assert_eq!(hit, Some((13, 25, MountKind::Rootfs)));
        assert_eq!(&gout[..13], b"/usr/bin/node");
        assert_eq!(&hout[..25], b"/data/rootfs/usr/bin/node");
        // Different follow_last must miss.
        assert_eq!(
            lookup_resolved_path(b"/other", b"/bin/node", false, g, &mut gout, &mut hout),
            None
        );

        // Relative path distinguishes base_guest.
        store_resolved_path(
            b"/home/a",
            b"foo.txt",
            true,
            g,
            b"/home/a/foo.txt",
            b"/data/rootfs/home/a/foo.txt",
            MountKind::PersistentBind,
        );
        assert_eq!(
            lookup_resolved_path(b"/home/a", b"foo.txt", true, g, &mut gout, &mut hout),
            Some((15, 27, MountKind::PersistentBind))
        );
        assert_eq!(
            lookup_resolved_path(b"/home/b", b"foo.txt", true, g, &mut gout, &mut hout),
            None
        );

        // /proc paths and VirtualProcSys must never be cached.
        store_resolved_path(
            b"/",
            b"/proc/self/exe",
            true,
            g,
            b"/usr/bin/node",
            b"/data/rootfs/usr/bin/node",
            MountKind::Rootfs,
        );
        assert_eq!(
            lookup_resolved_path(b"/", b"/proc/self/exe", true, g, &mut gout, &mut hout),
            None
        );
        store_resolved_path(
            b"/",
            b"/sys/kernel",
            true,
            g,
            b"/sys/kernel",
            b"/sys/kernel",
            MountKind::VirtualProcSys,
        );
        assert_eq!(
            lookup_resolved_path(b"/", b"/sys/kernel", true, g, &mut gout, &mut hout),
            None
        );

        invalidate_all();
        assert_eq!(
            lookup_resolved_path(b"/other", b"/bin/node", true, current_gen(), &mut gout, &mut hout),
            None
        );
    }
}
