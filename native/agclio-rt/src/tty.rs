//! Zero-overhead Android SELinux fallback for Linux `termios2` and `TCSETSF` ioctls.
//!
//! glibc 2.42+ (Ubuntu 26.04) routes `tcgetattr`/`isatty`/`tcsetattr` through
//! `TCGETS2`/`TCSETS{,W,F}2`, which Android SELinux `allowxperm` rejects with
//! `-EACCES` on PTYs (and even on pipes before the driver can return `-ENOTTY`).
//! Some Android policies also reject `TCSETSF` while permitting `TCSETSW` and
//! `TCFLSH`.
//!
//! Only these 5 ioctl request codes are trapped in seccomp BPF (`args[1]` filter);
//! every other `ioctl` and every non-ioctl syscall stays on the kernel fast path.

#[cfg(all(target_arch = "aarch64", feature = "freestanding-aarch64"))]
use core::sync::atomic::AtomicBool;
use core::sync::atomic::{AtomicU32, AtomicU64, Ordering};

/// Linux AArch64 `asm-generic/termbits.h` `struct termios` size (bytes).
pub const TERMIOS_LEN: usize = 36;
/// Linux AArch64 `asm-generic/termbits.h` `struct termios2` size (bytes).
pub const TERMIOS2_LEN: usize = 44;

const C_CFLAG_OFF: usize = 8;
const C_ISPEED_OFF: usize = 36;
const C_OSPEED_OFF: usize = 40;

pub const TCGETS: u32 = 0x5401;
pub const TCSETS: u32 = 0x5402;
pub const TCSETSW: u32 = 0x5403;
pub const TCSETSF: u32 = 0x5404;
pub const TCFLSH: u32 = 0x540b;
pub const TCIFLUSH: usize = 0;

pub const TCGETS2: u32 = 0x802c_542a;
pub const TCSETS2: u32 = 0x402c_542b;
pub const TCSETSW2: u32 = 0x402c_542c;
pub const TCSETSF2: u32 = 0x402c_542d;

pub const TIOCGPTN: u32 = 0x8004_5430;

pub const CBAUD: u32 = 0x100f;
pub const CBAUDEX: u32 = 0x1000;
pub const BOTHER: u32 = 0x1000;
pub const CIBAUD: u32 = 0x100f_0000;
pub const IBSHIFT: u32 = 16;
const B38400: u32 = 0x000f;

/// Exact set of ioctl command codes trapped by seccomp BPF and trampoline dispatch.
pub const TRAPPED_TTY_IOCTLS: &[u32] = &[
    TCGETS2,
    TCSETS2,
    TCSETSW2,
    TCSETSF2,
    TCSETSF,
];

#[inline]
pub const fn is_trapped_tty_ioctl(cmd: u32) -> bool {
    matches!(cmd, TCGETS2 | TCSETS2 | TCSETSW2 | TCSETSF2 | TCSETSF)
}

const BAUD_LOW: [u32; 16] = [
    0, 50, 75, 110, 134, 150, 200, 300, 600, 1200, 1800, 2400, 4800, 9600, 19200, 38400,
];

const BAUD_HIGH: [u32; 16] = [
    0, 57600, 115200, 230400, 460800, 500000, 576000, 921600, 1000000, 1152000, 1500000, 2000000,
    2500000, 3000000, 3500000, 4000000,
];

#[inline]
pub const fn cflag_to_baud(bits: u32) -> u32 {
    let idx = (bits & 0x0f) as usize;
    if (bits & CBAUDEX) != 0 {
        BAUD_HIGH[idx]
    } else {
        BAUD_LOW[idx]
    }
}

#[inline]
pub fn baud_to_cflag(baud: u32) -> Option<u32> {
    let mut i = 0usize;
    while i < BAUD_LOW.len() {
        if BAUD_LOW[i] == baud {
            return Some(i as u32);
        }
        i += 1;
    }
    let mut j = 1usize;
    while j < BAUD_HIGH.len() {
        if BAUD_HIGH[j] == baud {
            return Some(CBAUDEX | (j as u32));
        }
        j += 1;
    }
    None
}

/// Convert classic 36-byte Linux AArch64 `termios` into 44-byte `termios2`.
pub fn termios_to_termios2(
    t1: &[u8; TERMIOS_LEN],
    bother_override: Option<(u32, u32)>,
) -> [u8; TERMIOS2_LEN] {
    let mut t2 = [0u8; TERMIOS2_LEN];
    t2[..TERMIOS_LEN].copy_from_slice(t1);

    let cflag = u32::from_ne_bytes([
        t1[C_CFLAG_OFF],
        t1[C_CFLAG_OFF + 1],
        t1[C_CFLAG_OFF + 2],
        t1[C_CFLAG_OFF + 3],
    ]);

    let (out_cflag, ispeed, ospeed) = if let Some((b_ispeed, b_ospeed)) = bother_override {
        let mut cf = (cflag & !(CBAUD | CIBAUD)) | BOTHER;
        if b_ispeed != 0 && b_ispeed != b_ospeed {
            cf |= BOTHER << IBSHIFT;
        }
        (cf, b_ispeed, b_ospeed)
    } else {
        let ospeed = cflag_to_baud(cflag & CBAUD);
        let ibaud = (cflag & CIBAUD) >> IBSHIFT;
        let ispeed = if ibaud == 0 { ospeed } else { cflag_to_baud(ibaud) };
        (cflag, ispeed, ospeed)
    };

    t2[C_CFLAG_OFF..C_CFLAG_OFF + 4].copy_from_slice(&out_cflag.to_ne_bytes());
    t2[C_ISPEED_OFF..C_ISPEED_OFF + 4].copy_from_slice(&ispeed.to_ne_bytes());
    t2[C_OSPEED_OFF..C_OSPEED_OFF + 4].copy_from_slice(&ospeed.to_ne_bytes());
    t2
}

/// Convert 44-byte `termios2` into classic 36-byte `termios`.
///
/// Returns `(termios_bytes, bother_rates)` where `bother_rates` is `Some((ispeed, ospeed))`
/// when custom `BOTHER` baud rate(s) could not be represented directly in `c_cflag`.
pub fn termios2_to_termios(t2: &[u8; TERMIOS2_LEN]) -> ([u8; TERMIOS_LEN], Option<(u32, u32)>) {
    let mut t1 = [0u8; TERMIOS_LEN];
    t1.copy_from_slice(&t2[..TERMIOS_LEN]);

    let mut cflag = u32::from_ne_bytes([
        t2[C_CFLAG_OFF],
        t2[C_CFLAG_OFF + 1],
        t2[C_CFLAG_OFF + 2],
        t2[C_CFLAG_OFF + 3],
    ]);
    let ispeed = u32::from_ne_bytes([
        t2[C_ISPEED_OFF],
        t2[C_ISPEED_OFF + 1],
        t2[C_ISPEED_OFF + 2],
        t2[C_ISPEED_OFF + 3],
    ]);
    let ospeed = u32::from_ne_bytes([
        t2[C_OSPEED_OFF],
        t2[C_OSPEED_OFF + 1],
        t2[C_OSPEED_OFF + 2],
        t2[C_OSPEED_OFF + 3],
    ]);

    let out_bother = (cflag & CBAUD) == BOTHER;
    let in_bother = ((cflag & CIBAUD) >> IBSHIFT) == BOTHER;
    if !out_bother && !in_bother {
        return (t1, None);
    }

    let mut need_cache = false;
    if out_bother {
        if let Some(std_bits) = baud_to_cflag(ospeed) {
            cflag = (cflag & !CBAUD) | std_bits;
        } else {
            cflag = (cflag & !CBAUD) | B38400;
            need_cache = true;
        }
    }
    if in_bother {
        if ispeed == 0 || ispeed == ospeed {
            cflag &= !CIBAUD;
        } else if let Some(std_bits) = baud_to_cflag(ispeed) {
            cflag = (cflag & !CIBAUD) | (std_bits << IBSHIFT);
        } else {
            cflag &= !CIBAUD;
            need_cache = true;
        }
    }

    t1[C_CFLAG_OFF..C_CFLAG_OFF + 4].copy_from_slice(&cflag.to_ne_bytes());
    let bother = if need_cache {
        Some((if ispeed == 0 { ospeed } else { ispeed }, ospeed))
    } else {
        None
    };
    (t1, bother)
}

// Lock-free per-PTY custom `BOTHER` baud cache (keyed by `TIOCGPTN` pty number).
// Wait-free for readers and signal/fork safe; never calls `TIOCGPTN` when empty.
const BOTHER_SLOTS: usize = 16;
const SLOT_EMPTY: u32 = u32::MAX;
const SLOT_BUSY: u32 = u32::MAX - 1;

struct BotherSlot {
    key: AtomicU32,
    rates: AtomicU64,
}

impl BotherSlot {
    const fn empty() -> Self {
        Self {
            key: AtomicU32::new(SLOT_EMPTY),
            rates: AtomicU64::new(0),
        }
    }
}

static BOTHER_ACTIVE: AtomicU32 = AtomicU32::new(0);
static BOTHER_TABLE: [BotherSlot; BOTHER_SLOTS] = [const { BotherSlot::empty() }; BOTHER_SLOTS];

#[inline]
fn pack_rates(ispeed: u32, ospeed: u32) -> u64 {
    ((ospeed as u64) << 32) | (ispeed as u64)
}

#[inline]
fn unpack_rates(packed: u64) -> (u32, u32) {
    (packed as u32, (packed >> 32) as u32)
}

pub fn bother_cache_store(ptn: u32, ispeed: u32, ospeed: u32) {
    if ptn >= SLOT_BUSY {
        return;
    }
    let packed = pack_rates(ispeed, ospeed);
    for slot in &BOTHER_TABLE {
        if slot.key.load(Ordering::Acquire) == ptn {
            slot.rates.store(packed, Ordering::Release);
            return;
        }
    }
    for slot in &BOTHER_TABLE {
        if slot
            .key
            .compare_exchange(SLOT_EMPTY, SLOT_BUSY, Ordering::AcqRel, Ordering::Relaxed)
            .is_ok()
        {
            slot.rates.store(packed, Ordering::Relaxed);
            slot.key.store(ptn, Ordering::Release);
            BOTHER_ACTIVE.fetch_add(1, Ordering::Relaxed);
            return;
        }
    }
    let slot = &BOTHER_TABLE[(ptn as usize) % BOTHER_SLOTS];
    slot.rates.store(packed, Ordering::Relaxed);
    slot.key.store(ptn, Ordering::Release);
}

pub fn bother_cache_clear(ptn: u32) {
    if ptn >= SLOT_BUSY || BOTHER_ACTIVE.load(Ordering::Relaxed) == 0 {
        return;
    }
    for slot in &BOTHER_TABLE {
        if slot
            .key
            .compare_exchange(ptn, SLOT_EMPTY, Ordering::AcqRel, Ordering::Relaxed)
            .is_ok()
        {
            BOTHER_ACTIVE.fetch_sub(1, Ordering::Relaxed);
            return;
        }
    }
}

pub fn bother_cache_lookup(ptn: u32) -> Option<(u32, u32)> {
    if ptn >= SLOT_BUSY || BOTHER_ACTIVE.load(Ordering::Relaxed) == 0 {
        return None;
    }
    for slot in &BOTHER_TABLE {
        if slot.key.load(Ordering::Acquire) == ptn {
            let packed = slot.rates.load(Ordering::Acquire);
            if slot.key.load(Ordering::Acquire) == ptn {
                return Some(unpack_rates(packed));
            }
        }
    }
    None
}

/// Latched once host SELinux rejects `termios2` while classic `termios` works.
#[cfg(all(target_arch = "aarch64", feature = "freestanding-aarch64"))]
static TERMIOS2_REFUSED: AtomicBool = AtomicBool::new(false);
/// Latched once host SELinux rejects `TCSETSF` while `TCSETSW` works.
#[cfg(all(target_arch = "aarch64", feature = "freestanding-aarch64"))]
static TCSETSF_REFUSED: AtomicBool = AtomicBool::new(false);

#[cfg(all(target_arch = "aarch64", feature = "freestanding-aarch64"))]
#[inline]
unsafe fn query_pty_number(fd: usize) -> Option<u32> {
    let mut ptn: u32 = 0;
    let r = unsafe {
        crate::sys::syscall3(
            crate::sys::SYS_IOCTL,
            fd,
            TIOCGPTN as usize,
            (&mut ptn as *mut u32) as usize,
        )
    };
    if r == 0 {
        Some(ptn)
    } else {
        None
    }
}

#[cfg(all(target_arch = "aarch64", feature = "freestanding-aarch64"))]
#[inline(never)]
unsafe fn apply_tcsetsf_bytes(fd: usize, t1: &[u8; TERMIOS_LEN]) -> isize {
    use crate::sys::{syscall3, EACCES, SYS_IOCTL};

    if !TCSETSF_REFUSED.load(Ordering::Relaxed) {
        let r = unsafe { syscall3(SYS_IOCTL, fd, TCSETSF as usize, t1.as_ptr() as usize) };
        if r != -EACCES {
            return r;
        }
    }

    // Fallback: drain output & apply termios via TCSETSW, then discard unread input.
    let r = unsafe { syscall3(SYS_IOCTL, fd, TCSETSW as usize, t1.as_ptr() as usize) };
    if r < 0 {
        return r;
    }
    TCSETSF_REFUSED.store(true, Ordering::Relaxed);
    let _ = unsafe { syscall3(SYS_IOCTL, fd, TCFLSH as usize, TCIFLUSH) };
    0
}

#[cfg(all(target_arch = "aarch64", feature = "freestanding-aarch64"))]
#[inline(never)]
pub unsafe fn handle_tty_ioctl(fd: usize, cmd: u32, arg: usize) -> isize {
    use crate::sys::{syscall3, EACCES, ENOTTY, SYS_IOCTL};

    match cmd {
        TCSETSF => {
            if !TCSETSF_REFUSED.load(Ordering::Relaxed) {
                let r = unsafe { syscall3(SYS_IOCTL, fd, TCSETSF as usize, arg) };
                if r != -EACCES {
                    return r;
                }
            }
            let mut t1 = [0u8; TERMIOS_LEN];
            if let Err(e) = crate::guest_memory::read_exact(arg, &mut t1) {
                return e;
            }
            unsafe { apply_tcsetsf_bytes(fd, &t1) }
        }
        TCGETS2 => {
            if !TERMIOS2_REFUSED.load(Ordering::Relaxed) {
                let r = unsafe { syscall3(SYS_IOCTL, fd, TCGETS2 as usize, arg) };
                if r != -EACCES {
                    return r;
                }
            }
            let mut t1 = [0u8; TERMIOS_LEN];
            let r = unsafe { syscall3(SYS_IOCTL, fd, TCGETS as usize, t1.as_mut_ptr() as usize) };
            if r < 0 {
                if r == -ENOTTY {
                    TERMIOS2_REFUSED.store(true, Ordering::Relaxed);
                }
                return r;
            }
            TERMIOS2_REFUSED.store(true, Ordering::Relaxed);
            let bother = if BOTHER_ACTIVE.load(Ordering::Relaxed) != 0 {
                unsafe { query_pty_number(fd) }.and_then(bother_cache_lookup)
            } else {
                None
            };
            let t2 = termios_to_termios2(&t1, bother);
            if let Err(e) = crate::guest_memory::write_exact(arg, &t2) {
                return e;
            }
            0
        }
        TCSETS2 | TCSETSW2 | TCSETSF2 => {
            if !TERMIOS2_REFUSED.load(Ordering::Relaxed) {
                let r = unsafe { syscall3(SYS_IOCTL, fd, cmd as usize, arg) };
                if r != -EACCES {
                    return r;
                }
            }
            let mut t2 = [0u8; TERMIOS2_LEN];
            if let Err(e) = crate::guest_memory::read_exact(arg, &mut t2) {
                return e;
            }
            let (t1, bother) = termios2_to_termios(&t2);
            let r = match cmd {
                TCSETS2 => unsafe { syscall3(SYS_IOCTL, fd, TCSETS as usize, t1.as_ptr() as usize) },
                TCSETSW2 => unsafe {
                    syscall3(SYS_IOCTL, fd, TCSETSW as usize, t1.as_ptr() as usize)
                },
                TCSETSF2 => unsafe { apply_tcsetsf_bytes(fd, &t1) },
                _ => unreachable!(),
            };
            if r < 0 {
                if r == -ENOTTY {
                    TERMIOS2_REFUSED.store(true, Ordering::Relaxed);
                }
                return r;
            }
            TERMIOS2_REFUSED.store(true, Ordering::Relaxed);
            if let Some((ispeed, ospeed)) = bother {
                if let Some(ptn) = unsafe { query_pty_number(fd) } {
                    bother_cache_store(ptn, ispeed, ospeed);
                }
            } else if BOTHER_ACTIVE.load(Ordering::Relaxed) != 0 {
                if let Some(ptn) = unsafe { query_pty_number(fd) } {
                    bother_cache_clear(ptn);
                }
            }
            0
        }
        _ => unsafe { syscall3(SYS_IOCTL, fd, cmd as usize, arg) },
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn put_u32(buf: &mut [u8], off: usize, val: u32) {
        buf[off..off + 4].copy_from_slice(&val.to_ne_bytes());
    }

    fn get_u32(buf: &[u8], off: usize) -> u32 {
        u32::from_ne_bytes([buf[off], buf[off + 1], buf[off + 2], buf[off + 3]])
    }

    #[test]
    fn trapped_ioctl_predicate_is_exact() {
        for &cmd in TRAPPED_TTY_IOCTLS {
            assert!(is_trapped_tty_ioctl(cmd));
        }
        // Classic termios/window/nonblock ioctls must stay on kernel fast path.
        assert!(!is_trapped_tty_ioctl(TCGETS));
        assert!(!is_trapped_tty_ioctl(TCSETS));
        assert!(!is_trapped_tty_ioctl(TCSETSW));
        assert!(!is_trapped_tty_ioctl(TCFLSH));
        assert!(!is_trapped_tty_ioctl(0x5413)); // TIOCGWINSZ
        assert!(!is_trapped_tty_ioctl(0x5421)); // FIONBIO
    }

    #[test]
    fn standard_and_extended_baud_roundtrip() {
        assert_eq!(cflag_to_baud(0), 0);
        assert_eq!(cflag_to_baud(0o000015), 9600);
        assert_eq!(cflag_to_baud(0o000017), 38400);
        assert_eq!(cflag_to_baud(0o010002), 115200);
        assert_eq!(cflag_to_baud(0o010017), 4_000_000);

        assert_eq!(baud_to_cflag(9600), Some(0o000015));
        assert_eq!(baud_to_cflag(38400), Some(0o000017));
        assert_eq!(baud_to_cflag(115200), Some(0o010002));
        assert_eq!(baud_to_cflag(4_000_000), Some(0o010017));
        assert_eq!(baud_to_cflag(250_000), None);
    }

    #[test]
    fn termios_to_termios2_preserves_fields_and_speeds() {
        let mut t1 = [0u8; TERMIOS_LEN];
        put_u32(&mut t1, 0, 0x1122_3344);
        put_u32(&mut t1, 4, 0x5566_7788);
        put_u32(&mut t1, C_CFLAG_OFF, 0o010002 | 0o000060); // B115200 | CS8
        put_u32(&mut t1, 12, 0x99aa_bbcc);
        t1[16] = 7;
        t1[17] = 3; // VINTR = ^C
        t1[35] = 0x5a;

        let t2 = termios_to_termios2(&t1, None);
        assert_eq!(&t2[..TERMIOS_LEN], &t1[..]);
        assert_eq!(get_u32(&t2, C_ISPEED_OFF), 115200);
        assert_eq!(get_u32(&t2, C_OSPEED_OFF), 115200);

        // Distinct input speed via CIBAUD.
        put_u32(&mut t1, C_CFLAG_OFF, 0o010002 | (0o000015 << IBSHIFT));
        let t2_split = termios_to_termios2(&t1, None);
        assert_eq!(get_u32(&t2_split, C_ISPEED_OFF), 9600);
        assert_eq!(get_u32(&t2_split, C_OSPEED_OFF), 115200);

        // BOTHER override restores custom speeds & BOTHER bits.
        let t2_bother = termios_to_termios2(&t1, Some((123_456, 250_000)));
        assert_eq!(get_u32(&t2_bother, C_CFLAG_OFF) & CBAUD, BOTHER);
        assert_eq!((get_u32(&t2_bother, C_CFLAG_OFF) & CIBAUD) >> IBSHIFT, BOTHER);
        assert_eq!(get_u32(&t2_bother, C_ISPEED_OFF), 123_456);
        assert_eq!(get_u32(&t2_bother, C_OSPEED_OFF), 250_000);
    }

    #[test]
    fn termios2_to_termios_handles_standard_and_bother() {
        // Standard BOTHER rate (115200) collapses into standard CBAUD without needing cache.
        let mut t2 = [0u8; TERMIOS2_LEN];
        put_u32(&mut t2, C_CFLAG_OFF, BOTHER | 0o000060);
        put_u32(&mut t2, C_ISPEED_OFF, 115200);
        put_u32(&mut t2, C_OSPEED_OFF, 115200);
        let (t1, bother) = termios2_to_termios(&t2);
        assert_eq!(get_u32(&t1, C_CFLAG_OFF), 0o010002 | 0o000060);
        assert_eq!(bother, None);

        // Arbitrary BOTHER rate (250000) falls back to B38400 and requests caching.
        put_u32(&mut t2, C_CFLAG_OFF, BOTHER | 0o000060);
        put_u32(&mut t2, C_ISPEED_OFF, 250_000);
        put_u32(&mut t2, C_OSPEED_OFF, 250_000);
        let (t1, bother) = termios2_to_termios(&t2);
        assert_eq!(get_u32(&t1, C_CFLAG_OFF), B38400 | 0o000060);
        assert_eq!(bother, Some((250_000, 250_000)));
    }

    #[test]
    fn bother_cache_store_lookup_update_clear() {
        let ptn = 4242;
        bother_cache_clear(ptn);
        assert_eq!(bother_cache_lookup(ptn), None);

        bother_cache_store(ptn, 250_000, 250_000);
        assert_eq!(bother_cache_lookup(ptn), Some((250_000, 250_000)));

        bother_cache_store(ptn, 123_456, 789_012);
        assert_eq!(bother_cache_lookup(ptn), Some((123_456, 789_012)));

        bother_cache_clear(ptn);
        assert_eq!(bother_cache_lookup(ptn), None);
    }
}
