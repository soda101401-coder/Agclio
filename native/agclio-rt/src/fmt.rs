//! Stack-only fixed-buffer formatting and C-string utilities (zero `core::fmt`).

/// Format an unsigned 64-bit integer as base-10 ASCII into `buf`, returning the written slice.
pub fn format_u64(mut n: u64, buf: &mut [u8; 24]) -> &[u8] {
    if n == 0 {
        buf[23] = b'0';
        return &buf[23..24];
    }
    let mut pos = 24;
    while n > 0 {
        pos -= 1;
        buf[pos] = b'0' + (n % 10) as u8;
        n /= 10;
    }
    &buf[pos..24]
}

/// Format a syscall probe result as `ok\n` or `err:<errno>\n` into `out`.
pub fn format_probe_status<'a>(ret: isize, out: &'a mut [u8; 32]) -> &'a [u8] {
    if ret >= 0 {
        out[..3].copy_from_slice(b"ok\n");
        return &out[..3];
    }
    let errno = ret.wrapping_neg() as u64;
    let mut digits = [0u8; 24];
    let d = format_u64(errno, &mut digits);
    out[..4].copy_from_slice(b"err:");
    out[4..4 + d.len()].copy_from_slice(d);
    out[4 + d.len()] = b'\n';
    &out[..5 + d.len()]
}

/// Compare a NUL-terminated C string against a Rust byte slice.
///
/// # Safety
/// `cstr` must be non-null and point to a valid NUL-terminated byte string.
pub unsafe fn cstr_eq(cstr: *const u8, target: &[u8]) -> bool { unsafe {
    if cstr.is_null() {
        return false;
    }
    let mut i = 0;
    while i < target.len() {
        let b = *cstr.add(i);
        if b == 0 || b != target[i] {
            return false;
        }
        i += 1;
    }
    *cstr.add(i) == 0
}}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn formats_numbers_accurately() {
        let mut buf = [0u8; 24];
        assert_eq!(format_u64(0, &mut buf), b"0");
        assert_eq!(format_u64(4096, &mut buf), b"4096");
        assert_eq!(format_u64(16384, &mut buf), b"16384");
        assert_eq!(format_u64(u64::MAX, &mut buf), b"18446744073709551615");
    }

    #[test]
    fn formats_probe_status_lines() {
        let mut out = [0u8; 32];
        assert_eq!(format_probe_status(0, &mut out), b"ok\n");
        assert_eq!(format_probe_status(7, &mut out), b"ok\n");
        assert_eq!(format_probe_status(-13, &mut out), b"err:13\n");
        assert_eq!(format_probe_status(-38, &mut out), b"err:38\n");
    }

    #[test]
    fn compares_cstr_safely() {
        let s = b"--probe\0";
        unsafe {
            assert!(cstr_eq(s.as_ptr(), b"--probe"));
            assert!(!cstr_eq(s.as_ptr(), b"--prob"));
            assert!(!cstr_eq(s.as_ptr(), b"--probe2"));
            assert!(!cstr_eq(core::ptr::null(), b""));
        }
    }
}
