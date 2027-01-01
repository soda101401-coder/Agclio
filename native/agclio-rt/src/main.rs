#![no_std]
#![no_main]

use core::arch::naked_asm;
use core::panic::PanicInfo;

use agclio_rt::auxv::read_pagesz_from_stack;
use agclio_rt::domain::MountKind;
use agclio_rt::elf::loader::{capture_host_auxv, ul_exec};
use agclio_rt::fmt::{cstr_eq, format_probe_status, format_u64};
use agclio_rt::startup_env::take_guest_env;
use agclio_rt::path::{guest_to_host, normalize_guest_path, PATH_MAX};
use agclio_rt::sigsys::{agclio_sigsys_entry, install_seccomp_and_handler, RUNTIME_CFG};
use agclio_rt::sys::{
    exit_group, syscall1, syscall2, syscall3, syscall5, unblock_art_signals, write_all,
    MFD_CLOEXEC, PR_SET_NO_NEW_PRIVS, SECCOMP_SET_MODE_FILTER, SYS_CHDIR, SYS_CLOSE,
    SYS_MEMFD_CREATE, SYS_PRCTL, SYS_SECCOMP, SockFilter, SockFprog,
};

const VERSION_LINE: &[u8] = b"agclio-rt version 0.2.0 (m2-freestanding-aarch64)\n";

#[panic_handler]
fn panic(_info: &PanicInfo) -> ! {
    write_all(2, b"agclio-rt: fatal panic\n");
    exit_group(125)
}

#[unsafe(no_mangle)]
#[unsafe(naked)]
#[unsafe(link_section = ".text._start")]
pub unsafe extern "C" fn _start() -> ! {
    naked_asm!(
        "mov x0, sp",
        "mov x29, #0",
        "mov x30, #0",
        "b {entry}",
        entry = sym agclio_rt_entry,
    );
}

unsafe fn cstr_bytes<'a>(p: *const u8) -> &'a [u8] { unsafe {
    if p.is_null() {
        return b"";
    }
    let mut n = 0usize;
    while *p.add(n) != 0 {
        n += 1;
    }
    core::slice::from_raw_parts(p, n)
}}

fn parse_bind_arg(spec: &[u8]) -> (&[u8], &[u8], MountKind) {
    // Supports: `<host>`, `<host>:<guest>`, `<host>:<guest>:ro`
    let mut first_colon = None;
    let mut second_colon = None;
    for (i, &b) in spec.iter().enumerate() {
        if b == b':' {
            if first_colon.is_none() {
                first_colon = Some(i);
            } else if second_colon.is_none() {
                second_colon = Some(i);
            }
        }
    }
    let (host, guest, ro) = match (first_colon, second_colon) {
        (None, _) => (spec, spec, false),
        (Some(c1), None) => (&spec[..c1], &spec[c1 + 1..], false),
        (Some(c1), Some(c2)) => (&spec[..c1], &spec[c1 + 1..c2], &spec[c2 + 1..] == b"ro"),
    };
    let kind = if ro {
        MountKind::ReadOnlyBind
    } else if guest == b"/proc" || guest == b"/sys" || guest == b"/dev" {
        MountKind::VirtualProcSys
    } else {
        MountKind::PersistentBind
    };
    (host, guest, kind)
}

#[unsafe(no_mangle)]
extern "C" fn agclio_rt_entry(sp: *const usize) -> ! {
    unblock_art_signals();
    core::hint::black_box(agclio_sigsys_entry as *const () as usize);

    let argc = unsafe { *sp };
    let argv = unsafe { sp.add(1) as *const *const u8 };
    let mut envp = unsafe {
        let mut p = sp.add(1 + argc + 1);
        let start = p as *const *const u8;
        let _ = &mut p;
        start
    };

    let pagesz = unsafe { read_pagesz_from_stack(sp) };
    unsafe {
        capture_host_auxv(sp);
        let cfg = &mut *(&raw mut RUNTIME_CFG);
        cfg.pagesz = if pagesz >= 4096 { pagesz } else { 4096 };
    }

    let mut workdir: &[u8] = b"/";
    let mut has_root = false;
    let mut cmd_idx: Option<usize> = None;

    let mut i = 1usize;
    while i < argc {
        let arg = unsafe { *argv.add(i) };
        let s = unsafe { cstr_bytes(arg) };

        if unsafe { cstr_eq(arg, b"-V") || cstr_eq(arg, b"--version") } {
            write_all(1, VERSION_LINE);
            exit_group(0);
        }
        if unsafe { cstr_eq(arg, b"--probe") } {
            run_probe(sp);
        }
        if s == b"--guest-env" {
            // Host argv is writable kernel startup memory. The explicit guest
            // environment occupies its own terminated pointer vector, and
            // the host envp / trailing command argv remain unchanged.
            match unsafe { take_guest_env(argv.cast_mut(), argc, i + 1) } {
                Some((command, guest_env)) => {
                    cmd_idx = Some(command);
                    envp = guest_env;
                    break;
                }
                None => {
                    write_all(2, b"agclio-rt: invalid --guest-env entries or missing command\n");
                    exit_group(2);
                }
            }
        }
        if s == b"--" {
            if i + 1 < argc {
                cmd_idx = Some(i + 1);
            }
            break;
        }
        if s == b"-u" || s == b"--fake-id=0:0" {
            unsafe {
                (*(&raw mut RUNTIME_CFG)).fake_root = true;
            }
            i += 1;
            continue;
        }
        if s == b"--test-deny-linkat" {
            unsafe {
                (*(&raw mut RUNTIME_CFG)).deny_linkat_for_test = true;
            }
            i += 1;
            continue;
        }
        if s == b"-r" && i + 1 < argc {
            let val = unsafe { cstr_bytes(*argv.add(i + 1)) };
            unsafe {
                has_root = (*(&raw mut RUNTIME_CFG)).set_root(val);
            }
            i += 2;
            continue;
        }
        if s == b"-w" && i + 1 < argc {
            workdir = unsafe { cstr_bytes(*argv.add(i + 1)) };
            i += 2;
            continue;
        }
        if (s == b"-b" || s == b"--bind") && i + 1 < argc {
            let val = unsafe { cstr_bytes(*argv.add(i + 1)) };
            let (h, g, k) = parse_bind_arg(val);
            unsafe {
                let _ = (*(&raw mut RUNTIME_CFG)).add_bind(h, g, k);
            }
            i += 2;
            continue;
        }
        if !s.starts_with(b"-") {
            cmd_idx = Some(i);
            break;
        }
        i += 1;
    }

    let Some(ci) = cmd_idx else {
        write_all(2, b"agclio-rt: missing guest command (usage: agclio-rt -r <rootfs> [-w <cwd>] [-b <h>:<g>] [-u] [--guest-env NAME=VALUE ...] -- <cmd> [args...])\n");
        exit_group(2);
    };
    if !has_root {
        write_all(2, b"agclio-rt: missing -r <rootfs>\n");
        exit_group(2);
    }

    unsafe {
        let cfg = &*(&raw const RUNTIME_CFG);
        let mut norm_cwd = [0u8; PATH_MAX];
        let cwd_len = normalize_guest_path(b"/", workdir, &mut norm_cwd).unwrap_or(1);
        let mut host_cwd = [0u8; PATH_MAX];
        if let Some(tr) = guest_to_host(cfg, &norm_cwd[..cwd_len], &mut host_cwd) {
            let _ = tr;
            let _ = syscall1(SYS_CHDIR, host_cwd.as_ptr() as usize);
        }

        if let Err(e) = install_seccomp_and_handler() {
            let mut buf = [0u8; 32];
            write_all(2, b"agclio-rt: seccomp setup failed: ");
            write_all(2, format_probe_status(e, &mut buf));
            exit_group(126);
        }

        let guest_cmd = cstr_bytes(*argv.add(ci));
        let guest_argv = argv.add(ci);
        match ul_exec(cfg, &norm_cwd[..cwd_len], guest_cmd, guest_argv, envp, true) {
            Ok(never) => match never {},
            Err(e) => {
                let mut buf = [0u8; 32];
                write_all(2, b"agclio-rt: ul_exec failed: ");
                write_all(2, format_probe_status(e, &mut buf));
                exit_group(127);
            }
        }
    }
}

fn write_probe_kv(key: &[u8], ret: isize) {
    let mut buf = [0u8; 32];
    write_all(1, key);
    write_all(1, b"=");
    write_all(1, format_probe_status(ret, &mut buf));
}

fn run_probe(sp: *const usize) -> ! {
    write_all(1, VERSION_LINE);

    let pagesz = unsafe { read_pagesz_from_stack(sp) };
    let mut digits = [0u8; 24];
    write_all(1, b"pagesz=");
    write_all(1, format_u64(pagesz, &mut digits));
    write_all(1, b"\n");

    let name = b"agclio-rt-probe\0";
    let mfd = unsafe { syscall2(SYS_MEMFD_CREATE, name.as_ptr() as usize, MFD_CLOEXEC) };
    if mfd >= 0 {
        unsafe {
            let _ = syscall1(SYS_CLOSE, mfd as usize);
        }
    }
    write_probe_kv(b"memfd_create", mfd);

    let nnp = unsafe { syscall5(SYS_PRCTL, PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) };
    write_probe_kv(b"no_new_privs", nnp);

    let allow = SockFilter {
        code: 0x06, // BPF_RET | BPF_K
        jt: 0,
        jf: 0,
        k: 0x7fff_0000, // SECCOMP_RET_ALLOW
    };
    let prog = SockFprog {
        len: 1,
        filter: &allow as *const SockFilter,
    };
    let sc = unsafe {
        syscall3(
            SYS_SECCOMP,
            SECCOMP_SET_MODE_FILTER,
            0,
            (&prog as *const SockFprog) as usize,
        )
    };
    write_probe_kv(b"seccomp_filter", sc);

    let ok = mfd >= 0 && nnp >= 0 && sc >= 0;
    exit_group(if ok { 0 } else { 1 })
}
