//! Lazy `svc #0` binary rewriting for `agclio-rt` (AArch64 freestanding).
//!
//! On the first `SIGSYS` trap from an eligible hot syscall site `S`, patches the
//! 4-byte `svc #0` (`0xD400_0001`) in-place to `b <trampoline>`, bypassing the
//! kernel `SECCOMP_RET_TRAP -> SIGSYS -> rt_sigreturn` round-trip on all future
//! invocations.
//!
//! Safety & fallback guarantees:
//! - Only patches sites the CPU actually executed as `svc #0` (zero risk of
//!   corrupting `.gcc_except_table` or read-only data).
//! - Never patches shared (`MAP_SHARED`) mappings or `agclio-rt`'s own image.
//! - Uses `/proc/self/mem` (`pread64`/`pwrite64`) so kernel performs safe copy +
//!   AArch64 icache maintenance without risking a fault inside a signal handler.
//! - Preserves all 31 GPRs (`x0..x30`, including `x16`/`x17`) and `nzcv`; compiled
//!   under `aarch64-unknown-none-softfloat` so zero FP/NEON registers are touched.
//! - Switches to a lock-free `.bss` scratch stack pool so small guest stacks
//!   (Go goroutines, small `sigaltstack`) cannot overflow.
//! - Gracefully degrades to the existing `SIGSYS` path on any SELinux `execmem` /
//!   `execmod` / `MDWE` refusal.

use core::arch::global_asm;
use core::sync::atomic::{AtomicU8, AtomicU32, Ordering};

use crate::sigsys::{agclio_tramp_dispatch, RUNTIME_CFG};
use crate::sys::{
    flush_icache, syscall1, syscall2, syscall3, syscall4, syscall6, AT_FDCWD, EACCES, ENOENT,
    EPERM, MAP_ANONYMOUS, MAP_FIXED_NOREPLACE, MAP_PRIVATE, O_CLOEXEC, O_RDONLY, O_RDWR,
    PROT_EXEC, PROT_READ, PROT_WRITE, SYS_CLOSE, SYS_MMAP, SYS_MPROTECT, SYS_MUNMAP, SYS_OPENAT,
    SYS_PREAD64, SYS_PWRITE64, SYS_READ,
};

pub const SVC0_INSN: u32 = 0xD400_0001;
const B_OPCODE: u32 = 0x1400_0000;
const BL_OPCODE: u32 = 0x9400_0000;
const BRANCH_REACH: isize = 1isize << 27; // +-128 MiB
const SAFE_HOLE_REACH: usize = 120 * 1024 * 1024; // 120 MiB margin for +-128 MiB `b`
const LAZY_POOL_SIZE: usize = 128 * 1024; // 128 KiB (~8,000 16-byte stubs per VMA)
const MAX_LAZY_REGIONS: usize = 64;

// Guard window around agclio-rt's static link base (0x7000_0000).
const MONITOR_GUARD_LO: usize = 0x6F80_0000;
const MONITOR_GUARD_HI: usize = 0x7080_0000;

// Lock-free 8 x 32 KiB scratch stacks for trampoline dispatch (zero binary size cost in .bss).
pub const TRAMP_STACK_COUNT: usize = 8;
const TRAMP_STACK_SIZE: usize = 32 * 1024;

#[repr(C, align(16))]
struct TrampStack([u8; TRAMP_STACK_SIZE]);

static TRAMP_STACK_BUSY: AtomicU8 = AtomicU8::new(0);
static mut TRAMP_STACKS: [TrampStack; TRAMP_STACK_COUNT] =
    [const { TrampStack([0u8; TRAMP_STACK_SIZE]) }; TRAMP_STACK_COUNT];

#[derive(Copy, Clone)]
struct LazyRegion {
    lo: usize,
    hi: usize,
    prot: usize,
    pool: usize,
    used: usize,
    live: bool,
}

impl LazyRegion {
    const fn empty() -> Self {
        Self {
            lo: 0,
            hi: 0,
            prot: 0,
            pool: 0,
            used: 0,
            live: false,
        }
    }
}

static LAZY_BUSY: AtomicU32 = AtomicU32::new(0);
static LAZY_OFF: AtomicU32 = AtomicU32::new(0);
static mut LAZY_COUNT: usize = 0;
static mut LAZY_REGIONS: [LazyRegion; MAX_LAZY_REGIONS] =
    [const { LazyRegion::empty() }; MAX_LAZY_REGIONS];

// Shared trampoline + 16-byte per-site stub templates live in `.rodata` (copied into each
// region's RX pool, never executed in place) so `.text.sigsys` remains strictly free of
// `x28` for `check_rt_abi.py`.
//
// Callee-saved GPRs (`x19..x28`) are preserved by AArch64 AAPCS64 in our softfloat Rust
// dispatcher, saving 160 bytes of stack traffic per syscall and shrinking per-site I-Cache
// footprint from ~240 bytes to 16 bytes (15x).
#[cfg(all(target_arch = "aarch64", feature = "freestanding-aarch64"))]
global_asm!(
    ".section .rodata, \"a\", @progbits",
    ".balign 8",
    ".global agclio_svc_shared_tpl",
    ".global agclio_svc_shared_disp",
    ".global agclio_svc_shared_tpl_end",
    "agclio_svc_shared_tpl:",
    "    mrs x16, nzcv",
    "    cmp w8, #220",
    "    b.eq 3f",
    "2:",
    "    sub sp, sp, #176",
    "    stp x0, x1, [sp, #0]",
    "    stp x2, x3, [sp, #16]",
    "    stp x4, x5, [sp, #32]",
    "    stp x6, x7, [sp, #48]",
    "    stp x8, x9, [sp, #64]",
    "    stp x10, x11, [sp, #80]",
    "    stp x12, x13, [sp, #96]",
    "    stp x14, x15, [sp, #112]",
    "    stp x17, x18, [sp, #128]",
    "    stp x29, x30, [sp, #144]",
    "    add x17, sp, #192",
    "    stp x16, x17, [sp, #160]",
    "    mov x0, sp",
    "    add x1, sp, #168",
    "    ldr x16, agclio_svc_shared_disp",
    "    blr x16",
    "    str x0, [sp, #0]",
    "    ldp x16, x17, [sp, #160]",
    "    msr nzcv, x16",
    "    ldp x29, x30, [sp, #144]",
    "    ldp x17, x18, [sp, #128]",
    "    ldp x14, x15, [sp, #112]",
    "    ldp x12, x13, [sp, #96]",
    "    ldp x10, x11, [sp, #80]",
    "    ldp x8, x9, [sp, #64]",
    "    ldp x6, x7, [sp, #48]",
    "    ldp x4, x5, [sp, #32]",
    "    ldp x2, x3, [sp, #16]",
    "    ldp x0, x1, [sp, #0]",
    "    add sp, sp, #176",
    "    ret",
    // Out-of-line thread-creation clone bypass: if a rewritten generic syscall() wrapper is
    // called with SYS_CLONE (220) + CLONE_VM (0x100) without CLONE_VFORK (0x4000), copy the
    // stub's saved (guest_x16, guest_x30) onto child's new stack so both parent and child
    // cleanly unwind through stub+8 (`ldp x16, x30, [sp], #16; b ret_site`).
    "3:",
    "    tst x0, #0x100",
    "    b.eq 2b",
    "    tst x0, #0x4000",
    "    b.ne 2b",
    "    cmp x1, #4096",
    "    b.lo 4f",
    "    sub sp, sp, #32",
    "    stp x17, x18, [sp, #0]",
    "    str x16, [sp, #16]",
    "    ldp x17, x18, [sp, #32]",
    "    sub x1, x1, #16",
    "    stp x17, x18, [x1, #0]",
    "    ldr x16, [sp, #16]",
    "    msr nzcv, x16",
    "    ldp x17, x18, [sp, #0]",
    "    add sp, sp, #32",
    "    svc #0",
    "    add x1, x1, #16",
    "    ret",
    "4:",
    "    msr nzcv, x16",
    "    svc #0",
    "    ret",
    ".balign 8",
    "agclio_svc_shared_disp:",
    "    .quad 0",
    "agclio_svc_shared_tpl_end:",
    ".balign 4",
    ".global agclio_svc_stub_tpl",
    ".global agclio_svc_stub_bl",
    ".global agclio_svc_stub_back",
    ".global agclio_svc_stub_tpl_end",
    "agclio_svc_stub_tpl:",
    "    stp x16, x30, [sp, #-16]!",
    "agclio_svc_stub_bl:",
    "    brk #0",
    "    ldp x16, x30, [sp], #16",
    "agclio_svc_stub_back:",
    "    brk #0",
    "agclio_svc_stub_tpl_end:",
    // Stack switch helper: agclio_tramp_run_on_stack(newsp, fn, a0, a1, slot_idx) -> isize
    ".section .text, \"ax\", @progbits",
    ".balign 16",
    ".global agclio_tramp_run_on_stack",
    "agclio_tramp_run_on_stack:",
    "    mov x9, x1",
    "    mov x10, sp",
    "    mov sp, x0",
    "    stp x10, x30, [sp, #-16]!",
    "    mov x0, x2",
    "    mov x1, x3",
    "    mov x2, x4",
    "    blr x9",
    "    ldp x10, x30, [sp], #16",
    "    mov sp, x10",
    "    ret",
);

#[cfg(all(target_arch = "aarch64", feature = "freestanding-aarch64"))]
unsafe extern "C" {
    static agclio_svc_shared_tpl: u8;
    static agclio_svc_shared_disp: u8;
    static agclio_svc_shared_tpl_end: u8;
    static agclio_svc_stub_tpl: u8;
    static agclio_svc_stub_bl: u8;
    static agclio_svc_stub_back: u8;
    static agclio_svc_stub_tpl_end: u8;
    fn agclio_tramp_run_on_stack(
        newsp: usize,
        func: unsafe extern "C" fn(*mut u64, *mut u64, usize) -> isize,
        a0: *mut u64,
        a1: *mut u64,
        slot_idx: usize,
    ) -> isize;
}

/// Encode AArch64 unconditional `b <target>` at `at`. Returns `None` if out of +-128 MiB range.
#[inline]
pub fn encode_b(at: usize, target: usize) -> Option<u32> {
    let delta = (target as isize).wrapping_sub(at as isize);
    if delta < -BRANCH_REACH || delta >= BRANCH_REACH || (delta & 3) != 0 {
        return None;
    }
    Some(B_OPCODE | (((delta >> 2) as u32) & 0x03FF_FFFF))
}

/// Encode AArch64 `bl <target>` at `at`. Returns `None` if out of +-128 MiB range.
#[inline]
pub fn encode_bl(at: usize, target: usize) -> Option<u32> {
    let delta = (target as isize).wrapping_sub(at as isize);
    if delta < -BRANCH_REACH || delta >= BRANCH_REACH || (delta & 3) != 0 {
        return None;
    }
    Some(BL_OPCODE | (((delta >> 2) as u32) & 0x03FF_FFFF))
}

#[inline]
fn page_down(addr: usize, pagesz: usize) -> usize {
    addr & !(pagesz - 1)
}

#[inline]
fn page_up(addr: usize, pagesz: usize) -> usize {
    addr.saturating_add(pagesz - 1) & !(pagesz - 1)
}

#[inline]
fn overlaps_monitor(lo: usize, hi: usize) -> bool {
    lo < MONITOR_GUARD_HI && hi > MONITOR_GUARD_LO
}

#[inline]
fn is_hot_rewritable_syscall(nr: usize) -> bool {
    use crate::sys::*;
    matches!(
        nr,
        SYS_OPENAT
            | SYS_OPENAT2
            | SYS_NEWFSTATAT
            | SYS_STATX
            | SYS_FSTAT
            | SYS_FACCESSAT
            | SYS_FACCESSAT2
            | SYS_READLINKAT
            | SYS_GETCWD
            | SYS_GETDENTS64
            | SYS_UNLINKAT
            | SYS_MKDIRAT
            | SYS_RENAMEAT
            | SYS_RENAMEAT2
            | SYS_LINKAT
            | SYS_SYMLINKAT
            | SYS_UTIMENSAT
            | SYS_FCHMODAT
            | SYS_FCHMODAT2
            | SYS_FCHOWNAT
            | SYS_STATFS
            | SYS_TRUNCATE
            | SYS_CHDIR
            | SYS_FCHDIR
            | SYS_MKNODAT
            | SYS_GETUID
            | SYS_GETEUID
            | SYS_GETGID
            | SYS_GETEGID
            | SYS_GETRESUID
            | SYS_GETRESGID
            | SYS_FCHOWN
    )
}

/// Run `inner(regs, user_sp, slot_idx)` on a 32 KiB `.bss` scratch stack if a slot is free,
/// passing its exclusive `slot_idx` (or `usize::MAX` when falling back to the caller's stack).
#[cfg(all(target_arch = "aarch64", feature = "freestanding-aarch64"))]
#[inline]
pub unsafe fn run_on_tramp_stack(
    inner: unsafe extern "C" fn(*mut u64, *mut u64, usize) -> isize,
    regs: *mut u64,
    user_sp: *mut u64,
) -> isize { unsafe {
    let mut slot: Option<usize> = None;
    loop {
        let cur = TRAMP_STACK_BUSY.load(Ordering::Acquire);
        let free = (!cur).trailing_zeros() as usize;
        if free >= TRAMP_STACK_COUNT {
            break;
        }
        let bit = 1u8 << free;
        if TRAMP_STACK_BUSY
            .compare_exchange_weak(cur, cur | bit, Ordering::AcqRel, Ordering::Acquire)
            .is_ok()
        {
            slot = Some(free);
            break;
        }
    }
    if let Some(idx) = slot {
        let base = (&raw mut TRAMP_STACKS as *mut TrampStack).add(idx) as usize;
        let top = (base + TRAMP_STACK_SIZE) & !15usize;
        let ret = agclio_tramp_run_on_stack(top, inner, regs, user_sp, idx);
        TRAMP_STACK_BUSY.fetch_and(!(1u8 << idx), Ordering::Release);
        ret
    } else {
        inner(regs, user_sp, usize::MAX)
    }
}}

#[derive(Copy, Clone, Debug, PartialEq, Eq)]
struct MapsVma {
    lo: usize,
    hi: usize,
    prot: usize,
    private: bool,
}

fn parse_hex(bytes: &[u8]) -> Option<(usize, usize)> {
    let mut v = 0usize;
    let mut i = 0usize;
    while i < bytes.len() {
        let d = match bytes[i] {
            b'0'..=b'9' => (bytes[i] - b'0') as usize,
            b'a'..=b'f' => (bytes[i] - b'a' + 10) as usize,
            b'A'..=b'F' => (bytes[i] - b'A' + 10) as usize,
            _ => break,
        };
        v = v.checked_mul(16)?.checked_add(d)?;
        i += 1;
    }
    if i == 0 {
        None
    } else {
        Some((v, i))
    }
}

fn parse_maps_line(line: &[u8]) -> Option<MapsVma> {
    let (lo, n1) = parse_hex(line)?;
    if n1 >= line.len() || line[n1] != b'-' {
        return None;
    }
    let (hi, n2) = parse_hex(&line[n1 + 1..])?;
    let p = n1 + 1 + n2;
    if p + 5 > line.len() || line[p] != b' ' {
        return None;
    }
    let perms = &line[p + 1..p + 5];
    let mut prot = 0usize;
    if perms[0] == b'r' {
        prot |= PROT_READ;
    }
    if perms[1] == b'w' {
        prot |= PROT_WRITE;
    }
    if perms[2] == b'x' {
        prot |= PROT_EXEC;
    }
    let private = perms[3] == b'p';
    Some(MapsVma {
        lo,
        hi,
        prot,
        private,
    })
}

fn hole_in_reach(cand: usize, vma_lo: usize, vma_hi: usize) -> bool {
    let cand_end = cand.saturating_add(LAZY_POOL_SIZE);
    if overlaps_monitor(cand, cand_end) {
        return false;
    }
    let d1 = cand.abs_diff(vma_lo);
    let d2 = cand_end.abs_diff(vma_hi);
    d1 <= SAFE_HOLE_REACH && d2 <= SAFE_HOLE_REACH
}

#[inline(never)]
unsafe fn find_vma_and_hole(site: usize, pagesz: usize) -> Option<(MapsVma, usize)> { unsafe {
    let fd = syscall4(
        SYS_OPENAT,
        AT_FDCWD as usize,
        b"/proc/self/maps\0".as_ptr() as usize,
        O_RDONLY | O_CLOEXEC,
        0,
    );
    if fd < 0 {
        return None;
    }

    let mut buf = [0u8; 4096];
    let mut line = [0u8; 512];
    let mut line_len = 0usize;
    let mut discard_line = false;

    let mut prev_end = 0x10000usize;
    let mut before_hole = 0usize;
    let mut found: Option<MapsVma> = None;
    let mut best_hole = 0usize;

    loop {
        let n = syscall3(SYS_READ, fd as usize, buf.as_mut_ptr() as usize, buf.len());
        if n <= 0 {
            break;
        }
        let chunk = &buf[..n as usize];
        for &b in chunk {
            if b == b'\n' {
                if !discard_line && line_len > 0 {
                    if let Some(vma) = parse_maps_line(&line[..line_len]) {
                        let gap_lo = page_up(prev_end, pagesz);
                        let gap_hi = page_down(vma.lo, pagesz);
                        if gap_hi > gap_lo && gap_hi - gap_lo >= LAZY_POOL_SIZE {
                            if let Some(target) = found {
                                if best_hole == 0 {
                                    let cand = gap_lo;
                                    if hole_in_reach(cand, target.lo, target.hi) {
                                        best_hole = cand;
                                    }
                                }
                            } else {
                                let cand = page_down(gap_hi - LAZY_POOL_SIZE, pagesz);
                                if cand >= gap_lo && !overlaps_monitor(cand, cand + LAZY_POOL_SIZE) {
                                    before_hole = cand;
                                }
                            }
                        }
                        if found.is_none() && site >= vma.lo && site < vma.hi {
                            found = Some(vma);
                            if before_hole != 0 && hole_in_reach(before_hole, vma.lo, vma.hi) {
                                best_hole = before_hole;
                            }
                        }
                        prev_end = vma.hi;
                    }
                }
                line_len = 0;
                discard_line = false;
                if found.is_some() && best_hole != 0 {
                    break;
                }
            } else if !discard_line {
                if line_len < line.len() {
                    line[line_len] = b;
                    line_len += 1;
                } else {
                    discard_line = true;
                }
            }
        }
        if found.is_some() && best_hole != 0 {
            break;
        }
    }

    let _ = syscall1(SYS_CLOSE, fd as usize);
    let target = found?;
    if best_hole == 0 {
        let after = page_up(prev_end, pagesz);
        if hole_in_reach(after, target.lo, target.hi) {
            best_hole = after;
        }
    }
    Some((target, best_hole))
}}

#[cfg(all(target_arch = "aarch64", feature = "freestanding-aarch64"))]
unsafe fn emit_trampoline(r: &mut LazyRegion, site: usize, pagesz: usize) -> Option<usize> { unsafe {
    let tpl_start = (&agclio_svc_stub_tpl as *const u8) as usize;
    let tpl_end = (&agclio_svc_stub_tpl_end as *const u8) as usize;
    let tsz = tpl_end - tpl_start;
    let aligned_tsz = (tsz + 7) & !7usize;
    if r.used + aligned_tsz > LAZY_POOL_SIZE {
        return None;
    }
    let slot = r.pool + r.used;
    let ret_site = site + 4;
    let bl_off = (&agclio_svc_stub_bl as *const u8) as usize - tpl_start;
    let back_off = (&agclio_svc_stub_back as *const u8) as usize - tpl_start;

    let _entry_br = encode_b(site, slot)?;
    let bl_shared = encode_bl(slot + bl_off, r.pool)?;
    let back_br = encode_b(slot + back_off, ret_site)?;

    let p0 = page_down(slot, pagesz);
    let p1 = page_up(slot + tsz, pagesz);
    if syscall3(SYS_MPROTECT, p0, p1 - p0, PROT_READ | PROT_WRITE | PROT_EXEC) < 0 {
        return None;
    }

    core::ptr::copy_nonoverlapping(tpl_start as *const u8, slot as *mut u8, tsz);
    *((slot + bl_off) as *mut u32) = bl_shared;
    *((slot + back_off) as *mut u32) = back_br;
    flush_icache(slot, tsz);

    let _ = syscall3(SYS_MPROTECT, p0, p1 - p0, PROT_READ | PROT_EXEC);
    r.used += aligned_tsz;
    Some(slot)
}}

#[cfg(all(target_arch = "aarch64", feature = "freestanding-aarch64"))]
unsafe fn alloc_pool_at(hole: usize, pagesz: usize) -> Option<(usize, usize)> { unsafe {
    if hole == 0 || overlaps_monitor(hole, hole + LAZY_POOL_SIZE) {
        return None;
    }
    let p = syscall6(
        SYS_MMAP,
        hole,
        LAZY_POOL_SIZE,
        PROT_READ | PROT_WRITE,
        MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED_NOREPLACE,
        usize::MAX,
        0,
    );
    if p < 0 {
        return None;
    }
    let addr = p as usize;
    if addr != hole {
        let _ = syscall2(SYS_MUNMAP, addr, LAZY_POOL_SIZE);
        return None;
    }
    // Emit the region's shared trampoline at offset 0 while still RW, then flip to RX
    // (simultaneously probing Android SELinux execmem with zero extra mprotect).
    let shared_start = (&agclio_svc_shared_tpl as *const u8) as usize;
    let shared_end = (&agclio_svc_shared_tpl_end as *const u8) as usize;
    let shared_sz = shared_end - shared_start;
    let disp_off = (&agclio_svc_shared_disp as *const u8) as usize - shared_start;
    let used = (shared_sz + 15) & !15usize;
    if used > pagesz {
        let _ = syscall2(SYS_MUNMAP, addr, LAZY_POOL_SIZE);
        return None;
    }
    core::ptr::copy_nonoverlapping(shared_start as *const u8, addr as *mut u8, shared_sz);
    *((addr + disp_off) as *mut u64) = (agclio_tramp_dispatch as *const () as usize) as u64;
    flush_icache(addr, shared_sz);

    if syscall3(SYS_MPROTECT, addr, pagesz, PROT_READ | PROT_EXEC) < 0 {
        let _ = syscall2(SYS_MUNMAP, addr, LAZY_POOL_SIZE);
        LAZY_OFF.store(1, Ordering::Release);
        return None;
    }
    Some((addr, used))
}}

/// Attempt to lazily rewrite a trapped `svc #0` site at `site` (`si_call_addr - 4`) to `b tramp`.
/// Non-blocking and completely best-effort; on any contention or policy refusal, the site simply
/// stays on the existing `SIGSYS` path.
#[cfg(all(target_arch = "aarch64", feature = "freestanding-aarch64"))]
#[inline(never)]
pub unsafe fn try_lazy_rewrite_site(site: usize, nr: usize) { unsafe {
    let cfg = &*(&raw const RUNTIME_CFG);
    if !cfg.lazy_rewrite || (site & 3) != 0 || LAZY_OFF.load(Ordering::Relaxed) != 0 {
        return;
    }
    if !is_hot_rewritable_syscall(nr) || overlaps_monitor(site, site + 4) {
        return;
    }
    if LAZY_BUSY
        .compare_exchange(0, 1, Ordering::Acquire, Ordering::Relaxed)
        .is_err()
    {
        return;
    }

    let pagesz = if cfg.pagesz >= 4096 {
        cfg.pagesz as usize
    } else {
        4096
    };

    let count = *(&raw const LAZY_COUNT);
    let regions = &mut *(&raw mut LAZY_REGIONS);
    let mut reg_idx: Option<usize> = None;
    for i in 0..count {
        if site >= regions[i].lo && site < regions[i].hi {
            reg_idx = Some(i);
            break;
        }
    }

    if reg_idx.is_none() {
        if count >= MAX_LAZY_REGIONS {
            LAZY_BUSY.store(0, Ordering::Release);
            return;
        }
        let Some((vma, hole)) = find_vma_and_hole(site, pagesz) else {
            LAZY_BUSY.store(0, Ordering::Release);
            return;
        };
        let usable = vma.private && (vma.prot & PROT_EXEC) != 0 && hole != 0;
        let (pool, used) = if usable {
            alloc_pool_at(hole, pagesz).unwrap_or((0, 0))
        } else {
            (0, 0)
        };
        regions[count] = LazyRegion {
            lo: vma.lo,
            hi: vma.hi,
            prot: vma.prot,
            pool,
            used,
            live: pool != 0,
        };
        *(&raw mut LAZY_COUNT) = count + 1;
        reg_idx = Some(count);
    }

    let idx = reg_idx.unwrap();
    if !regions[idx].live {
        LAZY_BUSY.store(0, Ordering::Release);
        return;
    }

    let mfd = syscall4(
        SYS_OPENAT,
        AT_FDCWD as usize,
        b"/proc/self/mem\0".as_ptr() as usize,
        O_RDWR | O_CLOEXEC,
        0,
    );
    if mfd < 0 {
        if mfd == -EACCES || mfd == -EPERM || mfd == -ENOENT {
            LAZY_OFF.store(1, Ordering::Release);
        }
        LAZY_BUSY.store(0, Ordering::Release);
        return;
    }

    let mut insn: u32 = 0;
    let rd = syscall4(
        SYS_PREAD64,
        mfd as usize,
        (&mut insn as *mut u32) as usize,
        4,
        site,
    );
    if rd != 4 {
        regions[idx].live = false;
        let _ = syscall1(SYS_CLOSE, mfd as usize);
        LAZY_BUSY.store(0, Ordering::Release);
        return;
    }
    if insn != SVC0_INSN {
        // Already patched by another thread or not a literal `svc #0`.
        let _ = syscall1(SYS_CLOSE, mfd as usize);
        LAZY_BUSY.store(0, Ordering::Release);
        return;
    }

    let vma_prot = regions[idx].prot;
    if (vma_prot & PROT_EXEC) == 0 {
        regions[idx].live = false;
        let _ = syscall1(SYS_CLOSE, mfd as usize);
        LAZY_BUSY.store(0, Ordering::Release);
        return;
    }

    let Some(slot) = emit_trampoline(&mut regions[idx], site, pagesz) else {
        regions[idx].live = false;
        let _ = syscall1(SYS_CLOSE, mfd as usize);
        LAZY_BUSY.store(0, Ordering::Release);
        return;
    };
    let Some(br) = encode_b(site, slot) else {
        regions[idx].live = false;
        let _ = syscall1(SYS_CLOSE, mfd as usize);
        LAZY_BUSY.store(0, Ordering::Release);
        return;
    };

    let p0 = page_down(site, pagesz);
    let p1 = page_up(site + 4, pagesz);
    let add_w = (vma_prot & PROT_WRITE) == 0;
    if add_w && syscall3(SYS_MPROTECT, p0, p1 - p0, vma_prot | PROT_WRITE) < 0 {
        regions[idx].live = false;
        let _ = syscall1(SYS_CLOSE, mfd as usize);
        LAZY_BUSY.store(0, Ordering::Release);
        return;
    }

    let wr = syscall4(
        SYS_PWRITE64,
        mfd as usize,
        (&br as *const u32) as usize,
        4,
        site,
    );
    if add_w {
        let _ = syscall3(SYS_MPROTECT, p0, p1 - p0, vma_prot);
    }
    if wr != 4 {
        regions[idx].live = false;
    }

    let _ = syscall1(SYS_CLOSE, mfd as usize);
    LAZY_BUSY.store(0, Ordering::Release);
}}

/// Called on emulated `execve` (single-threaded on the new stack) to release all
/// lazy trampoline pools and clear state.
#[cfg(all(target_arch = "aarch64", feature = "freestanding-aarch64"))]
pub unsafe fn reset_after_exec() { unsafe {
    let count = *(&raw const LAZY_COUNT);
    let regions = &mut *(&raw mut LAZY_REGIONS);
    for i in 0..count {
        if regions[i].pool != 0 {
            let _ = syscall2(SYS_MUNMAP, regions[i].pool, LAZY_POOL_SIZE);
            regions[i].pool = 0;
        }
        regions[i].live = false;
    }
    *(&raw mut LAZY_COUNT) = 0;
    LAZY_BUSY.store(0, Ordering::Release);
    TRAMP_STACK_BUSY.store(0, Ordering::Release);
}}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn encode_b_forward_backward_and_bounds() {
        // Forward +16 bytes -> imm26 = 4
        assert_eq!(encode_b(0x1000, 0x1010), Some(0x1400_0004));
        // Backward -4 bytes -> imm26 = 0x03FF_FFFF
        assert_eq!(encode_b(0x1004, 0x1000), Some(0x17FF_FFFF));
        // Unaligned target rejected
        assert_eq!(encode_b(0x1000, 0x1002), None);
        // Out of +-128 MiB reach rejected
        assert_eq!(encode_b(0x1000, 0x1000 + (128 * 1024 * 1024)), None);
        assert_eq!(encode_b(0x1000_0000, 0x1000_0000 - (128 * 1024 * 1024) - 4), None);
        // BL encoding forward/backward
        assert_eq!(encode_bl(0x1000, 0x1010), Some(0x9400_0004));
        assert_eq!(encode_bl(0x1004, 0x1000), Some(0x97FF_FFFF));
    }

    #[test]
    fn parse_maps_line_extracts_bounds_and_perms() {
        let line = b"7f80001000-7f80150000 r-xp 00000000 fe:01 12345 /usr/lib/aarch64-linux-gnu/libc.so.6";
        let v = parse_maps_line(line).expect("valid maps line");
        assert_eq!(v.lo, 0x7f80001000);
        assert_eq!(v.hi, 0x7f80150000);
        assert_eq!(v.prot, PROT_READ | PROT_EXEC);
        assert!(v.private);

        let shared = b"7f80200000-7f80204000 r-xs 00000000 fe:01 99 /dev/shm/x";
        let s = parse_maps_line(shared).expect("valid shared line");
        assert!(!s.private);
    }
}
