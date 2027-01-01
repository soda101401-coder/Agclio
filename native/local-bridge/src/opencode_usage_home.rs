//! Physical data authority for the existing managed OpenCode endpoint.
//! A profile label is not enough to identify the native persistent store.
use std::{
    collections::BTreeMap,
    fs,
    os::unix::fs::MetadataExt,
    path::{Path, PathBuf},
};

#[derive(Clone, Debug)]
pub(crate) struct UsageHome {
    path: PathBuf,
    identity: String,
}

impl UsageHome {
    fn identity_at(path: &Path) -> Option<String> {
        if path.canonicalize().ok()?.as_path() != path {
            return None;
        }
        let meta = fs::metadata(path).ok()?;
        if !meta.is_dir() {
            return None;
        }
        // A mounted persistent directory is shared between runtime generations.
        Some(format!("{:x}:{:x}", meta.dev(), meta.ino()))
    }

    pub(crate) fn current_identity(&self) -> Option<String> {
        (Self::identity_at(&self.path).as_deref() == Some(&self.identity))
            .then(|| self.identity.clone())
    }

    /// Verify the Android-owned native launch contract, not the active UI profile
    /// or a remote endpoint publication. Failure disables statistics only.
    pub(crate) fn from_launch(
        files: &Path,
        profile: &str,
        runtime_id: &str,
        config: &Path,
        argv: &[String],
        env: &BTreeMap<String, String>,
    ) -> Option<Self> {
        if profile.is_empty()
            || profile.len() > 48
            || !matches!(profile.as_bytes()[0], b'a'..=b'z' | b'0'..=b'9')
            || !profile
                .bytes()
                .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'_' || b == b'-')
        {
            return None;
        }
        let agent_data = files.join("agent-data");
        let xdg = agent_data.join("profiles").join(profile).join("xdg");
        let data = xdg.join("data");
        let expected_config = xdg.join("config/opencode-agclio");
        if config.canonicalize().ok()? != expected_config {
            return None;
        }
        let identity = Self::identity_at(&data)?;
        // A nested launcher or explicit DB/test-home override cannot establish
        // the same data identity from the profile directory.
        if env.contains_key("OPENCODE_DB") || env.contains_key("OPENCODE_TEST_HOME") {
            return None;
        }
        if runtime_id == "app:android" {
            if Path::new(env.get("XDG_DATA_HOME")?).canonicalize().ok()? != data
                || serve_index(argv)? != 0
            {
                return None;
            }
        } else if runtime_id.starts_with("app:linux:") {
            let guest_data = format!("/opt/agclio/agent-data/profiles/{profile}/xdg/data");
            // Root Chroot is supplied by the same Android launch builder as a
            // literal exec command. Decode that exact quoted shape, never run it.
            let root_tokens;
            let tokens = if argv.len() == 3 && argv[1] == "-c" {
                root_tokens = literal_exec_tokens(&argv[2])?;
                &root_tokens[..]
            } else {
                argv
            };
            let serve = serve_index(tokens)?;
            let prefix = &tokens[..serve];
            // Only the known Android-generated execution shapes attest that
            // this argument is an environment assignment, not program text.
            // The profile/runtime service still starts on any route; an
            // unverified plan just keeps optional usage unavailable.
            let launch_args;
            let assignments;
            let env_marker = prefix
                .windows(2)
                .position(|v| v[0] == "/usr/bin/env" && v[1] == "-i");
            if let Some(marker) = prefix.iter().position(|v| v == "--guest-env") {
                let shell = prefix.len().checked_sub(4)?;
                let separator = shell.checked_sub(1)?;
                if Path::new(prefix.first()?).file_name()?.to_str()? != "libagclio_rt.so"
                    || marker < 2 || prefix[marker - 2] != "-w"
                    || prefix[shell..] != ["/bin/sh", "-c", "umask 022; exec \"$@\"", "sh"]
                    || prefix.get(separator)?.as_str() != "--"
                    || marker >= separator
                    || root_tokens_present(argv)
                    || env_marker.is_some()
                {
                    return None;
                }
                launch_args = &prefix[..marker];
                assignments = prefix[marker + 1..separator].iter()
                    .map(String::as_str).collect::<Vec<_>>();
                if assignments.iter().any(|v| !v.split_once('=').is_some_and(|(k, _)| !k.is_empty())) {
                    return None;
                }
            } else if let Some(marker) = env_marker {
                let shell = prefix.len().checked_sub(4)?;
                if prefix[shell..] != ["/bin/sh", "-c", "umask 022; exec \"$@\"", "sh"]
                    || marker + 2 > shell
                    || root_tokens_present(argv)
                {
                    return None;
                }
                launch_args = &prefix[..marker];
                assignments = prefix[marker + 2..shell]
                    .iter()
                    .map(String::as_str)
                    .collect::<Vec<_>>();
                if assignments.iter().any(|v| !v.contains('=')) {
                    return None;
                }
            } else {
                if root_tokens_present(argv) {
                    if prefix.last()?.as_str() != "--" {
                        return None;
                    }
                } else {
                    let shell = prefix.len().checked_sub(4)?;
                    if prefix[shell..] != ["/bin/sh", "-c", "exec \"$@\"", "sh"] {
                        return None;
                    }
                }
                launch_args = prefix;
                assignments = prefix
                    .windows(2)
                    .filter(|v| v[0] == "--env")
                    .map(|v| v[1].as_str())
                    .collect::<Vec<_>>();
            }
            let mut values = assignments
                .iter()
                .filter_map(|token| token.strip_prefix("XDG_DATA_HOME="));
            if values.next() != Some(guest_data.as_str())
                || values.next().is_some()
                || assignments
                    .iter()
                    .any(|t| t.starts_with("OPENCODE_DB=") || t.starts_with("OPENCODE_TEST_HOME="))
            {
                return None;
            }
            // Each executor binds the same physical app directory into the
            // guest. Reject ambiguous overlapping binds rather than infer data.
            let expected_mount = Path::new("/opt/agclio/agent-data");
            let target = Path::new(&guest_data);
            let mut mount_proven = false;
            for pair in launch_args.windows(2) {
                if !matches!(pair[0].as_str(), "-b" | "--bind" | "--bind-optional") {
                    continue;
                }
                let mut parts = pair[1].split(':');
                let host = parts.next()?;
                let guest = parts.next().unwrap_or(host);
                let guest = Path::new(guest);
                if !target.starts_with(guest) && !guest.starts_with(target) {
                    continue;
                }
                if mount_proven
                    || guest != expected_mount
                    || pair[0] == "--bind-optional"
                    || Path::new(host).canonicalize().ok()? != agent_data
                {
                    return None;
                }
                mount_proven = true;
            }
            if !mount_proven {
                return None;
            }
        } else {
            return None;
        }
        Some(Self {
            path: data,
            identity,
        })
    }
}

fn root_tokens_present(argv: &[String]) -> bool {
    argv.len() == 3 && argv[1] == "-c"
}

fn serve_index(argv: &[String]) -> Option<usize> {
    let index = argv.len().checked_sub(6)?;
    let tail = &argv[index..];
    (!tail[0].is_empty()
        && !tail[0].starts_with('-')
        && tail[1] == "serve"
        && tail[2] == "--hostname"
        && tail[3] == "127.0.0.1"
        && tail[4] == "--port"
        && tail[5].parse::<u16>().ok().is_some_and(|p| p > 0))
    .then_some(index)
}

/// Parse only the literal single-quoted token grammar emitted by
/// buildRootChrootShellCommand/quoteShellArgument. No expansions, operators,
/// double-quoted words or unquoted shell parameters are accepted.
fn literal_exec_tokens(command: &str) -> Option<Vec<String>> {
    let mut rest = command.strip_prefix("exec ")?;
    let mut out = Vec::new();
    while !rest.is_empty() {
        rest = rest.strip_prefix('\'')?;
        let mut token = String::new();
        loop {
            let end = rest.find('\'')?;
            token.push_str(&rest[..end]);
            rest = &rest[end + 1..];
            if let Some(tail) = rest.strip_prefix("\"'\"'") {
                token.push('\'');
                rest = tail;
            } else {
                break;
            }
        }
        out.push(token);
        if rest.is_empty() {
            break;
        }
        rest = rest.strip_prefix(' ')?;
    }
    (!out.is_empty()).then_some(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn paths(root: &Path) -> (PathBuf, PathBuf) {
        let xdg = root.join("agent-data/profiles/work/xdg");
        let data = xdg.join("data");
        let config = xdg.join("config/opencode-agclio");
        fs::create_dir_all(&data).unwrap();
        fs::create_dir_all(&config).unwrap();
        (data, config)
    }

    #[test]
    fn native_data_path_is_published_instead_of_a_profile_label() {
        let tmp = tempfile::tempdir().unwrap();
        let root = tmp.path().canonicalize().unwrap();
        let (data, config) = paths(&root);
        let mut env =
            BTreeMap::from([("XDG_DATA_HOME".into(), data.to_string_lossy().into_owned())]);
        let argv = [
            "opencode",
            "serve",
            "--hostname",
            "127.0.0.1",
            "--port",
            "12345",
        ]
        .map(String::from);
        let home =
            UsageHome::from_launch(&root, "work", "app:android", &config, &argv, &env).unwrap();
        let actual = home.current_identity().unwrap();
        assert_eq!(actual, UsageHome::identity_at(&data).unwrap());
        env.insert("OPENCODE_DB".into(), "/another.db".into());
        assert!(
            UsageHome::from_launch(&root, "work", "app:android", &config, &argv, &env).is_none()
        );
        fs::rename(&data, data.with_extension("replaced")).unwrap();
        fs::create_dir(&data).unwrap();
        assert!(home.current_identity().is_none());
    }

    #[test]
    fn guest_owner_requires_exact_mount_and_data_assignment() {
        let tmp = tempfile::tempdir().unwrap();
        let root = tmp.path().canonicalize().unwrap();
        let (_, config) = paths(&root);
        let mount = format!(
            "{}:/opt/agclio/agent-data",
            root.join("agent-data").display()
        );
        let mut argv = vec![
            "burrow".into(),
            "-b".into(),
            mount.clone(),
            "--".into(),
            "/usr/bin/env".into(),
            "-i".into(),
            "XDG_DATA_HOME=/opt/agclio/agent-data/profiles/work/xdg/data".into(),
            "/bin/sh".into(),
            "-c".into(),
            "umask 022; exec \"$@\"".into(),
            "sh".into(),
            "opencode".into(),
            "serve".into(),
            "--hostname".into(),
            "127.0.0.1".into(),
            "--port".into(),
            "12345".into(),
        ];
        let env = BTreeMap::new();
        let home = UsageHome::from_launch(&root, "work", "app:linux:debian", &config, &argv, &env)
            .unwrap();
        let root_args = vec![
            "root-executor".to_owned(),
            "--bind".into(),
            mount.clone(),
            "--env".into(),
            argv[6].clone(),
            "--".into(),
            "opencode".into(),
            "serve".into(),
            "--hostname".into(),
            "127.0.0.1".into(),
            "--port".into(),
            "12345".into(),
        ];
        let quoted = "exec ".to_owned()
            + &root_args
                .iter()
                .map(|s| format!("'{}'", s.replace('\'', "'\"'\"'")))
                .collect::<Vec<_>>()
                .join(" ");
        let root_plan = vec!["su".into(), "-c".into(), quoted];
        let root_home =
            UsageHome::from_launch(&root, "work", "app:linux:debian", &config, &root_plan, &env)
                .unwrap();
        assert_eq!(root_home.current_identity(), home.current_identity());
        let crest_args = vec![
            "crest".to_owned(),
            "--bind".into(),
            mount,
            "--env".into(),
            argv[6].clone(),
            "/rootfs".into(),
            "/bin/sh".into(),
            "-c".into(),
            "exec \"$@\"".into(),
            "sh".into(),
            "opencode".into(),
            "serve".into(),
            "--hostname".into(),
            "127.0.0.1".into(),
            "--port".into(),
            "12345".into(),
        ];
        let crest_home = UsageHome::from_launch(
            &root,
            "work",
            "app:linux:debian",
            &config,
            &crest_args,
            &env,
        )
        .unwrap();
        assert_eq!(crest_home.current_identity(), home.current_identity());
        let mut rt = vec!["/app/native/libagclio_rt.so".to_owned(), "-b".into(), argv[2].clone(),
            "-w".into(), "/workspace".into(), "--guest-env".into(), argv[6].clone(), "--".into()];
        rt.extend_from_slice(&argv[7..]);
        let rt_home = UsageHome::from_launch(&root, "work", "app:linux:debian", &config, &rt, &env)
            .unwrap();
        assert_eq!(rt_home.current_identity(), home.current_identity());
        for invalid in ["OPENCODE_DB=/other.db", "OPENCODE_TEST_HOME=/other", "XDG_DATA_HOME=/duplicate", "--"] {
            let mut malformed = rt.clone();
            malformed.insert(7, invalid.into());
            assert!(UsageHome::from_launch(&root, "work", "app:linux:debian", &config, &malformed, &env).is_none());
        }
        rt[7] = "not-a-separator".into();
        assert!(UsageHome::from_launch(&root, "work", "app:linux:debian", &config, &rt, &env).is_none());
        argv[6] = "XDG_DATA_HOME=/opt/agclio/agent-data/profiles/personal/xdg/data".into();
        assert!(
            UsageHome::from_launch(&root, "work", "app:linux:debian", &config, &argv, &env)
                .is_none()
        );
    }

    #[test]
    fn root_wrapper_parser_only_understands_literal_exec() {
        assert_eq!(
            literal_exec_tokens("exec '/bin/tool' 'a'\"'\"'b' ''").unwrap(),
            ["/bin/tool", "a'b", ""]
        );
        assert!(literal_exec_tokens("exec '/bin/tool'; echo test").is_none());
        assert!(literal_exec_tokens("exec /bin/tool").is_none());
        assert!(literal_exec_tokens("exec '$HOME' $(something)").is_none());
    }
}
