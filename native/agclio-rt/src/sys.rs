//! Raw AArch64 Linux syscall wrappers (zero libc, zero heap, zero TLS).
//!
//! All host syscalls route through a single `agclio_syscall_gadget` (`svc #0` + `ret`)
//! whose return PC (`agclio_syscall_gadget_ret`) is whitelisted in the `trap:` tail of
//! the seccomp BPF filter. This preserves Linux 5.11+ `SECCOMP_CACHE` bitmap speed for
//! all untrapped syscalls while preventing recursive `SIGSYS` traps from our own runtime.

#![allow(dead_code)]

use core::arch::{asm, global_asm};

pub const SYS_SETXATTR: usize = 5;
pub const SYS_LSETXATTR: usize = 6;
pub const SYS_GETXATTR: usize = 8;
pub const SYS_LGETXATTR: usize = 9;
pub const SYS_LISTXATTR: usize = 11;
pub const SYS_LLISTXATTR: usize = 12;
pub const SYS_REMOVEXATTR: usize = 14;
pub const SYS_LREMOVEXATTR: usize = 15;
pub const SYS_GETCWD: usize = 17;
pub const SYS_FCNTL: usize = 25;
pub const SYS_INOTIFY_ADD_WATCH: usize = 27;
pub const SYS_IOCTL: usize = 29;
pub const SYS_FLOCK: usize = 32;
pub const SYS_MKNODAT: usize = 33;
pub const SYS_MKDIRAT: usize = 34;
pub const SYS_UNLINKAT: usize = 35;
pub const SYS_SYMLINKAT: usize = 36;
pub const SYS_LINKAT: usize = 37;
pub const SYS_RENAMEAT: usize = 38;
pub const SYS_STATFS: usize = 43;
pub const SYS_TRUNCATE: usize = 45;
pub const SYS_FACCESSAT: usize = 48;
pub const SYS_CHDIR: usize = 49;
pub const SYS_FCHDIR: usize = 50;
pub const SYS_FCHMODAT: usize = 53;
pub const SYS_FCHOWNAT: usize = 54;
pub const SYS_FCHOWN: usize = 55;
pub const SYS_OPENAT: usize = 56;
pub const SYS_CLOSE: usize = 57;
pub const SYS_GETDENTS64: usize = 61;
pub const SYS_LSEEK: usize = 62;
pub const SYS_READ: usize = 63;
pub const SYS_WRITE: usize = 64;
pub const SYS_PREAD64: usize = 67;
pub const SYS_PWRITE64: usize = 68;
pub const SYS_READLINKAT: usize = 78;
pub const SYS_NEWFSTATAT: usize = 79;
pub const SYS_FSTAT: usize = 80;
pub const SYS_UTIMENSAT: usize = 88;
pub const SYS_EXIT_GROUP: usize = 94;
pub const SYS_SIGALTSTACK: usize = 132;
pub const SYS_RT_SIGACTION: usize = 134;
pub const SYS_RT_SIGPROCMASK: usize = 135;
pub const SYS_RT_SIGRETURN: usize = 139;
pub const SYS_SETREGID: usize = 143;
pub const SYS_SETGID: usize = 144;
pub const SYS_SETREUID: usize = 145;
pub const SYS_SETUID: usize = 146;
pub const SYS_SETRESUID: usize = 147;
pub const SYS_GETRESUID: usize = 148;
pub const SYS_SETRESGID: usize = 149;
pub const SYS_GETRESGID: usize = 150;
pub const SYS_SETFSUID: usize = 151;
pub const SYS_SETFSGID: usize = 152;
pub const SYS_SETGROUPS: usize = 159;
pub const SYS_UMASK: usize = 166;
pub const SYS_PRCTL: usize = 167;
pub const SYS_GETPID: usize = 172;
pub const SYS_SYSINFO: usize = 179;
pub const SYS_GETUID: usize = 174;
pub const SYS_GETEUID: usize = 175;
pub const SYS_GETGID: usize = 176;
pub const SYS_GETEGID: usize = 177;
pub const SYS_GETTID: usize = 178;
pub const SYS_BIND: usize = 200;
pub const SYS_ACCEPT: usize = 202;
pub const SYS_CONNECT: usize = 203;
pub const SYS_GETSOCKNAME: usize = 204;
pub const SYS_GETPEERNAME: usize = 205;
pub const SYS_SENDTO: usize = 206;
pub const SYS_RECVFROM: usize = 207;
pub const SYS_ACCEPT4: usize = 242;
pub const SYS_MUNMAP: usize = 215;
pub const SYS_CLONE: usize = 220;
pub const SYS_EXECVE: usize = 221;
pub const SYS_MMAP: usize = 222;
pub const SYS_MPROTECT: usize = 226;
pub const SYS_MADVISE: usize = 233;
pub const SYS_RENAMEAT2: usize = 276;
pub const SYS_SECCOMP: usize = 277;
pub const SYS_GETRANDOM: usize = 278;
pub const SYS_MEMFD_CREATE: usize = 279;
pub const SYS_EXECVEAT: usize = 281;
pub const SYS_STATX: usize = 291;
pub const SYS_IO_URING_SETUP: usize = 425;
pub const SYS_IO_URING_ENTER: usize = 426;
pub const SYS_IO_URING_REGISTER: usize = 427;
pub const SYS_CLONE3: usize = 435;
pub const SYS_OPENAT2: usize = 437;
pub const SYS_FACCESSAT2: usize = 439;
pub const SYS_FCHMODAT2: usize = 452;

pub const AT_FDCWD: isize = -100;
pub const AT_SYMLINK_NOFOLLOW: usize = 0x100;
pub const AT_REMOVEDIR: usize = 0x200;
pub const AT_SYMLINK_FOLLOW: usize = 0x400;

pub const O_RDONLY: usize = 0;
pub const O_WRONLY: usize = 1;
pub const O_RDWR: usize = 2;
pub const O_CREAT: usize = 0o100;
pub const O_EXCL: usize = 0o200;
pub const O_TRUNC: usize = 0o1000;
pub const O_NONBLOCK: usize = 0o0004000;  // AArch64 asm-generic/fcntl.h
pub const O_DIRECTORY: usize = 0o0040000; // AArch64 asm-generic/fcntl.h
pub const O_NOFOLLOW: usize = 0o0100000;  // AArch64 asm-generic/fcntl.h
pub const O_CLOEXEC: usize = 0o2000000;
pub const O_PATH: usize = 0o10000000;
pub const O_TMPFILE_BIT: usize = 0o20000000; // __O_TMPFILE

pub const F_GETFD: usize = 1;
pub const FD_CLOEXEC: isize = 1;

pub const AF_UNIX: u16 = 1;

pub const CLONE_VM: usize = 0x0000_0100;
pub const CLONE_VFORK: usize = 0x0000_4000;
pub const CLONE_THREAD: usize = 0x0001_0000;

pub const S_IFMT: u32 = 0o170000;
pub const S_IFDIR: u32 = 0o040000;
pub const S_IFLNK: u32 = 0o120000;

pub const PROT_NONE: usize = 0;
pub const PROT_READ: usize = 1;
pub const PROT_WRITE: usize = 2;
pub const PROT_EXEC: usize = 4;

pub const MAP_PRIVATE: usize = 0x02;
pub const MAP_FIXED: usize = 0x10;
pub const MAP_FIXED_NOREPLACE: usize = 0x10_0000;
pub const MAP_ANONYMOUS: usize = 0x20;

pub const MADV_DONTNEED: usize = 4;
pub const MADV_NOHUGEPAGE: usize = 15;

pub const RENAME_NOREPLACE: usize = 1;

pub const SIG_BLOCK: usize = 0;
pub const SIG_UNBLOCK: usize = 1;
pub const SIG_SETMASK: usize = 2;
pub const SIGQUIT: u32 = 3;
pub const SIGUSR1: u32 = 10;
pub const SIGSYS: usize = 31;

pub const SA_SIGINFO: u64 = 0x0000_0004;
pub const SA_RESTORER: u64 = 0x0400_0000;
pub const SA_ONSTACK: u64 = 0x0800_0000;
pub const SA_NODEFER: u64 = 0x4000_0000;

pub const SS_ONSTACK: i32 = 1;
pub const SS_DISABLE: i32 = 2;

pub const PR_SET_NO_NEW_PRIVS: usize = 38;
pub const PR_GET_AUXV: usize = 0x4155_5856;
pub const SECCOMP_SET_MODE_FILTER: usize = 1;
pub const MFD_CLOEXEC: usize = 1;

pub const EPERM: isize = 1;
pub const EBADF: isize = 9;
pub const ENOENT: isize = 2;
pub const E2BIG: isize = 7;
pub const EINTR: isize = 4;
pub const EIO: isize = 5;
pub const ENOEXEC: isize = 8;
pub const EACCES: isize = 13;
pub const EFAULT: isize = 14;
pub const EEXIST: isize = 17;
pub const EXDEV: isize = 18;
pub const ENOTDIR: isize = 20;
pub const EISDIR: isize = 21;
pub const EINVAL: isize = 22;
pub const ENOTTY: isize = 25;
pub const EROFS: isize = 30;
pub const ERANGE: isize = 34;
pub const ENAMETOOLONG: isize = 36;
pub const ENOSYS: isize = 38;
pub const ELOOP: isize = 40;
pub const EOVERFLOW: isize = 75;
pub const EOPNOTSUPP: isize = 95;

/// Linux AArch64 `struct stat` (`asm-generic/stat.h`, 128 bytes).
#[repr(C)]
#[derive(Clone, Copy)]
pub struct Kstat {
    pub st_dev: u64,
    pub st_ino: u64,
    pub st_mode: u32,
    pub st_nlink: u32,
    pub st_uid: u32,
    pub st_gid: u32,
    pub st_rdev: u64,
    pub __pad1: u64,
    pub st_size: i64,
    pub st_blksize: i32,
    pub __pad2: i32,
    pub st_blocks: i64,
    pub st_atime: i64,
    pub st_atime_nsec: i64,
    pub st_mtime: i64,
    pub st_mtime_nsec: i64,
    pub st_ctime: i64,
    pub st_ctime_nsec: i64,
    pub __unused: [u32; 2],
}

const _: () = {
    assert!(core::mem::size_of::<Kstat>() == 128);
    assert!(core::mem::offset_of!(Kstat, st_ino) == 8);
    assert!(core::mem::offset_of!(Kstat, st_mode) == 16);
    assert!(core::mem::offset_of!(Kstat, st_nlink) == 20);
    assert!(core::mem::offset_of!(Kstat, st_uid) == 24);
    assert!(core::mem::offset_of!(Kstat, st_gid) == 28);
};

#[repr(C)]
#[derive(Clone, Copy)]
pub struct SockFilter {
    pub code: u16,
    pub jt: u8,
    pub jf: u8,
    pub k: u32,
}

#[repr(C)]
pub struct SockFprog {
    pub len: u16,
    pub filter: *const SockFilter,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct KernelSigAction {
    pub handler: usize,
    pub flags: u64,
    pub restorer: usize,
    pub mask: u64,
}

global_asm!(
    ".section .text, \"ax\", @progbits",
    ".balign 4",
    ".global agclio_syscall_gadget",
    ".global agclio_syscall_gadget_ret",
    "agclio_syscall_gadget:",
    "    mov x8, x0",
    "    mov x0, x1",
    "    mov x1, x2",
    "    mov x2, x3",
    "    mov x3, x4",
    "    mov x4, x5",
    "    mov x5, x6",
    "    svc #0",
    "agclio_syscall_gadget_ret:",
    "    ret",
    ".balign 4",
    ".global agclio_bounce_wait",
    ".global agclio_bounce_wait_ret",
    ".global agclio_bounce_complete_ret",
    "agclio_bounce_wait:",
    "    svc #0",
    "agclio_bounce_wait_ret:",
    "    mov x8, #56",
    "    svc #0",
    "agclio_bounce_complete_ret:",
    "    brk #0",
    ".balign 4",
    ".global agclio_rt_sigreturn_trampoline",
    "agclio_rt_sigreturn_trampoline:",
    "    mov x8, #139",
    "    svc #0",
);

unsafe extern "C" {
    pub fn agclio_syscall_gadget(
        nr: usize,
        a0: usize,
        a1: usize,
        a2: usize,
        a3: usize,
        a4: usize,
        a5: usize,
    ) -> isize;
    pub static agclio_syscall_gadget_ret: u8;
    pub static agclio_bounce_wait: u8;
    pub static agclio_bounce_wait_ret: u8;
    pub static agclio_bounce_complete_ret: u8;
    pub fn agclio_rt_sigreturn_trampoline();
}

#[inline(always)]
pub unsafe fn syscall1(nr: usize, a0: usize) -> isize { unsafe {
    agclio_syscall_gadget(nr, a0, 0, 0, 0, 0, 0)
}}

#[inline(always)]
pub unsafe fn syscall2(nr: usize, a0: usize, a1: usize) -> isize { unsafe {
    agclio_syscall_gadget(nr, a0, a1, 0, 0, 0, 0)
}}

#[inline(always)]
pub unsafe fn syscall3(nr: usize, a0: usize, a1: usize, a2: usize) -> isize { unsafe {
    agclio_syscall_gadget(nr, a0, a1, a2, 0, 0, 0)
}}

#[inline(always)]
pub unsafe fn syscall4(nr: usize, a0: usize, a1: usize, a2: usize, a3: usize) -> isize { unsafe {
    agclio_syscall_gadget(nr, a0, a1, a2, a3, 0, 0)
}}

#[inline(always)]
pub unsafe fn syscall5(nr: usize, a0: usize, a1: usize, a2: usize, a3: usize, a4: usize) -> isize { unsafe {
    agclio_syscall_gadget(nr, a0, a1, a2, a3, a4, 0)
}}

#[inline(always)]
pub unsafe fn syscall6(
    nr: usize,
    a0: usize,
    a1: usize,
    a2: usize,
    a3: usize,
    a4: usize,
    a5: usize,
) -> isize { unsafe {
    agclio_syscall_gadget(nr, a0, a1, a2, a3, a4, a5)
}}

pub fn write_all(fd: usize, mut data: &[u8]) {
    while !data.is_empty() {
        let r = unsafe { syscall3(SYS_WRITE, fd, data.as_ptr() as usize, data.len()) };
        if r == -EINTR { continue; }
        if r <= 0 { break; }
        data = &data[r as usize..];
    }
}

pub fn exit_group(code: usize) -> ! {
    unsafe {
        syscall1(SYS_EXIT_GROUP, code);
        core::hint::unreachable_unchecked()
    }
}

/// Clear Android ART JVM inherited `SigBlk` entries (`SIGQUIT`, `SIGUSR1`).
pub fn unblock_art_signals() {
    let mask: u64 = (1u64 << (SIGQUIT - 1)) | (1u64 << (SIGUSR1 - 1));
    unsafe {
        let _ = syscall4(
            SYS_RT_SIGPROCMASK,
            SIG_UNBLOCK,
            (&mask as *const u64) as usize,
            0,
            core::mem::size_of::<u64>(),
        );
    }
}

/// Flush AArch64 data cache to PoU and invalidate instruction cache for `[start, start+len)`.
/// Mandatory after `pread` into anonymous RW pages followed by `mprotect(PROT_EXEC)`.
pub fn flush_icache(start: usize, len: usize) {
    if len == 0 {
        return;
    }
    let ctr: u64;
    unsafe {
        asm!("mrs {}, ctr_el0", out(reg) ctr, options(nomem, nostack));
    }
    let dline = 4usize << ((ctr >> 16) & 0xf);
    let iline = 4usize << (ctr & 0xf);
    let end = start.saturating_add(len);

    let mut addr = start & !(dline - 1);
    while addr < end {
        unsafe {
            asm!("dc cvau, {}", in(reg) addr, options(nostack));
        }
        addr += dline;
    }
    unsafe {
        asm!("dsb ish", options(nostack));
    }
    let mut iaddr = start & !(iline - 1);
    while iaddr < end {
        unsafe {
            asm!("ic ivau, {}", in(reg) iaddr, options(nostack));
        }
        iaddr += iline;
    }
    unsafe {
        asm!("dsb ish", "isb", options(nostack));
    }
}
