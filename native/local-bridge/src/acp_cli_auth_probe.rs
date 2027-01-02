//! Fallback authentication status probe for ACP CLIs that do not advertise
//! optional ACP `agentCapabilities.auth.status`.
//!
//! Runs inside `local-bridge` on the host executing the CLI (local Android Linux,
//! desktop, or remote host) so both local and remote modes share a single SSOT
//! projected into `AuthCatalog`.

use std::{
    collections::{HashMap, HashSet},
    fs,
    path::{Path, PathBuf},
    time::Duration,
};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum CliFamily {
    CodeBuddy,
    DeepSeek,
    Claude,
    Gemini,
    Codex,
    Qwen,
    Kimi,
    OpenCode,
    Kiro,
    Copilot,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct CliAuthProbeResult {
    pub(crate) state: &'static str,
    pub(crate) account_label: Option<String>,
}

#[derive(Debug, Clone, Default)]
pub(crate) struct CliAuthProbeInput {
    pub(crate) registry_id: Option<String>,
    pub(crate) name: Option<String>,
    pub(crate) command: Vec<String>,
    pub(crate) env: HashMap<String, String>,
    pub(crate) home_dir: Option<PathBuf>,
    pub(crate) extra_dirs: Vec<PathBuf>,
    pub(crate) host_only: bool,
}

pub(crate) fn identify_cli(
    registry_id: Option<&str>,
    command: &[String],
    name: Option<&str>,
) -> Option<CliFamily> {
    let reg = registry_id.map(|s| s.trim().to_ascii_lowercase()).unwrap_or_default();
    let bin = command
        .first()
        .map(|s| s.rsplit('/').next().unwrap_or(s).trim().to_ascii_lowercase())
        .unwrap_or_default();
    let lower_name = name.map(|s| s.trim().to_ascii_lowercase()).unwrap_or_default();

    if matches!(reg.as_str(), "codebuddy" | "codebuddy-code")
        || matches!(bin.as_str(), "codebuddy" | "cbc")
        || lower_name.contains("codebuddy")
    {
        Some(CliFamily::CodeBuddy)
    } else if matches!(reg.as_str(), "deepseek-harness" | "dsh")
        || matches!(bin.as_str(), "dsh" | "dsh-acp")
        || lower_name.contains("deepseek")
    {
        Some(CliFamily::DeepSeek)
    } else if matches!(reg.as_str(), "claude-acp" | "claude")
        || matches!(bin.as_str(), "claude" | "claude-agent-acp" | "claude-code-acp")
    {
        Some(CliFamily::Claude)
    } else if reg == "gemini" || bin == "gemini" {
        Some(CliFamily::Gemini)
    } else if matches!(reg.as_str(), "codex" | "codex-acp")
        || matches!(bin.as_str(), "codex" | "codex-acp")
    {
        Some(CliFamily::Codex)
    } else if matches!(reg.as_str(), "qwen-code" | "qwen") || bin == "qwen" {
        Some(CliFamily::Qwen)
    } else if reg == "kimi" || bin == "kimi" {
        Some(CliFamily::Kimi)
    } else if reg == "opencode" || bin == "opencode" {
        Some(CliFamily::OpenCode)
    } else if reg == "kiro" || bin == "kiro-cli" {
        Some(CliFamily::Kiro)
    } else if reg == "github-copilot" || bin == "copilot" {
        Some(CliFamily::Copilot)
    } else {
        None
    }
}

pub(crate) fn env_key_status_inner(
    family: CliFamily,
    env: &HashMap<String, String>,
) -> Option<CliAuthProbeResult> {
    let keys: &[&str] = match family {
        CliFamily::CodeBuddy => &["CODEBUDDY_API_KEY", "CODEBUDDY_AUTH_TOKEN"],
        CliFamily::DeepSeek => &["DEEPSEEK_API_KEY", "OPENAI_API_KEY", "ANTHROPIC_API_KEY"],
        CliFamily::Claude => &["ANTHROPIC_API_KEY", "CLAUDE_CODE_OAUTH_TOKEN"],
        CliFamily::Gemini => &["GEMINI_API_KEY", "GOOGLE_API_KEY"],
        CliFamily::Codex => &["OPENAI_API_KEY"],
        CliFamily::Qwen => &["QWEN_API_KEY", "DASHSCOPE_API_KEY", "OPENAI_API_KEY"],
        CliFamily::Kimi => &["KIMI_API_KEY", "MOONSHOT_API_KEY"],
        CliFamily::OpenCode => &[
            "OPENAI_API_KEY",
            "ANTHROPIC_API_KEY",
            "DEEPSEEK_API_KEY",
            "GEMINI_API_KEY",
        ],
        CliFamily::Kiro => &[],
        CliFamily::Copilot => &["GH_TOKEN", "GITHUB_TOKEN", "COPILOT_GITHUB_TOKEN"],
    };
    for &key in keys {
        if env.get(key).is_some_and(|v| !v.trim().is_empty()) {
            return Some(CliAuthProbeResult {
                state: "authenticated",
                account_label: Some(format!("API Key ({key})")),
            });
        }
    }
    None
}

fn non_empty_file(path: &Path) -> bool {
    fs::metadata(path).map(|m| m.is_file() && m.len() > 0).unwrap_or(false)
}

fn read_small_text(path: &Path) -> Option<String> {
    let meta = fs::metadata(path).ok()?;
    if !meta.is_file() || meta.len() == 0 || meta.len() > 2 * 1024 * 1024 {
        return None;
    }
    fs::read_to_string(path).ok()
}

fn file_contains_any(path: &Path, needles: &[&str]) -> bool {
    let Some(text) = read_small_text(path) else {
        return false;
    };
    needles.iter().any(|needle| text.contains(needle))
}

fn yaml_has_kv_entry(path: &Path) -> bool {
    let Some(text) = read_small_text(path) else {
        return false;
    };
    text.lines().any(|line| {
        let trimmed = line.trim();
        if trimmed.is_empty() || trimmed.starts_with('#') {
            return false;
        }
        trimmed
            .split_once(':')
            .is_some_and(|(k, v)| !k.trim().is_empty() && !v.trim().is_empty())
    })
}

pub(crate) fn probe_family_directories(
    family: CliFamily,
    candidate_dirs: &[PathBuf],
) -> Option<CliAuthProbeResult> {
    let existing: Vec<&Path> = candidate_dirs
        .iter()
        .map(PathBuf::as_path)
        .filter(|p| p.is_dir())
        .collect();
    if existing.is_empty() {
        return None;
    }

    match family {
        CliFamily::CodeBuddy => {
            let has_account_creds = existing.iter().any(|dir| {
                let auth_dir = dir.join("auth");
                let has_auth_dir = auth_dir.is_dir()
                    && fs::read_dir(&auth_dir)
                        .ok()
                        .and_then(|mut it| it.next())
                        .is_some();
                let has_auth_file = [
                    "auth.json",
                    "credentials.json",
                    ".credentials.json",
                    "oauth.json",
                    "token.json",
                    "session.json",
                ]
                .iter()
                .any(|f| non_empty_file(&dir.join(f)));
                has_auth_dir || has_auth_file
            });
            let has_custom_models = !has_account_creds
                && existing
                    .iter()
                    .any(|dir| file_contains_any(&dir.join("models.json"), &["\"apiKey\"", "\"models\""]));
            if has_account_creds || has_custom_models {
                Some(CliAuthProbeResult {
                    state: "authenticated",
                    account_label: Some("CodeBuddy".to_owned()),
                })
            } else {
                Some(CliAuthProbeResult { state: "unauthenticated", account_label: None })
            }
        }
        CliFamily::DeepSeek => {
            let has_cred = existing.iter().any(|dir| yaml_has_kv_entry(&dir.join(".credentials.yaml")));
            Some(if has_cred {
                CliAuthProbeResult { state: "authenticated", account_label: Some("DeepSeek".to_owned()) }
            } else {
                CliAuthProbeResult { state: "unauthenticated", account_label: None }
            })
        }
        CliFamily::Claude => {
            let has_cred = existing
                .iter()
                .any(|dir| file_contains_any(&dir.join(".credentials.json"), &["accessToken", "oauth"]));
            Some(if has_cred {
                CliAuthProbeResult { state: "authenticated", account_label: Some("Claude".to_owned()) }
            } else {
                CliAuthProbeResult { state: "unauthenticated", account_label: None }
            })
        }
        CliFamily::Gemini => {
            let has_cred = existing.iter().any(|dir| non_empty_file(&dir.join("oauth_creds.json")));
            Some(if has_cred {
                CliAuthProbeResult { state: "authenticated", account_label: Some("Google".to_owned()) }
            } else {
                CliAuthProbeResult { state: "unauthenticated", account_label: None }
            })
        }
        CliFamily::Codex => {
            let has_cred = existing.iter().any(|dir| {
                file_contains_any(&dir.join("auth.json"), &["tokens", "OPENAI_API_KEY", "access_token"])
            });
            Some(if has_cred {
                CliAuthProbeResult { state: "authenticated", account_label: Some("Codex".to_owned()) }
            } else {
                CliAuthProbeResult { state: "unauthenticated", account_label: None }
            })
        }
        CliFamily::Qwen => {
            let has_cred = existing.iter().any(|dir| non_empty_file(&dir.join("oauth_creds.json")));
            Some(if has_cred {
                CliAuthProbeResult { state: "authenticated", account_label: Some("Qwen".to_owned()) }
            } else {
                CliAuthProbeResult { state: "unauthenticated", account_label: None }
            })
        }
        CliFamily::Kimi => {
            let has_cred = existing.iter().any(|dir| non_empty_file(&dir.join("credentials.json")));
            Some(if has_cred {
                CliAuthProbeResult { state: "authenticated", account_label: Some("Kimi".to_owned()) }
            } else {
                CliAuthProbeResult { state: "unauthenticated", account_label: None }
            })
        }
        CliFamily::OpenCode => {
            let has_cred = existing.iter().any(|dir| {
                file_contains_any(&dir.join("auth.json"), &["\"key\"", "\"access\"", "\"refresh\""])
            });
            Some(if has_cred {
                CliAuthProbeResult { state: "authenticated", account_label: Some("OpenCode".to_owned()) }
            } else {
                CliAuthProbeResult { state: "unauthenticated", account_label: None }
            })
        }
        CliFamily::Copilot => {
            let has_cred = existing.iter().any(|dir| {
                non_empty_file(&dir.join("apps.json"))
                    || non_empty_file(&dir.join("hosts.json"))
                    || file_contains_any(&dir.join("hosts.yml"), &["oauth_token", "user:"])
            });
            if has_cred {
                Some(CliAuthProbeResult {
                    state: "authenticated",
                    account_label: Some("GitHub Copilot".to_owned()),
                })
            } else {
                None
            }
        }
        CliFamily::Kiro => None,
    }
}

fn expand_dir(raw: &str, home: Option<&Path>) -> Option<PathBuf> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }
    if trimmed == "~" {
        return home.map(Path::to_path_buf);
    }
    if let Some(rest) = trimmed.strip_prefix("~/") {
        return home.map(|h| h.join(rest));
    }
    Some(PathBuf::from(trimmed))
}

fn candidate_dirs_for_family(
    family: CliFamily,
    env: &HashMap<String, String>,
    home: Option<&Path>,
    extra_dirs: &[PathBuf],
) -> Vec<PathBuf> {
    let mut dirs = Vec::new();
    let mut seen = HashSet::new();
    let mut push = |p: PathBuf| {
        let key = fs::canonicalize(&p).unwrap_or_else(|_| p.clone());
        if seen.insert(key) {
            dirs.push(p);
        }
    };

    for d in extra_dirs {
        push(d.clone());
    }

    let push_env_or_home = |env_key: Option<&str>, default_rel: &str, sub: Option<&str>, push: &mut dyn FnMut(PathBuf)| {
        if let Some(key) = env_key {
            if let Some(val) = env.get(key) {
                if let Some(base) = expand_dir(val, home) {
                    push(match sub {
                        Some(s) => base.join(s),
                        None => base,
                    });
                }
            }
        }
        if let Some(h) = home {
            let base = h.join(default_rel);
            push(match sub {
                Some(s) => base.join(s),
                None => base,
            });
        }
    };

    match family {
        CliFamily::CodeBuddy => {
            push_env_or_home(Some("CODEBUDDY_CONFIG_DIR"), ".codebuddy", None, &mut push);
            push_env_or_home(Some("XDG_DATA_HOME"), ".local/share", Some("codebuddy"), &mut push);
        }
        CliFamily::DeepSeek => {
            push_env_or_home(Some("DSH_HOME"), ".dsh", None, &mut push);
        }
        CliFamily::Claude => {
            push_env_or_home(Some("CLAUDE_CONFIG_DIR"), ".claude", None, &mut push);
        }
        CliFamily::Gemini => {
            push_env_or_home(None, ".gemini", None, &mut push);
        }
        CliFamily::Codex => {
            push_env_or_home(Some("CODEX_HOME"), ".codex", None, &mut push);
        }
        CliFamily::Qwen => {
            push_env_or_home(None, ".qwen", None, &mut push);
        }
        CliFamily::Kimi => {
            push_env_or_home(None, ".kimi", None, &mut push);
        }
        CliFamily::OpenCode => {
            push_env_or_home(Some("XDG_DATA_HOME"), ".local/share", Some("opencode"), &mut push);
        }
        CliFamily::Copilot => {
            push_env_or_home(Some("XDG_CONFIG_HOME"), ".config", Some("github-copilot"), &mut push);
            push_env_or_home(Some("XDG_CONFIG_HOME"), ".config", Some("gh"), &mut push);
        }
        CliFamily::Kiro => {}
    }
    dirs
}

pub(crate) async fn probe_cli_auth(input: &CliAuthProbeInput) -> Option<CliAuthProbeResult> {
    let mut merged_env: HashMap<String, String> = std::env::vars().collect();
    for (k, v) in &input.env {
        merged_env.insert(k.clone(), v.clone());
    }

    let family = identify_cli(
        input.registry_id.as_deref(),
        &input.command,
        input.name.as_deref(),
    );

    let Some(family) = family else {
        let has_explicit_key = input.env.iter().any(|(k, v)| {
            !v.trim().is_empty() && (k.ends_with("_API_KEY") || k.ends_with("_AUTH_TOKEN"))
        });
        return has_explicit_key.then(|| CliAuthProbeResult {
            state: "authenticated",
            account_label: Some("API Key".to_owned()),
        });
    };

    if let Some(hit) = env_key_status_inner(family, &merged_env) {
        return Some(hit);
    }

    let home = input
        .home_dir
        .clone()
        .or_else(|| merged_env.get("HOME").filter(|s| !s.trim().is_empty()).map(PathBuf::from));
    let dirs = candidate_dirs_for_family(family, &merged_env, home.as_deref(), &input.extra_dirs);
    if let Some(hit) = probe_family_directories(family, &dirs) {
        return Some(hit);
    }

    if input.host_only {
        return None;
    }

    let (bin, args, label): (&str, &[&str], &str) = match family {
        CliFamily::Kiro => ("kiro-cli", &["whoami"], "Kiro"),
        CliFamily::Copilot => ("gh", &["auth", "status"], "GitHub CLI"),
        _ => return None,
    };

    let mut cmd = tokio::process::Command::new(bin);
    cmd.args(args)
        .stdin(std::process::Stdio::null())
        .stdout(std::process::Stdio::null())
        .stderr(std::process::Stdio::null());
    if let Some(h) = home.as_deref().filter(|p| p.is_dir()) {
        cmd.current_dir(h);
    }
    for (k, v) in &input.env {
        cmd.env(k, v);
    }

    match tokio::time::timeout(Duration::from_secs(5), cmd.status()).await {
        Ok(Ok(status)) if status.success() => Some(CliAuthProbeResult {
            state: "authenticated",
            account_label: Some(label.to_owned()),
        }),
        Ok(Ok(_)) => Some(CliAuthProbeResult {
            state: "unauthenticated",
            account_label: None,
        }),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn identifies_known_cli_families() {
        assert_eq!(
            identify_cli(Some("gemini"), &["gemini".into(), "--acp".into()], Some("Gemini CLI")),
            Some(CliFamily::Gemini)
        );
        assert_eq!(
            identify_cli(Some("qwen-code"), &["qwen".into(), "--acp".into()], Some("Qwen Code")),
            Some(CliFamily::Qwen)
        );
        assert_eq!(
            identify_cli(Some("kimi"), &["kimi".into(), "--acp".into()], Some("Kimi")),
            Some(CliFamily::Kimi)
        );
        assert_eq!(
            identify_cli(Some("codebuddy"), &["codebuddy".into(), "--acp".into()], Some("CodeBuddy")),
            Some(CliFamily::CodeBuddy)
        );
        assert_eq!(
            identify_cli(None, &["custom-agent".into()], Some("Custom")),
            None
        );
    }

    #[test]
    fn probes_family_credential_directories() {
        let tmp = tempfile::tempdir().unwrap();
        let gemini_dir = tmp.path().join(".gemini");
        fs::create_dir_all(&gemini_dir).unwrap();
        assert_eq!(
            probe_family_directories(CliFamily::Gemini, &[gemini_dir.clone()]),
            Some(CliAuthProbeResult { state: "unauthenticated", account_label: None })
        );
        fs::write(gemini_dir.join("oauth_creds.json"), r#"{"access_token":"tok"}"#).unwrap();
        assert_eq!(
            probe_family_directories(CliFamily::Gemini, &[gemini_dir]),
            Some(CliAuthProbeResult { state: "authenticated", account_label: Some("Google".into()) })
        );

        let qwen_dir = tmp.path().join(".qwen");
        fs::create_dir_all(&qwen_dir).unwrap();
        fs::write(qwen_dir.join("oauth_creds.json"), r#"{"access_token":"tok"}"#).unwrap();
        assert_eq!(
            probe_family_directories(CliFamily::Qwen, &[qwen_dir]),
            Some(CliAuthProbeResult { state: "authenticated", account_label: Some("Qwen".into()) })
        );
    }

    #[test]
    fn detects_provider_env_api_keys() {
        let mut env = HashMap::new();
        env.insert("GEMINI_API_KEY".to_owned(), "AIza-test".to_owned());
        assert_eq!(
            env_key_status_inner(CliFamily::Gemini, &env),
            Some(CliAuthProbeResult {
                state: "authenticated",
                account_label: Some("API Key (GEMINI_API_KEY)".into()),
            })
        );
        assert_eq!(env_key_status_inner(CliFamily::Gemini, &HashMap::new()), None);
    }
}
