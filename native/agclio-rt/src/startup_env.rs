//! Optional initial guest environment in RT's own (kernel-created) argv.
//! The legacy initial invocation still inherits the original envp.

/// Parse the final `--guest-env NAME=VALUE ... -- COMMAND ...` block.
///
/// # Safety
/// `argv` addresses the writable kernel startup argv vector with `argc`
/// non-null pointers to NUL-terminated strings and a final NULL pointer.
/// The caller must not alter the returned vector before the loader copies it.
pub unsafe fn take_guest_env(
    argv: *mut *const u8, argc: usize, start: usize,
) -> Option<(usize, *const *const u8)> { unsafe {
    for i in start..argc {
        let arg = *argv.add(i);
        if arg.is_null() { return None; }
        // NAME=VALUE cannot collide with this exact separator; never inspect
        // or parse the contents of VALUE (which may itself contain '=').
        if *arg == b'-' && *arg.add(1) == b'-' && *arg.add(2) == 0 {
            let command = i + 1;
            if command >= argc || (*argv.add(command)).is_null() || **argv.add(command) == 0 {
                return None;
            }
            // The kernel-provided argv pointer array is writable. Reuse its
            // separator slot as envp's NULL terminator; command strings and
            // the host envp/auxv are untouched. No allocation or extra exec.
            *argv.add(i) = core::ptr::null();
            return Some((command, argv.add(start).cast_const()));
        }
        let mut p = arg;
        while *p != 0 && *p != b'=' { p = p.add(1); }
        if p == arg || *p != b'=' { return None; }
    }
    None
} }

#[cfg(test)]
mod tests {
    use super::*;
    use std::ffi::CString;

    fn with_argv(args: &[&str], test: impl FnOnce(&mut Vec<*const u8>, &[CString])) {
        let strings: Vec<_> = args.iter().map(|arg| CString::new(*arg).unwrap()).collect();
        let mut argv: Vec<_> = strings.iter().map(|arg| arg.as_ptr().cast::<u8>()).collect();
        argv.push(core::ptr::null());
        test(&mut argv, &strings);
    }

    #[test]
    fn preserves_guest_values_command_tail_and_host_envp() {
        with_argv(&["rt", "--guest-env", "EMPTY=", "PATH=/a::/b", "X=--",
                    "Y=a=b \n 中文", "--", "/bin/sh", "-c", "", "HOST=secret"],
            |argv, strings| {
                // Simulate initial argc + argv NULL, then host envp NULL.
                let argc = 10;
                argv.insert(argc, core::ptr::null());
                let before = argv.clone();
                let (command, envp) = unsafe { take_guest_env(argv.as_mut_ptr(), argc, 2).unwrap() };
                assert_eq!(command, 7);
                assert_eq!(envp, unsafe { argv.as_ptr().add(2) });
                assert_eq!(&argv[2..6], &before[2..6]);
                assert!(argv[6].is_null());
                assert_eq!(&argv[7..], &before[7..]);
                assert_eq!(&strings[5].to_bytes(), &"Y=a=b \n 中文".as_bytes());
            });
    }

    #[test]
    fn empty_guest_environment_is_not_host_inheritance() {
        with_argv(&["rt", "--guest-env", "--", "command"], |argv, _| {
            let (command, envp) = unsafe { take_guest_env(argv.as_mut_ptr(), 4, 2).unwrap() };
            assert_eq!(command, 3);
            assert!(unsafe { *envp }.is_null());
        });
    }

    #[test]
    fn malformed_or_missing_command_never_mutates_argv() {
        for args in [
            &["rt", "--guest-env", "A=B"][..],
            &["rt", "--guest-env", "A=B", "--"][..],
            &["rt", "--guest-env", "A=B", "--", ""][..],
            &["rt", "--guest-env", "A", "--", "cmd"][..],
            &["rt", "--guest-env", "=B", "--", "cmd"][..],
        ] {
            with_argv(args, |argv, _| {
                let before = argv.clone();
                assert!(unsafe { take_guest_env(argv.as_mut_ptr(), args.len(), 2) }.is_none());
                assert_eq!(*argv, before);
            });
        }
    }
}
