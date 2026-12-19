use std::env;
use std::fs;
use std::path::{Path, PathBuf};
use std::process::Command;

use serde::Deserialize;

use crate::util::{Result, capture_cmd, write_github_env_or_output};

#[derive(Debug, Clone, Deserialize)]
pub struct VersionMeta {
    pub version_code: i64,
    pub version_name: String,
    pub release_tag: String,
    #[serde(default)]
    pub changelog: ChangelogValue,
}

#[derive(Debug, Clone, Deserialize, Default)]
#[serde(untagged)]
pub enum ChangelogValue {
    #[default]
    Empty,
    Single(String),
    List(Vec<String>),
}

impl ChangelogValue {
    pub fn render(&self) -> String {
        match self {
            ChangelogValue::Empty => String::new(),
            ChangelogValue::Single(s) => s.clone(),
            ChangelogValue::List(items) => items.join("\n"),
        }
    }
}

pub fn read_version(root: &Path) -> Result<VersionMeta> {
    let version_file = if env::var("AGCLIO_PRIVATE_DEV").as_deref() == Ok("true") {
        "version-dev.json"
    } else {
        "version.json"
    };
    let path = root.join(version_file);
    let text = fs::read_to_string(&path)
        .map_err(|e| format!("Failed to read {}: {e}", path.display()))?;
    serde_json::from_str(&text)
        .map_err(|e| format!("Invalid JSON in {}: {e}", path.display()))
}

pub fn validate_version_format(meta: &VersionMeta) -> Result<()> {
    if !is_valid_version_name(&meta.version_name) {
        return Err(format!("Invalid APK version_name: {}", meta.version_name));
    }
    if !is_valid_release_tag(&meta.version_name, &meta.release_tag) {
        return Err(format!("Invalid Agclio APK release_tag: {}", meta.release_tag));
    }
    if meta.version_code < 1 {
        return Err(format!("Invalid version_code: {}", meta.version_code));
    }
    Ok(())
}

fn is_valid_version_name(name: &str) -> bool {
    let parts: Vec<&str> = name.split('.').collect();
    parts.len() >= 2 && parts.iter().all(|p| !p.is_empty() && p.bytes().all(|b| b.is_ascii_digit()))
}

fn is_valid_release_tag(version_name: &str, tag: &str) -> bool {
    let prefix = format!("v{version_name}");
    if tag == prefix {
        return true;
    }
    let Some(rest) = tag.strip_prefix(&prefix) else {
        return false;
    };
    let suffix = rest
        .strip_prefix("-zh-cn.")
        .or_else(|| rest.strip_prefix("-agclio."));
    let Some(num) = suffix else {
        return false;
    };
    !num.is_empty()
        && !num.starts_with('0')
        && num.bytes().all(|b| b.is_ascii_digit())
}

pub fn run_version_cmd(root: &Path, args: &[String]) -> Result<()> {
    let mut github_output = false;
    let mut notes_file: Option<PathBuf> = None;
    let mut check_ancestor: Option<String> = None;
    let mut i = 0;
    while i < args.len() {
        match args[i].as_str() {
            "--github-output" => github_output = true,
            "--notes-file" => {
                i += 1;
                let path = args.get(i).ok_or("--notes-file requires a path")?;
                notes_file = Some(PathBuf::from(path));
            }
            "--check-ancestor" => {
                i += 1;
                let git_ref = args.get(i).ok_or("--check-ancestor requires a git ref")?;
                check_ancestor = Some(git_ref.clone());
            }
            other => return Err(format!("Unknown version option: {other}")),
        }
        i += 1;
    }

    let meta = read_version(root)?;
    validate_version_format(&meta)?;

    if let Some(base_ref) = check_ancestor {
        let base_json = capture_cmd(
            Command::new("git")
                .current_dir(root)
                .args(["show", &format!("{base_ref}:version.json")]),
            "git show base version.json",
        )?;
        let base_meta: VersionMeta = serde_json::from_str(&base_json)
            .map_err(|e| format!("Invalid base version.json at {base_ref}: {e}"))?;
        if meta.version_code < base_meta.version_code {
            return Err(format!(
                "Release candidate version_code ({}) must not regress below {} ({})",
                meta.version_code, base_ref, base_meta.version_code
            ));
        }
        if env::var("GITHUB_REF")
            .map(|r| r.starts_with("refs/heads/release/"))
            .unwrap_or(false)
            && meta.version_code <= base_meta.version_code
        {
            return Err("Release branch candidate must advance version_code above main".to_string());
        }
    }

    if let Some(notes_path) = notes_file {
        let notes = format!("versionCode: {}\n\n{}\n", meta.version_code, meta.changelog.render());
        if let Some(parent) = notes_path.parent() {
            fs::create_dir_all(parent)
                .map_err(|e| format!("Failed to create {}: {e}", parent.display()))?;
        }
        fs::write(&notes_path, notes)
            .map_err(|e| format!("Failed to write {}: {e}", notes_path.display()))?;
    }

    if github_output {
        let output_path = env::var("GITHUB_OUTPUT")
            .map_err(|_| "GITHUB_OUTPUT is not set".to_string())?;
        write_github_env_or_output(
            Path::new(&output_path),
            &[
                format!("tag={}", meta.release_tag),
                format!("name={}", meta.version_name),
                format!("code={}", meta.version_code),
            ],
        )?;
    }

    println!(
        "version_name={} version_code={} release_tag={}",
        meta.version_name, meta.version_code, meta.release_tag
    );
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn validates_version_and_release_tags() {
        let ok = VersionMeta {
            version_code: 164,
            version_name: "2.0.2".into(),
            release_tag: "v2.0.2-zh-cn.31".into(),
            changelog: ChangelogValue::List(vec!["fix".into()]),
        };
        assert!(validate_version_format(&ok).is_ok());

        let ok_agclio = VersionMeta {
            release_tag: "v2.0.2-agclio.1".into(),
            ..ok.clone()
        };
        assert!(validate_version_format(&ok_agclio).is_ok());

        let ok_plain = VersionMeta {
            release_tag: "v2.0.2".into(),
            ..ok.clone()
        };
        assert!(validate_version_format(&ok_plain).is_ok());

        let bad_tag = VersionMeta {
            release_tag: "v2.0.2-zh-cn.0".into(),
            ..ok.clone()
        };
        assert!(validate_version_format(&bad_tag).is_err());

        let bad_name = VersionMeta {
            version_name: "2".into(),
            ..ok
        };
        assert!(validate_version_format(&bad_name).is_err());
    }
}
