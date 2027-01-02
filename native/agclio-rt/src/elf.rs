//! Freestanding AArch64 ELF64 + `PT_INTERP` (`ld-linux-aarch64.so.1`) userland loader (`ul_exec`).

pub const EI_MAG: [u8; 4] = [0x7f, b'E', b'L', b'F'];
pub const ELFCLASS64: u8 = 2;
pub const ELFDATA2LSB: u8 = 1;
pub const ET_EXEC: u16 = 2;
pub const ET_DYN: u16 = 3;
pub const EM_AARCH64: u16 = 183;

pub const PT_LOAD: u32 = 1;
pub const PT_INTERP: u32 = 3;
pub const PT_PHDR: u32 = 6;

pub const PF_X: u32 = 1;
pub const PF_W: u32 = 2;
pub const PF_R: u32 = 4;

#[repr(C)]
#[derive(Copy, Clone, Debug)]
pub struct Elf64Ehdr {
    pub e_ident: [u8; 16],
    pub e_type: u16,
    pub e_machine: u16,
    pub e_version: u32,
    pub e_entry: u64,
    pub e_phoff: u64,
    pub e_shoff: u64,
    pub e_flags: u32,
    pub e_ehsize: u16,
    pub e_phentsize: u16,
    pub e_phnum: u16,
    pub e_shentsize: u16,
    pub e_shnum: u16,
    pub e_shstrndx: u16,
}

#[repr(C)]
#[derive(Copy, Clone, Debug)]
pub struct Elf64Phdr {
    pub p_type: u32,
    pub p_flags: u32,
    pub p_offset: u64,
    pub p_vaddr: u64,
    pub p_paddr: u64,
    pub p_filesz: u64,
    pub p_memsz: u64,
    pub p_align: u64,
}

#[derive(Copy, Clone, Debug, Eq, PartialEq)]
pub struct Shebang<'a> {
    pub interp: &'a [u8],
    pub arg: Option<&'a [u8]>,
}

/// Parse a Linux `#!` shebang header from the first up-to-256 bytes of a file.
pub fn parse_shebang(header: &[u8]) -> Option<Shebang<'_>> {
    if header.len() < 3 || header[0] != b'#' || header[1] != b'!' {
        return None;
    }
    let line_end = header
        .iter()
        .position(|&b| b == b'\n' || b == b'\r' || b == 0)
        .unwrap_or(header.len());
    let mut s = &header[2..line_end];
    while let Some(&b) = s.first() {
        if b == b' ' || b == b'\t' {
            s = &s[1..];
        } else {
            break;
        }
    }
    if s.is_empty() {
        return None;
    }
    let interp_end = s
        .iter()
        .position(|&b| b == b' ' || b == b'\t')
        .unwrap_or(s.len());
    let interp = &s[..interp_end];
    let mut rest = &s[interp_end..];
    while let Some(&b) = rest.first() {
        if b == b' ' || b == b'\t' {
            rest = &rest[1..];
        } else {
            break;
        }
    }
    while let Some(&b) = rest.last() {
        if b == b' ' || b == b'\t' {
            rest = &rest[..rest.len() - 1];
        } else {
            break;
        }
    }
    let arg = if rest.is_empty() { None } else { Some(rest) };
    Some(Shebang { interp, arg })
}

pub fn validate_ehdr(eh: &Elf64Ehdr) -> bool {
    eh.e_ident[0..4] == EI_MAG
        && eh.e_ident[4] == ELFCLASS64
        && eh.e_ident[5] == ELFDATA2LSB
        && (eh.e_type == ET_EXEC || eh.e_type == ET_DYN)
        && eh.e_machine == EM_AARCH64
        && eh.e_phentsize as usize == core::mem::size_of::<Elf64Phdr>()
        && eh.e_phnum > 0
        && eh.e_phnum <= 64
}

pub const fn align_down(v: u64, page: u64) -> u64 {
    v & !(page - 1)
}

pub const fn align_up(v: u64, page: u64) -> u64 {
    (v.saturating_add(page - 1)) & !(page - 1)
}

/// Whole host pages backed by a single immutable PT_LOAD payload.
/// Partial pages and pages shared with other segments retain anonymous copy semantics.
fn file_page_range(ph: &Elf64Phdr, all: &[Elf64Phdr], page: u64) -> Option<(u64,u64,u64)> {
    if ph.p_type != PT_LOAD || ph.p_flags & PF_R == 0 || ph.p_flags & PF_W != 0
        || ph.p_filesz == 0 || ph.p_filesz > ph.p_memsz
        || ph.p_vaddr % page != ph.p_offset % page { return None; }
    let lo = align_up(ph.p_vaddr, page);
    let hi = align_down(ph.p_vaddr.checked_add(ph.p_filesz)?, page);
    if hi <= lo { return None; }
    for other in all {
        if core::ptr::eq(ph, other) || other.p_type != PT_LOAD || other.p_memsz == 0 { continue; }
        let other_lo = align_down(other.p_vaddr, page);
        let other_hi = align_up(other.p_vaddr.checked_add(other.p_memsz)?, page);
        if lo < other_hi && hi > other_lo { return None; }
    }
    let off = ph.p_offset.checked_add(lo.checked_sub(ph.p_vaddr)?)?;
    Some((lo, hi, off))
}

/// Partition `PT_LOAD` segments `(p_vaddr, p_memsz, p_flags)` into non-overlapping
/// host-page-aligned `(lo, hi, merged_flags)` intervals.
///
/// Prevents 16 KiB/64 KiB Android hosts from clobbering or stripping `PF_X` when
/// 4 KiB-aligned guest ELF segments share a host page.
pub fn compute_load_intervals(
    segs: &[(u64, u64, u32)],
    pagesz: u64,
    out: &mut [(u64, u64, u32); 128],
) -> usize {
    let mut bounds = [0u64; 128];
    let mut nb = 0usize;
    for &(vaddr, memsz, _) in segs {
        if memsz == 0 || nb + 2 > bounds.len() {
            continue;
        }
        bounds[nb] = align_down(vaddr, pagesz);
        bounds[nb + 1] = align_up(vaddr.saturating_add(memsz), pagesz);
        nb += 2;
    }
    // Insertion sort bounds[..nb]
    let mut i = 1usize;
    while i < nb {
        let key = bounds[i];
        let mut j = i;
        while j > 0 && bounds[j - 1] > key {
            bounds[j] = bounds[j - 1];
            j -= 1;
        }
        bounds[j] = key;
        i += 1;
    }
    // Deduplicate
    let mut uniq = 0usize;
    for k in 0..nb {
        if uniq == 0 || bounds[k] != bounds[uniq - 1] {
            bounds[uniq] = bounds[k];
            uniq += 1;
        }
    }
    let mut count = 0usize;
    if uniq < 2 {
        return 0;
    }
    for k in 0..(uniq - 1) {
        let iv_lo = bounds[k];
        let iv_hi = bounds[k + 1];
        if iv_hi <= iv_lo {
            continue;
        }
        let mut covered = false;
        let mut merged_flags = 0u32;
        for &(vaddr, memsz, flags) in segs {
            if memsz == 0 {
                continue;
            }
            let seg_lo = align_down(vaddr, pagesz);
            let seg_hi = align_up(vaddr.saturating_add(memsz), pagesz);
            if seg_lo <= iv_lo && iv_hi <= seg_hi {
                covered = true;
                merged_flags |= flags;
            }
        }
        if !covered {
            continue;
        }
        if count > 0 && out[count - 1].1 == iv_lo && out[count - 1].2 == merged_flags {
            out[count - 1].1 = iv_hi;
        } else if count < out.len() {
            out[count] = (iv_lo, iv_hi, merged_flags);
            count += 1;
        }
    }
    count
}

/// Fill all requested bytes using the supplied real entropy operation.
/// A short read is continued and EINTR retried; no predictable fallback.
fn fill_entropy_with(mut dst:&mut [u8],mut get:impl FnMut(&mut [u8])->isize)->Result<(),isize> {
    while !dst.is_empty() {
        let n=get(dst);
        if n == -4 {continue;} // EINTR
        if n<0 {return Err(n);}
        if n==0 || n as usize>dst.len(){return Err(-5);} // EIO
        dst=&mut dst[n as usize..];
    }
    Ok(())
}

#[cfg(all(target_arch = "aarch64", feature = "freestanding-aarch64"))]
pub mod loader {
    use core::arch::asm;
    use core::mem::{size_of, MaybeUninit};
    use core::sync::atomic::{AtomicBool, Ordering};

    use super::*;
    use crate::auxv::{
        AT_BASE, AT_ENTRY, AT_EXECFN, AT_NULL, AT_PAGESZ, AT_PHDR, AT_PHENT, AT_PHNUM, AT_RANDOM,
    };
    use crate::path::{normalize_guest_path, parse_decimal_u64, RuntimeConfig, PATH_MAX};
    use crate::sigsys::resolve_guest_path_with_work;
    use crate::exec_reclaim::{self, ImageRx};
    use crate::sys::{
        flush_icache, syscall1, syscall2, syscall3, syscall4, syscall6, AT_FDCWD, E2BIG, EACCES,
        ELOOP, ENOENT, ENOEXEC, FD_CLOEXEC, F_GETFD, MADV_DONTNEED, MADV_NOHUGEPAGE, MAP_ANONYMOUS,
        MAP_FIXED, MAP_PRIVATE, O_CLOEXEC, O_DIRECTORY, O_RDONLY, PROT_EXEC, PROT_NONE, PROT_READ,
        PROT_WRITE, SIGSYS, SIG_UNBLOCK, SYS_CLOSE, SYS_FCNTL, SYS_GETDENTS64, SYS_GETEGID,
        SYS_GETEUID, SYS_GETGID, SYS_GETRANDOM, SYS_GETUID, SYS_MADVISE, SYS_MMAP, SYS_MPROTECT,
        SYS_MUNMAP, SYS_OPENAT, SYS_PREAD64, SYS_RT_SIGPROCMASK, SYS_FSTAT, Kstat,
    };

    const AT_UID: u64 = 11;
    const AT_EUID: u64 = 12;
    const AT_GID: u64 = 13;
    const AT_EGID: u64 = 14;
    const AT_CLKTCK: u64 = 17;
    const AT_SECURE: u64 = 23;
    const AT_HWCAP: u64 = 16;
    const AT_HWCAP2: u64 = 26;

    const GUEST_STACK_SIZE: usize = 8 * 1024 * 1024;
    pub const MAX_AUXV_BYTES: usize = 512;

    /// Saved guest `auxv` bytes for `prctl(PR_GET_AUXV)` virtualization.
    pub static mut GUEST_AUXV: [u8; MAX_AUXV_BYTES] = [0; MAX_AUXV_BYTES];
    pub static mut GUEST_AUXV_LEN: usize = 0;

    /// Saved guest executable path for `/proc/self/exe` translation.
    pub static mut GUEST_EXEC_PATH: [u8; PATH_MAX] = [0; PATH_MAX];
    pub static mut GUEST_EXEC_PATH_LEN: usize = 0;

    /// Host `AT_HWCAP` / `AT_HWCAP2` / `AT_CLKTCK` captured once at startup.
    pub static mut HOST_HWCAP: u64 = 0;
    pub static mut HOST_HWCAP2: u64 = 0;
    pub static mut HOST_CLKTCK: u64 = 100;

    // Only the freshly reserved ET_DYN span belongs exclusively to this exec
    // attempt. On error it can be reclaimed without touching any old guest mapping.
    struct PendingSpan { addr: usize, len: usize }
    impl Drop for PendingSpan {
        fn drop(&mut self) {
            if self.len != 0 {
                unsafe { let _ = syscall2(SYS_MUNMAP, self.addr, self.len); }
            }
        }
    }

    struct MappedImage {
        _pending_span: PendingSpan,
        load_span:(usize,usize),
        rx: [ImageRx;64],
        rx_count: usize,
        entry: u64,
        base: u64,
        phdr_vaddr: u64,
        phent: u64,
        phnum: u64,
        interp: [u8; 256],
        interp_len: usize,
    }

    // One anonymous work area per exec attempt; integer-only fields are
    // valid in the kernel's zero-filled mapping. No shared buffer, guest
    // altstack ownership, or per-path syscall interception is needed.
    pub(crate) struct TrapExecPaths {
        pub raw: [u8; PATH_MAX],
        pub cwd: [u8; PATH_MAX],
        pub guest: [u8; PATH_MAX],
        pub execfn: [u8; PATH_MAX + 32],
    }
    struct MapWork {
        phdrs: [Elf64Phdr; 64],
        segs: [(u64,u64,u32); 64],
        intervals: [(u64,u64,u32); 128],
        file_ranges: [(u64,u64);64],
    }
    pub(crate) struct LoaderWork {
        cur_guest: [u8;PATH_MAX],
        resolved_guest: [u8;PATH_MAX],
        orig_script_guest: [u8;PATH_MAX],
        host_buf: [u8;PATH_MAX],
        interp_guest: [u8;PATH_MAX],
        interp_host: [u8;PATH_MAX],
        pub(crate) resolve_rem:[u8;PATH_MAX],
        pub(crate) resolve_link:[u8;PATH_MAX],
        close_fds:[usize;128],
        main: MappedImage,
        interp: MappedImage,
        mapper: MapWork,
    }
    struct ExecWork { paths: TrapExecPaths, loader: LoaderWork }
    // Single-slot lock-free .bss fast path avoids per-exec SYS_MMAP + page faults
    // + SYS_MUNMAP (including failed $PATH ENOENT probes); concurrent execve falls
    // back to a private anonymous mapping.
    static EXEC_WORK_BUSY: AtomicBool = AtomicBool::new(false);
    static mut EXEC_WORK_STATIC: MaybeUninit<ExecWork> = MaybeUninit::uninit();

    pub(crate) fn reset_exec_work_after_exec() {
        EXEC_WORK_BUSY.store(false, Ordering::Release);
    }

    pub(crate) struct ExecWorkGuard { addr: usize }
    impl ExecWorkGuard {
        pub(crate) fn acquire()->Result<Self,isize>{
            if EXEC_WORK_BUSY.compare_exchange(false, true, Ordering::Acquire, Ordering::Relaxed).is_ok() {
                let addr = (&raw mut EXEC_WORK_STATIC) as usize;
                unsafe {
                    let w = addr as *mut ExecWork;
                    core::ptr::write(&raw mut (*w).loader.main._pending_span, PendingSpan { addr: 0, len: 0 });
                    core::ptr::write(&raw mut (*w).loader.interp._pending_span, PendingSpan { addr: 0, len: 0 });
                    (*w).loader.main.rx_count = 0;
                    (*w).loader.main.interp_len = 0;
                    (*w).loader.main.load_span = (0, 0);
                    (*w).loader.interp.rx_count = 0;
                    (*w).loader.interp.interp_len = 0;
                    (*w).loader.interp.load_span = (0, 0);
                }
                return Ok(Self { addr });
            }
            let addr=unsafe{syscall6(SYS_MMAP,0,size_of::<ExecWork>(),PROT_READ|PROT_WRITE,
                MAP_PRIVATE|MAP_ANONYMOUS,usize::MAX,0)};
            if addr<0 && addr>-4096{return Err(addr);}
            Ok(Self{addr:addr as usize})
        }
        pub(crate) fn addr(&self)->usize{self.addr}
        pub(crate) fn parts(&mut self)->(&mut TrapExecPaths,&mut LoaderWork){
            let w=unsafe{&mut *(self.addr as *mut ExecWork)};
            (&mut w.paths,&mut w.loader)
        }
    }
    impl Drop for ExecWorkGuard {
        fn drop(&mut self){unsafe{
            // On an error, drop only private pending ET_DYN reservations
            // recorded by the two image owners, then release the workspace.
            core::ptr::drop_in_place(self.addr as *mut ExecWork);
            release_exec_work(self.addr);
        }}
    }
    #[inline]
    unsafe fn release_exec_work(addr:usize){unsafe{
        if addr == (&raw const EXEC_WORK_STATIC) as usize {
            let w = addr as *mut ExecWork;
            (*w).loader.main._pending_span.len = 0;
            (*w).loader.interp._pending_span.len = 0;
            EXEC_WORK_BUSY.store(false, Ordering::Release);
        } else {
            let _=syscall2(SYS_MUNMAP,addr,size_of::<ExecWork>());
        }
    }}

    fn elf_flags_to_prot(flags: u32) -> usize {
        let mut p = 0usize;
        if (flags & PF_R) != 0 {
            p |= PROT_READ;
        }
        if (flags & PF_W) != 0 {
            p |= PROT_WRITE;
        }
        if (flags & PF_X) != 0 {
            p |= PROT_EXEC;
        }
        p
    }

    fn pread_exact(fd: usize, mut buf: &mut [u8], mut off: u64) -> Result<(), isize> {
        while !buf.is_empty() {
            let r = unsafe {
                syscall4(
                    SYS_PREAD64,
                    fd,
                    buf.as_mut_ptr() as usize,
                    buf.len(),
                    off as usize,
                )
            };
            if r <= 0 {
                return Err(if r < 0 { r } else { -ENOEXEC });
            }
            let n = r as usize;
            off += n as u64;
            buf = &mut buf[n..];
        }
        Ok(())
    }

    fn map_elf_fd(fd: usize, pagesz: u64, work:&mut MapWork, image:&mut MappedImage) -> Result<(), isize> {
        let mut eh_bytes = [0u8; size_of::<Elf64Ehdr>()];
        pread_exact(fd, &mut eh_bytes, 0)?;
        let eh: Elf64Ehdr =
            unsafe { core::ptr::read_unaligned(eh_bytes.as_ptr() as *const Elf64Ehdr) };
        if !validate_ehdr(&eh) {
            return Err(-ENOEXEC);
        }

        let ph_count = eh.e_phnum as usize;
        let phdrs=&mut work.phdrs;
        let ph_bytes = unsafe {
            core::slice::from_raw_parts_mut(
                phdrs.as_mut_ptr() as *mut u8,
                ph_count * size_of::<Elf64Phdr>(),
            )
        };
        pread_exact(fd, ph_bytes, eh.e_phoff)?;

        let mut stat = core::mem::MaybeUninit::<Kstat>::uninit();
        let sr = unsafe { syscall2(SYS_FSTAT, fd, stat.as_mut_ptr() as usize) };
        if sr < 0 { return Err(sr); }
        let stat = unsafe { stat.assume_init() };
        let file_size = stat.st_size;
        if file_size < 0 { return Err(-ENOEXEC); }
        for ph in &phdrs[..ph_count] {
            if ph.p_type == PT_LOAD && (ph.p_filesz > ph.p_memsz
                || (ph.p_filesz != 0 && ph.p_offset.checked_add(ph.p_filesz).is_none_or(|end| end > file_size as u64))
                || ph.p_vaddr.checked_add(ph.p_memsz).is_none()) { return Err(-ENOEXEC); }
        }

        let mut min_vaddr = u64::MAX;
        let mut max_vaddr = 0u64;
        let interp = &mut image.interp;
        let mut interp_len = 0usize;
        let mut pt_phdr_vaddr: Option<u64> = None;

        for ph in &phdrs[..ph_count] {
            if ph.p_type == PT_LOAD && ph.p_memsz > 0 {
                let lo = align_down(ph.p_vaddr, pagesz);
                let hi = align_up(ph.p_vaddr + ph.p_memsz, pagesz);
                if lo < min_vaddr {
                    min_vaddr = lo;
                }
                if hi > max_vaddr {
                    max_vaddr = hi;
                }
            } else if ph.p_type == PT_INTERP && ph.p_filesz > 0 && ph.p_filesz <= 255 {
                let sz = ph.p_filesz as usize;
                pread_exact(fd, &mut interp[..sz], ph.p_offset)?;
                let mut n = sz;
                while n > 0 && interp[n - 1] == 0 {
                    n -= 1;
                }
                interp_len = n;
            } else if ph.p_type == PT_PHDR {
                pt_phdr_vaddr = Some(ph.p_vaddr);
            }
        }

        if min_vaddr == u64::MAX || max_vaddr <= min_vaddr {
            return Err(-ENOEXEC);
        }

        let mut pending_span = PendingSpan { addr: 0, len: 0 };
        let load_bias: u64 = if eh.e_type == ET_DYN {
            let span = (max_vaddr - min_vaddr) as usize;
            let r = unsafe {
                syscall6(
                    SYS_MMAP,
                    0,
                    span,
                    PROT_NONE,
                    MAP_PRIVATE | MAP_ANONYMOUS,
                    usize::MAX,
                    0,
                )
            };
            if r < 0 && r > -4096 {
                return Err(r);
            }
            pending_span = PendingSpan { addr: r as usize, len: span };
            (r as u64).wrapping_sub(min_vaddr)
        } else {
            0
        };

        let mut phdr_vaddr = pt_phdr_vaddr.map(|v| load_bias.wrapping_add(v)).unwrap_or(0);

        let segs = &mut work.segs;
        let mut seg_count = 0usize;
        for ph in &phdrs[..ph_count] {
            if ph.p_type == PT_LOAD && ph.p_memsz > 0 && seg_count < segs.len() {
                segs[seg_count] = (ph.p_vaddr, ph.p_memsz, ph.p_flags);
                seg_count += 1;
            }
        }
        let intervals = &mut work.intervals;
        let iv_count = compute_load_intervals(&segs[..seg_count], pagesz, intervals);

        // Pass 1: Map each covered host-page interval RW exactly once (prevents 16 KiB page
        // clobbering when two 4 KiB-aligned guest PT_LOAD segments share a host page).
        for &(iv_lo, iv_hi, _) in &intervals[..iv_count] {
            let map_addr = load_bias.wrapping_add(iv_lo) as usize;
            let map_len = (iv_hi - iv_lo) as usize;
            let m = unsafe {
                syscall6(
                    SYS_MMAP,
                    map_addr,
                    map_len,
                    PROT_READ | PROT_WRITE,
                    MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED,
                    usize::MAX,
                    0,
                )
            };
            if m < 0 && m > -4096 {
                return Err(m);
            }
        }

        // Pass 2: Map whole, non-overlapping immutable pages from their original
        // file; copy only the partial pages and any segment not safe to file-map.
        // The kernel's actual mapping error is returned; no alternate permission path.
        let file_ranges = &mut work.file_ranges;
        let mut file_count = 0usize;
        let rx = &mut image.rx;
        let mut rx_count=0usize;
        for ph in &phdrs[..ph_count] {
            if ph.p_type != PT_LOAD || ph.p_memsz == 0 {
                continue;
            }
            if ph.p_filesz > 0 {
                let dst = load_bias.wrapping_add(ph.p_vaddr) as *mut u8;
                if let Some((lo, hi, off)) = file_page_range(ph, &phdrs[..ph_count], pagesz) {
                    let leading = (lo - ph.p_vaddr) as usize;
                    let trailing = (ph.p_vaddr + ph.p_filesz - hi) as usize;
                    if leading != 0 {
                        pread_exact(fd, unsafe { core::slice::from_raw_parts_mut(dst, leading) }, ph.p_offset)?;
                    }
                    if trailing != 0 {
                        pread_exact(fd, unsafe { core::slice::from_raw_parts_mut(load_bias.wrapping_add(hi) as *mut u8, trailing) }, off + hi - lo)?;
                    }
                    let mapped = unsafe { syscall6(SYS_MMAP, load_bias.wrapping_add(lo) as usize,
                        (hi-lo) as usize, elf_flags_to_prot(ph.p_flags),
                        MAP_PRIVATE | MAP_FIXED, fd, off as usize) };
                    if mapped < 0 && mapped > -4096 { return Err(mapped); }
                    file_ranges[file_count] = (lo, hi);
                    file_count += 1;
                    if ph.p_flags & PF_X != 0 && stat.st_ino != 0 {
                        rx[rx_count] = ImageRx {span:(load_bias.wrapping_add(lo) as usize,load_bias.wrapping_add(hi) as usize), offset:off,dev:stat.st_dev,ino:stat.st_ino};
                        rx_count+=1;
                    }
                } else {
                    let slice = unsafe { core::slice::from_raw_parts_mut(dst, ph.p_filesz as usize) };
                    pread_exact(fd, slice, ph.p_offset)?;
                }
            }
            if phdr_vaddr == 0 && eh.e_phoff >= ph.p_offset && eh.e_phoff < ph.p_offset + ph.p_filesz
            {
                phdr_vaddr = load_bias
                    .wrapping_add(ph.p_vaddr)
                    .wrapping_add(eh.e_phoff - ph.p_offset);
            }
        }

        // Pass 3: Apply unioned per-interval permissions (preserving PF_X on shared 16 KiB pages).
        for &(iv_lo, iv_hi, merged_flags) in &intervals[..iv_count] {
            let map_addr = load_bias.wrapping_add(iv_lo) as usize;
            let map_len = (iv_hi - iv_lo) as usize;
            let prot = elf_flags_to_prot(merged_flags);
            let mp = unsafe { syscall3(SYS_MPROTECT, map_addr, map_len, prot) };
            if mp < 0 {
                return Err(mp);
            }
            if (merged_flags & PF_X) != 0 {
                // mmap of file-backed executable pages uses the kernel's cache
                // coherency handling. Flush only copied anonymous intervals.
                let mut cursor = iv_lo;
                while cursor < iv_hi {
                    let mut next = iv_hi;
                    let mut skip = cursor;
                    for &(lo, hi) in &file_ranges[..file_count] {
                        if lo <= cursor && cursor < hi {
                            skip = skip.max(hi.min(iv_hi));
                        } else if lo > cursor {
                            next = next.min(lo);
                        }
                    }
                    if skip > cursor { cursor = skip; }
                    else {
                        flush_icache(load_bias.wrapping_add(cursor) as usize, (next-cursor) as usize);
                        cursor = next;
                    }
                }
            }
        }

        image._pending_span=pending_span;
        image.load_span=(load_bias.wrapping_add(min_vaddr) as usize,load_bias.wrapping_add(max_vaddr) as usize);
        image.rx_count=rx_count;
        image.entry=load_bias.wrapping_add(eh.e_entry);
        image.base=load_bias;
        image.phdr_vaddr=phdr_vaddr;
        image.phent=eh.e_phentsize as u64;
        image.phnum=eh.e_phnum as u64;
        image.interp_len=interp_len;
        Ok(())
    }

    /// Capture host `AT_HWCAP` / `AT_HWCAP2` / `AT_CLKTCK` from initial `_start` stack.
    pub unsafe fn capture_host_auxv(sp: *const usize) { unsafe {
        let argc = *sp;
        let mut p = sp.add(1 + argc + 1);
        while *p != 0 {
            p = p.add(1);
        }
        let mut aux = p.add(1) as *const u64;
        loop {
            let k = *aux;
            let v = *aux.add(1);
            if k == AT_NULL {
                break;
            }
            match k {
                AT_HWCAP => HOST_HWCAP = v,
                AT_HWCAP2 => HOST_HWCAP2 = v,
                AT_CLKTCK => HOST_CLKTCK = v,
                _ => {}
            }
            aux = aux.add(2);
        }
    }}

    /// Close all open file descriptors marked `FD_CLOEXEC` before transferring control
    /// to the newly mapped ELF image. Uses `/proc/self/fd` to handle high fd numbers
    /// (such as libuv/V8 epoll/pipe fds) without O(RLIMIT_NOFILE) scanning.
    #[inline(never)]
    unsafe fn close_on_exec_fds(buf:&mut [u8;4096],to_close:&mut [usize;128]) { unsafe {
        const PROC_FD: &[u8] = b"/proc/self/fd\0";
        for _ in 0..64 {
            let dir_fd = syscall4(
                SYS_OPENAT,
                AT_FDCWD as usize,
                PROC_FD.as_ptr() as usize,
                O_RDONLY | O_DIRECTORY | O_CLOEXEC,
                0,
            );
            if dir_fd < 0 {
                for fd in 0..1024usize {
                    let flags = syscall3(SYS_FCNTL, fd, F_GETFD, 0);
                    if flags >= 0 && (flags & FD_CLOEXEC) != 0 {
                        let _ = syscall1(SYS_CLOSE, fd);
                    }
                }
                return;
            }
            let dir_fd_u = dir_fd as usize;
            let mut count = 0usize;
            loop {
                let n = syscall3(SYS_GETDENTS64, dir_fd_u, buf.as_mut_ptr() as usize, buf.len());
                if n <= 0 {
                    break;
                }
                let total = n as usize;
                let mut pos = 0usize;
                while pos + 19 <= total {
                    let reclen = u16::from_ne_bytes([buf[pos + 16], buf[pos + 17]]) as usize;
                    if reclen < 19 || pos + reclen > total {
                        break;
                    }
                    let name_start = pos + 19;
                    let mut name_end = name_start;
                    let limit = pos + reclen;
                    while name_end < limit && buf[name_end] != 0 {
                        name_end += 1;
                    }
                    if let Some(fd_val) = parse_decimal_u64(&buf[name_start..name_end]) {
                        let fd = fd_val as usize;
                        if fd != dir_fd_u {
                            let flags = syscall3(SYS_FCNTL, fd, F_GETFD, 0);
                            if flags >= 0 && (flags & FD_CLOEXEC) != 0 && count < to_close.len() {
                                to_close[count] = fd;
                                count += 1;
                            }
                        }
                    }
                    pos += reclen;
                }
                if count == to_close.len() {
                    break;
                }
            }
            let _ = syscall1(SYS_CLOSE, dir_fd_u);
            for i in 0..count {
                let _ = syscall1(SYS_CLOSE, to_close[i]);
            }
            if count < to_close.len() {
                break;
            }
        }
    }}

    unsafe fn cstr_len(p: *const u8) -> usize { unsafe {
        if p.is_null() {
            return 0;
        }
        let mut n = 0;
        while *p.add(n) != 0 {
            n += 1;
        }
        n
    }}

    // The execveat-only admission path supplies an already opened file, not
    // a pathname that might resolve to a different inode. Own it immediately
    // so even an early path/argument error closes exactly that descriptor.
    struct OpenedExec<'a> {
        fd: Option<isize>,
        execfn: &'a [u8],
        allow_script: bool,
    }
    impl Drop for OpenedExec<'_> {
        fn drop(&mut self) {
            if let Some(fd)=self.fd.take() {
                let _=unsafe {syscall1(SYS_CLOSE,fd as usize)};
            }
        }
    }

    /// Load a guest ELF (or `#!` script) and transfer execution to its entry point.
    /// Returns `Err(-errno)` if the target cannot be opened or is not a valid executable,
    /// leaving the current process intact (required for `$PATH` search in `/bin/sh`).
    #[inline(always)]
    pub unsafe fn ul_exec(
        cfg: &RuntimeConfig,
        cwd: &[u8],
        guest_path: &[u8],
        argv_ptrs: *const *const u8,
        envp_ptrs: *const *const u8,
        initial: bool,
    ) -> Result<core::convert::Infallible, isize> { unsafe {
        if initial {exec_reclaim::record_monitor_floor();}
        let mut work=ExecWorkGuard::acquire()?;
        let addr=work.addr();
        let (_,loader)=work.parts();
        ul_exec_inner(cfg,cwd,guest_path,argv_ptrs,envp_ptrs,initial,None,loader,addr)
    }}

    pub(crate) unsafe fn ul_exec_trapped(
        cfg:&RuntimeConfig,cwd:&[u8],guest_path:&[u8],argv_ptrs:*const *const u8,
        envp_ptrs:*const *const u8,loader:&mut LoaderWork,addr:usize
    )->Result<core::convert::Infallible,isize>{unsafe{
        ul_exec_inner(cfg,cwd,guest_path,argv_ptrs,envp_ptrs,false,None,loader,addr)
    }}

    /// Consume an opened, readable execution descriptor. The guest name is
    /// metadata only; its first image is always read and mapped from this fd.
    /// Descriptor-relative scripts need separate /dev/fd interpreter state
    /// and are intentionally not claimed here.
    pub(crate) unsafe fn ul_exec_opened(
        cfg: &RuntimeConfig,
        guest_path: &[u8],
        execfn: &[u8],
        argv_ptrs: *const *const u8,
        envp_ptrs: *const *const u8,
        fd: isize,
        allow_script: bool,
        loader:&mut LoaderWork,addr:usize,
    ) -> Result<core::convert::Infallible,isize> { unsafe {
        ul_exec_inner(cfg,b"/",guest_path,argv_ptrs,envp_ptrs,false,
            Some(OpenedExec{fd:Some(fd),execfn,allow_script}),loader,addr)
    }}

    unsafe fn ul_exec_inner(
        cfg: &RuntimeConfig,
        cwd: &[u8],
        guest_path: &[u8],
        argv_ptrs: *const *const u8,
        envp_ptrs: *const *const u8,
        initial: bool,
        mut supplied_exec:Option<OpenedExec<'_>>,
        work:&mut LoaderWork,work_addr:usize,
    ) -> Result<core::convert::Infallible, isize> { unsafe {
        // Resolve up to 4 shebang indirections cleanly, chasing guest symlinks at each hop.
        let cur_guest = &mut work.cur_guest;
        let mut cur_len = normalize_guest_path(cwd, guest_path, cur_guest).ok_or(-ENOENT)?;
        let resolved_guest = &mut work.resolved_guest;
        let mut resolved_len = cur_len;

        let mut shebang_interp = [0u8; 256];
        let mut shebang_interp_len = 0usize;
        let mut shebang_arg = [0u8; 256];
        let mut shebang_arg_len = 0usize;
        let mut has_shebang = false;
        let orig_script_guest = &mut work.orig_script_guest;
        let mut orig_script_len = 0usize;

        let mut fd: isize = -ENOENT;
        for depth in 0..4 {
            let supplied=if depth==0 {
                supplied_exec.as_mut().and_then(|source| source.fd.take())
            } else {None};
            let opened=if let Some(fd)=supplied {
                resolved_guest[..cur_len].copy_from_slice(&cur_guest[..cur_len]);
                resolved_len=cur_len;
                fd
            } else {
                let host_buf = &mut work.host_buf;
                let (rlen, _, _) = resolve_guest_path_with_work(
                    cfg,
                    b"/",
                    &cur_guest[..cur_len],
                    true,
                    resolved_guest,
                    host_buf,&mut work.resolve_rem,&mut work.resolve_link,
                )?;
                resolved_len = rlen;
                syscall4(
                    SYS_OPENAT,
                    AT_FDCWD as usize,
                    host_buf.as_ptr() as usize,
                    O_RDONLY | O_CLOEXEC,
                    0,
                )
            };
            if opened < 0 {
                return Err(opened);
            }

            let mut head = [0u8; 256];
            let r = syscall4(
                SYS_PREAD64,
                opened as usize,
                head.as_mut_ptr() as usize,
                head.len(),
                0,
            );
            if r < 4 {
                let _ = syscall1(SYS_CLOSE, opened as usize);
                return Err(-ENOEXEC);
            }
            let head_slice = &head[..r as usize];
            if let Some(sb) = parse_shebang(head_slice) {
                let _ = syscall1(SYS_CLOSE, opened as usize);
                if depth==0 && supplied_exec.as_ref().is_some_and(|source| !source.allow_script) {
                    return Err(-crate::sys::ENOSYS);
                }
                if depth == 3 {
                    return Err(-ELOOP);
                }
                if !has_shebang {
                    orig_script_guest[..cur_len].copy_from_slice(&cur_guest[..cur_len]);
                    orig_script_guest[cur_len] = 0;
                    orig_script_len = cur_len;
                    has_shebang = true;
                }
                let ilen = sb.interp.len().min(255);
                shebang_interp[..ilen].copy_from_slice(&sb.interp[..ilen]);
                shebang_interp[ilen] = 0;
                shebang_interp_len = ilen;
                if let Some(a) = sb.arg {
                    let alen = a.len().min(255);
                    shebang_arg[..alen].copy_from_slice(&a[..alen]);
                    shebang_arg[alen] = 0;
                    shebang_arg_len = alen;
                } else {
                    shebang_arg_len = 0;
                }
                cur_len =
                    normalize_guest_path(b"/", &shebang_interp[..shebang_interp_len], cur_guest)
                        .ok_or(-ENOENT)?;
                continue;
            }
            fd = opened;
            break;
        }
        if fd < 0 {
            return Err(-EACCES);
        }

        // Snapshot argv & envp strings onto a fresh guest stack before mapping overwrites old memory.
        let stack_base = syscall6(
            SYS_MMAP,
            0,
            GUEST_STACK_SIZE,
            PROT_READ | PROT_WRITE,
            MAP_PRIVATE | MAP_ANONYMOUS,
            usize::MAX,
            0,
        );
        if stack_base < 0 && stack_base > -4096 {
            let _ = syscall1(SYS_CLOSE, fd as usize);
            return Err(stack_base);
        }
        // Prevent Android THP=always kernels from faulting 2 MiB hugepages on the
        // 8 MiB guest stack (saves ~4 MiB RSS and 4 MiB page-zeroing per execve).
        let _ = syscall3(SYS_MADVISE, stack_base as usize, GUEST_STACK_SIZE, MADV_NOHUGEPAGE);
        let mut sp = (stack_base as usize) + GUEST_STACK_SIZE;

        // Push 16 kernel-random bytes for AT_RANDOM (glibc stack canary, OpenSSL/Node TLS).
        sp -= 16;
        let random=core::slice::from_raw_parts_mut(sp as *mut u8,16);
        if let Err(e)=fill_entropy_with(random,|dst|
            syscall3(SYS_GETRANDOM,dst.as_mut_ptr() as usize,dst.len(),0)) {
            let _=syscall1(SYS_CLOSE,fd as usize);
            let _=syscall2(SYS_MUNMAP,stack_base as usize,GUEST_STACK_SIZE);
            return Err(e);
        }
        let at_random = sp as u64;

        // Temporary pointer tables live at the bottom of the freshly mapped 8 MiB guest stack
        // (cleared before jumping), lifting the old 255-entry argv/envp cap to 16,384 each.
        const MAX_VEC_ENTRIES: usize = 16384;
        let env_addrs = (stack_base as usize) as *mut usize;
        let arg_addrs = ((stack_base as usize) + MAX_VEC_ENTRIES * size_of::<usize>()) as *mut usize;
        let stack_guard_floor =
            (stack_base as usize) + (2 * MAX_VEC_ENTRIES) * size_of::<usize>() + 320 * 1024;

        // Helper to push NUL-terminated bytes onto guest stack with overflow check.
        let push_bytes = |sp_cur: &mut usize, bytes: &[u8]| -> Result<usize, isize> {
            let need = bytes.len().saturating_add(1);
            if *sp_cur <= stack_guard_floor.saturating_add(need) {
                return Err(-E2BIG);
            }
            *sp_cur -= need;
            let dst = *sp_cur as *mut u8;
            core::ptr::copy_nonoverlapping(bytes.as_ptr(), dst, bytes.len());
            *dst.add(bytes.len()) = 0;
            Ok(*sp_cur)
        };

        let cleanup_stack_err = |err: isize| -> isize {
            let _ = syscall1(SYS_CLOSE, fd as usize);
            let _ = syscall2(SYS_MUNMAP, stack_base as usize, GUEST_STACK_SIZE);
            err
        };

        // Push AT_EXECFN (real guest path).
        let execfn=supplied_exec.as_ref().map_or(&cur_guest[..cur_len],|source|source.execfn);
        let at_execfn = match push_bytes(&mut sp, execfn) {
            Ok(a) => a as u64,
            Err(e) => return Err(cleanup_stack_err(e)),
        };

        // The native initial monitor receives kernel-owned argv/envp.
        // Keep the original direct copy for that entry point. On the
        // execveat admission path, user pointers are copied through a
        // kernel-checked snapshot, without a validate-then-read race.
        let mut envc = 0usize;
        let mut argc = 0usize;
        if initial || supplied_exec.is_none(){
            // Copy envp strings onto new stack.
            if !envp_ptrs.is_null() {
                loop {
                    let ep = *envp_ptrs.add(envc);
                    if ep.is_null() {
                        break;
                    }
                    if envc >= MAX_VEC_ENTRIES {
                        return Err(cleanup_stack_err(-E2BIG));
                    }
                    let elen = cstr_len(ep);
                    let eslice = core::slice::from_raw_parts(ep, elen);
                    match push_bytes(&mut sp, eslice) {
                        Ok(a) => *env_addrs.add(envc) = a,
                        Err(e) => return Err(cleanup_stack_err(e)),
                    }
                    envc += 1;
                }
            }

            // Copy argv strings onto new stack (prepending shebang interpreter + optional arg if needed).
            if has_shebang {
                match push_bytes(&mut sp, &shebang_interp[..shebang_interp_len]) {
                    Ok(a) => *arg_addrs.add(argc) = a,
                    Err(e) => return Err(cleanup_stack_err(e)),
                }
                argc += 1;
                if shebang_arg_len > 0 {
                    match push_bytes(&mut sp, &shebang_arg[..shebang_arg_len]) {
                        Ok(a) => *arg_addrs.add(argc) = a,
                        Err(e) => return Err(cleanup_stack_err(e)),
                    }
                    argc += 1;
                }
                match push_bytes(&mut sp, &orig_script_guest[..orig_script_len]) {
                    Ok(a) => *arg_addrs.add(argc) = a,
                    Err(e) => return Err(cleanup_stack_err(e)),
                }
                argc += 1;
            }
            if !argv_ptrs.is_null() {
                let mut ai = if has_shebang { 1usize } else { 0usize };
                loop {
                    let ap = *argv_ptrs.add(ai);
                    if ap.is_null() {
                        break;
                    }
                    if argc >= MAX_VEC_ENTRIES {
                        return Err(cleanup_stack_err(-E2BIG));
                    }
                    let alen = cstr_len(ap);
                    let aslice = core::slice::from_raw_parts(ap, alen);
                    match push_bytes(&mut sp, aslice) {
                        Ok(a) => *arg_addrs.add(argc) = a,
                        Err(e) => return Err(cleanup_stack_err(e)),
                    }
                    argc += 1;
                    ai += 1;
                }
            }
        }else{
            // Existing reserved stack area is disjoint from both argv/env
            // address tables and the destination above stack_guard_floor.
            // Short IOV batches reuse it instead of growing the SIGSYS stack
            // or adding a heap mapping to ordinary exec.
            let scratch_base=stack_base as usize+2*MAX_VEC_ENTRIES*size_of::<usize>();
            let scratch=core::slice::from_raw_parts_mut(scratch_base as *mut u8,
                stack_guard_floor-scratch_base);
            let copied=crate::guest_memory::with_exec_reader((stack_base as usize,stack_base as usize+GUEST_STACK_SIZE),|reader|{
                reader.copy_vector(envp_ptrs as usize,MAX_VEC_ENTRIES,cfg.pagesz as usize,scratch,|bytes|{
                    let a=push_bytes(&mut sp,bytes)?;
                    *env_addrs.add(envc)=a;
                    envc+=1;
                    Ok(())
                })?;
                if has_shebang {
                    *arg_addrs.add(argc)=push_bytes(&mut sp,&shebang_interp[..shebang_interp_len])?;
                    argc+=1;
                    if shebang_arg_len>0 {
                        *arg_addrs.add(argc)=push_bytes(&mut sp,&shebang_arg[..shebang_arg_len])?;
                        argc+=1;
                    }
                    *arg_addrs.add(argc)=push_bytes(&mut sp,&orig_script_guest[..orig_script_len])?;
                    argc+=1;
                }
                // Read argv[0] safely too, but do not include it in a
                // shebang invocation. An empty argv has no second element.
                let mut skip=has_shebang;
                let limit=MAX_VEC_ENTRIES-argc+if skip{1}else{0};
                reader.copy_vector(argv_ptrs as usize,limit,cfg.pagesz as usize,scratch,|bytes|{
                    if skip{skip=false;return Ok(());}
                    let a=push_bytes(&mut sp,bytes)?;
                    *arg_addrs.add(argc)=a;
                    argc+=1;
                    Ok(())
                })?;
                Ok(())
            });
            if let Err(e)=copied{return Err(cleanup_stack_err(e));}
        }

        // Map main ELF image.
        if let Err(e)=map_elf_fd(fd as usize,cfg.pagesz,&mut work.mapper,&mut work.main){
            let _=syscall1(SYS_CLOSE,fd as usize);
            let _=syscall2(SYS_MUNMAP,stack_base as usize,GUEST_STACK_SIZE);
            return Err(e);
        }
        let main_img=&work.main;
        let _ = syscall1(SYS_CLOSE, fd as usize);

        // Map PT_INTERP if dynamically linked (resolving guest symlinks such as `/lib -> /usr/lib`).
        let _interp_img: Option<&MappedImage>;
        let (jump_entry, at_base) = if main_img.interp_len > 0 {
            let interp_guest = &mut work.interp_guest;
            let interp_host = &mut work.interp_host;
            if let Err(e) = resolve_guest_path_with_work(
                cfg, b"/", &main_img.interp[..main_img.interp_len], true,
                interp_guest, interp_host,&mut work.resolve_rem,&mut work.resolve_link,
            ) {
                let _ = syscall2(SYS_MUNMAP, stack_base as usize, GUEST_STACK_SIZE);
                return Err(e);
            }
            let ifd = syscall4(
                SYS_OPENAT,
                AT_FDCWD as usize,
                interp_host.as_ptr() as usize,
                O_RDONLY | O_CLOEXEC,
                0,
            );
            if ifd < 0 {
                let _ = syscall2(SYS_MUNMAP, stack_base as usize, GUEST_STACK_SIZE);
                return Err(ifd);
            }
            if let Err(e)=map_elf_fd(ifd as usize,cfg.pagesz,&mut work.mapper,&mut work.interp){
                let _=syscall1(SYS_CLOSE,ifd as usize);
                let _=syscall2(SYS_MUNMAP,stack_base as usize,GUEST_STACK_SIZE);
                return Err(e);
            }
            let interp_img=&work.interp;
            let _ = syscall1(SYS_CLOSE, ifd as usize);
            let entry_base = (interp_img.entry, interp_img.base);
            _interp_img = Some(interp_img);
            entry_base
        } else {
            _interp_img = None;
            (main_img.entry, 0)
        };

        // Enforce POSIX execve close-on-exec semantics (required by libuv/Node.js error pipes).
        close_on_exec_fds(&mut work.host_buf,&mut work.close_fds);

        // Record canonical guest exec path for `/proc/self/exe`.
        GUEST_EXEC_PATH[..resolved_len].copy_from_slice(&resolved_guest[..resolved_len]);
        GUEST_EXEC_PATH[resolved_len] = 0;
        GUEST_EXEC_PATH_LEN = resolved_len;

        // Build guest auxv table and save a verbatim copy for `prctl(PR_GET_AUXV)`.
        let (uid, euid, gid, egid) = if cfg.fake_root {
            (0u64, 0u64, 0u64, 0u64)
        } else {
            (
                syscall1(SYS_GETUID, 0) as u64,
                syscall1(SYS_GETEUID, 0) as u64,
                syscall1(SYS_GETGID, 0) as u64,
                syscall1(SYS_GETEGID, 0) as u64,
            )
        };
        let aux_pairs: [(u64, u64); 17] = [
            (AT_PHDR, main_img.phdr_vaddr),
            (AT_PHENT, main_img.phent),
            (AT_PHNUM, main_img.phnum),
            (AT_PAGESZ, cfg.pagesz),
            (AT_BASE, at_base),
            (AT_ENTRY, main_img.entry),
            (AT_UID, uid),
            (AT_EUID, euid),
            (AT_GID, gid),
            (AT_EGID, egid),
            (AT_CLKTCK, HOST_CLKTCK),
            (AT_HWCAP, HOST_HWCAP),
            (AT_HWCAP2, HOST_HWCAP2),
            (AT_SECURE, 0),
            (AT_RANDOM, at_random),
            (AT_EXECFN, at_execfn),
            (AT_NULL, 0),
        ];
        let aux_byte_len = aux_pairs.len() * 16;
        GUEST_AUXV_LEN = aux_byte_len;
        for (idx, (k, v)) in aux_pairs.iter().enumerate() {
            let off = idx * 16;
            GUEST_AUXV[off..off + 8].copy_from_slice(&k.to_le_bytes());
            GUEST_AUXV[off + 8..off + 16].copy_from_slice(&v.to_le_bytes());
        }

        // Align sp down to 16 bytes so final `sp` after pushing all words is 16-byte aligned.
        let total_words = 1 + (argc + 1) + (envc + 1) + aux_pairs.len() * 2;
        sp &= !15usize;
        if (total_words & 1) != 0 {
            sp -= 8;
        }
        sp -= total_words * 8;
        let base_words = sp as *mut u64;
        let mut w = 0usize;
        *base_words.add(w) = argc as u64;
        w += 1;
        for i in 0..argc {
            *base_words.add(w) = *arg_addrs.add(i) as u64;
            w += 1;
        }
        *base_words.add(w) = 0;
        w += 1;
        for i in 0..envc {
            *base_words.add(w) = *env_addrs.add(i) as u64;
            w += 1;
        }
        // Zero temporary pointer scratch at bottom of guest stack and release those pages
        // back to the kernel so child processes keep minimal private dirty RSS.
        core::ptr::write_bytes(env_addrs as *mut u8, 0, envc * size_of::<usize>());
        core::ptr::write_bytes(arg_addrs as *mut u8, 0, argc * size_of::<usize>());
        let low_end = if !initial && supplied_exec.is_some() {
            stack_guard_floor
        } else {
            (stack_base as usize)
                + MAX_VEC_ENTRIES * size_of::<usize>()
                + align_up((argc * size_of::<usize>()) as u64, cfg.pagesz) as usize
        };
        let low_len = align_up((low_end - (stack_base as usize)) as u64, cfg.pagesz) as usize;
        if low_len > 0 && (stack_base as usize) + low_len <= sp {
            let _ = syscall3(SYS_MADVISE, stack_base as usize, low_len, MADV_DONTNEED);
        }
        *base_words.add(w) = 0;
        w += 1;
        for &(k, v) in &aux_pairs {
            *base_words.add(w) = k;
            *base_words.add(w + 1) = v;
            w += 2;
        }

        // Exact file-backed RX remains the fallback. Exclusive successful
        // exec can also retire old pages when monitor/incoming ownership and
        // kernel registration lifetimes are accounted for.
        let main_rx=&main_img.rx[..main_img.rx_count];
        let interp_rx=if let Some(ref image)=_interp_img {
            &image.rx[..image.rx_count]
        } else { &[][..] };
        if initial {
            exec_reclaim::record_initial(main_rx,interp_rx);
        } else {
            #[cfg(not(test))]
            unsafe extern "C" { static __bss_end: u8; }
            #[cfg(not(test))]
            let runtime_end=align_up((&__bss_end as *const u8) as u64,cfg.pagesz) as usize;
            // Host-lib tests use their normal linker; they never launch a guest.
            #[cfg(test)]
            let runtime_end=0x70000000usize;
            let protected=[
                (stack_base as usize,stack_base as usize+GUEST_STACK_SIZE),
                (0x70000000,runtime_end),
                (work_addr,align_up((work_addr+size_of::<ExecWork>()) as u64,cfg.pagesz) as usize)];
            // Preserve the entire incoming ELF reservations, including RW/BSS
            // and sparse holes. This is separate from exact RX fallback.
            let incoming=[main_img.load_span,_interp_img.as_ref().map(|i|i.load_span).unwrap_or((0,0))];
            if exec_reclaim::prepare(main_rx,interp_rx,&protected,&incoming,cfg.pagesz as usize) {
                release_exec_work(work_addr);
                // The following code runs on a stable new stack; the old
                // SIGSYS frame is not used again and async signals remain masked.
                asm!("mov sp, x9","mov x0, x9","mov x1, x10","b {commit}",
                    in("x9")sp,in("x10")jump_entry as usize,
                    commit=sym exec_reclaim::enter,options(noreturn));
            }
        }

        release_exec_work(work_addr);
        // Ensure SIGSYS is unblocked before jumping to the new guest image.
        let sigsys_bit: u64 = 1u64 << (SIGSYS - 1);
        let _ = syscall4(
            SYS_RT_SIGPROCMASK,
            SIG_UNBLOCK,
            (&sigsys_bit as *const u64) as usize,
            0,
            8,
        );

        asm!(
            "mov sp, x9",
            "mov x0, #0",
            "mov x29, #0",
            "mov x30, #0",
            "br x10",
            in("x9") sp,
            in("x10") jump_entry,
            options(noreturn)
        );
    }}
}

#[cfg(test)]
mod tests {
    use super::*;


    #[test]
    fn file_pages_keep_partial_bss_and_shared_host_pages_anonymous() {
        let rx = Elf64Phdr {p_type:PT_LOAD,p_flags:PF_R|PF_X,p_offset:0x1080,
            p_vaddr:0x41080,p_paddr:0,p_filesz:0x5180,p_memsz:0x7000,p_align:4096};
        let rw=Elf64Phdr {p_type:PT_LOAD,p_flags:PF_R|PF_W,p_offset:0x9000,
            p_vaddr:0x48000,p_paddr:0,p_filesz:0x1000,p_memsz:0x2000,p_align:4096};
        let ph=[rx,rw];
        assert_eq!(file_page_range(&ph[0],&ph,4096),Some((0x42000,0x46000,0x2000)));
        assert_eq!(file_page_range(&ph[0],&ph,16384),None);
        assert_eq!(file_page_range(&ph[1],&ph,4096),None);
        let aligned = Elf64Phdr {p_offset:0x4000,p_vaddr:0x44000,p_filesz:0x9000,p_memsz:0xc000,..rx};
        let ph16=[aligned];
        assert_eq!(file_page_range(&ph16[0],&ph16,16384),Some((0x44000,0x4c000,0x4000)));
        let misaligned=Elf64Phdr{p_offset:0x5000,..aligned};
        let ph16=[misaligned];
        assert_eq!(file_page_range(&ph16[0],&ph16,16384),None);
        let overlap=Elf64Phdr {p_vaddr:0x45000,p_memsz:4096,..rw};
        let ph=[rx,overlap];
        assert_eq!(file_page_range(&ph[0],&ph,4096),None);
    }

    #[test]
    fn entropy_short_read_and_eintr_without_synthetic_bytes() {
        let mut out=[0u8;16];
        let mut call=0;
        assert_eq!(fill_entropy_with(&mut out,|dst|{
            call+=1;
            match call {
                1=>-4,
                2=>{dst[..3].fill(7);3},
                _=>{dst.fill(9);dst.len() as isize}
            }
        }),Ok(()));
        assert_eq!(&out[..3],&[7;3]);
        assert_eq!(&out[3..],&[9;13]);
        assert_eq!(fill_entropy_with(&mut out,|_|-38),Err(-38));
        assert_eq!(fill_entropy_with(&mut out,|_|0),Err(-5));
    }

    #[test]
    fn parses_shebang_with_and_without_arg() {
        assert_eq!(
            parse_shebang(b"#!/bin/sh\necho hi\n"),
            Some(Shebang {
                interp: b"/bin/sh",
                arg: None
            })
        );
        assert_eq!(
            parse_shebang(b"#! /usr/bin/env -S python3 \r\nprint(1)"),
            Some(Shebang {
                interp: b"/usr/bin/env",
                arg: Some(b"-S python3")
            })
        );
        assert_eq!(parse_shebang(b"\x7fELF\x02\x01\x01\x00"), None);
    }

    #[test]
    fn aligns_4k_and_16k_pages() {
        assert_eq!(align_down(0x401234, 4096), 0x401000);
        assert_eq!(align_up(0x401234, 4096), 0x402000);
        assert_eq!(align_down(0x405234, 16384), 0x404000);
        assert_eq!(align_up(0x405234, 16384), 0x408000);
    }

    #[test]
    fn merges_overlapping_4k_segments_on_16k_host_pages() {
        // 4 KiB-aligned guest ELF: RX [0x0..0x13000), RW [0x13000..0x15000)
        // On a 16 KiB host, [0x10000..0x14000) is shared and must retain PF_R | PF_W | PF_X.
        let segs = [
            (0x00000u64, 0x13000u64, PF_R | PF_X),
            (0x13000u64, 0x02000u64, PF_R | PF_W),
        ];
        let mut out = [(0u64, 0u64, 0u32); 128];
        let n = compute_load_intervals(&segs, 16384, &mut out);
        assert_eq!(n, 3);
        assert_eq!(out[0], (0x00000, 0x10000, PF_R | PF_X));
        assert_eq!(out[1], (0x10000, 0x14000, PF_R | PF_W | PF_X));
        assert_eq!(out[2], (0x14000, 0x18000, PF_R | PF_W));
    }
}
