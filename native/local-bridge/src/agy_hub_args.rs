//! Validation and port-rewriting helpers for native AGY Hub launch argv.
//! Supports both direct executor argv (Crest, Burrow, Termux) and Root Chroot
//! invocations wrapped in `su -c "exec '...' ... '--' '<guest>' '--hub' '--hub-port=...'"`.
use std::{ffi::OsStr, io, ops::Range, path::Path};

fn wrapped_su_command_index(argv: &[String]) -> Option<usize> {
    match argv {
        [su, flag, _]
            if flag == "-c" && Path::new(su).file_name() == Some(OsStr::new("su")) =>
        {
            Some(2)
        }
        [env, su, flag, _]
            if flag == "-c"
                && Path::new(env).file_name() == Some(OsStr::new("env"))
                && su == "su" =>
        {
            Some(3)
        }
        _ => None,
    }
}

fn parse_root_chroot_exec_tokens(command: &str) -> Option<Vec<String>> {
    let mut rest = command.strip_prefix("exec ")?;
    let mut tokens = Vec::new();
    while !rest.is_empty() {
        rest = rest.strip_prefix('\'')?;
        let mut token = String::new();
        loop {
            let quote = rest.find('\'')?;
            token.push_str(&rest[..quote]);
            rest = &rest[quote + 1..];
            if let Some(after_escaped) = rest.strip_prefix("\"'\"'") {
                token.push('\'');
                rest = after_escaped;
            } else {
                break;
            }
        }
        tokens.push(token);
        if rest.is_empty() {
            break;
        }
        rest = rest.strip_prefix(' ')?;
        if rest.is_empty() {
            return None;
        }
    }
    if tokens.len() < 3 {
        return None;
    }
    Some(tokens)
}

fn format_root_chroot_exec_tokens(tokens: &[String]) -> String {
    let mut out = String::from("exec");
    for token in tokens {
        out.push(' ');
        out.push('\'');
        out.push_str(&token.replace('\'', "'\"'\"'"));
        out.push('\'');
    }
    out
}

fn guest_args_range(tokens: &[String]) -> Option<Range<usize>> {
    let separator = tokens.iter().position(|token| token == "--")?;
    if separator == 0 || separator + 1 >= tokens.len() {
        return None;
    }
    Some((separator + 1)..tokens.len())
}

fn has_valid_hub_flags(args: &[String], port: u16) -> bool {
    args.iter().filter(|arg| arg.as_str() == "--hub").count() == 1
        && args.iter().filter(|arg| arg.starts_with("--hub-port=")).count() == 1
        && args.contains(&format!("--hub-port={port}"))
}

pub(crate) fn validate_hub_argv(argv: &[String], port: u16) -> io::Result<()> {
    let valid = if let Some(cmd_index) = wrapped_su_command_index(argv) {
        parse_root_chroot_exec_tokens(&argv[cmd_index])
            .and_then(|tokens| {
                let range = guest_args_range(&tokens)?;
                Some(has_valid_hub_flags(&tokens[range], port))
            })
            .unwrap_or(false)
    } else {
        has_valid_hub_flags(argv, port)
    };
    if valid {
        Ok(())
    } else {
        Err(io::Error::other("Invalid native Hub arguments"))
    }
}

pub(crate) fn rewrite_hub_port_argv(
    argv: &mut [String],
    old_port: u16,
    new_port: u16,
) -> io::Result<()> {
    if old_port == new_port {
        return Ok(());
    }
    let requested = format!("--hub-port={old_port}");
    let updated = format!("--hub-port={new_port}");
    if let Some(cmd_index) = wrapped_su_command_index(argv) {
        let mut tokens = parse_root_chroot_exec_tokens(&argv[cmd_index])
            .ok_or_else(|| io::Error::other("Invalid native Hub arguments"))?;
        let range = guest_args_range(&tokens)
            .ok_or_else(|| io::Error::other("Invalid native Hub arguments"))?;
        let mut replaced = 0usize;
        for token in &mut tokens[range] {
            if *token == requested {
                *token = updated.clone();
                replaced += 1;
            }
        }
        if replaced != 1 {
            return Err(io::Error::other("Invalid native Hub arguments"));
        }
        argv[cmd_index] = format_root_chroot_exec_tokens(&tokens);
        return Ok(());
    }
    for arg in argv {
        if *arg == requested {
            *arg = updated.clone();
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn validates_and_rewrites_direct_hub_argv() {
        let mut argv = vec![
            "/data/app/libcrest_chroot.so".into(),
            "--work-dir".into(),
            "/root".into(),
            "/root/.agclio/agy-hub-preview/agy-hub".into(),
            "--hub".into(),
            "--hub-port=21900".into(),
        ];
        validate_hub_argv(&argv, 21900).unwrap();
        assert!(validate_hub_argv(&argv, 21901).is_err());
        rewrite_hub_port_argv(&mut argv, 21900, 31900).unwrap();
        validate_hub_argv(&argv, 31900).unwrap();
        assert_eq!(argv[5], "--hub-port=31900");
    }

    #[test]
    fn validates_and_rewrites_root_chroot_su_command() {
        let cmd = concat!(
            "exec '/data/app/libagclio_root_chroot.so' '--root' '/data/rootfs' ",
            "'--env' 'MSG=a'\"'\"'b' '--' '/root/.agclio/agy-hub-preview/agy-hub' ",
            "'--hub' '--hub-port=21900' '--app_data_dir=antigravity-cli'"
        );
        let mut argv = vec!["/system/bin/su".into(), "-c".into(), cmd.into()];
        validate_hub_argv(&argv, 21900).unwrap();
        rewrite_hub_port_argv(&mut argv, 21900, 42100).unwrap();
        validate_hub_argv(&argv, 42100).unwrap();
        assert!(argv[2].contains("'--env' 'MSG=a'\"'\"'b'"));
        assert!(argv[2].contains("'--hub-port=42100'"));
        assert!(!argv[2].contains("'--hub-port=21900'"));

        let mut env_argv = vec![
            "/system/bin/env".into(),
            "su".into(),
            "-c".into(),
            cmd.into(),
        ];
        validate_hub_argv(&env_argv, 21900).unwrap();
        rewrite_hub_port_argv(&mut env_argv, 21900, 42101).unwrap();
        validate_hub_argv(&env_argv, 42101).unwrap();
    }

    #[test]
    fn rejects_malformed_or_injected_root_chroot_commands() {
        let unquoted = "exec /data/app/libagclio_root_chroot.so -- /root/agy --hub --hub-port=21900";
        assert!(validate_hub_argv(
            &["/system/bin/su".into(), "-c".into(), unquoted.into()],
            21900
        )
        .is_err());

        let injected = "exec '/data/app/libagclio_root_chroot.so' '--' '/root/agy' '--hub' '--hub-port=21900'; id";
        assert!(validate_hub_argv(
            &["/system/bin/su".into(), "-c".into(), injected.into()],
            21900
        )
        .is_err());

        let before_separator = "exec '/data/app/libagclio_root_chroot.so' '--hub' '--hub-port=21900' '--' '/root/agy'";
        assert!(validate_hub_argv(
            &["/system/bin/su".into(), "-c".into(), before_separator.into()],
            21900
        )
        .is_err());
    }
}
