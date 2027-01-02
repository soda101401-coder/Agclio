//! In-process `seccomp RET_TRAP -> SIGSYS` dispatcher (`nr`-first BPF cache friendly).
//!
//! All hot handler entry functions live in `.sigsys.text` -> `.text.sigsys` and are
//! post-link verified by `tools/check_rt_abi.py` for zero `tpidr_el0`, zero FP/NEON,
//! and zero unguarded `x28`.

use core::sync::atomic::{AtomicU32, AtomicU64, Ordering};

use crate::domain::{classify_linkat_iter, parent_dir, LinkDisposition, MountEntry, MountKind};
use crate::elf::loader::{ul_exec_trapped, ul_exec_opened, ExecWorkGuard, LoaderWork, GUEST_AUXV, GUEST_AUXV_LEN, GUEST_EXEC_PATH, GUEST_EXEC_PATH_LEN};
use crate::fmt::format_u64;
use crate::path::{
    format_fixed8_u64, guest_to_host, host_to_guest_exact_with_buf, host_to_guest_with_buf,
    l2s_target_ino, parse_decimal_u64, RuntimeConfig, PATH_MAX,
};
use crate::sys::{
    agclio_bounce_complete_ret, agclio_bounce_wait, agclio_bounce_wait_ret,
    agclio_rt_sigreturn_trampoline, agclio_syscall_gadget_ret, syscall1, syscall2, syscall3,
    syscall4, syscall5, syscall6, KernelSigAction, Kstat, SockFilter, SockFprog, AF_UNIX, AT_FDCWD,
    AT_REMOVEDIR, AT_SYMLINK_FOLLOW, AT_SYMLINK_NOFOLLOW, EACCES, EEXIST, EFAULT, EINVAL, EISDIR,
    ELOOP, ENAMETOOLONG, EBADF, ENOENT, ENOSYS, ENOTDIR, EOPNOTSUPP, EPERM, ERANGE, EROFS, EXDEV, EIO,
    EOVERFLOW, O_CLOEXEC, O_CREAT, MAP_ANONYMOUS, MAP_PRIVATE, O_DIRECTORY, O_EXCL, O_NOFOLLOW,
    O_NONBLOCK, O_PATH, O_RDONLY, O_TMPFILE_BIT, O_WRONLY, PROT_READ, PROT_WRITE, PR_GET_AUXV,
    PR_SET_NO_NEW_PRIVS, RENAME_NOREPLACE, SA_NODEFER, SA_ONSTACK, SA_RESTORER, SA_SIGINFO,
    SS_DISABLE, SS_ONSTACK,
    CLONE_THREAD, CLONE_VFORK, CLONE_VM, SECCOMP_SET_MODE_FILTER, SIGSYS, SIG_BLOCK, SIG_SETMASK, SIG_UNBLOCK, SYS_ACCEPT, SYS_ACCEPT4, SYS_BIND, SYS_CHDIR, SYS_CLONE, SYS_CLONE3, SYS_IO_URING_ENTER, SYS_IO_URING_REGISTER, SYS_IO_URING_SETUP,
    SYS_CLOSE, SYS_CONNECT, SYS_FCHDIR, SYS_EXECVE, SYS_EXECVEAT, SYS_FACCESSAT, SYS_FACCESSAT2, SYS_FCHMODAT, SYS_FSTAT, SYS_FLOCK,
    SYS_FCHMODAT2, SYS_FCHOWN, SYS_FCHOWNAT, SYS_GETCWD, SYS_GETDENTS64, SYS_GETEGID,
    SYS_GETEUID, SYS_GETGID, SYS_GETRESGID, SYS_GETRESUID, SYS_GETXATTR, SYS_LGETXATTR,
    SYS_LISTXATTR, SYS_LLISTXATTR, SYS_LREMOVEXATTR, SYS_LSETXATTR, SYS_REMOVEXATTR, SYS_SETXATTR,
    SYS_SETFSGID, SYS_SETFSUID,
    SYS_SETGID, SYS_SETGROUPS, SYS_SETREGID, SYS_SETRESGID, SYS_SETRESUID, SYS_SETREUID,
    SYS_SETUID,
    SYS_GETPEERNAME, SYS_GETPID, SYS_GETSOCKNAME, SYS_GETUID, SYS_INOTIFY_ADD_WATCH, SYS_IOCTL, SYS_LINKAT,
    SYS_MKDIRAT, SYS_MKNODAT, SYS_NEWFSTATAT, SYS_OPENAT, SYS_OPENAT2, SYS_PRCTL, SYS_READ, SYS_READLINKAT,
    SYS_RECVFROM, SYS_RENAMEAT, SYS_RENAMEAT2, SYS_SENDTO,
    SYS_MMAP, SYS_MUNMAP, SYS_RT_SIGACTION, SYS_RT_SIGPROCMASK, SYS_SECCOMP, SYS_SIGALTSTACK, SYS_STATFS, SYS_STATX, SYS_SYMLINKAT,
    SYS_TRUNCATE, SYS_UNLINKAT, SYS_UTIMENSAT, SYS_WRITE, S_IFDIR, S_IFLNK, S_IFMT,
};

pub static mut RUNTIME_CFG: RuntimeConfig = RuntimeConfig::new();
static TMP_SEQ: AtomicU64 = AtomicU64::new(1);

/// Lock-free 32-slot `.bss` scratch pool for `SIGSYS` handlers.
/// Keeps per-trap stack frames under ~1 KiB even on small pthread stacks.
#[repr(C)]
struct PathWork {
    raw:[u8;PATH_MAX],
    base:[u8;PATH_MAX],
    rem:[u8;PATH_MAX],
    link:[u8;PATH_MAX],
}
impl PathWork {
    const fn zeroed()->Self{Self{raw:[0;PATH_MAX],base:[0;PATH_MAX],rem:[0;PATH_MAX],link:[0;PATH_MAX]}}
}
#[repr(C)]
struct ScratchSlot {
    g: [u8; PATH_MAX],
    h: [u8; PATH_MAX],
    cwd: [u8; PATH_MAX],
    aux: [u8; PATH_MAX],
    path: PathWork,
}

impl ScratchSlot {
    const fn zeroed() -> Self {
        Self {
            g: [0; PATH_MAX],
            h: [0; PATH_MAX],
            cwd: [0; PATH_MAX],
            aux: [0; PATH_MAX],
            path:PathWork::zeroed(),
        }
    }
}

const SCRATCH_SLOTS: usize = 32;
static SCRATCH_BUSY: AtomicU32 = AtomicU32::new(0);
// Called only after successful exec on its new stack with exclusive mm.
pub(crate) fn reset_scratch_after_exec(){
    SCRATCH_BUSY.store(0,Ordering::Release);
    bump_nonlink_gen();
    crate::elf::loader::reset_exec_work_after_exec();
    unsafe { crate::rewrite::reset_after_exec(); }
}
static mut SCRATCH_POOL: [ScratchSlot; SCRATCH_SLOTS] = [const { ScratchSlot::zeroed() }; SCRATCH_SLOTS];
// Dedicated per-trampoline-stack scratch slots (1:1 with `rewrite::TRAMP_STACKS`),
// avoiding a second atomic CAS/release on every trampolined single-path syscall.
static mut TRAMP_SCRATCH: [ScratchSlot; crate::rewrite::TRAMP_STACK_COUNT] =
    [const { ScratchSlot::zeroed() }; crate::rewrite::TRAMP_STACK_COUNT];

struct ScratchGuard {
    idx: usize,
    overflow: *mut ScratchSlot,
}

impl ScratchGuard {
    #[inline]
    fn acquire() -> Result<Self,isize> {
        loop {
            let cur = SCRATCH_BUSY.load(Ordering::Acquire);
            if cur != u32::MAX {
                let idx = (!cur).trailing_zeros() as usize;
                let bit = 1u32 << idx;
                if SCRATCH_BUSY
                    .compare_exchange_weak(cur, cur | bit, Ordering::AcqRel, Ordering::Acquire)
                    .is_ok()
                {
                    return Ok(Self { idx, overflow:core::ptr::null_mut() });
                }
            } else {
                // No spin on a saturated (or COW-inherited) bitmap. A
                // privately allocated overflow slot never aliases a live
                // normal/overflow slot, even under CLONE_VM or a nested signal.
                let r=unsafe {syscall6(SYS_MMAP,0,core::mem::size_of::<ScratchSlot>(),
                    PROT_READ|PROT_WRITE,MAP_PRIVATE|MAP_ANONYMOUS,usize::MAX,0)};
                if r<0 && r>-4096 {return Err(r);}
                return Ok(Self{idx:0,overflow:r as *mut ScratchSlot});
            }
        }
    }

    #[inline]
    unsafe fn slot_mut(&mut self) -> &mut ScratchSlot { unsafe {
        if self.overflow.is_null() { &mut SCRATCH_POOL[self.idx] }
        else {&mut *self.overflow}
    }}
}

impl Drop for ScratchGuard {
    #[inline]
    fn drop(&mut self) {
        if self.overflow.is_null() {
            SCRATCH_BUSY.fetch_and(!(1u32 << self.idx), Ordering::Release);
        } else {
            let _=unsafe {syscall2(SYS_MUNMAP,self.overflow as usize,core::mem::size_of::<ScratchSlot>())};
        }
    }
}

#[inline]
fn bump_nonlink_gen() {
    crate::path_cache::invalidate_all();
}

/// Per-slot seqlock-protected AF_UNIX bind table in `.bss` (zero heap).
/// Records exact `(st_dev, st_ino, bound_sun_path) -> guest_sun_path` so
/// `getsockname`, `getpeername`, and `recvfrom` recover exact guest paths even
/// when long Android host paths were bound via `/proc/self/fd/<dfd>/<leaf>`.
const UNIX_BIND_SLOTS: usize = 32;
const UNIX_SUN_MAX: usize = 108;

#[repr(C)]
struct UnixBindEntry {
    seq: AtomicU32,
    r#gen: u64,
    st_dev: u64,
    st_ino: u64,
    bound_len: u8,
    guest_len: u8,
    bound_path: [u8; UNIX_SUN_MAX],
    guest_path: [u8; UNIX_SUN_MAX],
}

impl UnixBindEntry {
    const fn zeroed() -> Self {
        Self {
            seq: AtomicU32::new(0),
            r#gen: 0,
            st_dev: 0,
            st_ino: 0,
            bound_len: 0,
            guest_len: 0,
            bound_path: [0; UNIX_SUN_MAX],
            guest_path: [0; UNIX_SUN_MAX],
        }
    }
}

static UNIX_BIND_GEN: AtomicU64 = AtomicU64::new(1);
static UNIX_BIND_NEXT: AtomicU32 = AtomicU32::new(0);
static mut UNIX_BIND_TABLE: [UnixBindEntry; UNIX_BIND_SLOTS] =
    [const { UnixBindEntry::zeroed() }; UNIX_BIND_SLOTS];

unsafe fn unix_bind_record(st_dev: u64, st_ino: u64, bound: &[u8], guest: &[u8]) { unsafe {
    if bound.is_empty() || guest.is_empty() || bound.len() > UNIX_SUN_MAX || guest.len() > UNIX_SUN_MAX {
        return;
    }
    let gen_val = UNIX_BIND_GEN.fetch_add(1, Ordering::AcqRel);
    let mut target: Option<usize> = None;
    for idx in 0..UNIX_BIND_SLOTS {
        let e = &*(&raw const UNIX_BIND_TABLE as *const UnixBindEntry).add(idx);
        let s1 = e.seq.load(Ordering::Acquire);
        if (s1 & 1) != 0 || s1 == 0 {
            continue;
        }
        let bl = e.bound_len as usize;
        let same_ino = st_ino != 0 && e.st_dev == st_dev && e.st_ino == st_ino;
        let same_bound = bl == bound.len() && bl <= UNIX_SUN_MAX && &e.bound_path[..bl] == bound;
        let s2 = e.seq.load(Ordering::Acquire);
        if s1 == s2 && (same_ino || same_bound) {
            target = Some(idx);
            break;
        }
    }
    let start = target.unwrap_or_else(|| (UNIX_BIND_NEXT.fetch_add(1, Ordering::Relaxed) as usize) % UNIX_BIND_SLOTS);
    for step in 0..UNIX_BIND_SLOTS {
        let idx = (start + step) % UNIX_BIND_SLOTS;
        let e = &mut *(&raw mut UNIX_BIND_TABLE as *mut UnixBindEntry).add(idx);
        let s = e.seq.load(Ordering::Acquire);
        if (s & 1) != 0 {
            continue;
        }
        if e.seq.compare_exchange(s, s.wrapping_add(1), Ordering::AcqRel, Ordering::Acquire).is_ok() {
            e.r#gen = gen_val;
            e.st_dev = st_dev;
            e.st_ino = st_ino;
            e.bound_len = bound.len() as u8;
            e.guest_len = guest.len() as u8;
            e.bound_path[..bound.len()].copy_from_slice(bound);
            e.guest_path[..guest.len()].copy_from_slice(guest);
            e.seq.store(s.wrapping_add(2), Ordering::Release);
            return;
        }
    }
}}

unsafe fn unix_bind_lookup_by_ino(
    st_dev: u64,
    st_ino: u64,
    bound: &[u8],
    out: &mut [u8; UNIX_SUN_MAX],
) -> Option<usize> { unsafe {
    if st_ino == 0 || bound.is_empty() || bound.len() > UNIX_SUN_MAX {
        return None;
    }
    let mut best_gen = 0u64;
    let mut best_len: Option<usize> = None;
    let mut tmp = [0u8; UNIX_SUN_MAX];
    for idx in 0..UNIX_BIND_SLOTS {
        let e = &*(&raw const UNIX_BIND_TABLE as *const UnixBindEntry).add(idx);
        for _ in 0..3 {
            let s1 = e.seq.load(Ordering::Acquire);
            if s1 == 0 || (s1 & 1) != 0 {
                break;
            }
            let edev = e.st_dev;
            let eino = e.st_ino;
            let egen = e.r#gen;
            let bl = e.bound_len as usize;
            let gl = e.guest_len as usize;
            let matched = edev == st_dev
                && eino == st_ino
                && bl == bound.len()
                && bl <= UNIX_SUN_MAX
                && gl > 0
                && gl <= UNIX_SUN_MAX
                && &e.bound_path[..bl] == bound;
            if matched {
                tmp[..gl].copy_from_slice(&e.guest_path[..gl]);
            }
            let s2 = e.seq.load(Ordering::Acquire);
            if s1 == s2 {
                if matched && egen >= best_gen {
                    best_gen = egen;
                    out[..gl].copy_from_slice(&tmp[..gl]);
                    best_len = Some(gl);
                }
                break;
            }
        }
    }
    best_len
}}

unsafe fn unix_bind_lookup_by_bound_path(
    bound: &[u8],
    out: &mut [u8; UNIX_SUN_MAX],
) -> Option<usize> { unsafe {
    if bound.is_empty() || bound.len() > UNIX_SUN_MAX {
        return None;
    }
    let mut best_gen = 0u64;
    let mut best_len: Option<usize> = None;
    let mut tmp = [0u8; UNIX_SUN_MAX];
    for idx in 0..UNIX_BIND_SLOTS {
        let e = &*(&raw const UNIX_BIND_TABLE as *const UnixBindEntry).add(idx);
        for _ in 0..3 {
            let s1 = e.seq.load(Ordering::Acquire);
            if s1 == 0 || (s1 & 1) != 0 {
                break;
            }
            let egen = e.r#gen;
            let bl = e.bound_len as usize;
            let gl = e.guest_len as usize;
            let matched = bl == bound.len()
                && bl <= UNIX_SUN_MAX
                && gl > 0
                && gl <= UNIX_SUN_MAX
                && &e.bound_path[..bl] == bound;
            if matched {
                tmp[..gl].copy_from_slice(&e.guest_path[..gl]);
            }
            let s2 = e.seq.load(Ordering::Acquire);
            if s1 == s2 {
                if matched && egen >= best_gen {
                    best_gen = egen;
                    out[..gl].copy_from_slice(&tmp[..gl]);
                    best_len = Some(gl);
                }
                break;
            }
        }
    }
    best_len
}}

/// Seqlock-protected `guest_cwd` cache to avoid calling `SYS_GETCWD` on every relative path.
static CWD_SEQ: AtomicU32 = AtomicU32::new(0);
static mut CWD_CACHE_LEN: usize = 0;
static mut CWD_CACHE_BUF: [u8; PATH_MAX] = [0; PATH_MAX];

#[inline]
fn invalidate_cwd_cache() {
    CWD_SEQ.store(0, Ordering::Release);
}

const LD_ABS: u16 = 0x20; // BPF_LD | BPF_W | BPF_ABS
const JEQ: u16 = 0x15; // BPF_JMP | BPF_JEQ | BPF_K
const JSET: u16 = 0x45; // BPF_JMP | BPF_JSET | BPF_K
const RET: u16 = 0x06; // BPF_RET | BPF_K

const RET_ALLOW: u32 = 0x7fff_0000;
const RET_ERRNO: u32 = 0x0005_0000;
const RET_TRAP: u32 = 0x0003_0000;
const AUDIT_ARCH_AARCH64: u32 = 0xc000_00b7;
const TRAP_DATA: u16 = 0x4147; // 'AG'
const SYS_SECCOMP_CODE: i32 = 1;

#[repr(C)]
pub struct Ksiginfo {
    pub signo: i32,
    pub errno_: i32,
    pub code: i32,
    pub pad: i32,
    pub call_addr: usize,
    pub syscall: i32,
    pub arch: u32,
}

#[repr(C, align(16))]
pub struct Ksigcontext {
    pub fault_address: u64,
    pub regs: [u64; 31],
    pub sp: u64,
    pub pc: u64,
    pub pstate: u64,
    pub reserved: [u8; 4096],
}

#[repr(C)]
pub struct Kstack {
    pub sp: usize,
    pub flags: i32,
    pub _pad: i32,
    pub size: usize,
}

#[repr(C)]
pub struct Kucontext {
    pub flags: u64,
    pub link: usize,
    pub stack: Kstack,
    pub sigmask: u64,
    pub unused: [u8; 120],
    pub mcontext: Ksigcontext,
}

const _: () = {
    assert!(core::mem::offset_of!(Kucontext, mcontext) == 176);
    assert!(core::mem::offset_of!(Ksigcontext, regs) == 8);
};

/// Syscalls answered directly with `-ENOSYS` inside seccomp BPF (zero SIGSYS overhead).
const ENOSYS_SYSCALLS: &[u32] = &[
    SYS_CLONE3 as u32,
    SYS_IO_URING_SETUP as u32,
    SYS_IO_URING_ENTER as u32,
    SYS_IO_URING_REGISTER as u32,
];

const TRAPPED_SYSCALLS: &[u32] = &[
    // Hot path first to minimize BPF linear JEQ evaluations on trapped syscalls.
    SYS_OPENAT as u32,
    SYS_NEWFSTATAT as u32,
    SYS_STATX as u32,
    SYS_FACCESSAT as u32,
    SYS_READLINKAT as u32,
    SYS_GETDENTS64 as u32,
    SYS_GETCWD as u32,
    SYS_FACCESSAT2 as u32,
    SYS_OPENAT2 as u32,
    SYS_EXECVE as u32,
    SYS_EXECVEAT as u32,
    SYS_UNLINKAT as u32,
    SYS_RENAMEAT as u32,
    SYS_RENAMEAT2 as u32,
    SYS_MKDIRAT as u32,
    SYS_SYMLINKAT as u32,
    SYS_LINKAT as u32,
    SYS_CHDIR as u32,
    SYS_FCHDIR as u32,
    SYS_FCHMODAT as u32,
    SYS_FCHMODAT2 as u32,
    SYS_FCHOWNAT as u32,
    SYS_STATFS as u32,
    SYS_TRUNCATE as u32,
    SYS_INOTIFY_ADD_WATCH as u32,
    SYS_BIND as u32,
    SYS_CONNECT as u32,
    SYS_GETSOCKNAME as u32,
    SYS_GETPEERNAME as u32,
    SYS_ACCEPT as u32,
    crate::exec_reclaim::SYS_RSEQ as u32,
    crate::exec_reclaim::SYS_TIMER_CREATE as u32,
    SYS_MKNODAT as u32,
    // Cold path-based xattr syscalls kept at tail so hot trapped syscalls exit BPF earlier.
    SYS_GETXATTR as u32,
    SYS_LGETXATTR as u32,
    SYS_LISTXATTR as u32,
    SYS_LLISTXATTR as u32,
    SYS_SETXATTR as u32,
    SYS_LSETXATTR as u32,
    SYS_REMOVEXATTR as u32,
    SYS_LREMOVEXATTR as u32,
];

const FAKE_ROOT_SYSCALLS: &[u32] = &[
    SYS_FSTAT as u32,
    SYS_GETUID as u32,
    SYS_GETEUID as u32,
    SYS_GETGID as u32,
    SYS_GETEGID as u32,
    SYS_GETRESUID as u32,
    SYS_GETRESGID as u32,
    SYS_FCHOWN as u32,
    SYS_SETUID as u32,
    SYS_SETGID as u32,
    SYS_SETREUID as u32,
    SYS_SETREGID as u32,
    SYS_SETRESUID as u32,
    SYS_SETRESGID as u32,
    SYS_SETFSUID as u32,
    SYS_SETFSGID as u32,
    SYS_SETGROUPS as u32,
];

const SINGLE_PATH_SYSCALLS: &[u32] = &[
    SYS_GETCWD as u32,
    SYS_CHDIR as u32,
    SYS_STATFS as u32,
    SYS_TRUNCATE as u32,
    SYS_INOTIFY_ADD_WATCH as u32,
    SYS_OPENAT as u32,
    SYS_NEWFSTATAT as u32,
    SYS_STATX as u32,
    SYS_FACCESSAT as u32,
    SYS_FACCESSAT2 as u32,
    SYS_READLINKAT as u32,
    SYS_MKDIRAT as u32,
    SYS_MKNODAT as u32,
    SYS_UNLINKAT as u32,
    SYS_SYMLINKAT as u32,
    SYS_FCHMODAT as u32,
    SYS_FCHMODAT2 as u32,
    SYS_UTIMENSAT as u32,
    SYS_FCHOWNAT as u32,
    SYS_GETXATTR as u32,
    SYS_LGETXATTR as u32,
    SYS_LISTXATTR as u32,
    SYS_LLISTXATTR as u32,
    SYS_SETXATTR as u32,
    SYS_LSETXATTR as u32,
    SYS_REMOVEXATTR as u32,
    SYS_LREMOVEXATTR as u32,
];

const fn build_nr_bitmap(nrs: &[u32]) -> [u64; 8] {
    let mut map = [0u64; 8];
    let mut i = 0usize;
    while i < nrs.len() {
        let nr = nrs[i] as usize;
        if nr < 512 {
            map[nr >> 6] |= 1u64 << (nr & 63);
        }
        i += 1;
    }
    map
}

#[inline(always)]
const fn bitmap_has(map: &[u64; 8], nr: usize) -> bool {
    nr < 512 && ((map[nr >> 6] >> (nr & 63)) & 1) != 0
}

const TRAPPED_BITMAP: [u64; 8] = build_nr_bitmap(TRAPPED_SYSCALLS);
const FAKE_ROOT_BITMAP: [u64; 8] = build_nr_bitmap(FAKE_ROOT_SYSCALLS);
const SINGLE_PATH_BITMAP: [u64; 8] = build_nr_bitmap(SINGLE_PATH_SYSCALLS);

/// Install the `SIGSYS` handler and `nr`-first seccomp BPF filter.
pub unsafe fn install_seccomp_and_handler() -> Result<(), isize> { unsafe {
    // Install a dedicated 64 KiB alternate signal stack for SIGSYS delivery.
    const ALTSTACK_SIZE: usize = 64 * 1024;
    let alt_base = syscall6(
        SYS_MMAP,
        0,
        ALTSTACK_SIZE,
        PROT_READ | PROT_WRITE,
        MAP_PRIVATE | MAP_ANONYMOUS,
        usize::MAX,
        0,
    );
    let mut sa_flags = SA_SIGINFO | SA_RESTORER | SA_NODEFER;
    if !(alt_base < 0 && alt_base > -4096) {
        let ss = Kstack {
            sp: alt_base as usize,
            flags: 0,
            _pad: 0,
            size: ALTSTACK_SIZE,
        };
        if syscall2(SYS_SIGALTSTACK, (&ss as *const Kstack) as usize, 0) == 0 {
            sa_flags |= SA_ONSTACK;
        }
    }

    let sa = KernelSigAction {
        handler: agclio_sigsys_entry as *const () as usize,
        flags: sa_flags,
        restorer: agclio_rt_sigreturn_trampoline as *const () as usize,
        mask: 0,
    };
    let r = syscall4(
        SYS_RT_SIGACTION,
        SIGSYS,
        (&sa as *const KernelSigAction) as usize,
        0,
        8,
    );
    if r < 0 {
        return Err(r);
    }

    // Probe once after SIGSYS is installed (so an outer Android Zygote seccomp
    // RET_TRAP on get_robust_list cleanly returns -ENOSYS) whether we need to
    // trap SYS_SET_ROBUST_LIST to support full exec address-space reclaim.
    let need_set_robust_trap = !crate::exec_reclaim::probe_robust_list_query();

    let nnp = syscall5(SYS_PRCTL, PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0);
    if nnp < 0 {
        return Err(nnp);
    }

    let mut prog = [SockFilter {
        code: RET,
        jt: 0,
        jf: 0,
        k: RET_ALLOW,
    }; 160];
    let mut i = 0usize;

    // 1. Arch check: AArch64 only.
    prog[i] = SockFilter { code: LD_ABS, jt: 0, jf: 0, k: 4 };
    i += 1;
    prog[i] = SockFilter { code: JEQ, jt: 1, jf: 0, k: AUDIT_ARCH_AARCH64 };
    i += 1;
    prog[i] = SockFilter { code: RET, jt: 0, jf: 0, k: RET_ALLOW };
    i += 1;

    // 2. Load syscall nr FIRST (keeps Linux 5.11+ SECCOMP_CACHE active for all untrapped syscalls!).
    prog[i] = SockFilter { code: LD_ABS, jt: 0, jf: 0, k: 0 };
    i += 1;

    let enosys_jump_start = i;
    for &nr in ENOSYS_SYSCALLS {
        prog[i] = SockFilter { code: JEQ, jt: 0, jf: 0, k: nr };
        i += 1;
    }
    let enosys_jump_end = i;

    let trap_jump_start = i;
    for &nr in TRAPPED_SYSCALLS {
        prog[i] = SockFilter { code: JEQ, jt: 0, jf: 0, k: nr };
        i += 1;
    }
    // Only trap fake_root identity/ownership syscalls when fake_root is enabled;
    // otherwise leave them on kernel SECCOMP_CACHE with zero trap overhead.
    if (&*(&raw const RUNTIME_CFG)).fake_root {
        for &nr in FAKE_ROOT_SYSCALLS {
            prog[i] = SockFilter { code: JEQ, jt: 0, jf: 0, k: nr };
            i += 1;
        }
    }
    if need_set_robust_trap {
        prog[i] = SockFilter { code: JEQ, jt: 0, jf: 0, k: crate::exec_reclaim::SYS_SET_ROBUST_LIST as u32 };
        i += 1;
    }
    let trap_jump_end = i;

    // Special-case SYS_CLONE: only trap when CLONE_VFORK is set (posix_spawn/vfork),
    // leaving pthread_create (CLONE_THREAD without CLONE_VFORK) on the kernel fast path.
    let clone_j_idx = i;
    prog[i] = SockFilter { code: JEQ, jt: 0, jf: 0, k: SYS_CLONE as u32 };
    i += 1;

    // Special-case SYS_SENDTO / SYS_RECVFROM: only trap when args[4] (dest_addr/src_addr)
    // is non-null, leaving connected TCP/UDP send/recv on the kernel fast path (zero traps).
    let sendto_j_idx = i;
    prog[i] = SockFilter { code: JEQ, jt: 0, jf: 0, k: SYS_SENDTO as u32 };
    i += 1;
    let recvfrom_j_idx = i;
    prog[i] = SockFilter { code: JEQ, jt: 0, jf: 0, k: SYS_RECVFROM as u32 };
    i += 1;

    // Special-case SYS_PRCTL: only trap PR_GET_AUXV; leave PR_SET_NAME/PR_SET_VMA/etc. on kernel fast path.
    let prctl_j_idx = i;
    prog[i] = SockFilter { code: JEQ, jt: 0, jf: 0, k: SYS_PRCTL as u32 };
    i += 1;

    // Special-case SYS_RT_SIGPROCMASK: allow SIG_UNBLOCK and NULL-set queries on kernel fast path.
    let sigmask_j_idx = i;
    prog[i] = SockFilter { code: JEQ, jt: 0, jf: 0, k: SYS_RT_SIGPROCMASK as u32 };
    i += 1;

    // Special-case SYS_UTIMENSAT: allow NULL args[1] (futimens) on kernel fast path.
    // Note: legacy SYS_ACCEPT (202) must stay unconditionally trapped because Android
    // Zygote's outer seccomp rejects it with ENOSYS (Bionic uses accept4 = 242).
    let utimensat_j_idx = i;
    prog[i] = SockFilter { code: JEQ, jt: 0, jf: 0, k: SYS_UTIMENSAT as u32 };
    i += 1;

    // Special-case SYS_RT_SIGACTION: allow query-only calls (args[0] != SIGSYS && args[1] == NULL) on kernel fast path.
    let sigaction_j_idx = i;
    prog[i] = SockFilter { code: JEQ, jt: 0, jf: 0, k: SYS_RT_SIGACTION as u32 };
    i += 1;

    // Special-case SYS_IOCTL: keep at tail of special-case checks; trap only termios2/TCSETSF
    // commands so Android SELinux allowxperm rejections fall back to TCGETS/TCSETS* cleanly.
    let ioctl_j_idx = i;
    prog[i] = SockFilter { code: JEQ, jt: 0, jf: 0, k: SYS_IOCTL as u32 };
    i += 1;

    // Default fast path: allow untrapped syscalls without ever reading instruction_pointer.
    prog[i] = SockFilter { code: RET, jt: 0, jf: 0, k: RET_ALLOW };
    i += 1;

    // Direct -ENOSYS return for clone3 / io_uring (zero SIGSYS overhead).
    let enosys_idx = i;
    prog[i] = SockFilter { code: RET, jt: 0, jf: 0, k: RET_ERRNO | (ENOSYS as u32) };
    i += 1;

    // clone_check: load args[0] (clone_flags, offset 16) and trap iff CLONE_VFORK is set.
    let clone_check_idx = i;
    prog[i] = SockFilter { code: LD_ABS, jt: 0, jf: 0, k: 16 };
    i += 1;
    let clone_trap_j = i;
    prog[i] = SockFilter { code: JSET, jt: 0, jf: 0, k: CLONE_VFORK as u32 };
    i += 1;
    prog[i] = SockFilter { code: RET, jt: 0, jf: 0, k: RET_ALLOW };
    i += 1;

    // sockaddr_arg4_check: load args[4] (offset 48 lo, 52 hi); allow immediately if NULL.
    let arg4_check_idx = i;
    prog[i] = SockFilter { code: LD_ABS, jt: 0, jf: 0, k: 48 };
    i += 1;
    let arg4_lo_j = i;
    prog[i] = SockFilter { code: JEQ, jt: 0, jf: 0, k: 0 };
    i += 1;
    prog[i] = SockFilter { code: LD_ABS, jt: 0, jf: 0, k: 52 };
    i += 1;
    let arg4_hi_j = i;
    prog[i] = SockFilter { code: JEQ, jt: 0, jf: 0, k: 0 };
    i += 1;
    prog[i] = SockFilter { code: RET, jt: 0, jf: 0, k: RET_ALLOW };
    i += 1;

    // prctl_check: load args[0] (offset 16); trap iff PR_GET_AUXV.
    let prctl_check_idx = i;
    prog[i] = SockFilter { code: LD_ABS, jt: 0, jf: 0, k: 16 };
    i += 1;
    let prctl_trap_j = i;
    prog[i] = SockFilter { code: JEQ, jt: 0, jf: 0, k: PR_GET_AUXV as u32 };
    i += 1;
    prog[i] = SockFilter { code: RET, jt: 0, jf: 0, k: RET_ALLOW };
    i += 1;

    // sigmask_check: allow SIG_UNBLOCK (how == 1) and query-only calls (set_ptr == NULL).
    let sigmask_check_idx = i;
    prog[i] = SockFilter { code: LD_ABS, jt: 0, jf: 0, k: 16 };
    i += 1;
    let sigmask_unblock_j = i;
    prog[i] = SockFilter { code: JEQ, jt: 0, jf: 0, k: SIG_UNBLOCK as u32 };
    i += 1;
    prog[i] = SockFilter { code: LD_ABS, jt: 0, jf: 0, k: 24 };
    i += 1;
    let sigmask_lo_j = i;
    prog[i] = SockFilter { code: JEQ, jt: 0, jf: 0, k: 0 };
    i += 1;
    prog[i] = SockFilter { code: LD_ABS, jt: 0, jf: 0, k: 28 };
    i += 1;
    let sigmask_hi_j = i;
    prog[i] = SockFilter { code: JEQ, jt: 0, jf: 0, k: 0 };
    i += 1;
    let sigmask_allow_idx = i;
    prog[i] = SockFilter { code: RET, jt: 0, jf: 0, k: RET_ALLOW };
    i += 1;

    // arg1_check (utimensat/accept): load args[1] (offset 24 lo, 28 hi); allow immediately if NULL.
    let arg1_check_idx = i;
    prog[i] = SockFilter { code: LD_ABS, jt: 0, jf: 0, k: 24 };
    i += 1;
    let arg1_lo_j = i;
    prog[i] = SockFilter { code: JEQ, jt: 0, jf: 0, k: 0 };
    i += 1;
    prog[i] = SockFilter { code: LD_ABS, jt: 0, jf: 0, k: 28 };
    i += 1;
    let arg1_hi_j = i;
    prog[i] = SockFilter { code: JEQ, jt: 0, jf: 0, k: 0 };
    i += 1;
    prog[i] = SockFilter { code: RET, jt: 0, jf: 0, k: RET_ALLOW };
    i += 1;

    // sigaction_check: trap if args[0] == SIGSYS; otherwise allow iff args[1] == NULL.
    let sigaction_check_idx = i;
    prog[i] = SockFilter { code: LD_ABS, jt: 0, jf: 0, k: 16 };
    i += 1;
    let sigaction_sigsys_j = i;
    prog[i] = SockFilter { code: JEQ, jt: 0, jf: 0, k: SIGSYS as u32 };
    i += 1;
    prog[i] = SockFilter { code: LD_ABS, jt: 0, jf: 0, k: 24 };
    i += 1;
    let sigaction_lo_j = i;
    prog[i] = SockFilter { code: JEQ, jt: 0, jf: 0, k: 0 };
    i += 1;
    prog[i] = SockFilter { code: LD_ABS, jt: 0, jf: 0, k: 28 };
    i += 1;
    let sigaction_hi_j = i;
    prog[i] = SockFilter { code: JEQ, jt: 0, jf: 0, k: 0 };
    i += 1;
    prog[i] = SockFilter { code: RET, jt: 0, jf: 0, k: RET_ALLOW };
    i += 1;

    // ioctl_check: load args[1] lo32 (offset 24); trap only termios2 + TCSETSF commands.
    let ioctl_check_idx = i;
    prog[i] = SockFilter { code: LD_ABS, jt: 0, jf: 0, k: 24 };
    i += 1;
    let ioctl_j_start = i;
    for &cmd in crate::tty::TRAPPED_TTY_IOCTLS {
        prog[i] = SockFilter { code: JEQ, jt: 0, jf: 0, k: cmd };
        i += 1;
    }
    let ioctl_j_end = i;
    prog[i] = SockFilter { code: RET, jt: 0, jf: 0, k: RET_ALLOW };
    i += 1;

    // Trap tail: patch all JEQ/JSET jumps to land at their targets.
    let trap_idx = i;
    for j in enosys_jump_start..enosys_jump_end {
        prog[j].jt = (enosys_idx - j - 1) as u8;
    }
    for j in trap_jump_start..trap_jump_end {
        prog[j].jt = (trap_idx - j - 1) as u8;
    }
    prog[clone_j_idx].jt = (clone_check_idx - clone_j_idx - 1) as u8;
    prog[sendto_j_idx].jt = (arg4_check_idx - sendto_j_idx - 1) as u8;
    prog[recvfrom_j_idx].jt = (arg4_check_idx - recvfrom_j_idx - 1) as u8;
    prog[prctl_j_idx].jt = (prctl_check_idx - prctl_j_idx - 1) as u8;
    prog[sigmask_j_idx].jt = (sigmask_check_idx - sigmask_j_idx - 1) as u8;
    prog[utimensat_j_idx].jt = (arg1_check_idx - utimensat_j_idx - 1) as u8;
    prog[sigaction_j_idx].jt = (sigaction_check_idx - sigaction_j_idx - 1) as u8;
    prog[ioctl_j_idx].jt = (ioctl_check_idx - ioctl_j_idx - 1) as u8;
    prog[clone_trap_j].jt = (trap_idx - clone_trap_j - 1) as u8;
    prog[arg4_lo_j].jf = (trap_idx - arg4_lo_j - 1) as u8;
    prog[arg4_hi_j].jf = (trap_idx - arg4_hi_j - 1) as u8;
    prog[prctl_trap_j].jt = (trap_idx - prctl_trap_j - 1) as u8;
    prog[sigmask_unblock_j].jt = (sigmask_allow_idx - sigmask_unblock_j - 1) as u8;
    prog[sigmask_lo_j].jf = (trap_idx - sigmask_lo_j - 1) as u8;
    prog[sigmask_hi_j].jf = (trap_idx - sigmask_hi_j - 1) as u8;
    prog[arg1_lo_j].jf = (trap_idx - arg1_lo_j - 1) as u8;
    prog[arg1_hi_j].jf = (trap_idx - arg1_hi_j - 1) as u8;
    prog[sigaction_sigsys_j].jt = (trap_idx - sigaction_sigsys_j - 1) as u8;
    prog[sigaction_lo_j].jf = (trap_idx - sigaction_lo_j - 1) as u8;
    prog[sigaction_hi_j].jf = (trap_idx - sigaction_hi_j - 1) as u8;
    for j in ioctl_j_start..ioctl_j_end {
        prog[j].jt = (trap_idx - j - 1) as u8;
    }

    // Whitelist calls originating from our own `agclio_syscall_gadget` and
    // `agclio_bounce_wait` (`svc #0` -> PC = ret). Both live 8 bytes apart in `.text`.
    let gadget_ret = (&agclio_syscall_gadget_ret as *const u8) as u64;
    let bounce_ret = (&agclio_bounce_wait_ret as *const u8) as u64;
    let hi = (gadget_ret >> 32) as u32;
    if (bounce_ret >> 32) as u32 != hi {
        return Err(-EINVAL);
    }
    let gadget_lo = gadget_ret as u32;
    let bounce_lo = bounce_ret as u32;

    prog[i] = SockFilter { code: LD_ABS, jt: 0, jf: 0, k: 8 }; // ip low
    i += 1;
    prog[i] = SockFilter { code: JEQ, jt: 1, jf: 0, k: gadget_lo };
    i += 1;
    prog[i] = SockFilter { code: JEQ, jt: 0, jf: 3, k: bounce_lo };
    i += 1;
    prog[i] = SockFilter { code: LD_ABS, jt: 0, jf: 0, k: 12 }; // ip high
    i += 1;
    prog[i] = SockFilter { code: JEQ, jt: 0, jf: 1, k: hi };
    i += 1;
    prog[i] = SockFilter { code: RET, jt: 0, jf: 0, k: RET_ALLOW };
    i += 1;
    prog[i] = SockFilter {
        code: RET,
        jt: 0,
        jf: 0,
        k: RET_TRAP | (TRAP_DATA as u32),
    };
    i += 1;

    let fprog = SockFprog {
        len: i as u16,
        filter: prog.as_ptr(),
    };
    let sc = syscall3(
        SYS_SECCOMP,
        SECCOMP_SET_MODE_FILTER,
        0,
        (&fprog as *const SockFprog) as usize,
    );
    if sc < 0 {
        return Err(sc);
    }
    Ok(())
}}

unsafe fn read_user_cstr(ptr: usize, out: &mut [u8]) -> Option<usize> { unsafe {
    if ptr == 0 {
        return None;
    }
    let p = ptr as *const u8;
    let mut n = 0usize;
    while n + 1 < out.len() {
        let b = *p.add(n);
        out[n] = b;
        if b == 0 {
            return Some(n);
        }
        n += 1;
    }
    None
}}

#[inline(never)]
unsafe fn current_guest_cwd(
    cfg: &RuntimeConfig,
    out: &mut [u8; PATH_MAX],
    host: &mut [u8; PATH_MAX],
    norm: &mut [u8; PATH_MAX],
) -> usize { unsafe {
    let s1 = CWD_SEQ.load(Ordering::Acquire);
    if s1 != 0 && (s1 & 1) == 0 {
        let clen = CWD_CACHE_LEN;
        if clen > 0 && clen < PATH_MAX {
            core::ptr::copy_nonoverlapping((&raw const CWD_CACHE_BUF).cast::<u8>(), out.as_mut_ptr(), clen + 1);
            core::sync::atomic::fence(Ordering::Acquire);
            if CWD_SEQ.load(Ordering::Relaxed) == s1 {
                return clen;
            }
        }
    }

    let r = syscall2(SYS_GETCWD, host.as_mut_ptr() as usize, host.len());
    let glen = if r <= 0 {
        out[0] = b'/';
        out[1] = 0;
        1
    } else {
        let hlen = (r as usize).saturating_sub(1);
        host_to_guest_with_buf(cfg, &host[..hlen], out, norm).unwrap_or_else(|| {
            out[0] = b'/';
            out[1] = 0;
            1
        })
    };

    if CWD_SEQ
        .compare_exchange(0, 1, Ordering::AcqRel, Ordering::Relaxed)
        .is_ok()
    {
        core::ptr::copy_nonoverlapping(out.as_ptr(), (&raw mut CWD_CACHE_BUF).cast::<u8>(), glen + 1);
        CWD_CACHE_LEN = glen;
        CWD_SEQ.store(2, Ordering::Release);
    }
    glen
}}

#[inline(never)]
unsafe fn resolve_dirfd_base(
    cfg: &RuntimeConfig,
    dirfd: isize,
    base: &mut [u8; PATH_MAX],
    hdir: &mut [u8; PATH_MAX],
    norm: &mut [u8; PATH_MAX],
) -> Result<usize,isize> { unsafe {
    // The syscall ABI's dirfd is an int, even when xN is zero-extended.
    let dirfd=dirfd as i32 as isize;
    if dirfd == AT_FDCWD {
        return Ok(current_guest_cwd(cfg, base, hdir, norm));
    }
    // Relative lookup requires an actual directory descriptor. In particular,
    // normalizing ".." must not turn a regular-file FD into a successful path.
    let mut st=core::mem::MaybeUninit::<Kstat>::uninit();
    let sr=syscall2(SYS_FSTAT,dirfd as usize,st.as_mut_ptr() as usize);
    if sr<0 {return Err(sr);}
    if (st.assume_init().st_mode&S_IFMT)!=S_IFDIR {return Err(-ENOTDIR);}
    let mut proc_fd = [0u8; 48];
    proc_fd[..14].copy_from_slice(b"/proc/self/fd/");
    let mut d = [0u8; 24];
    let digits = format_u64(dirfd as u64, &mut d);
    proc_fd[14..14 + digits.len()].copy_from_slice(digits);
    proc_fd[14 + digits.len()] = 0;
    let rl = syscall4(
        SYS_READLINKAT,
        AT_FDCWD as usize,
        proc_fd.as_ptr() as usize,
        hdir.as_mut_ptr() as usize,
        hdir.len() - 1,
    );
    if rl < 0 {return Err(rl);}
    if rl == 0 {return Err(-ENOENT);}
    if rl as usize >= hdir.len()-1 {return Err(-ENAMETOOLONG);}
    // Keep the existing host-to-guest containment behavior; no native FD
    // outside the root/bind mapping becomes an escape path.
    host_to_guest_with_buf(cfg, &hdir[..rl as usize], base, norm).ok_or(-ENAMETOOLONG)
}}

/// Resolve a guest path (`raw_path`, relative to `base_guest`) to canonical guest + host paths,
/// walking components left-to-right and expanding guest symlinks up to 16 levels without
/// allowing guest-absolute symlinks to escape to the host root.
#[inline(never)]
pub unsafe fn resolve_guest_path_to_host(
    cfg: &RuntimeConfig,
    base_guest: &[u8],
    raw_path: &[u8],
    follow_last: bool,
    guest_out: &mut [u8; PATH_MAX],
    host_out: &mut [u8; PATH_MAX],
) -> Result<(usize, usize, MountKind), isize> { unsafe {
    let mut rem=[0u8;PATH_MAX];
    let mut link_buf=[0u8;PATH_MAX];
    resolve_guest_path_impl(cfg,base_guest,raw_path,follow_last,guest_out,host_out,&mut rem,&mut link_buf)
}}

#[inline(never)]
pub(crate) unsafe fn resolve_guest_path_with_work(
    cfg:&RuntimeConfig,base_guest:&[u8],raw_path:&[u8],follow_last:bool,
    guest_out:&mut [u8;PATH_MAX],host_out:&mut [u8;PATH_MAX],
    rem:&mut [u8;PATH_MAX],link_buf:&mut [u8;PATH_MAX],
)->Result<(usize,usize,MountKind),isize>{unsafe{
    resolve_guest_path_impl(cfg,base_guest,raw_path,follow_last,guest_out,host_out,rem,link_buf)
}}

#[inline(always)]
unsafe fn resolve_guest_path_impl(
    cfg:&RuntimeConfig,base_guest:&[u8],raw_path:&[u8],follow_last:bool,
    guest_out:&mut [u8;PATH_MAX],host_out:&mut [u8;PATH_MAX],
    rem:&mut [u8;PATH_MAX],link_buf:&mut [u8;PATH_MAX],
)->Result<(usize,usize,MountKind),isize>{unsafe{
    if raw_path.is_empty() {
        guest_out[0] = 0;
        host_out[0] = 0;
        return Ok((0, 0, MountKind::Rootfs));
    }
    if raw_path.len() >= PATH_MAX {
        return Err(-ENAMETOOLONG);
    }

    // Capture generation before reading any filesystem state so concurrent mutations
    // invalidate any entry stored at the end of this walk.
    let cache_gen = crate::path_cache::current_gen();
    if let Some(hit) = crate::path_cache::lookup_resolved_path(
        base_guest,
        raw_path,
        follow_last,
        cache_gen,
        guest_out,
        host_out,
    ) {
        return Ok(hit);
    }
    let mut cacheable = true;

    // Right-aligned remaining path queue so symlink targets can be prepended in-place.
    let mut rem_pos = PATH_MAX - raw_path.len();
    rem[rem_pos..PATH_MAX].copy_from_slice(raw_path);

    let mut cur_len: usize;
    if raw_path[0] == b'/' {
        guest_out[0] = b'/';
        cur_len = 1;
    } else if base_guest.is_empty() {
        guest_out[0] = b'/';
        cur_len = 1;
    } else {
        let blen = base_guest.len().min(PATH_MAX - 1);
        guest_out[..blen].copy_from_slice(&base_guest[..blen]);
        cur_len = blen;
    }

    let mut symlinks_followed = 0usize;

    while rem_pos < PATH_MAX {
        while rem_pos < PATH_MAX && rem[rem_pos] == b'/' {
            rem_pos += 1;
        }
        if rem_pos >= PATH_MAX {
            break;
        }
        let start = rem_pos;
        while rem_pos < PATH_MAX && rem[rem_pos] != b'/' {
            rem_pos += 1;
        }
        let comp_len = rem_pos - start;

        let mut peek = rem_pos;
        while peek < PATH_MAX && rem[peek] == b'/' {
            peek += 1;
        }
        let has_more = peek < PATH_MAX;

        if comp_len == 1 && rem[start] == b'.' {
            continue;
        }
        if comp_len == 2 && rem[start] == b'.' && rem[start + 1] == b'.' {
            if cur_len > 1 {
                while cur_len > 1 && guest_out[cur_len - 1] != b'/' {
                    cur_len -= 1;
                }
                if cur_len > 1 {
                    cur_len -= 1;
                }
            }
            continue;
        }

        let prev_cur_len = cur_len;
        if cur_len > 1 {
            if cur_len + 1 >= PATH_MAX {
                return Err(-ENAMETOOLONG);
            }
            guest_out[cur_len] = b'/';
            cur_len += 1;
        }
        if cur_len + comp_len >= PATH_MAX {
            return Err(-ENAMETOOLONG);
        }
        guest_out[cur_len..cur_len + comp_len].copy_from_slice(&rem[start..start + comp_len]);
        cur_len += comp_len;

        if has_more || follow_last {
            // Virtualize `/proc/{self,thread-self,<own_pid>}/{exe,root}` during path resolution so
            // `execve`/`open`/`stat` on `/proc/.../exe` target the guest binary and `/proc/.../root`
            // stays inside guest rootfs instead of escaping to Android host `/`.
            if is_self_exe(&guest_out[..cur_len]) && GUEST_EXEC_PATH_LEN > 0 {
                cacheable = false;
                symlinks_followed += 1;
                if symlinks_followed > 16 {
                    return Err(-ELOOP);
                }
                let tlen = GUEST_EXEC_PATH_LEN;
                guest_out[0] = b'/';
                cur_len = 1;
                let exe_ptr = (&raw const GUEST_EXEC_PATH) as *const u8;
                let exe_slice = core::slice::from_raw_parts(exe_ptr, tlen);
                if has_more {
                    if tlen + 1 > peek {
                        return Err(-ENAMETOOLONG);
                    }
                    rem[peek - 1] = b'/';
                    rem[peek - 1 - tlen..peek - 1].copy_from_slice(exe_slice);
                    rem_pos = peek - 1 - tlen;
                } else {
                    if tlen > PATH_MAX {
                        return Err(-ENAMETOOLONG);
                    }
                    rem[PATH_MAX - tlen..PATH_MAX].copy_from_slice(exe_slice);
                    rem_pos = PATH_MAX - tlen;
                }
                continue;
            }
            if is_self_root(&guest_out[..cur_len]) {
                cacheable = false;
                symlinks_followed += 1;
                if symlinks_followed > 16 {
                    return Err(-ELOOP);
                }
                guest_out[0] = b'/';
                cur_len = 1;
                continue;
            }
            let tr = guest_to_host(cfg, &guest_out[..cur_len], host_out).ok_or(-ENAMETOOLONG)?;
            if tr.kind != MountKind::VirtualProcSys {
                let host_slice = &host_out[..tr.host_len];
                let rl = if crate::path_cache::is_nonlink_cached(host_slice, cache_gen) {
                    -EINVAL
                } else if let Some(tlen) =
                    crate::path_cache::lookup_symlink(host_slice, cache_gen, link_buf)
                {
                    tlen as isize
                } else {
                    let r = syscall4(
                        SYS_READLINKAT,
                        AT_FDCWD as usize,
                        host_out.as_ptr() as usize,
                        link_buf.as_mut_ptr() as usize,
                        link_buf.len() - 1,
                    );
                    if r == -EINVAL {
                        crate::path_cache::record_nonlink(host_slice, cache_gen);
                    } else if r > 0 {
                        crate::path_cache::store_symlink(
                            host_slice,
                            &link_buf[..r as usize],
                            cache_gen,
                        );
                    } else {
                        cacheable = false;
                    }
                    r
                };
                if rl > 0 {
                    symlinks_followed += 1;
                    if symlinks_followed > 16 {
                        return Err(-ELOOP);
                    }
                    let tlen = rl as usize;
                    if link_buf[0] == b'/' {
                        guest_out[0] = b'/';
                        cur_len = 1;
                    } else {
                        cur_len = prev_cur_len;
                    }
                    if has_more {
                        if tlen + 1 > peek {
                            return Err(-ENAMETOOLONG);
                        }
                        rem[peek - 1] = b'/';
                        rem[peek - 1 - tlen..peek - 1].copy_from_slice(&link_buf[..tlen]);
                        rem_pos = peek - 1 - tlen;
                    } else {
                        if tlen > PATH_MAX {
                            return Err(-ENAMETOOLONG);
                        }
                        rem[PATH_MAX - tlen..PATH_MAX].copy_from_slice(&link_buf[..tlen]);
                        rem_pos = PATH_MAX - tlen;
                    }
                    continue;
                }
            }
        }
    }

    if cur_len == 0 {
        guest_out[0] = b'/';
        cur_len = 1;
    }
    guest_out[cur_len] = 0;
    let tr = guest_to_host(cfg, &guest_out[..cur_len], host_out).ok_or(-ENAMETOOLONG)?;
    if cacheable && tr.kind != MountKind::VirtualProcSys {
        crate::path_cache::store_resolved_path(
            base_guest,
            raw_path,
            follow_last,
            cache_gen,
            &guest_out[..cur_len],
            &host_out[..tr.host_len],
            tr.kind,
        );
    }
    Ok((cur_len, tr.host_len, tr.kind))
}}

#[inline(never)]
unsafe fn resolve_at_path_opts(
    cfg: &RuntimeConfig,
    dirfd: isize,
    user_ptr: usize,
    follow_last: bool,
    guest_out: &mut [u8; PATH_MAX],
    host_out: &mut [u8; PATH_MAX],
    work:&mut PathWork,
) -> Result<(usize, usize, MountKind), isize> { unsafe {
    let raw=&mut work.raw;
    let rlen = read_user_cstr(user_ptr, raw).ok_or(-ENAMETOOLONG)?;
    if rlen == 0 {
        guest_out[0] = 0;
        host_out[0] = 0;
        return Ok((0, 0, MountKind::Rootfs));
    }

    let base=&mut work.base;
    let base_len = if raw[0] == b'/' {
        base[0] = b'/';
        1
    } else {
        resolve_dirfd_base(cfg, dirfd, base, &mut work.rem, &mut work.link)?
    };
    resolve_guest_path_with_work(
        cfg,
        &base[..base_len],
        &raw[..rlen],
        follow_last,
        guest_out,
        host_out,&mut work.rem,&mut work.link,
    )
}}

#[inline]
fn cfg_mount_entries(cfg:&RuntimeConfig)->impl Iterator<Item=MountEntry<'_>>+Clone{
    core::iter::once(MountEntry{id:0,guest_prefix:b"/",kind:MountKind::Rootfs})
        .chain(cfg.binds[..cfg.bind_count].iter().map(|b|MountEntry{
            id:b.id,guest_prefix:b.guest_bytes(),kind:b.kind,
        }))
}

#[inline]
fn own_pid_u64() -> u64 {
    let p = unsafe { syscall1(SYS_GETPID, 0) };
    if p > 0 { p as u64 } else { 0 }
}

#[inline]
fn is_self_exe(guest: &[u8]) -> bool {
    crate::procfs_fallback::is_self_exe(guest, own_pid_u64)
}

#[inline]
fn is_self_root(guest: &[u8]) -> bool {
    crate::procfs_fallback::is_self_root(guest, own_pid_u64)
}

fn basename(path: &[u8]) -> &[u8] {
    let mut i = path.len();
    while i > 0 {
        i -= 1;
        if path[i] == b'/' {
            return &path[i + 1..];
        }
    }
    path
}

/// Build `<root>/.agclio-l2s/<ino><suffix>\0` into `out`.
fn build_l2s_host_path(
    cfg: &RuntimeConfig,
    ino: &[u8],
    suffix: &[u8],
    out: &mut [u8; PATH_MAX],
) -> Option<usize> {
    let root = cfg.root_bytes();
    const DIR: &[u8] = b"/.agclio-l2s/";
    let total = root.len() + DIR.len() + ino.len() + suffix.len();
    if total + 1 > out.len() {
        return None;
    }
    let mut p = 0;
    out[p..p + root.len()].copy_from_slice(root);
    p += root.len();
    out[p..p + DIR.len()].copy_from_slice(DIR);
    p += DIR.len();
    out[p..p + ino.len()].copy_from_slice(ino);
    p += ino.len();
    out[p..p + suffix.len()].copy_from_slice(suffix);
    p += suffix.len();
    out[p] = 0;
    Some(p)
}

/// If `host_path` is a Rootfs symlink pointing to `"/.agclio-l2s/<ino>"`, rewrite `host_path`
/// in-place to the backing file `"<root>/.agclio-l2s/<ino>"` so `lstat`/`statx` sees `S_IFREG`.
#[inline(never)]
unsafe fn maybe_deref_l2s_host(cfg: &RuntimeConfig, host_path: &mut [u8; PATH_MAX]) -> Option<usize> { unsafe {
    let mut lbuf = [0u8; 128];
    let rl = syscall4(
        SYS_READLINKAT,
        AT_FDCWD as usize,
        host_path.as_ptr() as usize,
        lbuf.as_mut_ptr() as usize,
        lbuf.len() - 1,
    );
    if rl <= 0 {
        return None;
    }
    let Some(ino) = l2s_target_ino(&lbuf[..rl as usize]) else {
        return None;
    };
    build_l2s_host_path(cfg, ino, b"", host_path)
}}

// Stable per-rootfs directory inode lock: not the .cnt inode, which is
// atomically replaced and may be removed. Only emulated hardlink mutations
// take it; successful native linkat never enters this path.
struct L2sLock {fd:usize, old_mask:u64}
impl Drop for L2sLock {
    fn drop(&mut self) {
        unsafe {
            let _=syscall1(SYS_CLOSE,self.fd);
            let _=syscall4(SYS_RT_SIGPROCMASK,SIG_SETMASK,&self.old_mask as *const u64 as usize,0,8);
        }
    }
}

unsafe fn lock_l2s_store(cfg:&RuntimeConfig,create:bool,store_dir:&mut [u8;PATH_MAX])->Result<L2sLock,isize> {unsafe {
    let root=cfg.root_bytes();
    const DIR:&[u8]=b"/.agclio-l2s";
    if root.len()+DIR.len()+1>store_dir.len(){return Err(-ENAMETOOLONG);}
    store_dir[..root.len()].copy_from_slice(root);
    store_dir[root.len()..root.len()+DIR.len()].copy_from_slice(DIR);
    store_dir[root.len()+DIR.len()]=0;
    if create {
        let mk=syscall3(SYS_MKDIRAT,AT_FDCWD as usize,store_dir.as_ptr() as usize,0o700);
        if mk<0 && mk!=-EEXIST{return Err(mk);}
    }
    // A guest async signal must not re-enter this thread's own flock
    // transaction through a second open file description. SIGSYS stays live
    // for any genuine host denial. No mask changes on native link success.
    let block=!(1u64<<(SIGSYS-1));
    let mut old_mask=0u64;
    let r=syscall4(SYS_RT_SIGPROCMASK,SIG_BLOCK,&block as *const u64 as usize,&mut old_mask as *mut u64 as usize,8);
    if r<0{return Err(r);}
    let fd=syscall4(SYS_OPENAT,AT_FDCWD as usize,store_dir.as_ptr() as usize,O_RDONLY|O_DIRECTORY|O_CLOEXEC,0);
    if fd<0 {
        let _=syscall4(SYS_RT_SIGPROCMASK,SIG_SETMASK,&old_mask as *const u64 as usize,0,8);
        return Err(fd);
    }
    let guard=L2sLock{fd:fd as usize,old_mask};
    let r=syscall2(SYS_FLOCK,guard.fd,2); // LOCK_EX
    if r<0{return Err(r);}
    Ok(guard)
}}

unsafe fn write_l2s_count(cnt_path: &[u8], val: u64) -> isize { unsafe {
    if val>99_999_999{return -EOVERFLOW;}
    // Preserve the existing eight-digit sidecar format. Replace atomically
    // rather than truncating a file a concurrent stat() might be reading.
    let Some(n)=cnt_path.iter().position(|&b|b==0) else{return -ENAMETOOLONG;};
    let mut scratch=match ScratchGuard::acquire(){Ok(s)=>s,Err(e)=>return e};
    let tmp=&mut scratch.slot_mut().aux;
    let mut pid_buf=[0u8;24];
    let mut seq_buf=[0u8;24];
    let pid=format_u64(syscall1(SYS_GETPID,0) as u64,&mut pid_buf);
    let seq=format_u64(TMP_SEQ.fetch_add(1,Ordering::Relaxed),&mut seq_buf);
    const SUFFIX:&[u8]=b".tmp-";
    let total=n+SUFFIX.len()+pid.len()+1+seq.len();
    if total+1>tmp.len(){return -ENAMETOOLONG;}
    tmp[..n].copy_from_slice(&cnt_path[..n]);
    let mut p=n;
    tmp[p..p+SUFFIX.len()].copy_from_slice(SUFFIX);p+=SUFFIX.len();
    tmp[p..p+pid.len()].copy_from_slice(pid);p+=pid.len();
    tmp[p]=b'-';p+=1;
    tmp[p..p+seq.len()].copy_from_slice(seq);p+=seq.len();tmp[p]=0;
    let fd=syscall4(SYS_OPENAT,AT_FDCWD as usize,tmp.as_ptr() as usize,
        O_WRONLY|O_CREAT|O_EXCL|O_CLOEXEC,0o600);
    if fd<0{return fd;}
    let mut buf=[0u8;8];
    let bytes=format_fixed8_u64(val,&mut buf);
    let wr=syscall3(SYS_WRITE,fd as usize,bytes.as_ptr() as usize,bytes.len());
    let cr=syscall1(SYS_CLOSE,fd as usize);
    let r=if wr<0 {wr} else if wr as usize !=bytes.len(){-EIO} else if cr<0{cr} else{
        syscall4(SYS_RENAMEAT,AT_FDCWD as usize,tmp.as_ptr() as usize,AT_FDCWD as usize,cnt_path.as_ptr() as usize)
    };
    if r<0 {let _=syscall3(SYS_UNLINKAT,AT_FDCWD as usize,tmp.as_ptr() as usize,0);}
    r
}}

/// If `host_path` points to `<root>/.agclio-l2s/<ino>`, return the stored hardlink count.
#[inline(never)]
unsafe fn l2s_count_for_host_path(
    cfg: &RuntimeConfig,
    host_path: &[u8],
    cnt_path: &mut [u8; PATH_MAX],
) -> Option<u64> { unsafe {
    let root = cfg.root_bytes();
    const DIR: &[u8] = b"/.agclio-l2s/";
    let prefix_len = root.len() + DIR.len();
    let hlen = host_path.len();
    if hlen <= prefix_len || &host_path[..root.len()] != root || &host_path[root.len()..prefix_len] != DIR {
        return None;
    }
    let ino = &host_path[prefix_len..hlen];
    if ino.is_empty() || ino.contains(&b'/') || ino.contains(&b'.') {
        return None;
    }
    build_l2s_host_path(cfg, ino, b".cnt", cnt_path)?;
    read_l2s_count(cnt_path)
}}

unsafe fn read_l2s_count(cnt_path: &[u8]) -> Option<u64> { unsafe {
    let fd = syscall4(
        SYS_OPENAT,
        AT_FDCWD as usize,
        cnt_path.as_ptr() as usize,
        O_RDONLY | O_CLOEXEC,
        0,
    );
    if fd < 0 {
        return None;
    }
    let mut buf = [0u8; 32];
    let n = syscall3(SYS_READ, fd as usize, buf.as_mut_ptr() as usize, buf.len());
    let _ = syscall1(SYS_CLOSE, fd as usize);
    if n != 8 {
        return None;
    }
    parse_decimal_u64(&buf[..n as usize])
}}

#[inline(never)]
unsafe fn handle_openat_tmpfile(
    cfg: &RuntimeConfig,
    host_dir: &[u8],
    flags: usize,
    mode: usize,
    tmp: &mut [u8; PATH_MAX],
) -> isize { unsafe {
    if !cfg.deny_linkat_for_test {
        let r = syscall4(
            SYS_OPENAT,
            AT_FDCWD as usize,
            host_dir.as_ptr() as usize,
            flags,
            mode,
        );
        if r >= 0 || (r != -EOPNOTSUPP && r != -EINVAL && r != -EISDIR) {
            return r;
        }
    }

    let pid = syscall1(SYS_GETPID, 0) as u64;
    let seq = TMP_SEQ.fetch_add(1, Ordering::Relaxed);
    let mut pid_buf = [0u8; 24];
    let mut seq_buf = [0u8; 24];
    let pid_s = format_u64(pid, &mut pid_buf);
    let seq_s = format_u64(seq, &mut seq_buf);

    let prefix = b"/.agclio-tmp-";
    let total = host_dir.len() + prefix.len() + pid_s.len() + 1 + seq_s.len();
    if total + 1 > tmp.len() {
        return -ENAMETOOLONG;
    }
    let mut p = 0;
    tmp[p..p + host_dir.len()].copy_from_slice(host_dir);
    p += host_dir.len();
    tmp[p..p + prefix.len()].copy_from_slice(prefix);
    p += prefix.len();
    tmp[p..p + pid_s.len()].copy_from_slice(pid_s);
    p += pid_s.len();
    tmp[p] = b'-';
    p += 1;
    tmp[p..p + seq_s.len()].copy_from_slice(seq_s);
    p += seq_s.len();
    tmp[p] = 0;

    let clean_flags = (flags & !(O_TMPFILE_BIT | O_DIRECTORY)) | O_CREAT | O_EXCL;
    let fd = syscall4(
        SYS_OPENAT,
        AT_FDCWD as usize,
        tmp.as_ptr() as usize,
        clean_flags,
        mode & 0o777,
    );
    if fd >= 0 {
        let _ = syscall3(SYS_UNLINKAT, AT_FDCWD as usize, tmp.as_ptr() as usize, 0);
    }
    fd
}}

unsafe fn l2s_ino_at(host:&[u8],out:&mut [u8;64])->usize {unsafe {
    let mut target=[0u8;128];
    let rl=syscall4(SYS_READLINKAT,AT_FDCWD as usize,host.as_ptr() as usize,
        target.as_mut_ptr() as usize,target.len()-1);
    if rl<=0{return 0;}
    if let Some(ino)=l2s_target_ino(&target[..rl as usize]) {
        if ino.len()<=out.len(){out[..ino.len()].copy_from_slice(ino);return ino.len();}
    }
    0
}}

unsafe fn unlink_l2s(cfg:&RuntimeConfig,host:&[u8],flags:usize,work:&mut PathWork)->isize {unsafe {
    let _lock=match lock_l2s_store(cfg,false,&mut work.raw){
        Ok(l)=>l,
        // No store means a dangling alias, so there is no backing to delete.
        Err(e) if e == -ENOENT=>return syscall3(SYS_UNLINKAT,AT_FDCWD as usize,host.as_ptr() as usize,flags),
        Err(e)=>return e,
    };
    // Re-read under the lock; a prior guessed target cannot authorize GC.
    let mut ino=[0u8;64];
    let len=l2s_ino_at(host,&mut ino);
    let cnt=&mut work.base;
    let known=len>0 && build_l2s_host_path(cfg,&ino[..len],b".cnt",cnt).is_some();
    let count=if known {read_l2s_count(cnt)}else{None};
    let r=syscall3(SYS_UNLINKAT,AT_FDCWD as usize,host.as_ptr() as usize,flags);
    if r!=0{return r;}
    // Unknown/corrupt metadata is not proof of a last alias. Retain backing
    // rather than discarding another live reference. A failed decrement
    // likewise leaves a conservative overcount, not lost data.
    if let Some(cur)=count {
        if cur>1 {let _=write_l2s_count(cnt,cur-1);}
        else if cur==1 {
            let backing=&mut work.rem;
            if build_l2s_host_path(cfg,&ino[..len],b"",backing).is_some(){
                let br=syscall3(SYS_UNLINKAT,AT_FDCWD as usize,backing.as_ptr() as usize,0);
                if br==0 {let _=syscall3(SYS_UNLINKAT,AT_FDCWD as usize,cnt.as_ptr() as usize,0);}
            }
        }
    }
    r
}}

// A BENEATH lookup can retain its true native dirfd only when the guest
// directory is exactly this held inode and its subtree contains no independent
// virtual bind. The kernel, not our string walker, enforces every RESOLVE bit.
#[inline(never)]
unsafe fn openat2_beneath(cfg:&RuntimeConfig,dirfd:isize,raw:&[u8],how:&[u64;3])->isize {unsafe {
    const RESOLVE_IN_ROOT:u64=0x10;
    const F_DUPFD_CLOEXEC:usize=1030;
    if how[2]&RESOLVE_IN_ROOT!=0{return -EINVAL;} // Linux forbids BENEATH|IN_ROOT
    if raw[0]==b'/' {
        // BENEATH itself rejects absolute names (EXDEV). Do not translate
        // them into relative names, or weaken the caller's kernel constraint.
        return syscall4(SYS_OPENAT2,dirfd as usize,raw.as_ptr() as usize,how.as_ptr() as usize,24);
    }
    // Pin actual directory identity for the remainder of this syscall, even
    // if a different thread closes/reuses its original descriptor.
    let held=if dirfd==AT_FDCWD {
        syscall4(SYS_OPENAT,AT_FDCWD as usize,b".\0".as_ptr() as usize,O_PATH|O_DIRECTORY|O_CLOEXEC,0)
    }else{
        syscall3(crate::sys::SYS_FCNTL,dirfd as usize,F_DUPFD_CLOEXEC,0)
    };
    if held<0{return held;}
    let result=(||->Result<isize,isize>{
        let mut scratch=ScratchGuard::acquire()?;
        let slot=scratch.slot_mut();
        let blen=resolve_dirfd_base(cfg,held,&mut slot.g,&mut slot.path.rem,&mut slot.path.link)?;
        let guest=&slot.g[..blen];
        let tr=guest_to_host(cfg,guest,&mut slot.h).ok_or(-ENAMETOOLONG)?;
        // A virtual nested mount cannot be represented by this native dirfd.
        // BENEATH may walk any path under its anchor (also via symlinks), so
        // never accidentally open the physical placeholder under such a bind.
        for b in &cfg.binds[..cfg.bind_count] {
            let prefix=b.guest_bytes();
            if prefix.len()>guest.len() && prefix.starts_with(guest)
                && (guest==b"/" || prefix[guest.len()]==b'/'){
                return Err(-ENOSYS);
            }
        }
        let mut live=core::mem::MaybeUninit::<Kstat>::uninit();
        let mut mapped=core::mem::MaybeUninit::<Kstat>::uninit();
        let r=syscall2(SYS_FSTAT,held as usize,live.as_mut_ptr() as usize);
        if r<0{return Err(r);}
        let r=syscall4(SYS_NEWFSTATAT,AT_FDCWD as usize,slot.h.as_ptr() as usize,
            mapped.as_mut_ptr() as usize,AT_SYMLINK_NOFOLLOW);
        if r<0{return Err(r);}
        let live=live.assume_init();
        let mapped=mapped.assume_init();
        if live.st_dev!=mapped.st_dev || live.st_ino!=mapped.st_ino || (mapped.st_mode&S_IFMT)!=S_IFDIR {
            return Err(-EXDEV);
        }
        let flags=how[0] as usize;
        if tr.kind==MountKind::ReadOnlyBind && ((flags&3)!=0 || (flags&(O_CREAT|O_TMPFILE_BIT|crate::sys::O_TRUNC))!=0){
            return Err(-EROFS);
        }
        // Keep relative path, pinned original anchor and all original bits.
        Ok(syscall4(SYS_OPENAT2,held as usize,raw.as_ptr() as usize,how.as_ptr() as usize,24))
    })();
    let _=syscall1(SYS_CLOSE,held as usize);
    match result{Ok(r)=>r,Err(e)=>e}
}}

// openat2 is a separate syscall ABI, not openat with ignored RESOLVE flags.
// resolve=0 uses the existing guest translator. BENEATH uses a pinned
// native directory only when one physical subtree represents the guest.
#[inline(never)]
unsafe fn handle_openat2(cfg:&RuntimeConfig,x:&[u64;9])->isize {unsafe {
    const HOW_SIZE:usize=24;
    let len=x[3] as usize;
    if len<HOW_SIZE{return -EINVAL;}
    if len>cfg.pagesz as usize{return -crate::sys::E2BIG;}
    let ptr=x[2] as usize;
    // Linux copy_struct_from_user accepts zero-only future ABI extensions.
    // Snapshot before interpreting flags: never re-read caller-controlled how.
    let mut how=[0u64;3];
    let raw_how=core::slice::from_raw_parts_mut(how.as_mut_ptr().cast::<u8>(),HOW_SIZE);
    let r=crate::guest_memory::read_exact(ptr,raw_how);
    if let Err(e)=r{return e;}
    let mut extra=[0u8;256];
    let mut off=HOW_SIZE;
    while off<len {
        let n=(len-off).min(extra.len());
        let Some(addr)=ptr.checked_add(off) else{return -14;};
        if let Err(e)=crate::guest_memory::read_exact(addr,&mut extra[..n]){return e;}
        if extra[..n].iter().any(|&b|b!=0){return -crate::sys::E2BIG;}
        off+=n;
    }
    let mut scratch=match ScratchGuard::acquire(){Ok(s)=>s,Err(e)=>return e};
    let slot=scratch.slot_mut();
    let raw=&mut slot.path.raw;
    let rlen=match crate::guest_memory::read_cstr(x[1] as usize,raw,cfg.pagesz as usize){
        Ok(0)=>return -ENOENT,Ok(n)=>n,Err(e)=>return e,
    };
    let dirfd=x[0] as i32 as isize;
    const RESOLVE_BENEATH:u64=0x08;
    if how[2]&RESOLVE_BENEATH!=0{
        return openat2_beneath(cfg,dirfd,&raw[..rlen+1],&how);
    }
    if how[2]!=0{return -ENOSYS;}
    let base=&mut slot.path.base;
    let baselen=if raw[0]==b'/' {base[0]=b'/';1}
        else {match resolve_dirfd_base(cfg,dirfd,base,&mut slot.path.rem,&mut slot.path.link){Ok(n)=>n,Err(e)=>return e}};
    let flags=how[0] as usize;
    let trailing_slash=raw[rlen-1]==b'/';
    let follow_last=trailing_slash || ((flags&O_NOFOLLOW)==0 && (flags&(O_CREAT|O_EXCL))!=(O_CREAT|O_EXCL));
    let (glen,mut hlen,kind)=match resolve_guest_path_with_work(cfg,&base[..baselen],&raw[..rlen],
        follow_last,&mut slot.g,&mut slot.h,&mut slot.path.rem,&mut slot.path.link){Ok(v)=>v,Err(e)=>return e};
    if kind==MountKind::ReadOnlyBind && ((flags&3)!=0 || (flags&(O_CREAT|O_TMPFILE_BIT|crate::sys::O_TRUNC))!=0){
        return -EROFS;
    }
    // A trailing slash is part of native directory/symlink semantics.
    if trailing_slash && hlen>0 && slot.h[hlen-1]!=b'/' {
        if hlen+1>=slot.h.len(){return -ENAMETOOLONG;}
        slot.h[hlen]=b'/';hlen+=1;slot.h[hlen]=0;
    }
    // Passing the known-size snapshot after validating zero extension is
    // equivalent to the kernel's copy_struct_from_user. Native flags/mode
    // validation and native kernel/outer-seccomp errors are preserved.
    // A synthetic Rootfs hardlink is a logical regular file. Preserve native
    // O_PATH|O_NOFOLLOW semantics for real symlinks and retry only native ELOOP
    // for non-O_PATH opens, leaving successful ordinary opens untouched.
    let l2s_nofollow=kind==MountKind::Rootfs && !trailing_slash && flags&O_NOFOLLOW!=0;
    if l2s_nofollow && flags&O_PATH!=0 {
        let _=maybe_deref_l2s_host(cfg,&mut slot.h);
    }
    let r=syscall4(SYS_OPENAT2,AT_FDCWD as usize,slot.h.as_ptr() as usize,how.as_ptr() as usize,HOW_SIZE);
    if l2s_nofollow && flags&O_PATH==0 && r == -ELOOP && maybe_deref_l2s_host(cfg,&mut slot.h).is_some() {
        return syscall4(SYS_OPENAT2,AT_FDCWD as usize,slot.h.as_ptr() as usize,how.as_ptr() as usize,HOW_SIZE);
    }
    if r == -EACCES {
        if let Some(fd) = crate::procfs_fallback::try_open_restricted_proc(cfg, &slot.g[..glen], flags) {
            return fd;
        }
    }
    r
}}

#[inline(always)]
unsafe fn maybe_fake_root_kstat(cfg: &RuntimeConfig, r: isize, stat_ptr: usize) { unsafe {
    if r == 0 && cfg.fake_root && stat_ptr != 0 {
        let base = stat_ptr as *mut u8;
        core::ptr::write_unaligned(base.add(core::mem::offset_of!(Kstat, st_uid)) as *mut u32, 0);
        core::ptr::write_unaligned(base.add(core::mem::offset_of!(Kstat, st_gid)) as *mut u32, 0);
    }
}}

#[inline(always)]
unsafe fn maybe_fake_root_statx(cfg: &RuntimeConfig, r: isize, statx_ptr: usize) { unsafe {
    // Linux UAPI struct statx fixed offsets: stx_uid=20, stx_gid=24 (both __u32).
    if r == 0 && cfg.fake_root && statx_ptr != 0 {
        let base = statx_ptr as *mut u8;
        core::ptr::write_unaligned(base.add(20) as *mut u32, 0);
        core::ptr::write_unaligned(base.add(24) as *mut u32, 0);
    }
}}

#[inline(always)]
unsafe fn write_fake_root_res_ids(r_ptr: usize, e_ptr: usize, s_ptr: usize) { unsafe {
    if r_ptr != 0 {
        core::ptr::write_unaligned(r_ptr as *mut u32, 0);
    }
    if e_ptr != 0 {
        core::ptr::write_unaligned(e_ptr as *mut u32, 0);
    }
    if s_ptr != 0 {
        core::ptr::write_unaligned(s_ptr as *mut u32, 0);
    }
}}

#[inline(never)]
unsafe fn handle_single_path(cfg: &RuntimeConfig, nr: usize, x: &[u64; 9]) -> isize { unsafe {
    let mut scratch = match ScratchGuard::acquire() {Ok(s)=>s,Err(e)=>return e};
    handle_single_path_with_slot(cfg, nr, x, scratch.slot_mut())
}}

#[inline(never)]
unsafe fn handle_single_path_with_slot(
    cfg: &RuntimeConfig,
    nr: usize,
    x: &[u64; 9],
    slot: &mut ScratchSlot,
) -> isize { unsafe {
    let g = &mut slot.g;
    let h = &mut slot.h;
    match nr {
        SYS_GETCWD => {
            let user_buf = x[0] as *mut u8;
            let user_sz = x[1] as usize;
            if user_buf.is_null() || user_sz == 0 {
                return -EINVAL;
            }
            let glen = current_guest_cwd(cfg, g, &mut slot.path.rem, &mut slot.path.link);
            if glen + 1 > user_sz {
                return -ERANGE;
            }
            core::ptr::copy_nonoverlapping(g.as_ptr(), user_buf, glen + 1);
            (glen + 1) as isize
        }
        SYS_CHDIR => match resolve_at_path_opts(cfg, AT_FDCWD, x[0] as usize, true, g, h, &mut slot.path) {
            Ok(_) => {
                let r = syscall1(SYS_CHDIR, h.as_ptr() as usize);
                if r == 0 {
                    invalidate_cwd_cache();
                }
                r
            }
            Err(e) => e,
        },
        SYS_STATFS => match resolve_at_path_opts(cfg, AT_FDCWD, x[0] as usize, true, g, h, &mut slot.path) {
            Ok(_) => syscall2(SYS_STATFS, h.as_ptr() as usize, x[1] as usize),
            Err(e) => e,
        },
        SYS_TRUNCATE => match resolve_at_path_opts(cfg, AT_FDCWD, x[0] as usize, true, g, h, &mut slot.path) {
            Ok((_, _, MountKind::ReadOnlyBind)) => -EROFS,
            Ok(_) => syscall2(SYS_TRUNCATE, h.as_ptr() as usize, x[1] as usize),
            Err(e) => e,
        },
        SYS_INOTIFY_ADD_WATCH => {
            match resolve_at_path_opts(cfg, AT_FDCWD, x[1] as usize, true, g, h, &mut slot.path) {
                Ok(_) => syscall3(
                    SYS_INOTIFY_ADD_WATCH,
                    x[0] as usize,
                    h.as_ptr() as usize,
                    x[2] as usize,
                ),
                Err(e) => e,
            }
        }
        SYS_OPENAT => {
            let flags = x[2] as usize;
            let follow_last = (flags & O_NOFOLLOW) == 0;
            match resolve_at_path_opts(cfg, x[0] as isize, x[1] as usize, follow_last, g, h, &mut slot.path) {
                Ok((glen, hlen, kind)) => {
                    if kind == MountKind::ReadOnlyBind
                        && ((flags & 0o3) != 0 || (flags & O_CREAT) != 0 || (flags & O_TMPFILE_BIT) != 0)
                    {
                        return -EROFS;
                    }
                    if (flags & O_TMPFILE_BIT) != 0 {
                        return handle_openat_tmpfile(cfg, &h[..hlen], flags, x[3] as usize, &mut slot.path.raw);
                    }
                    let l2s_nofollow=kind==MountKind::Rootfs && flags&O_NOFOLLOW!=0;
                    if l2s_nofollow && flags&O_PATH!=0 {
                        let _=maybe_deref_l2s_host(cfg,h);
                    }
                    let r=syscall4(
                        SYS_OPENAT,
                        AT_FDCWD as usize,
                        h.as_ptr() as usize,
                        flags,
                        x[3] as usize,
                    );
                    // No additional filesystem syscall on any successful normal open.
                    // The kernel still enforces O_NOFOLLOW on the backing name.
                    if l2s_nofollow && flags&O_PATH==0 && r == -ELOOP && maybe_deref_l2s_host(cfg,h).is_some() {
                        return syscall4(SYS_OPENAT,AT_FDCWD as usize,h.as_ptr() as usize,flags,x[3] as usize);
                    }
                    if r == -EACCES {
                        if let Some(fd) = crate::procfs_fallback::try_open_restricted_proc(cfg, &g[..glen], flags) {
                            return fd;
                        }
                    }
                    r
                }
                Err(e) => e,
            }
        }
        SYS_NEWFSTATAT => {
            let flags = x[3] as usize;
            let follow_last = (flags & AT_SYMLINK_NOFOLLOW) == 0;
            match resolve_at_path_opts(cfg, x[0] as isize, x[1] as usize, follow_last, g, h, &mut slot.path) {
                Ok((0, _, _)) => {
                    let r = syscall4(
                        SYS_NEWFSTATAT,
                        x[0] as usize,
                        x[1] as usize,
                        x[2] as usize,
                        flags,
                    );
                    maybe_fake_root_kstat(cfg, r, x[2] as usize);
                    r
                }
                Ok((_, mut hlen, kind)) => {
                    let mut r = syscall4(
                        SYS_NEWFSTATAT,
                        AT_FDCWD as usize,
                        h.as_ptr() as usize,
                        x[2] as usize,
                        flags,
                    );
                    if r == 0 && !follow_last && kind == MountKind::Rootfs && x[2] != 0 {
                        let mode = core::ptr::read_unaligned(
                            (x[2] as *const u8).add(core::mem::offset_of!(Kstat, st_mode))
                                as *const u32,
                        );
                        if (mode & S_IFMT) == S_IFLNK {
                            if let Some(rewritten_len) = maybe_deref_l2s_host(cfg, h) {
                                hlen = rewritten_len;
                                r = syscall4(
                                    SYS_NEWFSTATAT,
                                    AT_FDCWD as usize,
                                    h.as_ptr() as usize,
                                    x[2] as usize,
                                    flags,
                                );
                            }
                        }
                    }
                    if r == 0 && kind == MountKind::Rootfs && x[2] != 0 {
                        if let Some(cnt) = l2s_count_for_host_path(cfg, &h[..hlen], &mut slot.path.raw) {
                            core::ptr::write_unaligned(
                                (x[2] as *mut u8).add(core::mem::offset_of!(Kstat, st_nlink))
                                    as *mut u32,
                                cnt as u32,
                            );
                        }
                    }
                    maybe_fake_root_kstat(cfg, r, x[2] as usize);
                    r
                }
                Err(e) => e,
            }
        }
        SYS_STATX => {
            const STATX_TYPE: u32 = 0x0001;
            let flags = x[2] as usize;
            let follow_last = (flags & AT_SYMLINK_NOFOLLOW) == 0;
            match resolve_at_path_opts(cfg, x[0] as isize, x[1] as usize, follow_last, g, h, &mut slot.path) {
                Ok((0, _, _)) => {
                    let r = syscall5(
                        SYS_STATX,
                        x[0] as usize,
                        x[1] as usize,
                        flags,
                        x[3] as usize,
                        x[4] as usize,
                    );
                    maybe_fake_root_statx(cfg, r, x[4] as usize);
                    r
                }
                Ok((_, mut hlen, kind)) => {
                    let mut r = syscall5(
                        SYS_STATX,
                        AT_FDCWD as usize,
                        h.as_ptr() as usize,
                        flags,
                        x[3] as usize,
                        x[4] as usize,
                    );
                    if r == 0 && !follow_last && kind == MountKind::Rootfs && x[4] != 0 {
                        let stx_ptr = x[4] as *const u8;
                        let stx_mask = core::ptr::read_unaligned(stx_ptr as *const u32);
                        let stx_mode =
                            core::ptr::read_unaligned(stx_ptr.add(28) as *const u16) as u32;
                        if (stx_mask & STATX_TYPE) == 0 || (stx_mode & S_IFMT) == S_IFLNK {
                            if let Some(rewritten_len) = maybe_deref_l2s_host(cfg, h) {
                                hlen = rewritten_len;
                                r = syscall5(
                                    SYS_STATX,
                                    AT_FDCWD as usize,
                                    h.as_ptr() as usize,
                                    flags,
                                    x[3] as usize,
                                    x[4] as usize,
                                );
                            }
                        }
                    }
                    if r == 0 && kind == MountKind::Rootfs && x[4] != 0 {
                        if let Some(cnt) = l2s_count_for_host_path(cfg, &h[..hlen], &mut slot.path.raw) {
                            core::ptr::write_unaligned(
                                (x[4] as *mut u8).add(16) as *mut u32,
                                cnt as u32,
                            );
                        }
                    }
                    maybe_fake_root_statx(cfg, r, x[4] as usize);
                    r
                }
                Err(e) => e,
            }
        }
        SYS_FACCESSAT | SYS_FACCESSAT2 => {
            let follow_last = nr == SYS_FACCESSAT || (x[3] as usize & AT_SYMLINK_NOFOLLOW) == 0;
            match resolve_at_path_opts(cfg, x[0] as isize, x[1] as usize, follow_last, g, h, &mut slot.path) {
                Ok(_) => syscall4(
                    nr,
                    AT_FDCWD as usize,
                    h.as_ptr() as usize,
                    x[2] as usize,
                    x[3] as usize,
                ),
                Err(e) => e,
            }
        }
        SYS_READLINKAT => {
            match resolve_at_path_opts(cfg, x[0] as isize, x[1] as usize, false, g, h, &mut slot.path) {
                Ok((glen, _, kind)) => {
                    let guest_path = &g[..glen];
                    if guest_path.starts_with(b"/proc/") {
                        let bufsiz = x[3] as isize;
                        if bufsiz <= 0 {
                            return -EINVAL;
                        }
                        if x[2] == 0 {
                            return -EFAULT;
                        }
                        let max_out = bufsiz as usize;
                        let dst = x[2] as *mut u8;
                        if is_self_exe(guest_path) && GUEST_EXEC_PATH_LEN > 0 {
                            let sz = max_out.min(GUEST_EXEC_PATH_LEN);
                            core::ptr::copy_nonoverlapping(
                                (&raw const GUEST_EXEC_PATH) as *const u8,
                                dst,
                                sz,
                            );
                            return sz as isize;
                        }
                        if is_self_root(guest_path) {
                            *dst = b'/';
                            return 1;
                        }
                        if crate::procfs_fallback::is_proc_host_path_link(guest_path) {
                            let r = syscall4(
                                SYS_READLINKAT,
                                AT_FDCWD as usize,
                                h.as_ptr() as usize,
                                slot.path.raw.as_mut_ptr() as usize,
                                slot.path.raw.len(),
                            );
                            if r <= 0 {
                                return r;
                            }
                            let raw_slice = &slot.path.raw[..r as usize];
                            if let Some(tlen) = crate::procfs_fallback::translate_proc_readlink_target(
                                cfg,
                                raw_slice,
                                &mut slot.path.base,
                                &mut slot.path.rem,
                            ) {
                                let sz = max_out.min(tlen);
                                core::ptr::copy_nonoverlapping(slot.path.base.as_ptr(), dst, sz);
                                return sz as isize;
                            }
                            let sz = max_out.min(raw_slice.len());
                            core::ptr::copy_nonoverlapping(raw_slice.as_ptr(), dst, sz);
                            return sz as isize;
                        }
                    }
                    if kind == MountKind::Rootfs {
                        let mut probe = [0u8; 128];
                        let pr = syscall4(
                            SYS_READLINKAT,
                            AT_FDCWD as usize,
                            h.as_ptr() as usize,
                            probe.as_mut_ptr() as usize,
                            probe.len() - 1,
                        );
                        if pr > 0 && l2s_target_ino(&probe[..pr as usize]).is_some() {
                            return -EINVAL;
                        }
                    }
                    syscall4(
                        SYS_READLINKAT,
                        AT_FDCWD as usize,
                        h.as_ptr() as usize,
                        x[2] as usize,
                        x[3] as usize,
                    )
                }
                Err(e) => e,
            }
        }
        SYS_MKDIRAT => {
            match resolve_at_path_opts(cfg, x[0] as isize, x[1] as usize, false, g, h, &mut slot.path) {
                Ok((_, _, MountKind::ReadOnlyBind)) => -EROFS,
                Ok(_) => syscall3(SYS_MKDIRAT, AT_FDCWD as usize, h.as_ptr() as usize, x[2] as usize),
                Err(e) => e,
            }
        }
        SYS_MKNODAT => {
            match resolve_at_path_opts(cfg, x[0] as isize, x[1] as usize, false, g, h, &mut slot.path) {
                Ok((_, _, MountKind::ReadOnlyBind)) => -EROFS,
                Ok(_) => syscall4(
                    SYS_MKNODAT,
                    AT_FDCWD as usize,
                    h.as_ptr() as usize,
                    x[2] as usize,
                    x[3] as usize,
                ),
                Err(e) => e,
            }
        }
        SYS_UNLINKAT => {
            let flags = x[2] as usize;
            match resolve_at_path_opts(cfg, x[0] as isize, x[1] as usize, false, g, h, &mut slot.path) {
                Ok((_, _, MountKind::ReadOnlyBind)) => -EROFS,
                Ok((_, _, kind)) => {
                    let mut ino=[0u8;64];
                    let len=if (flags&AT_REMOVEDIR)==0 && kind==MountKind::Rootfs {
                        l2s_ino_at(h,&mut ino)
                    }else{0};
                    let r=if len!=0 {
                        unlink_l2s(cfg,h,flags,&mut slot.path)
                    }else{
                        syscall3(SYS_UNLINKAT,AT_FDCWD as usize,h.as_ptr() as usize,flags)
                    };
                    if r==0 {bump_nonlink_gen();}
                    r
                }
                Err(e)=>e,
            }
        }
        SYS_SYMLINKAT => {
            match resolve_at_path_opts(cfg, x[1] as isize, x[2] as usize, false, g, h, &mut slot.path) {
                Ok((_, _, MountKind::ReadOnlyBind)) => -EROFS,
                Ok(_) => {
                    let r = syscall3(
                        SYS_SYMLINKAT,
                        x[0] as usize,
                        AT_FDCWD as usize,
                        h.as_ptr() as usize,
                    );
                    if r == 0 {
                        bump_nonlink_gen();
                    }
                    r
                }
                Err(e) => e,
            }
        }
        SYS_FCHMODAT | SYS_FCHMODAT2 => {
            let follow_last = nr == SYS_FCHMODAT || (x[3] as usize & AT_SYMLINK_NOFOLLOW) == 0;
            match resolve_at_path_opts(cfg, x[0] as isize, x[1] as usize, follow_last, g, h, &mut slot.path) {
                Ok((_, _, MountKind::ReadOnlyBind)) => -EROFS,
                Ok(_) => syscall4(
                    nr,
                    AT_FDCWD as usize,
                    h.as_ptr() as usize,
                    x[2] as usize,
                    x[3] as usize,
                ),
                Err(e) => e,
            }
        }
        SYS_UTIMENSAT => {
            if x[1] == 0 {
                // futimens(fd, times) passes pathname == NULL.
                return syscall4(SYS_UTIMENSAT, x[0] as usize, 0, x[2] as usize, x[3] as usize);
            }
            let follow_last = (x[3] as usize & AT_SYMLINK_NOFOLLOW) == 0;
            match resolve_at_path_opts(cfg, x[0] as isize, x[1] as usize, follow_last, g, h, &mut slot.path) {
                Ok((_, _, MountKind::ReadOnlyBind)) => -EROFS,
                Ok(_) => syscall4(
                    SYS_UTIMENSAT,
                    AT_FDCWD as usize,
                    h.as_ptr() as usize,
                    x[2] as usize,
                    x[3] as usize,
                ),
                Err(e) => e,
            }
        }
        SYS_FCHOWNAT => {
            let follow_last = (x[4] as usize & AT_SYMLINK_NOFOLLOW) == 0;
            match resolve_at_path_opts(cfg, x[0] as isize, x[1] as usize, follow_last, g, h, &mut slot.path) {
                Ok((_, _, MountKind::ReadOnlyBind)) => -EROFS,
                Ok(_) => {
                    if cfg.fake_root {
                        0
                    } else {
                        syscall5(
                            SYS_FCHOWNAT,
                            AT_FDCWD as usize,
                            h.as_ptr() as usize,
                            x[2] as usize,
                            x[3] as usize,
                            x[4] as usize,
                        )
                    }
                }
                Err(e) => e,
            }
        }
        SYS_GETXATTR | SYS_LGETXATTR => {
            let follow_last = nr == SYS_GETXATTR;
            match resolve_at_path_opts(cfg, AT_FDCWD, x[0] as usize, follow_last, g, h, &mut slot.path) {
                Ok((_, _, kind)) => {
                    if !follow_last && kind == MountKind::Rootfs {
                        let _ = maybe_deref_l2s_host(cfg, h);
                    }
                    syscall4(nr, h.as_ptr() as usize, x[1] as usize, x[2] as usize, x[3] as usize)
                }
                Err(e) => e,
            }
        }
        SYS_LISTXATTR | SYS_LLISTXATTR => {
            let follow_last = nr == SYS_LISTXATTR;
            match resolve_at_path_opts(cfg, AT_FDCWD, x[0] as usize, follow_last, g, h, &mut slot.path) {
                Ok((_, _, kind)) => {
                    if !follow_last && kind == MountKind::Rootfs {
                        let _ = maybe_deref_l2s_host(cfg, h);
                    }
                    syscall3(nr, h.as_ptr() as usize, x[1] as usize, x[2] as usize)
                }
                Err(e) => e,
            }
        }
        SYS_SETXATTR | SYS_LSETXATTR => {
            let follow_last = nr == SYS_SETXATTR;
            match resolve_at_path_opts(cfg, AT_FDCWD, x[0] as usize, follow_last, g, h, &mut slot.path) {
                Ok((_, _, MountKind::ReadOnlyBind)) => -EROFS,
                Ok((_, _, kind)) => {
                    if !follow_last && kind == MountKind::Rootfs {
                        let _ = maybe_deref_l2s_host(cfg, h);
                    }
                    syscall5(
                        nr,
                        h.as_ptr() as usize,
                        x[1] as usize,
                        x[2] as usize,
                        x[3] as usize,
                        x[4] as usize,
                    )
                }
                Err(e) => e,
            }
        }
        SYS_REMOVEXATTR | SYS_LREMOVEXATTR => {
            let follow_last = nr == SYS_REMOVEXATTR;
            match resolve_at_path_opts(cfg, AT_FDCWD, x[0] as usize, follow_last, g, h, &mut slot.path) {
                Ok((_, _, MountKind::ReadOnlyBind)) => -EROFS,
                Ok((_, _, kind)) => {
                    if !follow_last && kind == MountKind::Rootfs {
                        let _ = maybe_deref_l2s_host(cfg, h);
                    }
                    syscall2(nr, h.as_ptr() as usize, x[1] as usize)
                }
                Err(e) => e,
            }
        }
        _ => -ENOSYS,
    }
}}

#[inline]
unsafe fn invoke_sockaddr_in(nr: usize, x: &[u64; 9], addr: usize, addrlen: usize) -> isize { unsafe {
    if nr == SYS_SENDTO {
        syscall6(
            SYS_SENDTO,
            x[0] as usize,
            x[1] as usize,
            x[2] as usize,
            x[3] as usize,
            addr,
            addrlen,
        )
    } else {
        syscall3(nr, x[0] as usize, addr, addrlen)
    }
}}

#[inline(never)]
unsafe fn handle_sockaddr(cfg: &RuntimeConfig, nr: usize, x: &[u64; 9]) -> isize { unsafe {
    let (addr_ptr, addrlen) = if nr == SYS_SENDTO {
        (x[4] as usize, x[5] as usize)
    } else {
        (x[1] as usize, x[2] as usize)
    };
    if addr_ptr == 0 || addrlen <= 2 || (addrlen as isize) < 0 {
        return invoke_sockaddr_in(nr, x, addr_ptr, addrlen);
    }
    let mut head = [0u8; 3];
    if let Err(e) = crate::guest_memory::read_exact(addr_ptr, &mut head) {
        return e;
    }
    let family = u16::from_ne_bytes([head[0], head[1]]);
    // Non-Unix families and abstract Unix namespace (`\0...`) pass through untouched.
    if family != AF_UNIX || head[2] == 0 {
        return invoke_sockaddr_in(nr, x, addr_ptr, addrlen);
    }

    let copy_n = addrlen.min(110);
    let mut raw_in = [0u8; 110];
    if let Err(e) = crate::guest_memory::read_exact(addr_ptr, &mut raw_in[..copy_n]) {
        return e;
    }
    let max_sun = copy_n - 2;
    let mut sun_len = 0usize;
    while sun_len < max_sun && raw_in[2 + sun_len] != 0 {
        sun_len += 1;
    }
    if sun_len == 0 {
        return invoke_sockaddr_in(nr, x, addr_ptr, addrlen);
    }
    let sun_slice = &raw_in[2..2 + sun_len];

    let mut scratch = match ScratchGuard::acquire() {Ok(s)=>s,Err(e)=>return e};
    let slot = scratch.slot_mut();
    let cwd_len = if sun_slice[0] == b'/' {
        slot.cwd[0] = b'/';
        1
    } else {
        current_guest_cwd(cfg, &mut slot.cwd, &mut slot.path.rem, &mut slot.path.link)
    };
    let follow_last = nr != SYS_BIND;
    let (_, hlen, kind) = match resolve_guest_path_with_work(
        cfg,
        &slot.cwd[..cwd_len],
        sun_slice,
        follow_last,
        &mut slot.g,
        &mut slot.h,
        &mut slot.path.rem,
        &mut slot.path.link,
    ) {
        Ok(v) => v,
        Err(e) => return e,
    };
    if nr == SYS_BIND && kind == MountKind::ReadOnlyBind {
        return -EROFS;
    }
    let mut sun_out = [0u8; 110];
    let fam_bytes = AF_UNIX.to_ne_bytes();
    sun_out[0] = fam_bytes[0];
    sun_out[1] = fam_bytes[1];
    if hlen <= 107 {
        sun_out[2..2 + hlen].copy_from_slice(&slot.h[..hlen]);
        sun_out[2 + hlen] = 0;
        let r = invoke_sockaddr_in(nr, x, sun_out.as_ptr() as usize, 2 + hlen + 1);
        if nr == SYS_BIND && r == 0 {
            let mut st = core::mem::MaybeUninit::<Kstat>::zeroed();
            if syscall2(SYS_FSTAT, x[0] as usize, st.as_mut_ptr() as usize) == 0 {
                let st = st.assume_init();
                unix_bind_record(st.st_dev, st.st_ino, &sun_out[2..2 + hlen], sun_slice);
            }
        }
        return r;
    }

    // Android app_data_file paths frequently exceed the 107-byte sun_path limit.
    // Open parent dir with O_PATH and bind/connect/sendto via `/proc/self/fd/<dfd>/<leaf>`.
    let mut slash = hlen;
    while slash > 0 && slot.h[slash - 1] != b'/' {
        slash -= 1;
    }
    if slash == 0 || slash == hlen {
        return -ENAMETOOLONG;
    }
    let leaf_len = hlen - slash;
    let parent_ptr = if slash == 1 {
        b"/\0".as_ptr() as usize
    } else {
        slot.h[slash - 1] = 0;
        slot.h.as_ptr() as usize
    };
    let dfd = syscall4(
        SYS_OPENAT,
        AT_FDCWD as usize,
        parent_ptr,
        O_PATH | O_CLOEXEC | O_DIRECTORY,
        0,
    );
    if dfd < 0 {
        return dfd;
    }
    let mut num_buf = [0u8; 24];
    let num_slice = format_u64(dfd as u64, &mut num_buf);
    const PROC_FD_PREFIX: &[u8] = b"/proc/self/fd/";
    let short_len = PROC_FD_PREFIX.len() + num_slice.len() + 1 + leaf_len;
    if short_len > 107 {
        let _ = syscall1(SYS_CLOSE, dfd as usize);
        return -ENAMETOOLONG;
    }
    let mut pos = 2usize;
    sun_out[pos..pos + PROC_FD_PREFIX.len()].copy_from_slice(PROC_FD_PREFIX);
    pos += PROC_FD_PREFIX.len();
    sun_out[pos..pos + num_slice.len()].copy_from_slice(num_slice);
    pos += num_slice.len();
    sun_out[pos] = b'/';
    pos += 1;
    sun_out[pos..pos + leaf_len].copy_from_slice(&slot.h[slash..hlen]);
    pos += leaf_len;
    sun_out[pos] = 0;
    let r = invoke_sockaddr_in(nr, x, sun_out.as_ptr() as usize, pos + 1);
    let _ = syscall1(SYS_CLOSE, dfd as usize);
    if nr == SYS_BIND && r == 0 {
        let mut st = core::mem::MaybeUninit::<Kstat>::zeroed();
        if syscall2(SYS_FSTAT, x[0] as usize, st.as_mut_ptr() as usize) == 0 {
            let st = st.assume_init();
            unix_bind_record(st.st_dev, st.st_ino, &sun_out[2..pos], sun_slice);
        }
    }
    r
}}

#[inline(never)]
unsafe fn handle_sockname_out(cfg: &RuntimeConfig, nr: usize, x: &[u64; 9]) -> isize { unsafe {
    let (addr_ptr, addrlen_ptr) = if nr == SYS_RECVFROM {
        (x[4] as usize, x[5] as usize)
    } else {
        (x[1] as usize, x[2] as usize)
    };
    if addr_ptr == 0 || addrlen_ptr == 0 {
        return if nr == SYS_RECVFROM {
            syscall6(SYS_RECVFROM, x[0] as usize, x[1] as usize, x[2] as usize, x[3] as usize, addr_ptr, addrlen_ptr)
        } else {
            syscall3(nr, x[0] as usize, addr_ptr, addrlen_ptr)
        };
    }

    let mut cap_bytes = [0u8; 4];
    if let Err(e) = crate::guest_memory::read_exact(addrlen_ptr, &mut cap_bytes) {
        return e;
    }
    let orig_cap_i32 = i32::from_ne_bytes(cap_bytes);
    if orig_cap_i32 < 0 {
        return -EINVAL;
    }
    let orig_cap = orig_cap_i32 as usize;

    let mut kaddr = [0u8; 128];
    let mut klen: u32 = kaddr.len() as u32;
    let r = if nr == SYS_RECVFROM {
        syscall6(
            SYS_RECVFROM,
            x[0] as usize,
            x[1] as usize,
            x[2] as usize,
            x[3] as usize,
            kaddr.as_mut_ptr() as usize,
            &mut klen as *mut u32 as usize,
        )
    } else {
        syscall3(
            nr,
            x[0] as usize,
            kaddr.as_mut_ptr() as usize,
            &mut klen as *mut u32 as usize,
        )
    };
    if r < 0 {
        return r;
    }

    let klen_usize = (klen as usize).min(kaddr.len());
    if klen_usize > 2 {
        let family = u16::from_ne_bytes([kaddr[0], kaddr[1]]);
        if family == AF_UNIX && kaddr[2] != 0 {
            let max_raw = klen_usize.min(110) - 2;
            let mut raw_len = max_raw;
            while raw_len > 0 && kaddr[2 + raw_len - 1] == 0 {
                raw_len -= 1;
            }
            if raw_len > 0 {
                let raw_path = &kaddr[2..2 + raw_len];
                let mut g_out = [0u8; UNIX_SUN_MAX];
                let mut resolved: Option<usize> = None;

                if nr == SYS_GETSOCKNAME {
                    let mut st = core::mem::MaybeUninit::<Kstat>::zeroed();
                    if syscall2(SYS_FSTAT, x[0] as usize, st.as_mut_ptr() as usize) == 0 {
                        let st = st.assume_init();
                        resolved = unix_bind_lookup_by_ino(st.st_dev, st.st_ino, raw_path, &mut g_out);
                    }
                }
                if resolved.is_none() && raw_path.starts_with(b"/proc/self/fd/") {
                    resolved = unix_bind_lookup_by_bound_path(raw_path, &mut g_out);
                }
                if resolved.is_none() && !raw_path.starts_with(b"/proc/self/fd/") {
                    if let Ok(mut scratch) = ScratchGuard::acquire() {
                        let slot = scratch.slot_mut();
                        if let Some(glen) = host_to_guest_exact_with_buf(cfg, raw_path, &mut slot.g, &mut slot.path.raw) {
                            if glen <= 107 {
                                g_out[..glen].copy_from_slice(&slot.g[..glen]);
                                resolved = Some(glen);
                            }
                        }
                    }
                }

                if let Some(glen) = resolved {
                    let mut out_un = [0u8; 110];
                    let fam_bytes = AF_UNIX.to_ne_bytes();
                    out_un[0] = fam_bytes[0];
                    out_un[1] = fam_bytes[1];
                    out_un[2..2 + glen].copy_from_slice(&g_out[..glen]);
                    out_un[2 + glen] = 0;
                    let full_len = (2 + glen + 1) as u32;
                    let write_n = (full_len as usize).min(orig_cap);
                    if let Err(e) = crate::guest_memory::write_exact(addr_ptr, &out_un[..write_n]) {
                        return e;
                    }
                    if let Err(e) = crate::guest_memory::write_exact(addrlen_ptr, &full_len.to_ne_bytes()) {
                        return e;
                    }
                    return r;
                }
            }
        }
    }

    let write_n = klen_usize.min(orig_cap);
    if let Err(e) = crate::guest_memory::write_exact(addr_ptr, &kaddr[..write_n]) {
        return e;
    }
    if let Err(e) = crate::guest_memory::write_exact(addrlen_ptr, &klen.to_ne_bytes()) {
        return e;
    }
    r
}}

#[inline(never)]
unsafe fn handle_getdents64(x: &[u64; 9]) -> isize { unsafe {
    let dirp = x[1] as *mut u8;
    if dirp.is_null() {
        return syscall3(SYS_GETDENTS64, x[0] as usize, x[1] as usize, x[2] as usize);
    }
    loop {
        let n = syscall3(SYS_GETDENTS64, x[0] as usize, x[1] as usize, x[2] as usize);
        if n <= 0 {
            return n;
        }
        let total = n as usize;
        let mut read_pos = 0usize;
        let mut write_pos = 0usize;
        while read_pos + 19 <= total {
            let entry = dirp.add(read_pos);
            let reclen = u16::from_ne_bytes([*entry.add(16), *entry.add(17)]) as usize;
            if reclen < 19 || read_pos + reclen > total {
                break;
            }
            let name_ptr = entry.add(19);
            let is_hidden = reclen >= 19 + 12
                && *name_ptr == b'.'
                && core::slice::from_raw_parts(name_ptr, 12) == b".agclio-l2s\0";
            if !is_hidden {
                if write_pos != read_pos {
                    core::ptr::copy(entry, dirp.add(write_pos), reclen);
                }
                write_pos += reclen;
            }
            read_pos += reclen;
        }
        if write_pos > 0 {
            return write_pos as isize;
        }
        // Entire batch was hidden; fetch next batch from kernel.
    }
}}

#[inline(never)]
unsafe fn handle_rename(cfg: &RuntimeConfig, nr: usize, x: &[u64; 9]) -> isize { unsafe {
    let mut scratch = match ScratchGuard::acquire() {Ok(s)=>s,Err(e)=>return e};
    let slot = scratch.slot_mut();
    let (_, _, sk) = match resolve_at_path_opts(cfg, x[0] as isize, x[1] as usize, false, &mut slot.g, &mut slot.h, &mut slot.path) {
        Ok(v) => v,
        Err(e) => return e,
    };
    let (_, _, dk) = match resolve_at_path_opts(cfg, x[2] as isize, x[3] as usize, false, &mut slot.g, &mut slot.aux, &mut slot.path) {
        Ok(v) => v,
        Err(e) => return e,
    };
    if sk == MountKind::ReadOnlyBind || dk == MountKind::ReadOnlyBind {
        return -EROFS;
    }
    let r = if nr == SYS_RENAMEAT2 {
        syscall5(
            SYS_RENAMEAT2,
            AT_FDCWD as usize,
            slot.h.as_ptr() as usize,
            AT_FDCWD as usize,
            slot.aux.as_ptr() as usize,
            x[4] as usize,
        )
    } else {
        syscall4(
            SYS_RENAMEAT,
            AT_FDCWD as usize,
            slot.h.as_ptr() as usize,
            AT_FDCWD as usize,
            slot.aux.as_ptr() as usize,
        )
    };
    if r == 0 {
        bump_nonlink_gen();
    }
    r
}}

#[inline(never)]
unsafe fn handle_rootfs_l2s_link(
    cfg: &RuntimeConfig,
    sg: &[u8],
    sh: &[u8],
    dh: &[u8],
    work: &mut PathWork,
) -> isize { unsafe {
    let _lock=match lock_l2s_store(cfg,true,&mut work.raw){Ok(l)=>l,Err(e)=>return e};
    // Destination must not already exist.
    let mut dst_st = core::mem::zeroed::<Kstat>();
    if syscall4(
        SYS_NEWFSTATAT,
        AT_FDCWD as usize,
        dh.as_ptr() as usize,
        (&mut dst_st as *mut Kstat) as usize,
        AT_SYMLINK_NOFOLLOW,
    ) == 0
    {
        return -EEXIST;
    }

    // Stat source (reject missing or directories).
    let mut src_st = core::mem::zeroed::<Kstat>();
    let sr = syscall4(
        SYS_NEWFSTATAT,
        AT_FDCWD as usize,
        sh.as_ptr() as usize,
        (&mut src_st as *mut Kstat) as usize,
        AT_SYMLINK_NOFOLLOW,
    );
    if sr < 0 {
        return sr;
    }
    if (src_st.st_mode & S_IFMT) == S_IFDIR {
        return -EPERM;
    }

    // Check if source is already backed by `.agclio-l2s/<ino>`.
    let mut existing_ino = [0u8; 64];
    let mut existing_ino_len = 0usize;
    if let Some(ino) = l2s_target_ino(sg) {
        if ino.len() <= existing_ino.len() {
            existing_ino[..ino.len()].copy_from_slice(ino);
            existing_ino_len = ino.len();
        }
    } else {
        let mut lbuf = [0u8; 128];
        let rl = syscall4(
            SYS_READLINKAT,
            AT_FDCWD as usize,
            sh.as_ptr() as usize,
            lbuf.as_mut_ptr() as usize,
            lbuf.len() - 1,
        );
        if rl > 0 {
            if let Some(ino) = l2s_target_ino(&lbuf[..rl as usize]) {
                if ino.len() <= existing_ino.len() {
                    existing_ino[..ino.len()].copy_from_slice(ino);
                    existing_ino_len = ino.len();
                }
            }
        }
    }

    let mut guest_target = [0u8; 128];
    const PREFIX: &[u8] = b"/.agclio-l2s/";

    if existing_ino_len > 0 {
        let ino = &existing_ino[..existing_ino_len];
        if PREFIX.len() + ino.len() + 1 > guest_target.len() {
            return -ENAMETOOLONG;
        }
        guest_target[..PREFIX.len()].copy_from_slice(PREFIX);
        guest_target[PREFIX.len()..PREFIX.len() + ino.len()].copy_from_slice(ino);
        guest_target[PREFIX.len() + ino.len()] = 0;

        let cnt_path=&mut work.base;
        if build_l2s_host_path(cfg,ino,b".cnt",cnt_path).is_none(){return -ENAMETOOLONG;}
        let Some(cur)=read_l2s_count(cnt_path) else{return -EIO;};
        if cur==0{return -EIO;}
        let Some(next)=cur.checked_add(1) else{return -EOVERFLOW;};
        let sl = syscall3(
            SYS_SYMLINKAT,
            guest_target.as_ptr() as usize,
            AT_FDCWD as usize,
            dh.as_ptr() as usize,
        );
        if sl < 0 {
            return sl;
        }
        let wr=write_l2s_count(cnt_path,next);
        if wr<0 {
            let _=syscall3(SYS_UNLINKAT,AT_FDCWD as usize,dh.as_ptr() as usize,0);
            return wr;
        }
        return 0;
    }

    // First hardlink for this inode: move original file into `<root>/.agclio-l2s/<ino>`.
    let mut ino_buf = [0u8; 24];
    let ino = format_u64(src_st.st_ino, &mut ino_buf);
    let backing = &mut work.rem;
    let cnt_path = &mut work.base;
    if build_l2s_host_path(cfg, ino, b"", backing).is_none()
        || build_l2s_host_path(cfg, ino, b".cnt", cnt_path).is_none()
    {
        return -ENAMETOOLONG;
    }

    let mv = syscall5(
        SYS_RENAMEAT2,
        AT_FDCWD as usize,
        sh.as_ptr() as usize,
        AT_FDCWD as usize,
        backing.as_ptr() as usize,
        RENAME_NOREPLACE,
    );
    if mv < 0 {
        return mv;
    }

    guest_target[..PREFIX.len()].copy_from_slice(PREFIX);
    guest_target[PREFIX.len()..PREFIX.len() + ino.len()].copy_from_slice(ino);
    guest_target[PREFIX.len() + ino.len()] = 0;

    let s1 = syscall3(
        SYS_SYMLINKAT,
        guest_target.as_ptr() as usize,
        AT_FDCWD as usize,
        sh.as_ptr() as usize,
    );
    if s1 < 0 {
        let _ = syscall5(
            SYS_RENAMEAT2,
            AT_FDCWD as usize,
            backing.as_ptr() as usize,
            AT_FDCWD as usize,
            sh.as_ptr() as usize,
            RENAME_NOREPLACE,
        );
        return s1;
    }

    let s2 = syscall3(
        SYS_SYMLINKAT,
        guest_target.as_ptr() as usize,
        AT_FDCWD as usize,
        dh.as_ptr() as usize,
    );
    if s2 < 0 {
        let _ = syscall3(SYS_UNLINKAT, AT_FDCWD as usize, sh.as_ptr() as usize, 0);
        let _ = syscall5(
            SYS_RENAMEAT2,
            AT_FDCWD as usize,
            backing.as_ptr() as usize,
            AT_FDCWD as usize,
            sh.as_ptr() as usize,
            RENAME_NOREPLACE,
        );
        return s2;
    }

    let wr=write_l2s_count(cnt_path,2);
    if wr<0 {
        let _=syscall3(SYS_UNLINKAT,AT_FDCWD as usize,dh.as_ptr() as usize,0);
        let _=syscall3(SYS_UNLINKAT,AT_FDCWD as usize,sh.as_ptr() as usize,0);
        // Never overwrite an unexpected replacement of the original name.
        let _=syscall5(SYS_RENAMEAT2,AT_FDCWD as usize,backing.as_ptr() as usize,
            AT_FDCWD as usize,sh.as_ptr() as usize,RENAME_NOREPLACE);
        return wr;
    }
    bump_nonlink_gen();
    0
}}

// The empty-source ABI names an open description, not a guest pathname.
// Scope this to genuine kernel O_TMPFILE descriptions: the named-unlink
// compatibility fallback cannot be relinked and must not fake inode identity.
const LINK_AT_EMPTY_PATH:usize=0x1000;

#[inline(never)]
unsafe fn link_tmpfile_fd(cfg:&RuntimeConfig,x:&[u64;9])->isize {unsafe {
    let flags=x[4] as usize;
    if flags&!(LINK_AT_EMPTY_PATH|AT_SYMLINK_FOLLOW)!=0{return -EINVAL;}
    let fd=x[0] as i32 as isize;
    if fd==AT_FDCWD{return -EXDEV;}
    // Pin the open description so an unrelated concurrent close/reuse cannot
    // substitute another inode between scope check and the link operation.
    let held=syscall3(crate::sys::SYS_FCNTL,fd as usize,1030,0);
    if held<0{return held;}
    let result=(||->Result<isize,isize>{
        let fl=syscall3(crate::sys::SYS_FCNTL,held as usize,3,0);
        if fl<0{return Err(fl);}
        // The fallback open+unlink is NOT an O_TMPFILE inode. Keep its
        // existing unsupported result rather than copy or resurrect it.
        if fl as usize&O_TMPFILE_BIT==0{return Err(-EXDEV);}
        let mut st=core::mem::MaybeUninit::<Kstat>::uninit();
        let r=syscall2(SYS_FSTAT,held as usize,st.as_mut_ptr() as usize);
        if r<0{return Err(r);}
        let st=st.assume_init();
        if st.st_mode&S_IFMT!=EXEC_S_IFREG || st.st_nlink!=0{return Err(-EXDEV);}
        let mut scratch=ScratchGuard::acquire()?;
        let slot=scratch.slot_mut();
        let mut proc=[0u8;48];
        exec_at_proc_name(held,&mut proc);
        let n=syscall4(SYS_READLINKAT,AT_FDCWD as usize,proc.as_ptr() as usize,
            slot.h.as_mut_ptr() as usize,PATH_MAX-1);
        if n<0{return Err(n);}
        if n==0||n as usize>=PATH_MAX-1{return Err(-ENAMETOOLONG);}
        // /proc reports the real directory of the pinned anonymous inode.
        // This name is for confinement only, never used to re-open the fd.
        let hn=n as usize;
        let sn=host_to_guest_exact_with_buf(cfg,&slot.h[..hn],&mut slot.g,&mut slot.path.raw).ok_or(-EXDEV)?;
        let tr=guest_to_host(cfg,&slot.g[..sn],&mut slot.aux).ok_or(-ENAMETOOLONG)?;
        let norm=crate::domain::normalize_android_data_alias(&slot.h[..hn],&mut slot.cwd).ok_or(-ENAMETOOLONG)?;
        if slot.cwd[..norm]!=slot.aux[..tr.host_len]{return Err(-EXDEV);}
        // Validate and map the destination using the same guest path rules,
        // without reading an invalid pointer directly in this low-frequency ABI.
        let raw=&mut slot.path.raw;
        let len=crate::guest_memory::read_cstr(x[3] as usize,raw,cfg.pagesz as usize)?;
        if len==0{return Err(-ENOENT);}
        let base=&mut slot.path.base;
        let blen=if raw[0]==b'/'{base[0]=b'/';1}
            else{resolve_dirfd_base(cfg,x[2] as isize,base,&mut slot.path.rem,&mut slot.path.link)?};
        let (dn,_,_)=resolve_guest_path_with_work(cfg,&base[..blen],&raw[..len],false,
            &mut slot.cwd,&mut slot.aux,&mut slot.path.rem,&mut slot.path.link)?;
        match classify_linkat_iter(cfg_mount_entries(cfg),&slot.g[..sn],&slot.cwd[..dn]){
            LinkDisposition::RootfsInodeStore|LinkDisposition::PersistentBindInvertRename=>{},
            LinkDisposition::ReadOnlyErofs=>return Err(-EROFS),
            LinkDisposition::VirtualRejectEperm=>return Err(-EPERM),
            LinkDisposition::CrossMountOrDirExdev=>return Err(-EXDEV),
        }
        if cfg.deny_linkat_for_test{return Err(-EPERM);}
        // Preserve true kernel errno and actual inode identity. No L2S/rename
        // or copy fallback: kernel decides O_EXCL, mount and SELinux/capability.
        Ok(syscall5(SYS_LINKAT,held as usize,b"\0".as_ptr() as usize,
            AT_FDCWD as usize,slot.aux.as_ptr() as usize,flags))
    })();
    let _=syscall1(SYS_CLOSE,held as usize);
    match result{Ok(r)|Err(r)=>r}
}}

#[inline(never)]
unsafe fn handle_linkat(cfg: &RuntimeConfig, x: &[u64; 9]) -> isize { unsafe {
    if x[4] as usize&LINK_AT_EMPTY_PATH!=0 {
        let mut first=[0u8;1];
        if let Err(e)=crate::guest_memory::read_exact(x[1] as usize,&mut first){return e;}
        if first[0]==0{return link_tmpfile_fd(cfg,x);}
    }
    let mut scratch = match ScratchGuard::acquire() {Ok(s)=>s,Err(e)=>return e};
    let slot = scratch.slot_mut();
    let sg = &mut slot.g;
    let sh = &mut slot.h;
    let dg = &mut slot.cwd;
    let dh = &mut slot.aux;
    let follow_src = (x[4] as usize & AT_SYMLINK_FOLLOW) != 0;
    let (sglen, _, _) =
        match resolve_at_path_opts(cfg, x[0] as isize, x[1] as usize, follow_src, sg, sh, &mut slot.path) {
            Ok(v) => v,
            Err(e) => return e,
        };
    let (dglen, _, _) =
        match resolve_at_path_opts(cfg, x[2] as isize, x[3] as usize, false, dg, dh, &mut slot.path) {
            Ok(v) => v,
            Err(e) => return e,
        };

    let disp = classify_linkat_iter(cfg_mount_entries(cfg), &sg[..sglen], &dg[..dglen]);

    if disp == LinkDisposition::ReadOnlyErofs {
        return -EROFS;
    }
    if disp == LinkDisposition::CrossMountOrDirExdev {
        return -EXDEV;
    }
    if disp == LinkDisposition::VirtualRejectEperm {
        return -EPERM;
    }

    // Try native linkat first unless `--test-deny-linkat` is active (simulating Android EACCES).
    if !cfg.deny_linkat_for_test {
        let r = syscall5(
            SYS_LINKAT,
            AT_FDCWD as usize,
            sh.as_ptr() as usize,
            AT_FDCWD as usize,
            dh.as_ptr() as usize,
            x[4] as usize,
        );
        if r == 0 || (r != -EACCES && r != -EPERM) {
            return r;
        }
    }

    match disp {
        LinkDisposition::PersistentBindInvertRename => {
            if parent_dir(&sg[..sglen]) != parent_dir(&dg[..dglen]) {
                return -EXDEV;
            }
            let dst_base=basename(&dg[..dglen]);
            let mut target=[0u8;256];
            if dst_base.len()>=target.len(){return -ENAMETOOLONG;}
            target[..dst_base.len()].copy_from_slice(dst_base);
            let rn = syscall5(
                SYS_RENAMEAT2, AT_FDCWD as usize, sh.as_ptr() as usize,
                AT_FDCWD as usize, dh.as_ptr() as usize, RENAME_NOREPLACE,
            );
            if rn<0{return rn;}
            let sl=syscall3(SYS_SYMLINKAT,target.as_ptr() as usize,AT_FDCWD as usize,sh.as_ptr() as usize);
            if sl<0 {
                // Failure must not masquerade as a successful hardlink. Never
                // overwrite a concurrently supplied source on rollback.
                let _=syscall5(SYS_RENAMEAT2,AT_FDCWD as usize,dh.as_ptr() as usize,
                    AT_FDCWD as usize,sh.as_ptr() as usize,RENAME_NOREPLACE);
                bump_nonlink_gen();
                return sl;
            }
            bump_nonlink_gen();
            0
        }
        LinkDisposition::RootfsInodeStore => handle_rootfs_l2s_link(cfg, &sg[..sglen], sh, dh, &mut slot.path),
        _ => -EXDEV,
    }
}}

// execveat alone needs descriptor identity and flags; the ordinary execve
// path and the hot open/stat BPF dispatch are unchanged.
const EXEC_AT_EMPTY_PATH:usize=0x1000;
const EXEC_S_IFREG:u32=0o100000;

unsafe fn exec_at_stat(fd:isize)->Result<Kstat,isize> {unsafe {
    let mut st=core::mem::MaybeUninit::<Kstat>::uninit();
    let r=syscall2(SYS_FSTAT,fd as usize,st.as_mut_ptr() as usize);
    if r<0{return Err(r);}
    let st=st.assume_init();
    if st.st_mode&S_IFMT==crate::sys::S_IFLNK {return Err(-ELOOP);}
    // At a minimum Linux cannot execute a regular file without any execute
    // bit, even for root. Do not substitute Android host X_OK/noexec policy
    // for the guest's user-space execution model.
    if st.st_mode&S_IFMT!=EXEC_S_IFREG || st.st_mode&0o111==0 {return Err(-EACCES);}
    Ok(st)
}}

fn exec_at_proc_name(fd:isize,out:&mut [u8;48]) {
    let mut digits=[0u8;24];
    let n=format_u64(fd as u64,&mut digits);
    out[..14].copy_from_slice(b"/proc/self/fd/");
    out[14..14+n.len()].copy_from_slice(n);
    out[14+n.len()]=0;
}

// A name is needed only for the existing guest /proc/self/exe metadata.
// Never execute an arbitrary file by reopening this name: the loader takes
// the actual fd. Unnamed, removed or unrepresentable identities are not
// claimed until the runtime can retain their /proc metadata independently.
#[inline(never)]
unsafe fn exec_at_guest_name(cfg:&RuntimeConfig,fd:isize,st:&Kstat,guest:&mut [u8;PATH_MAX],loader:&mut LoaderWork)->Result<usize,isize> {unsafe {
    let mut scratch=ScratchGuard::acquire()?;
    let slot=scratch.slot_mut();
    let mut proc=[0u8;48];
    exec_at_proc_name(fd,&mut proc);
    let n=syscall4(SYS_READLINKAT,AT_FDCWD as usize,proc.as_ptr() as usize,
        slot.h.as_mut_ptr() as usize,PATH_MAX-1);
    if n<0{return Err(n);}
    if n==0 || n as usize>=PATH_MAX-1{return Err(-ENAMETOOLONG);}
    let len=host_to_guest_exact_with_buf(cfg,&slot.h[..n as usize],guest,&mut slot.path.raw).ok_or(-ENOSYS)?;
    let _=resolve_guest_path_with_work(cfg,b"/",&guest[..len],true,&mut slot.g,&mut slot.aux,&mut loader.resolve_rem,&mut loader.resolve_link)?;
    let mut named=core::mem::MaybeUninit::<Kstat>::uninit();
    let r=syscall4(SYS_NEWFSTATAT,AT_FDCWD as usize,slot.aux.as_ptr() as usize,
        named.as_mut_ptr() as usize,0);
    if r<0{return Err(r);}
    let named=named.assume_init();
    if named.st_dev!=st.st_dev || named.st_ino!=st.st_ino{return Err(-ENOENT);}
    Ok(len)
}}

// Pin the caller's open description first. A readable fd needs no reopen;
// an O_PATH descriptor uses the pinned proc magic link, never its old name.
#[inline(never)]
unsafe fn exec_at_pin(dirfd:isize)->Result<isize,isize> {unsafe {
    const F_DUPFD_CLOEXEC:usize=1030;
    const F_GETFL:usize=3;
    const ETXTBSY:isize=26;
    let held=syscall3(crate::sys::SYS_FCNTL,dirfd as usize,F_DUPFD_CLOEXEC,0);
    if held<0{return Err(held);}
    let result=(||->Result<isize,isize>{
        let st=exec_at_stat(held)?;
        let flags=syscall3(crate::sys::SYS_FCNTL,held as usize,F_GETFL,0);
        if flags<0{return Err(flags);}
        if flags as usize&O_PATH==0 {
            if flags as usize&3!=O_RDONLY{return Err(-ETXTBSY);}
            return Ok(held);
        }
        let mut proc=[0u8;48];
        exec_at_proc_name(held,&mut proc);
        let read_fd=syscall4(SYS_OPENAT,AT_FDCWD as usize,proc.as_ptr() as usize,O_RDONLY|O_CLOEXEC,0);
        if read_fd<0{return Err(read_fd);}
        match exec_at_stat(read_fd) {
            Ok(read_stat) if read_stat.st_dev==st.st_dev && read_stat.st_ino==st.st_ino => Ok(read_fd),
            other=>{
                let _=syscall1(SYS_CLOSE,read_fd as usize);
                Err(match other{Err(e)=>e,_=>-ENOENT})
            }
        }
    })();
    if !matches!(result,Ok(fd) if fd==held){let _=syscall1(SYS_CLOSE,held as usize);}
    result
}}

#[inline(never)]
unsafe fn exec_at_open_path(cfg:&RuntimeConfig,raw:&[u8],nofollow:bool,guest:&mut [u8;PATH_MAX],loader:&mut LoaderWork)->Result<(isize,usize),isize> {unsafe {
    let mut scratch=ScratchGuard::acquire()?;
    let slot=scratch.slot_mut();
    let base_len=if raw[0]==b'/' {slot.cwd[0]=b'/';1} else {current_guest_cwd(cfg,&mut slot.cwd,&mut slot.path.rem,&mut slot.path.link)};
    let (len,_,kind)=resolve_guest_path_with_work(cfg,&slot.cwd[..base_len],raw,!nofollow,guest,&mut slot.h,&mut loader.resolve_rem,&mut loader.resolve_link)?;
    let flags=O_RDONLY|O_CLOEXEC|if nofollow {O_NOFOLLOW}else{0};
    let mut fd=syscall4(SYS_OPENAT,AT_FDCWD as usize,slot.h.as_ptr() as usize,flags,0);
    // Logical rootfs hardlinks are not guest symlinks, exactly as openat.
    if fd==-ELOOP && nofollow && kind==MountKind::Rootfs && maybe_deref_l2s_host(cfg,&mut slot.h).is_some() {
        fd=syscall4(SYS_OPENAT,AT_FDCWD as usize,slot.h.as_ptr() as usize,flags,0);
    }
    if fd<0{return Err(fd);}
    if let Err(e)=exec_at_stat(fd){let _=syscall1(SYS_CLOSE,fd as usize);return Err(e);}
    if raw.last()==Some(&b'/'){let _=syscall1(SYS_CLOSE,fd as usize);return Err(-ENOTDIR);}
    Ok((fd,len))
}}

#[inline(never)]
unsafe fn handle_execveat(cfg:&RuntimeConfig,x:&[u64;9])->isize {unsafe {
    let dirfd=x[0] as i32 as isize;
    let flags=x[4] as u32 as usize;
    if flags&!(EXEC_AT_EMPTY_PATH|AT_SYMLINK_NOFOLLOW)!=0{return -EINVAL;}
    let mut work=match ExecWorkGuard::acquire(){Ok(v)=>v,Err(e)=>return e};
    let addr=work.addr();
    let (paths,loader)=work.parts();
    let raw=&mut paths.raw;
    let len=match crate::guest_memory::read_cstr(x[1] as usize,raw,cfg.pagesz as usize) {
        Ok(n)=>n,Err(e)=>return e,
    };
    let nofollow=flags&AT_SYMLINK_NOFOLLOW!=0;
    let argv=x[2] as *const *const u8;
    let envp=x[3] as *const *const u8;
    let guest=&mut paths.guest;

    // Absolute paths ignore dirfd. AT_FDCWD uses the existing guest mapping
    // and can keep the ordinary script/interpreter path behavior.
    if len!=0 && (raw[0]==b'/' || dirfd==AT_FDCWD) {
        let (fd,glen)=match exec_at_open_path(cfg,&raw[..len],nofollow,guest,loader){
            Ok(v)=>v,Err(e)=>return e,
        };
        return match ul_exec_opened(cfg,&guest[..glen],&raw[..len],argv,envp,fd,true,loader,addr){
            Ok(v)=>match v{},Err(e)=>e,
        };
    }

    let fd=if len==0 {
        if flags&EXEC_AT_EMPTY_PATH==0{return -ENOENT;}
        if dirfd==AT_FDCWD{return -EACCES;}
        match exec_at_pin(dirfd){Ok(fd)=>fd,Err(e)=>return e}
    }else{
        // Native BENEATH preserves a real directory anchor and refuses
        // upward/absolute-symlink escapes. The existing helper also refuses
        // nested virtual binds; there is no string-reopen fallback.
        const RESOLVE_BENEATH:u64=0x08;
        const RESOLVE_NO_MAGICLINKS:u64=0x02;
        let how=[(O_RDONLY|O_CLOEXEC|if nofollow{O_NOFOLLOW}else{0}) as u64,
            0,RESOLVE_BENEATH|RESOLVE_NO_MAGICLINKS];
        let f=openat2_beneath(cfg,dirfd,raw,&how);
        if f<0{return f;}
        f
    };
    let result=(||->Result<usize,isize>{
        let st=exec_at_stat(fd)?;
        exec_at_guest_name(cfg,fd,&st,guest,loader)
    })();
    let glen=match result{
        Ok(n)=>n,Err(e)=>{let _=syscall1(SYS_CLOSE,fd as usize);return e;}
    };
    let execfn=&mut paths.execfn;
    execfn[..8].copy_from_slice(b"/dev/fd/");
    let mut digits=[0u8;24];
    let decimal=format_u64(dirfd as u64,&mut digits);
    let mut n=8+decimal.len();
    execfn[8..n].copy_from_slice(decimal);
    if len!=0{
        execfn[n]=b'/';n+=1;
        execfn[n..n+len].copy_from_slice(&raw[..len]);n+=len;
    }
    match ul_exec_opened(cfg,&guest[..glen],&execfn[..n],argv,envp,fd,false,loader,addr){
        Ok(v)=>match v{},Err(e)=>e,
    }
}}

#[inline(never)]
unsafe fn handle_exec(cfg: &RuntimeConfig, nr: usize, x: &[u64; 9]) -> isize { unsafe {
    if nr==SYS_EXECVEAT{return handle_execveat(cfg,x);}
    let mut work=match ExecWorkGuard::acquire(){Ok(v)=>v,Err(e)=>return e};
    let addr=work.addr();
    let (paths,loader)=work.parts();
    let raw=&mut paths.raw;
    let (path_ptr, argv_ptr, envp_ptr) =
        (x[0] as usize, x[1] as *const *const u8, x[2] as *const *const u8);
    let rlen = match read_user_cstr(path_ptr, raw) {
        Some(n) if n > 0 => n,
        _ => return -ENOENT,
    };
    let cwd=&mut paths.cwd;
    let cwd_len = current_guest_cwd(cfg, cwd, &mut loader.resolve_rem, &mut loader.resolve_link);
    match ul_exec_trapped(cfg, &cwd[..cwd_len], &raw[..rlen], argv_ptr, envp_ptr, loader, addr) {
        Ok(infallible) => match infallible {},
        Err(e) => e,
    }
}}

const BOUNCE_MAGIC: u64 = 0x6167_636c_424e_4331; // "agclBNC1"
const SMALL_ALTSTACK_THRESHOLD: usize = 16 * 1024;

#[repr(C, align(16))]
struct BounceHeader {
    magic: u64,
    _pad: u64,
    regs: [u64; 31],
    sp: u64,
    pc: u64,
    pstate: u64,
}

const _: () = {
    assert!(core::mem::size_of::<BounceHeader>() == 288);
};

#[inline(always)]
fn is_small_altstack_from_normal_stack(stack: &Kstack) -> bool {
    (stack.flags & (SS_DISABLE | SS_ONSTACK)) == 0
        && stack.size != 0
        && stack.size < SMALL_ALTSTACK_THRESHOLD
}

/// Complete a bounced blocking syscall after `agclio_bounce_wait` finishes and traps
/// at `agclio_bounce_complete_ret`. Restores guest registers/SP/PC/pstate while keeping `x0`.
#[inline(never)]
unsafe fn complete_bounce(mctx: &mut Ksigcontext) { unsafe {
    let rec = mctx.sp as usize;
    if rec == 0 || (rec & 15) != 0 {
        mctx.regs[0] = (-EFAULT) as u64;
        return;
    }
    let mut hdr = core::mem::MaybeUninit::<BounceHeader>::uninit();
    let hdr_bytes = core::slice::from_raw_parts_mut(
        hdr.as_mut_ptr() as *mut u8,
        core::mem::size_of::<BounceHeader>(),
    );
    if crate::guest_memory::read_exact(rec, hdr_bytes).is_err() {
        mctx.regs[0] = (-EFAULT) as u64;
        return;
    }
    let hdr = hdr.assume_init();
    if hdr.magic != BOUNCE_MAGIC {
        mctx.regs[0] = (-EFAULT) as u64;
        return;
    }
    let zero = 0u64.to_ne_bytes();
    let _ = crate::guest_memory::write_exact(rec, &zero);

    let ret = mctx.regs[0];
    mctx.regs = hdr.regs;
    mctx.regs[0] = ret;
    mctx.sp = hdr.sp;
    mctx.pc = hdr.pc;
    mctx.pstate = hdr.pstate;
}}

/// Cold-path bounce for potentially blocking syscalls (`openat`, `accept`) when the thread
/// has registered a small `< 16 KiB` sigaltstack (e.g. 8 KiB `SIGSTKSZ`) and trapped from
/// its normal stack. Re-issues the syscall in guest context via `agclio_bounce_wait` so any
/// nested signal (e.g. `SIGALRM` during a blocking FIFO open) delivers onto an empty altstack
/// and unwinds cleanly without overflowing or leaking `ScratchGuard`.
#[inline(never)]
unsafe fn try_bounce_blocking(
    cfg: &RuntimeConfig,
    nr: usize,
    mctx: &mut Ksigcontext,
) -> bool { unsafe {
    let hdr_size = core::mem::size_of::<BounceHeader>();
    let hdr = BounceHeader {
        magic: BOUNCE_MAGIC,
        _pad: 0,
        regs: mctx.regs,
        sp: mctx.sp,
        pc: mctx.pc,
        pstate: mctx.pstate,
    };
    let hdr_bytes = core::slice::from_raw_parts(
        (&hdr as *const BounceHeader) as *const u8,
        hdr_size,
    );

    match nr {
        SYS_OPENAT => {
            let flags = mctx.regs[2] as usize;
            if (flags & (O_NONBLOCK | O_PATH | O_DIRECTORY | O_TMPFILE_BIT)) != 0 {
                return false;
            }
            let mut guard = match ScratchGuard::acquire() {
                Ok(g) => g,
                Err(_) => return false,
            };
            let slot = guard.slot_mut();
            let follow_last = (flags & O_NOFOLLOW) == 0;
            let (hlen, kind) = match resolve_at_path_opts(
                cfg,
                mctx.regs[0] as isize,
                mctx.regs[1] as usize,
                follow_last,
                &mut slot.g,
                &mut slot.h,
                &mut slot.path,
            ) {
                Ok((_, hlen, kind)) => (hlen, kind),
                Err(_) => return false,
            };
            if hlen == 0 || hlen >= slot.h.len() {
                return false;
            }
            if kind == MountKind::ReadOnlyBind
                && ((flags & 0o3) != 0 || (flags & O_CREAT) != 0)
            {
                return false;
            }
            if kind == MountKind::Rootfs && (flags & O_NOFOLLOW) != 0 {
                return false;
            }
            let path_len_nul = hlen + 1;
            let total = hdr_size.saturating_add(path_len_nul);
            let Some(raw_rec) = (mctx.sp as usize).checked_sub(total) else {
                return false;
            };
            let rec = raw_rec & !15usize;
            if rec == 0 {
                return false;
            }
            let path_dst = rec + hdr_size;
            if crate::guest_memory::write_exact(rec, hdr_bytes).is_err() {
                return false;
            }
            if crate::guest_memory::write_exact(path_dst, &slot.h[..path_len_nul]).is_err() {
                let zero = 0u64.to_ne_bytes();
                let _ = crate::guest_memory::write_exact(rec, &zero);
                return false;
            }
            drop(guard);

            mctx.sp = rec as u64;
            mctx.pc = (&agclio_bounce_wait as *const u8) as usize as u64;
            mctx.regs[0] = (AT_FDCWD as isize) as u64;
            mctx.regs[1] = path_dst as u64;
            mctx.regs[2] = flags as u64;
            mctx.regs[8] = SYS_OPENAT as u64;
            true
        }
        SYS_OPENAT2 => {
            const HOW_SIZE: usize = 24;
            if (mctx.regs[3] as usize) != HOW_SIZE {
                return false;
            }
            let mut how = [0u64; 3];
            let raw_how = core::slice::from_raw_parts_mut(how.as_mut_ptr().cast::<u8>(), HOW_SIZE);
            if crate::guest_memory::read_exact(mctx.regs[2] as usize, raw_how).is_err() {
                return false;
            }
            if how[2] != 0 {
                return false;
            }
            let flags = how[0] as usize;
            if (flags & (O_NONBLOCK | O_PATH | O_DIRECTORY | O_TMPFILE_BIT)) != 0
                || (flags & (O_CREAT | O_EXCL)) == (O_CREAT | O_EXCL)
            {
                return false;
            }
            let mut guard = match ScratchGuard::acquire() {
                Ok(g) => g,
                Err(_) => return false,
            };
            let slot = guard.slot_mut();
            let raw = &mut slot.path.raw;
            let rlen = match crate::guest_memory::read_cstr(
                mctx.regs[1] as usize,
                raw,
                cfg.pagesz as usize,
            ) {
                Ok(n) if n > 0 => n,
                _ => return false,
            };
            if raw[rlen - 1] == b'/' {
                return false;
            }
            let dirfd = mctx.regs[0] as i32 as isize;
            let base = &mut slot.path.base;
            let baselen = if raw[0] == b'/' {
                base[0] = b'/';
                1
            } else {
                match resolve_dirfd_base(cfg, dirfd, base, &mut slot.path.rem, &mut slot.path.link) {
                    Ok(n) => n,
                    Err(_) => return false,
                }
            };
            let follow_last = (flags & O_NOFOLLOW) == 0;
            let (_, hlen, kind) = match resolve_guest_path_with_work(
                cfg,
                &base[..baselen],
                &raw[..rlen],
                follow_last,
                &mut slot.g,
                &mut slot.h,
                &mut slot.path.rem,
                &mut slot.path.link,
            ) {
                Ok(v) => v,
                Err(_) => return false,
            };
            if hlen == 0 || hlen >= slot.h.len() {
                return false;
            }
            if kind == MountKind::ReadOnlyBind
                && ((flags & 3) != 0 || (flags & (O_CREAT | crate::sys::O_TRUNC)) != 0)
            {
                return false;
            }
            if kind == MountKind::Rootfs && (flags & O_NOFOLLOW) != 0 {
                return false;
            }
            let path_len_nul = hlen + 1;
            let total = hdr_size.saturating_add(HOW_SIZE).saturating_add(path_len_nul);
            let Some(raw_rec) = (mctx.sp as usize).checked_sub(total) else {
                return false;
            };
            let rec = raw_rec & !15usize;
            if rec == 0 {
                return false;
            }
            let how_dst = rec + hdr_size;
            let path_dst = how_dst + HOW_SIZE;
            if crate::guest_memory::write_exact(rec, hdr_bytes).is_err() {
                return false;
            }
            if crate::guest_memory::write_exact(how_dst, raw_how).is_err()
                || crate::guest_memory::write_exact(path_dst, &slot.h[..path_len_nul]).is_err()
            {
                let zero = 0u64.to_ne_bytes();
                let _ = crate::guest_memory::write_exact(rec, &zero);
                return false;
            }
            drop(guard);

            mctx.sp = rec as u64;
            mctx.pc = (&agclio_bounce_wait as *const u8) as usize as u64;
            mctx.regs[0] = (AT_FDCWD as isize) as u64;
            mctx.regs[1] = path_dst as u64;
            mctx.regs[2] = how_dst as u64;
            mctx.regs[3] = HOW_SIZE as u64;
            mctx.regs[8] = SYS_OPENAT2 as u64;
            true
        }
        SYS_ACCEPT => {
            let Some(raw_rec) = (mctx.sp as usize).checked_sub(hdr_size) else {
                return false;
            };
            let rec = raw_rec & !15usize;
            if rec == 0 {
                return false;
            }
            if crate::guest_memory::write_exact(rec, hdr_bytes).is_err() {
                return false;
            }
            mctx.sp = rec as u64;
            mctx.pc = (&agclio_bounce_wait as *const u8) as usize as u64;
            mctx.regs[3] = 0;
            mctx.regs[8] = SYS_ACCEPT4 as u64;
            true
        }
        _ => false,
    }
}}

#[unsafe(no_mangle)]
#[unsafe(link_section = ".sigsys.text")]
pub unsafe extern "C" fn agclio_sigsys_entry(
    _sig: i32,
    info: *const Ksiginfo,
    uc: *mut Kucontext,
) { unsafe {
    if info.is_null() || uc.is_null() {
        return;
    }
    let si = &*info;
    if si.code != SYS_SECCOMP_CODE {
        return;
    }
    let mctx = &mut (*uc).mcontext;
    if (si.errno_ as u16) != TRAP_DATA {
        // An outer seccomp filter denied this call. Never dispatch or reissue it;
        // returning unchanged would expose the input register as a false success.
        mctx.regs[0] = (-ENOSYS) as u64;
        return;
    }
    let bounce_complete_pc = (&agclio_bounce_complete_ret as *const u8) as usize as u64;
    if mctx.pc == bounce_complete_pc {
        complete_bounce(mctx);
        return;
    }
    let nr = si.syscall as usize;
    let small_alt = is_small_altstack_from_normal_stack(&(*uc).stack);
    if small_alt
        && (nr == SYS_OPENAT || nr == SYS_OPENAT2 || nr == SYS_ACCEPT)
        && try_bounce_blocking(&*(&raw const RUNTIME_CFG), nr, mctx)
    {
        return;
    }
    let x9 = &mut *(mctx.regs.as_mut_ptr() as *mut [u64; 9]);
    mctx.regs[0] = agclio_sigsys_dispatch(nr, x9, &mut mctx.sp) as u64;
    if !small_alt && si.call_addr >= 4 {
        crate::rewrite::try_lazy_rewrite_site(si.call_addr - 4, nr);
    }
}}

#[inline]
fn is_trapped_by_filter(cfg: &RuntimeConfig, nr: usize, x: &[u64; 9]) -> bool {
    if bitmap_has(&TRAPPED_BITMAP, nr) {
        return true;
    }
    if cfg.fake_root && bitmap_has(&FAKE_ROOT_BITMAP, nr) {
        return true;
    }
    if nr == crate::exec_reclaim::SYS_SET_ROBUST_LIST && !crate::exec_reclaim::robust_get_supported() {
        return true;
    }
    match nr {
        SYS_CLONE => (x[0] as usize & CLONE_VFORK) != 0,
        SYS_SENDTO | SYS_RECVFROM => x[4] != 0,
        SYS_UTIMENSAT => x[1] != 0,
        SYS_RT_SIGACTION => (x[0] as usize) == SIGSYS || x[1] != 0,
        SYS_IOCTL => crate::tty::is_trapped_tty_ioctl(x[1] as u32),
        SYS_PRCTL => (x[0] as usize) == PR_GET_AUXV,
        SYS_RT_SIGPROCMASK => {
            let how = x[0] as usize;
            x[1] != 0 && (how == SIG_BLOCK || how == SIG_SETMASK)
        }
        _ => false,
    }
}

#[inline(never)]
unsafe extern "C" fn agclio_tramp_dispatch_inner(
    regs: *mut u64,
    user_sp: *mut u64,
    tramp_slot: usize,
) -> isize { unsafe {
    let x = &mut *(regs as *mut [u64; 9]);
    let sp = &mut *user_sp;
    let nr = x[8] as usize;
    if matches!(
        nr,
        SYS_CLONE3 | SYS_IO_URING_SETUP | SYS_IO_URING_ENTER | SYS_IO_URING_REGISTER
    ) {
        return -ENOSYS;
    }
    let cfg = &*(&raw const RUNTIME_CFG);
    if is_trapped_by_filter(cfg, nr, x) {
        if tramp_slot < crate::rewrite::TRAMP_STACK_COUNT && bitmap_has(&SINGLE_PATH_BITMAP, nr) {
            return handle_single_path_with_slot(cfg, nr, x, &mut TRAMP_SCRATCH[tramp_slot]);
        }
        agclio_sigsys_dispatch(nr, x, sp)
    } else {
        syscall6(
            nr,
            x[0] as usize,
            x[1] as usize,
            x[2] as usize,
            x[3] as usize,
            x[4] as usize,
            x[5] as usize,
        )
    }
}}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn agclio_tramp_dispatch(regs: *mut u64, user_sp: *mut u64) -> isize { unsafe {
    crate::rewrite::run_on_tramp_stack(agclio_tramp_dispatch_inner, regs, user_sp)
}}

#[unsafe(no_mangle)]
#[unsafe(link_section = ".sigsys.text")]
pub unsafe extern "C" fn agclio_sigsys_dispatch(
    nr: usize,
    x: &mut [u64; 9],
    user_sp: &mut u64,
) -> isize { unsafe {
    let cfg = &*(&raw const RUNTIME_CFG);

    match nr {
        SYS_CLONE3 => -ENOSYS,
        SYS_OPENAT2 => handle_openat2(cfg,x),
        SYS_IOCTL => crate::tty::handle_tty_ioctl(x[0] as usize, x[1] as u32, x[2] as usize),

        crate::exec_reclaim::SYS_RSEQ => {
            crate::exec_reclaim::begin_pointer_registration();
            let r=syscall4(nr,x[0] as usize,x[1] as usize,x[2] as usize,x[3] as usize);
            if r==0{crate::exec_reclaim::note_rseq(x[0] as usize,x[1] as usize,x[2] as usize,x[3] as usize);}
            crate::exec_reclaim::end_pointer_registration(nr,r);r
        }
        crate::exec_reclaim::SYS_SET_ROBUST_LIST => {
            crate::exec_reclaim::begin_pointer_registration();
            let r=syscall2(nr,x[0] as usize,x[1] as usize);
            if r==0{crate::exec_reclaim::note_robust_list(x[0] as usize,x[1] as usize);}
            crate::exec_reclaim::end_pointer_registration(nr,r);r
        }
        crate::exec_reclaim::SYS_TIMER_CREATE=>{
            crate::exec_reclaim::begin_pointer_registration();
            let r=syscall3(nr,x[0] as usize,x[1] as usize,x[2] as usize);
            crate::exec_reclaim::end_pointer_registration(nr,r);r
        }

        SYS_CLONE => {
            let orig_flags = x[0] as usize;
            let orig_newsp = x[1] as usize;
            let flags = if (orig_flags & CLONE_VFORK) != 0 && (orig_flags & CLONE_THREAD) == 0 {
                orig_flags & !(CLONE_VFORK | CLONE_VM)
            } else {
                orig_flags
            };
            if (flags & CLONE_VM) == 0 {
                // Pass newsp=0 so child unwinds this SIGSYS frame on a COW copy of the signal stack,
                // then switch child's mcontext.sp to orig_newsp before rt_sigreturn.
                let r = syscall5(
                    SYS_CLONE,
                    flags,
                    0,
                    x[2] as usize,
                    x[3] as usize,
                    x[4] as usize,
                );
                if r == 0 && orig_newsp != 0 {
                    *user_sp = orig_newsp as u64;
                }
                r
            } else {
                // Tasks sharing memory (CLONE_VM) must not share this live SIGSYS frame on the
                // parent's stack; forward orig_newsp directly.
                syscall5(
                    SYS_CLONE,
                    flags,
                    orig_newsp,
                    x[2] as usize,
                    x[3] as usize,
                    x[4] as usize,
                )
            }
        }

        SYS_FSTAT => {
            let r = syscall2(SYS_FSTAT, x[0] as usize, x[1] as usize);
            maybe_fake_root_kstat(cfg, r, x[1] as usize);
            r
        }

        SYS_FCHOWN => {
            if cfg.fake_root {
                if (x[0] as i32) < 0 {
                    -EBADF
                } else {
                    0
                }
            } else {
                syscall3(SYS_FCHOWN, x[0] as usize, x[1] as usize, x[2] as usize)
            }
        }

        SYS_GETUID | SYS_GETEUID | SYS_GETGID | SYS_GETEGID => {
            if cfg.fake_root {
                0
            } else {
                syscall1(nr, 0)
            }
        }

        SYS_GETRESUID | SYS_GETRESGID => {
            if cfg.fake_root {
                write_fake_root_res_ids(x[0] as usize, x[1] as usize, x[2] as usize);
                0
            } else {
                syscall3(nr, x[0] as usize, x[1] as usize, x[2] as usize)
            }
        }

        SYS_SETUID
        | SYS_SETGID
        | SYS_SETREUID
        | SYS_SETREGID
        | SYS_SETRESUID
        | SYS_SETRESGID
        | SYS_SETFSUID
        | SYS_SETFSGID
        | SYS_SETGROUPS => {
            if cfg.fake_root {
                0
            } else {
                syscall3(nr, x[0] as usize, x[1] as usize, x[2] as usize)
            }
        }

        SYS_RT_SIGACTION => {
            let sig = x[0] as usize;
            if sig == SIGSYS {
                if x[2] != 0 {
                    core::ptr::write_bytes(x[2] as *mut u8, 0, core::mem::size_of::<KernelSigAction>());
                }
                return 0;
            }
            let act_ptr = x[1] as usize;
            let old_ptr = x[2] as usize;
            let sigsetsize = x[3] as usize;
            if act_ptr != 0 && sigsetsize == 8 {
                let mut filtered = *(act_ptr as *const KernelSigAction);
                crate::exec_reclaim::note_caught_handler(sig, filtered.handler);
                filtered.mask &= !(1u64 << (SIGSYS - 1));
                syscall4(
                    SYS_RT_SIGACTION,
                    sig,
                    (&filtered as *const KernelSigAction) as usize,
                    old_ptr,
                    8,
                )
            } else {
                syscall4(SYS_RT_SIGACTION, sig, act_ptr, old_ptr, sigsetsize)
            }
        }

        SYS_RT_SIGPROCMASK => {
            let how = x[0] as usize;
            let set_ptr = x[1] as usize;
            let old_ptr = x[2] as usize;
            let sigsetsize = x[3] as usize;
            if set_ptr != 0 && sigsetsize == 8 && (how == SIG_BLOCK || how == SIG_SETMASK) {
                let mut filtered = *(set_ptr as *const u64);
                filtered &= !(1u64 << (SIGSYS - 1));
                syscall4(
                    SYS_RT_SIGPROCMASK,
                    how,
                    (&filtered as *const u64) as usize,
                    old_ptr,
                    8,
                )
            } else {
                syscall4(SYS_RT_SIGPROCMASK, how, set_ptr, old_ptr, sigsetsize)
            }
        }

        SYS_PRCTL => {
            if (x[0] as usize) == PR_GET_AUXV {
                let dst = x[1] as *mut u8;
                let dst_len = x[2] as usize;
                if dst.is_null() {
                    return -EINVAL;
                }
                let copy_len = dst_len.min(GUEST_AUXV_LEN);
                core::ptr::copy_nonoverlapping((&raw const GUEST_AUXV) as *const u8, dst, copy_len);
                return GUEST_AUXV_LEN as isize;
            }
            syscall5(
                SYS_PRCTL,
                x[0] as usize,
                x[1] as usize,
                x[2] as usize,
                x[3] as usize,
                x[4] as usize,
            )
        }

        SYS_FCHDIR => {
            let r = syscall1(SYS_FCHDIR, x[0] as usize);
            if r == 0 {
                invalidate_cwd_cache();
            }
            r
        }


        SYS_GETCWD
        | SYS_CHDIR
        | SYS_STATFS
        | SYS_TRUNCATE
        | SYS_INOTIFY_ADD_WATCH
        | SYS_OPENAT
        | SYS_NEWFSTATAT
        | SYS_STATX
        | SYS_FACCESSAT
        | SYS_FACCESSAT2
        | SYS_READLINKAT
        | SYS_MKDIRAT
        | SYS_MKNODAT
        | SYS_UNLINKAT
        | SYS_SYMLINKAT
        | SYS_FCHMODAT
        | SYS_FCHMODAT2
        | SYS_UTIMENSAT
        | SYS_FCHOWNAT
        | SYS_GETXATTR
        | SYS_LGETXATTR
        | SYS_LISTXATTR
        | SYS_LLISTXATTR
        | SYS_SETXATTR
        | SYS_LSETXATTR
        | SYS_REMOVEXATTR
        | SYS_LREMOVEXATTR => handle_single_path(cfg, nr, x),

        SYS_BIND | SYS_CONNECT | SYS_SENDTO => handle_sockaddr(cfg, nr, x),

        SYS_GETSOCKNAME | SYS_GETPEERNAME | SYS_RECVFROM => handle_sockname_out(cfg, nr, x),

        // Android Zygote's outer seccomp filter traps legacy SYS_ACCEPT (202) because
        // Bionic uses accept4 (242). Emulate it via SYS_ACCEPT4(..., flags = 0).
        SYS_ACCEPT => syscall4(
            SYS_ACCEPT4,
            x[0] as usize,
            x[1] as usize,
            x[2] as usize,
            0,
        ),

        SYS_GETDENTS64 => handle_getdents64(x),

        SYS_RENAMEAT | SYS_RENAMEAT2 => handle_rename(cfg, nr, x),

        SYS_LINKAT => handle_linkat(cfg, x),

        SYS_EXECVE | SYS_EXECVEAT => handle_exec(cfg, nr, x),

        // Unhandled owned trap: return a real unsupported error, never a false success.
        _ => -ENOSYS,
    }
}}

#[cfg(test)]
mod tests {
    use super::*;

    fn synthetic_trap(code: i32, tag: u16, syscall: i32, arg0: u64) -> (Ksiginfo, Kucontext) {
        // The Linux ABI records consist solely of integer and byte fields.
        let mut info: Ksiginfo = unsafe { core::mem::zeroed() };
        let mut context: Kucontext = unsafe { core::mem::zeroed() };
        info.code = code;
        info.errno_ = i32::from(tag);
        info.syscall = syscall;
        context.mcontext.regs[0] = arg0;
        (info, context)
    }


    // Deliberately fill the ordinary pool in the test only. Exercise real
    // kernel fork/CLONE_VM/signal delivery; never add a production fault knob.
    #[test]
    fn saturated_scratch_is_independent_in_fork_shared_mm_and_nested_signals() {
        use core::ffi::c_void;
        static FIRST:AtomicU64=AtomicU64::new(0);
        static NESTED:AtomicU32=AtomicU32::new(0);
        unsafe extern "C" {
            fn fork()->i32;
            fn waitpid(pid:i32,status:*mut i32,opts:i32)->i32;
            fn _exit(status:i32)->!;
            fn clone(func:extern "C" fn(*mut c_void)->i32,stack:*mut c_void,flags:i32,arg:*mut c_void,...)->i32;
            fn signal(sig:i32,handler:usize)->usize;
            fn raise(sig:i32)->i32;
            fn setrlimit(resource:i32,lim:*const Rlimit)->i32;
        }
        #[repr(C)]
        struct Rlimit {cur:u64,max:u64}

        fn overflow_works()->bool {
            let Ok(mut g)=ScratchGuard::acquire() else{return false;};
            if g.overflow.is_null(){return false;}
            unsafe {g.slot_mut().g[0]=0x51;}
            drop(g);
            SCRATCH_BUSY.load(Ordering::Acquire)==u32::MAX
        }
        extern "C" fn clone_child(_: *mut c_void)->i32 {
            if overflow_works(){0}else{1}
        }
        extern "C" fn inner(_:i32) {
            if let Ok(mut g)=ScratchGuard::acquire() {
                let ptr=g.overflow as usize as u64;
                if ptr!=0 && ptr!=FIRST.load(Ordering::Acquire) {
                    unsafe {g.slot_mut().g[0]=0x53;}
                    NESTED.store(1,Ordering::Release);
                }
            }
        }
        extern "C" fn outer(_:i32) {
            if let Ok(mut g)=ScratchGuard::acquire() {
                if g.overflow.is_null(){return;}
                unsafe {g.slot_mut().g[0]=0x52;}
                FIRST.store(g.overflow as usize as u64,Ordering::Release);
                let r=unsafe {raise(12)}; // SIGUSR2
                if r!=0 || unsafe {g.slot_mut().g[0]}!=0x52 {
                    NESTED.store(0,Ordering::Release);
                }
            }
        }
        unsafe fn waited(pid:i32)->bool { unsafe {
            if pid<=0{return false;}
            let mut status=0i32;
            waitpid(pid,&mut status,0)==pid && status==0
        }}
        let saved=SCRATCH_BUSY.swap(u32::MAX,Ordering::AcqRel);
        let ordinary=overflow_works();
        let (fork_ok,shared_ok,nested_ok,oom_ok)=unsafe {
            let pid=fork();
            if pid==0 {_exit(if overflow_works(){0}else{1});}
            let fork_ok=waited(pid);

            let stack_len=1024*1024;
            let stack=syscall6(SYS_MMAP,0,stack_len,PROT_READ|PROT_WRITE,
                MAP_PRIVATE|MAP_ANONYMOUS,usize::MAX,0);
            let shared_ok=if stack<0 {false} else {
                let pid=clone(clone_child,(stack as usize+stack_len) as *mut c_void,
                    (CLONE_VM as i32)|17,core::ptr::null_mut()); // SIGCHLD
                let ok=waited(pid);
                let _=syscall2(SYS_MUNMAP,stack as usize,stack_len);
                ok
            };

            NESTED.store(0,Ordering::Release);
            let old1=signal(10,outer as *const () as usize); // SIGUSR1
            let old2=signal(12,inner as *const () as usize);
            let nested_ok=old1!=usize::MAX && old2!=usize::MAX && raise(10)==0 &&
                NESTED.load(Ordering::Acquire)==1;
            if old1!=usize::MAX {let _=signal(10,old1);}
            if old2!=usize::MAX {let _=signal(12,old2);}

            // A child-only RLIMIT_AS forces a genuine mmap failure without
            // altering the test runner or device. The original errno survives.
            let pid=fork();
            if pid==0 {
                let limit=Rlimit{cur:1,max:1}; // RLIMIT_AS
                if setrlimit(9,&limit)!=0 {_exit(2);}
                let ok=matches!(ScratchGuard::acquire(),Err(e) if e == -12);
                _exit(if ok {0}else{1});
            }
            let oom_ok=waited(pid);
            (fork_ok,shared_ok,nested_ok,oom_ok)
        };
        let still_full=SCRATCH_BUSY.load(Ordering::Acquire)==u32::MAX;
        SCRATCH_BUSY.store(saved,Ordering::Release);
        assert!(ordinary&&fork_ok&&shared_ok&&nested_ok&&oom_ok&&still_full);
    }

    #[test]
    fn foreign_seccomp_trap_never_returns_arg0_as_success() {
        // Use a synthetic rejected syscall frame. Do not execute the syscall.
        let (info, mut context) = synthetic_trap(SYS_SECCOMP_CODE, 0, 196, 0);
        unsafe { agclio_sigsys_entry(0, &info, &mut context) };
        assert_eq!(context.mcontext.regs[0] as i64, -ENOSYS as i64);
    }

    #[test]
    fn non_seccomp_signal_does_not_change_registers() {
        let (info, mut context) = synthetic_trap(0, TRAP_DATA, 196, 123);
        unsafe { agclio_sigsys_entry(0, &info, &mut context) };
        assert_eq!(context.mcontext.regs[0], 123);
    }

    #[test]
    fn owned_trap_still_uses_normal_dispatch() {
        let (info, mut context) =
            synthetic_trap(SYS_SECCOMP_CODE, TRAP_DATA, SYS_CLONE3 as i32, 0);
        unsafe { agclio_sigsys_entry(0, &info, &mut context) };
        assert_eq!(context.mcontext.regs[0] as i64, -ENOSYS as i64);
    }

    #[test]
    fn unix_bind_table_tracks_inode_and_long_proc_fd_identity() {
        let mut out = [0u8; UNIX_SUN_MAX];
        unsafe {
            unix_bind_record(7, 1001, b"/proc/self/fd/9/a.sock", b"/tmp/deep/a.sock");
            let n = unix_bind_lookup_by_ino(7, 1001, b"/proc/self/fd/9/a.sock", &mut out).unwrap();
            assert_eq!(&out[..n], b"/tmp/deep/a.sock");
            assert_eq!(unix_bind_lookup_by_ino(7, 2002, b"/proc/self/fd/9/a.sock", &mut out), None);
            let n2 = unix_bind_lookup_by_bound_path(b"/proc/self/fd/9/a.sock", &mut out).unwrap();
            assert_eq!(&out[..n2], b"/tmp/deep/a.sock");
            unix_bind_record(7, 3003, b"/proc/self/fd/9/a.sock", b"/tmp/other/a.sock");
            let n3 = unix_bind_lookup_by_bound_path(b"/proc/self/fd/9/a.sock", &mut out).unwrap();
            assert_eq!(&out[..n3], b"/tmp/other/a.sock");
        }
    }

    #[test]
    fn small_altstack_gate_matches_only_inactive_small_altstack() {
        let disabled = Kstack { sp: 0x1000, flags: SS_DISABLE, _pad: 0, size: 8192 };
        let onstack = Kstack { sp: 0x1000, flags: SS_ONSTACK, _pad: 0, size: 8192 };
        let zero = Kstack { sp: 0x1000, flags: 0, _pad: 0, size: 0 };
        let small = Kstack { sp: 0x1000, flags: 0, _pad: 0, size: 8192 };
        let boundary = Kstack { sp: 0x1000, flags: 0, _pad: 0, size: 16 * 1024 };
        let large = Kstack { sp: 0x1000, flags: 0, _pad: 0, size: 64 * 1024 };
        assert!(!is_small_altstack_from_normal_stack(&disabled));
        assert!(!is_small_altstack_from_normal_stack(&onstack));
        assert!(!is_small_altstack_from_normal_stack(&zero));
        assert!(is_small_altstack_from_normal_stack(&small));
        assert!(!is_small_altstack_from_normal_stack(&boundary));
        assert!(!is_small_altstack_from_normal_stack(&large));
    }

    #[test]
    fn complete_bounce_restores_context_preserves_x0_and_clears_magic() {
        let mut saved_regs = [0u64; 31];
        for (idx, slot) in saved_regs.iter_mut().enumerate() {
            *slot = 0x1000 + idx as u64;
        }
        let hdr = BounceHeader {
            magic: BOUNCE_MAGIC,
            _pad: 0,
            regs: saved_regs,
            sp: 0x7fff_1230,
            pc: 0x5555_0040,
            pstate: 0x6000_0000,
        };
        let (info, mut context) =
            synthetic_trap(SYS_SECCOMP_CODE, TRAP_DATA, SYS_OPENAT as i32, (-crate::sys::EINTR) as u64);
        context.mcontext.sp = (&hdr as *const BounceHeader) as usize as u64;
        context.mcontext.pc = unsafe { (&agclio_bounce_complete_ret as *const u8) as usize as u64 };
        context.mcontext.regs[8] = SYS_OPENAT as u64;

        unsafe { agclio_sigsys_entry(0, &info, &mut context) };

        assert_eq!(context.mcontext.regs[0], (-crate::sys::EINTR) as u64);
        assert_eq!(&context.mcontext.regs[1..], &saved_regs[1..]);
        assert_eq!(context.mcontext.sp, 0x7fff_1230);
        assert_eq!(context.mcontext.pc, 0x5555_0040);
        assert_eq!(context.mcontext.pstate, 0x6000_0000);
        assert_eq!(unsafe { core::ptr::read_volatile(&hdr.magic) }, 0);

        // Replaying the cleared header must fail safely with -EFAULT.
        context.mcontext.sp = (&hdr as *const BounceHeader) as usize as u64;
        context.mcontext.pc = unsafe { (&agclio_bounce_complete_ret as *const u8) as usize as u64 };
        unsafe { agclio_sigsys_entry(0, &info, &mut context) };
        assert_eq!(context.mcontext.regs[0], (-EFAULT) as u64);
    }

    #[test]
    fn fake_root_kstat_and_statx_zero_uid_gid_only_when_enabled_and_ok() {
        let mut cfg = RuntimeConfig::new();
        let mut st: Kstat = unsafe { core::mem::zeroed() };
        st.st_uid = 10234;
        st.st_gid = 10234;
        let mut stx = [0u8; 64];
        stx[20..24].copy_from_slice(&10234u32.to_ne_bytes());
        stx[24..28].copy_from_slice(&10235u32.to_ne_bytes());

        // Disabled: untouched
        unsafe {
            maybe_fake_root_kstat(&cfg, 0, (&mut st as *mut Kstat) as usize);
            maybe_fake_root_statx(&cfg, 0, stx.as_mut_ptr() as usize);
        }
        assert_eq!(st.st_uid, 10234);
        assert_eq!(st.st_gid, 10234);
        assert_eq!(u32::from_ne_bytes(stx[20..24].try_into().unwrap()), 10234);
        assert_eq!(u32::from_ne_bytes(stx[24..28].try_into().unwrap()), 10235);

        // Enabled but error return: untouched
        cfg.fake_root = true;
        unsafe {
            maybe_fake_root_kstat(&cfg, -ENOENT, (&mut st as *mut Kstat) as usize);
            maybe_fake_root_statx(&cfg, -ENOENT, stx.as_mut_ptr() as usize);
        }
        assert_eq!(st.st_uid, 10234);
        assert_eq!(u32::from_ne_bytes(stx[20..24].try_into().unwrap()), 10234);

        // Enabled + r == 0: zeroed
        unsafe {
            maybe_fake_root_kstat(&cfg, 0, (&mut st as *mut Kstat) as usize);
            maybe_fake_root_statx(&cfg, 0, stx.as_mut_ptr() as usize);
        }
        assert_eq!(st.st_uid, 0);
        assert_eq!(st.st_gid, 0);
        assert_eq!(u32::from_ne_bytes(stx[20..24].try_into().unwrap()), 0);
        assert_eq!(u32::from_ne_bytes(stx[24..28].try_into().unwrap()), 0);

        // resuid/resgid helper tolerates NULL pointers
        let mut ruid = 10234u32;
        let mut suid = 10234u32;
        unsafe {
            write_fake_root_res_ids((&mut ruid as *mut u32) as usize, 0, (&mut suid as *mut u32) as usize);
        }
        assert_eq!(ruid, 0);
        assert_eq!(suid, 0);
    }

    #[test]
    fn syscall_bitmaps_match_tables_exactly() {
        for nr in 0usize..512 {
            let nr32 = nr as u32;
            assert_eq!(bitmap_has(&TRAPPED_BITMAP, nr), TRAPPED_SYSCALLS.contains(&nr32));
            assert_eq!(bitmap_has(&FAKE_ROOT_BITMAP, nr), FAKE_ROOT_SYSCALLS.contains(&nr32));
            assert_eq!(bitmap_has(&SINGLE_PATH_BITMAP, nr), SINGLE_PATH_SYSCALLS.contains(&nr32));
        }
        assert!(!bitmap_has(&TRAPPED_BITMAP, 512));
    }
}
