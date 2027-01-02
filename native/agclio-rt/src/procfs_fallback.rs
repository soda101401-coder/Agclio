//! Zero-overhead Android restricted-`/proc` fallback synthesis via anonymous `memfd`.
//!
//! Only invoked on the cold error path when host `openat`/`openat2` returns `-EACCES`
//! for a known `/proc/...` entry that is not covered by an explicit `-b` bind.

use crate::path::RuntimeConfig;

/// Linux UAPI `struct sysinfo` on 64-bit AArch64.
#[repr(C)]
#[derive(Clone, Copy)]
pub struct Sysinfo {
    pub uptime: i64,
    pub loads: [u64; 3],
    pub totalram: u64,
    pub freeram: u64,
    pub sharedram: u64,
    pub bufferram: u64,
    pub totalswap: u64,
    pub freeswap: u64,
    pub procs: u16,
    pub pad: u16,
    pub _pad2: u32,
    pub totalhigh: u64,
    pub freehigh: u64,
    pub mem_unit: u32,
    pub _f: [u8; 4],
}

impl Sysinfo {
    pub const fn zeroed() -> Self {
        Self {
            uptime: 0,
            loads: [0; 3],
            totalram: 0,
            freeram: 0,
            sharedram: 0,
            bufferram: 0,
            totalswap: 0,
            freeswap: 0,
            procs: 1,
            pad: 0,
            _pad2: 0,
            totalhigh: 0,
            freehigh: 0,
            mem_unit: 1,
            _f: [0; 4],
        }
    }
}

struct BufWriter<'a> {
    buf: &'a mut [u8],
    len: usize,
}

impl<'a> BufWriter<'a> {
    fn new(buf: &'a mut [u8]) -> Self {
        Self { buf, len: 0 }
    }

    fn push_bytes(&mut self, s: &[u8]) {
        let avail = self.buf.len().saturating_sub(self.len);
        let n = s.len().min(avail);
        self.buf[self.len..self.len + n].copy_from_slice(&s[..n]);
        self.len += n;
    }

    fn push_u64(&mut self, mut v: u64) {
        let mut tmp = [0u8; 20];
        let mut i = tmp.len();
        if v == 0 {
            self.push_bytes(b"0");
            return;
        }
        while v > 0 {
            i -= 1;
            tmp[i] = b'0' + (v % 10) as u8;
            v /= 10;
        }
        self.push_bytes(&tmp[i..]);
    }

    fn push_u64_2digits(&mut self, v: u64) {
        let mut tmp = [0u8; 2];
        tmp[0] = b'0' + ((v / 10) % 10) as u8;
        tmp[1] = b'0' + (v % 10) as u8;
        self.push_bytes(&tmp);
    }

    fn push_load_fixed16(&mut self, raw: u64) {
        let scaled = (raw.saturating_mul(100) + 32768) >> 16;
        self.push_u64(scaled / 100);
        self.push_bytes(b".");
        self.push_u64_2digits(scaled % 100);
    }
}

/// Format fallback content for a known Android-restricted `/proc` path.
/// Returns `Some(written_len)` if the path is supported, or `None` otherwise.
pub fn format_restricted_proc(
    guest_canon: &[u8],
    si: &Sysinfo,
    pid: u64,
    pagesz: u64,
    out: &mut [u8],
) -> Option<usize> {
    let mut w = BufWriter::new(out);
    match guest_canon {
        b"/proc/loadavg" => {
            w.push_load_fixed16(si.loads[0]);
            w.push_bytes(b" ");
            w.push_load_fixed16(si.loads[1]);
            w.push_bytes(b" ");
            w.push_load_fixed16(si.loads[2]);
            w.push_bytes(b" 1/");
            w.push_u64(if si.procs > 0 { si.procs as u64 } else { 1 });
            w.push_bytes(b" ");
            w.push_u64(if pid > 0 { pid } else { 1 });
            w.push_bytes(b"\n");
            Some(w.len)
        }
        b"/proc/uptime" => {
            let up = if si.uptime > 0 { si.uptime as u64 } else { 1 };
            w.push_u64(up);
            w.push_bytes(b".00 ");
            w.push_u64(up);
            w.push_bytes(b".00\n");
            Some(w.len)
        }
        b"/proc/stat" => {
            let procs = if si.procs > 0 { si.procs as u64 } else { 1 };
            w.push_bytes(b"cpu  0 0 0 0 0 0 0 0 0 0\ncpu0 0 0 0 0 0 0 0 0 0 0\nintr 0\nctxt 0\nbtime 1700000000\nprocesses ");
            w.push_u64(procs);
            w.push_bytes(b"\nprocs_running 1\nprocs_blocked 0\n");
            Some(w.len)
        }
        b"/proc/vmstat" => {
            let unit = if si.mem_unit > 0 { si.mem_unit as u64 } else { 1 };
            let ps = if pagesz >= 4096 { pagesz } else { 4096 };
            let free_pages = si.freeram.saturating_mul(unit) / ps;
            w.push_bytes(b"nr_free_pages ");
            w.push_u64(free_pages);
            w.push_bytes(b"\npgpgin 0\npgpgout 0\npswpin 0\npswpout 0\n");
            Some(w.len)
        }
        b"/proc/sys/kernel/cap_last_cap" => {
            w.push_bytes(b"40\n");
            Some(w.len)
        }
        b"/proc/sys/kernel/overflowuid" | b"/proc/sys/kernel/overflowgid" => {
            w.push_bytes(b"65534\n");
            Some(w.len)
        }
        _ => None,
    }
}

fn has_explicit_bind(cfg: &RuntimeConfig, guest_canon: &[u8]) -> bool {
    for i in 0..cfg.bind_count {
        let b = &cfg.binds[i];
        if &b.guest[..b.guest_len] == guest_canon {
            return true;
        }
    }
    false
}

/// Cold-path helper: synthesize an anonymous `memfd` when Android SELinux denies
/// `openat`/`openat2` on a restricted `/proc/...` file with `-EACCES`.
#[cfg(all(target_arch = "aarch64", feature = "freestanding-aarch64"))]
#[inline(never)]
pub unsafe fn try_open_restricted_proc(
    cfg: &RuntimeConfig,
    guest_canon: &[u8],
    flags: usize,
) -> Option<isize> {
    use crate::sys::{
        syscall1, syscall2, syscall3, MFD_CLOEXEC, O_CLOEXEC, SYS_CLOSE, SYS_GETPID, SYS_LSEEK,
        SYS_MEMFD_CREATE, SYS_SYSINFO, SYS_WRITE,
    };

    // Only synthesize for read-only opens under `/proc/`.
    if (flags & 0o3) != 0 || !guest_canon.starts_with(b"/proc/") {
        return None;
    }
    if has_explicit_bind(cfg, guest_canon) {
        return None;
    }

    let mut si = Sysinfo::zeroed();
    let _ = unsafe { syscall1(SYS_SYSINFO, (&mut si as *mut Sysinfo) as usize) };
    let pid = unsafe { syscall1(SYS_GETPID, 0) };
    let pid_u64 = if pid > 0 { pid as u64 } else { 1 };

    let mut text = [0u8; 256];
    let n = format_restricted_proc(guest_canon, &si, pid_u64, cfg.pagesz, &mut text)?;

    let mfd_flags = if (flags & O_CLOEXEC) != 0 {
        MFD_CLOEXEC
    } else {
        0
    };
    let fd = unsafe { syscall2(SYS_MEMFD_CREATE, b"agclio-proc\0".as_ptr() as usize, mfd_flags) };
    if fd < 0 {
        return None;
    }

    let mut off = 0usize;
    while off < n {
        let w = unsafe {
            syscall3(
                SYS_WRITE,
                fd as usize,
                text.as_ptr().add(off) as usize,
                n - off,
            )
        };
        if w <= 0 {
            let _ = unsafe { syscall1(SYS_CLOSE, fd as usize) };
            return None;
        }
        off += w as usize;
    }
    let _ = unsafe { syscall3(SYS_LSEEK, fd as usize, 0, 0) };
    Some(fd)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn formats_loadavg_uptime_stat_and_sysctl() {
        let mut si = Sysinfo::zeroed();
        si.uptime = 1234;
        si.loads = [65536, 32768, 16384]; // 1.00, 0.50, 0.25
        si.procs = 42;
        si.freeram = 4096;
        si.mem_unit = 4096;

        let mut buf = [0u8; 256];

        let n = format_restricted_proc(b"/proc/loadavg", &si, 99, 4096, &mut buf).unwrap();
        assert_eq!(&buf[..n], b"1.00 0.50 0.25 1/42 99\n");

        let n = format_restricted_proc(b"/proc/uptime", &si, 99, 4096, &mut buf).unwrap();
        assert_eq!(&buf[..n], b"1234.00 1234.00\n");

        let n = format_restricted_proc(b"/proc/vmstat", &si, 99, 4096, &mut buf).unwrap();
        assert!(core::str::from_utf8(&buf[..n]).unwrap().starts_with("nr_free_pages 4096\n"));

        let n = format_restricted_proc(b"/proc/sys/kernel/cap_last_cap", &si, 99, 4096, &mut buf).unwrap();
        assert_eq!(&buf[..n], b"40\n");

        let n = format_restricted_proc(b"/proc/sys/kernel/overflowuid", &si, 99, 4096, &mut buf).unwrap();
        assert_eq!(&buf[..n], b"65534\n");

        assert!(format_restricted_proc(b"/proc/self/maps", &si, 99, 4096, &mut buf).is_none());

        let mut cfg = RuntimeConfig::new();
        assert!(!has_explicit_bind(&cfg, b"/proc/loadavg"));
        assert!(cfg.add_bind(b"/tmp/fake_loadavg", b"/proc/loadavg", crate::domain::MountKind::ReadOnlyBind));
        assert!(has_explicit_bind(&cfg, b"/proc/loadavg"));
    }
}
