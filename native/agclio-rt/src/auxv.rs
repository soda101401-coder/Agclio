//! Zero-allocation Linux auxiliary vector (auxv) parser.

pub const AT_NULL: u64 = 0;
pub const AT_PHDR: u64 = 3;
pub const AT_PHENT: u64 = 4;
pub const AT_PHNUM: u64 = 5;
pub const AT_PAGESZ: u64 = 6;
pub const AT_BASE: u64 = 7;
pub const AT_ENTRY: u64 = 9;
pub const AT_RANDOM: u64 = 25;
pub const AT_EXECFN: u64 = 31;

/// Parse a slice of raw `(key, value)` pairs terminated by `AT_NULL` and return `AT_PAGESZ`.
pub fn find_pagesz_in_pairs(pairs: &[u64]) -> Option<u64> {
    let mut i = 0;
    while i + 1 < pairs.len() {
        let key = pairs[i];
        let val = pairs[i + 1];
        if key == AT_NULL {
            break;
        }
        if key == AT_PAGESZ {
            return Some(val);
        }
        i += 2;
    }
    None
}

/// Walk the raw Linux initial stack pointer (`sp`) to locate `auxv` and read `AT_PAGESZ`.
///
/// # Safety
/// `sp` must point to a valid Linux ELF process initial stack layout:
/// `[argc, argv..., NULL, envp..., NULL, auxv..., AT_NULL, 0]`.
pub unsafe fn read_pagesz_from_stack(sp: *const usize) -> u64 { unsafe {
    if sp.is_null() {
        return 0;
    }
    let argc = *sp;
    // Skip argc + argv[0..argc] + NULL terminator.
    let mut p = sp.add(1 + argc + 1);
    // Skip envp[0..] + NULL terminator.
    while *p != 0 {
        p = p.add(1);
    }
    let mut aux = p.add(1) as *const u64;
    loop {
        let key = *aux;
        let val = *aux.add(1);
        if key == AT_NULL {
            return 0;
        }
        if key == AT_PAGESZ {
            return val;
        }
        aux = aux.add(2);
    }
}}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn finds_pagesz_4k_and_16k() {
        let aux_4k = [AT_PHENT, 56, AT_PAGESZ, 4096, AT_NULL, 0];
        assert_eq!(find_pagesz_in_pairs(&aux_4k), Some(4096));

        let aux_16k = [AT_PAGESZ, 16384, AT_NULL, 0];
        assert_eq!(find_pagesz_in_pairs(&aux_16k), Some(16384));
    }

    #[test]
    fn stops_at_at_null() {
        let aux = [AT_PHENT, 56, AT_NULL, 0, AT_PAGESZ, 4096];
        assert_eq!(find_pagesz_in_pairs(&aux), None);
    }

    #[test]
    fn reads_pagesz_from_synthetic_stack() {
        let arg0 = b"agclio-rt\0".as_ptr() as usize;
        let env0 = b"PATH=/usr/bin\0".as_ptr() as usize;
        let stack: [usize; 10] = [
            1, // argc
            arg0,
            0, // argv NULL
            env0,
            0, // envp NULL
            AT_PHENT as usize,
            56,
            AT_PAGESZ as usize,
            16384,
            AT_NULL as usize,
        ];
        // SAFETY: synthetic stack follows exact Linux ELF startup layout.
        let pagesz = unsafe { read_pagesz_from_stack(stack.as_ptr()) };
        assert_eq!(pagesz, 16384);
    }
}
