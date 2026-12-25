//! Native AGY/editor config file operations, after the platform has granted
//! scoped volumes. Do not construct a Volume from an HTTP path. Its pinned
//! directory and native-visible root come from the same runtime/profile lease.
use super::native_cache::parse_jsonc;
use crate::services::{
    fs_actions::{rename_entry, Stage},
    fs_stream::{c_name, open_at},
};
use serde::Serialize;
use serde_json::Value;
use sha2::{Digest, Sha256};
use std::{
    collections::BTreeMap,
    ffi::OsStr,
    fs::{self, File},
    io::{self, Read, Write},
    os::{fd::AsRawFd, unix::fs::MetadataExt},
    path::{Component, Path, PathBuf},
};
const LIMIT: usize = 128 * 1024;
const MAX_NAMES: usize = 512;
const MAX_DIRECTORY_ENTRIES: usize = 4096;
const MISSING: &str = "MISSING";

/// The OS adapter has already checked and pinned the directory. This layer only
/// walks named children through the descriptor, never a caller-supplied path.
pub(super) struct Volume {
    pub(super) directory: File,
    pub(super) visible_root: PathBuf,
}

#[derive(Clone, Copy, Debug, Eq, Ord, PartialEq, PartialOrd)]
pub(super) enum Base {
    Home,
    Gemini,
    AgentSkills,
    Dsh,
    Codex,
    Claude,
    OpenCodeConfig,
    Workspace,
}

pub(super) type Volumes = BTreeMap<Base, Volume>;

#[derive(Clone, Copy)]
enum Shape {
    File,
    Markdown,
    NamedMarkdown,
    Skill,
    AgentDirectory,
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum Syntax {
    Markdown,
    Json,
    Jsonc,
    Mcp,
    Manifest,
}

struct Kind {
    global: Option<(Base, &'static str)>,
    workspace: Option<&'static str>,
    shape: Shape,
    syntax: Syntax,
}

impl Kind {
    fn parse(raw: &str) -> io::Result<Self> {
        use Base::*;
        use Shape::{AgentDirectory, File, Markdown, NamedMarkdown, Skill};
        let (global, workspace, shape, syntax) = match raw {
            "MCP" => (
                Some((Gemini, "config/mcp_config.json")),
                Some(".agents/mcp_config.json"),
                File,
                Syntax::Mcp,
            ),
            "SETTINGS" => (
                Some((Gemini, "antigravity-cli/settings.json")),
                None,
                File,
                Syntax::Json,
            ),
            "HOOKS" => (
                Some((Gemini, "config/hooks.json")),
                Some(".agents/hooks.json"),
                File,
                Syntax::Json,
            ),
            "SKILLS_MANIFEST" => (
                Some((Gemini, "config/skills.json")),
                Some(".agents/skills.json"),
                File,
                Syntax::Manifest,
            ),
            "RULES_MANIFEST" => (
                Some((Gemini, "config/rules.json")),
                Some(".agents/rules.json"),
                File,
                Syntax::Manifest,
            ),
            "AGENTS_MD" => (
                Some((Gemini, "AGENTS.md")),
                Some("AGENTS.md"),
                Markdown,
                Syntax::Markdown,
            ),
            "GEMINI_MD" => (
                Some((Gemini, "GEMINI.md")),
                Some("GEMINI.md"),
                Markdown,
                Syntax::Markdown,
            ),
            "CONFIG_AGENTS_MD" => (
                Some((Gemini, "config/AGENTS.md")),
                None,
                Markdown,
                Syntax::Markdown,
            ),
            "CONFIG_GEMINI_MD" => (
                Some((Gemini, "config/GEMINI.md")),
                None,
                Markdown,
                Syntax::Markdown,
            ),
            "DSH_HOME_AGENTS" => (Some((Dsh, "AGENTS.md")), None, Markdown, Syntax::Markdown),
            "DSH_SHARED_AGENTS" => (
                Some((Home, ".agents/AGENTS.md")),
                None,
                Markdown,
                Syntax::Markdown,
            ),
            "CODEX_USER_AGENTS" => (Some((Codex, "AGENTS.md")), None, Markdown, Syntax::Markdown),
            "CODEX_USER_OVERRIDE" => (
                Some((Codex, "AGENTS.override.md")),
                None,
                Markdown,
                Syntax::Markdown,
            ),
            "CLAUDE_USER_RULES" => (
                Some((Claude, "rules/agclio-global-context.md")),
                None,
                Markdown,
                Syntax::Markdown,
            ),
            "CLAUDE_USER_MD" => (
                Some((Claude, "CLAUDE.md")),
                None,
                Markdown,
                Syntax::Markdown,
            ),
            "OPENCODE_USER_JSON" => (
                Some((OpenCodeConfig, "opencode/opencode.json")),
                None,
                File,
                Syntax::Json,
            ),
            "OPENCODE_USER_JSONC" => (
                Some((OpenCodeConfig, "opencode/opencode.jsonc")),
                None,
                File,
                Syntax::Jsonc,
            ),
            "OPENCODE_USER_AGENTS" => (
                Some((OpenCodeConfig, "opencode/AGENTS.md")),
                None,
                Markdown,
                Syntax::Markdown,
            ),
            "CODEX_PROJECT_OVERRIDE" => {
                (None, Some("AGENTS.override.md"), Markdown, Syntax::Markdown)
            }
            "CLAUDE_PROJECT_MD" => (None, Some("CLAUDE.md"), Markdown, Syntax::Markdown),
            "CLAUDE_PROJECT_DIR_MD" => {
                (None, Some(".claude/CLAUDE.md"), Markdown, Syntax::Markdown)
            }
            "CLAUDE_PROJECT_MEMORY" => (
                None,
                Some(".claude/rules/agclio-project-memory.md"),
                Markdown,
                Syntax::Markdown,
            ),
            "OPENCODE_PROJECT_MEMORY" => (
                None,
                Some(".opencode/agclio-project-memory.md"),
                Markdown,
                Syntax::Markdown,
            ),
            "OPENCODE_PROJECT_JSON" => (None, Some("opencode.json"), File, Syntax::Json),
            "OPENCODE_PROJECT_JSONC" => (None, Some("opencode.jsonc"), File, Syntax::Jsonc),
            "OPENCODE_DIR_JSON" => (None, Some(".opencode/opencode.json"), File, Syntax::Json),
            "OPENCODE_DIR_JSONC" => (None, Some(".opencode/opencode.jsonc"), File, Syntax::Jsonc),
            "SKILL" => (
                Some((Gemini, "config/skills")),
                Some(".agents/skills"),
                Skill,
                Syntax::Markdown,
            ),
            "CLI_SKILL" => (
                Some((Gemini, "antigravity-cli/skills")),
                None,
                Skill,
                Syntax::Markdown,
            ),
            "LEGACY_SKILL" => (Some((Gemini, "skills")), None, Skill, Syntax::Markdown),
            "SHARED_AGENTS_SKILL" => (Some((AgentSkills, "")), None, Skill, Syntax::Markdown),
            "RULE" => (
                Some((Gemini, "config/rules")),
                Some(".agents/rules"),
                NamedMarkdown,
                Syntax::Markdown,
            ),
            "CLI_RULE" => (
                Some((Gemini, "antigravity-cli/rules")),
                None,
                NamedMarkdown,
                Syntax::Markdown,
            ),
            "AGENT_MD" => (
                Some((Gemini, "config/agents")),
                Some(".agents/agents"),
                NamedMarkdown,
                Syntax::Markdown,
            ),
            "AGENT_DIR_MD" => (
                Some((Gemini, "config/agents")),
                Some(".agents/agents"),
                AgentDirectory,
                Syntax::Markdown,
            ),
            _ => return Err(invalid("Unknown native editor config kind")),
        };
        Ok(Self {
            global,
            workspace,
            shape,
            syntax,
        })
    }

    fn base<'a>(&self, volumes: &'a Volumes, workspace: bool) -> io::Result<(&'a Volume, PathBuf)> {
        let (base, relative) = if workspace {
            (
                Base::Workspace,
                self.workspace
                    .ok_or_else(|| invalid("Config is global only"))?,
            )
        } else {
            self.global
                .ok_or_else(|| invalid("Config requires a scoped workspace"))?
        };
        let volume = volumes
            .get(&base)
            .filter(|root| root.visible_root.is_absolute())
            .ok_or_else(|| invalid("Native config volume not confirmed"))?;
        Ok((volume, PathBuf::from(relative)))
    }

    fn path(&self, relative: &Path, name: Option<&str>) -> io::Result<PathBuf> {
        if name.is_some_and(|name| !valid_name(name)) {
            return Err(invalid("Invalid native config name"));
        }
        match (self.shape, name) {
            (Shape::File | Shape::Markdown, None) if !relative.as_os_str().is_empty() => {
                Ok(relative.to_owned())
            }
            (Shape::Skill, Some(name)) => Ok(relative.join(name).join("SKILL.md")),
            (Shape::AgentDirectory, Some(name)) => Ok(relative.join(name).join("agent.md")),
            (Shape::NamedMarkdown, Some(name)) => Ok(relative.join(format!("{name}.md"))),
            _ => Err(invalid("Invalid native config name")),
        }
    }

    fn validate(&self, content: &str) -> io::Result<()> {
        if content.len() > LIMIT {
            return Err(invalid("Native config exceeds 128 KiB"));
        }
        if self.syntax == Syntax::Markdown {
            return Ok(());
        }
        let root: Value = if matches!(self.syntax, Syntax::Mcp | Syntax::Jsonc) {
            parse_jsonc(content)?
        } else {
            serde_json::from_str(content.trim_start_matches('\u{feff}'))
                .map_err(|_| invalid("Invalid native config JSON"))?
        };
        let root = root
            .as_object()
            .ok_or_else(|| invalid("Native config JSON must be an object"))?;
        if self.syntax == Syntax::Mcp
            && root.get("mcpServers").is_some_and(|servers| {
                servers
                    .as_object()
                    .is_none_or(|entries| entries.values().any(|value| !value.is_object()))
            })
        {
            return Err(invalid("Invalid native MCP definitions"));
        }
        Ok(())
    }

    fn default_contents(&self) -> &'static str {
        match self.syntax {
            Syntax::Markdown => "",
            Syntax::Mcp => "{\n  \"mcpServers\": {}\n}\n",
            Syntax::Manifest => "{\n  \"entries\": []\n}\n",
            _ => "{}\n",
        }
    }
}

// One kind-to-volume mapping, shared by all native editor operations.
pub(super) fn required_base(kind: &str, workspace: bool) -> io::Result<Base> {
    let kind = Kind::parse(kind)?;
    if workspace {
        kind.workspace
            .map(|_| Base::Workspace)
            .ok_or_else(|| invalid("Config is global only"))
    } else {
        kind.global
            .map(|(base, _)| base)
            .ok_or_else(|| invalid("Config requires a scoped workspace"))
    }
}
impl Base {
    pub(super) fn wire(self) -> &'static str {
        match self {
            Self::Home => "home",
            Self::Gemini => "gemini",
            Self::AgentSkills => "agentSkills",
            Self::Dsh => "dsh",
            Self::Codex => "codex",
            Self::Claude => "claude",
            Self::OpenCodeConfig => "xdgConfig",
            Self::Workspace => "workspace",
        }
    }
}
/// Native-editor planning is shared by directly mapped and guest-private
/// operations. The OS adapter receives no kind or schema policy, only a
/// validated relative filesystem action scoped to an actual runtime volume.
pub(super) struct GuestPlan {
    pub(super) base: Base,
    pub(super) relative: PathBuf,
    pub(super) mode: &'static str,
    kind: Kind,
}
impl GuestPlan {
    pub(super) fn new(
        kind: &str,
        name: Option<&str>,
        workspace: bool,
        listing: bool,
    ) -> io::Result<Self> {
        let kind = Kind::parse(kind)?;
        let (base, relative) = if workspace {
            (
                Base::Workspace,
                kind.workspace
                    .ok_or_else(|| invalid("Config is global only"))?,
            )
        } else {
            kind.global
                .ok_or_else(|| invalid("Config requires a workspace"))?
        };
        let mode = if listing {
            if name.is_some() {
                return Err(invalid("Unexpected native config name"));
            }
            match kind.shape {
                Shape::Skill => "skill",
                Shape::AgentDirectory => "agent-dir",
                Shape::NamedMarkdown => "rule",
                _ => return Err(invalid("Not a named native config directory")),
            }
        } else {
            "file"
        };
        let relative = if listing {
            PathBuf::from(relative)
        } else {
            kind.path(Path::new(relative), name)?
        };
        Ok(Self {
            base,
            relative,
            mode,
            kind,
        })
    }
    pub(super) fn validate(&self, text: &str) -> io::Result<()> {
        self.kind.validate(text)
    }
    pub(super) fn snapshot(&self, path: PathBuf, bytes: Option<Vec<u8>>) -> io::Result<Snapshot> {
        if bytes.as_ref().is_some_and(|b| b.len() > LIMIT) {
            return Err(invalid("Native config exceeds 128 KiB"));
        }
        let fingerprint = fingerprint(bytes.as_deref());
        let exists = bytes.is_some();
        let text = bytes
            .map(String::from_utf8)
            .transpose()
            .map_err(|_| invalid("Native config is not UTF-8"))?
            .unwrap_or_else(|| self.kind.default_contents().to_owned());
        Ok(Snapshot {
            path,
            text,
            exists,
            fingerprint,
        })
    }
}
pub(super) fn guest_names(raw: &str) -> io::Result<Vec<String>> {
    use base64::{engine::general_purpose::STANDARD, Engine};
    let mut names = Vec::new();
    for (index, line) in raw.lines().enumerate() {
        if index >= MAX_NAMES {
            return Err(invalid("Native config directory exceeds the result limit"));
        }
        let bytes = STANDARD
            .decode(
                line.strip_prefix("NAME:")
                    .ok_or_else(|| invalid("Malformed native config inventory"))?,
            )
            .map_err(|_| invalid("Malformed native config inventory"))?;
        if let Ok(name) = String::from_utf8(bytes) {
            if valid_name(&name) {
                names.push(name);
            }
        }
    }
    names.sort();
    names.dedup();
    Ok(names)
}

fn invalid(message: &str) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidInput, message)
}

fn changed() -> io::Error {
    io::Error::new(
        io::ErrorKind::AlreadyExists,
        "Native config revision changed; reopen the editor",
    )
}

fn valid_name(name: &str) -> bool {
    !name.trim().is_empty()
        && name.encode_utf16().count() <= 128
        && !name.starts_with('.')
        && !name
            .chars()
            .any(|ch| matches!(ch, '/' | '\\') || ch.is_control())
}

pub(super) fn directory(root: &File, path: &Path, create: bool) -> io::Result<File> {
    let mut dir = root.try_clone()?;
    for component in path.components() {
        let Component::Normal(name) = component else {
            return Err(invalid("Invalid relative native config path"));
        };
        let mut next = open_at(&dir, name, libc::O_RDONLY | libc::O_DIRECTORY, 0);
        if create
            && next
                .as_ref()
                .err()
                .is_some_and(|error| error.kind() == io::ErrorKind::NotFound)
        {
            let name_c = c_name(name)?;
            if unsafe { libc::mkdirat(dir.as_raw_fd(), name_c.as_ptr(), 0o700) } != 0 {
                let e = io::Error::last_os_error();
                if e.kind() != io::ErrorKind::AlreadyExists {
                    return Err(e);
                }
            }
            next = open_at(&dir, name, libc::O_RDONLY | libc::O_DIRECTORY, 0);
        }
        dir = next?;
    }
    Ok(dir)
}

fn read(dir: &File, name: &OsStr) -> io::Result<Option<Vec<u8>>> {
    let file = match open_at(dir, name, libc::O_RDONLY | libc::O_NONBLOCK, 0) {
        Ok(file) => file,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(None),
        Err(e) => return Err(e),
    };
    let metadata = file.metadata()?;
    if !metadata.is_file() || metadata.nlink() != 1 || metadata.len() > LIMIT as u64 {
        return Err(invalid(
            "Native config must be a bounded, private regular file",
        ));
    }
    let mut bytes = Vec::new();
    file.take(LIMIT as u64 + 1).read_to_end(&mut bytes)?;
    if bytes.len() > LIMIT {
        return Err(invalid("Native config exceeds 128 KiB"));
    }
    Ok(Some(bytes))
}

fn fingerprint(raw: Option<&[u8]>) -> String {
    raw.map(|bytes| hex::encode(Sha256::digest(bytes)))
        .unwrap_or_else(|| MISSING.to_owned())
}

#[derive(Debug, Serialize)]
pub(super) struct Snapshot {
    pub(super) path: PathBuf,
    pub(super) text: String,
    pub(super) exists: bool,
    pub(super) fingerprint: String,
}

fn snapshot(
    volume: &Volume,
    path: &Path,
    kind: &Kind,
    bytes: Option<Vec<u8>>,
) -> io::Result<Snapshot> {
    let fingerprint = fingerprint(bytes.as_deref());
    let exists = bytes.is_some();
    let text = bytes
        .map(String::from_utf8)
        .transpose()
        .map_err(|_| invalid("Native config is not UTF-8"))?
        .unwrap_or_else(|| kind.default_contents().to_owned());
    Ok(Snapshot {
        path: volume.visible_root.join(path),
        text,
        exists,
        fingerprint,
    })
}

pub(super) fn inspect(
    volumes: &Volumes,
    kind: &str,
    name: Option<&str>,
    workspace: bool,
) -> io::Result<Snapshot> {
    let kind = Kind::parse(kind)?;
    let (volume, rel) = kind.base(volumes, workspace)?;
    let path = kind.path(&rel, name)?;
    let bytes = match directory(
        &volume.directory,
        path.parent()
            .ok_or_else(|| invalid("Missing config directory"))?,
        false,
    ) {
        Ok(dir) => read(
            &dir,
            path.file_name()
                .ok_or_else(|| invalid("Missing config filename"))?,
        )?,
        Err(e) if e.kind() == io::ErrorKind::NotFound => None,
        Err(e) => return Err(e),
    };
    snapshot(volume, &path, &kind, bytes)
}

// The caller holds the runtime/profile volume lease and serializes editor
// writes. Concurrent native CLI writers do not hold that app lock. Check the
// revision immediately before rename, and require NOREPLACE for a new file.
pub(super) fn save(
    volumes: &Volumes,
    kind: &str,
    name: Option<&str>,
    workspace: bool,
    expected: &str,
    text: &str,
) -> io::Result<Snapshot> {
    if expected != MISSING
        && (expected.len() != 64 || !expected.bytes().all(|byte| byte.is_ascii_hexdigit()))
    {
        return Err(invalid("Native config revision required"));
    }
    let kind = Kind::parse(kind)?;
    kind.validate(text)?;
    let (volume, rel) = kind.base(volumes, workspace)?;
    let path = kind.path(&rel, name)?;
    let dir = directory(
        &volume.directory,
        path.parent()
            .ok_or_else(|| invalid("Missing config directory"))?,
        expected == MISSING,
    )
    .map_err(|e| {
        if e.kind() == io::ErrorKind::NotFound {
            changed()
        } else {
            e
        }
    })?;
    let target = path
        .file_name()
        .ok_or_else(|| invalid("Missing config filename"))?;
    let before = read(&dir, target)?;
    if fingerprint(before.as_deref()) != expected {
        return Err(changed());
    }
    let bytes = text.as_bytes();
    if before.as_deref() == Some(bytes) {
        return snapshot(volume, &path, &kind, before);
    }
    let stage = Stage::new(&dir)?;
    let payload = OsStr::new("config");
    let mut file = open_at(
        &stage.dir,
        payload,
        libc::O_WRONLY | libc::O_CREAT | libc::O_EXCL,
        0o600,
    )?;
    file.write_all(bytes)?;
    file.sync_all()?;
    drop(file);
    if fingerprint(read(&dir, target)?.as_deref()) != expected {
        return Err(changed());
    }
    rename_entry(
        &stage.dir,
        &c_name(payload)?,
        &dir,
        &c_name(target)?,
        before.is_some(),
    )?;
    dir.sync_all()?;
    let after = read(&dir, target)?;
    if after.as_deref() != Some(bytes) {
        return Err(changed());
    }
    snapshot(volume, &path, &kind, after)
}

pub(super) fn list_names(
    volumes: &Volumes,
    kind: &str,
    workspace: bool,
) -> io::Result<Vec<String>> {
    let kind = Kind::parse(kind)?;
    if matches!(kind.shape, Shape::File | Shape::Markdown) {
        return Err(invalid("Not a named native config directory"));
    }
    let (volume, rel) = kind.base(volumes, workspace)?;
    let base = match directory(&volume.directory, &rel, false) {
        Ok(dir) => dir,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(Vec::new()),
        Err(e) => return Err(e),
    };
    let mut names = Vec::new();
    for (index, entry) in fs::read_dir(format!("/proc/self/fd/{}", base.as_raw_fd()))?.enumerate() {
        if index >= MAX_DIRECTORY_ENTRIES {
            return Err(invalid("Native config directory exceeds the scan limit"));
        }
        let name = entry?.file_name();
        let Some(name) = name.to_str() else {
            continue;
        };
        let candidate = if matches!(kind.shape, Shape::NamedMarkdown) {
            let Some(stem) = name.strip_suffix(".md") else {
                continue;
            };
            if !valid_name(stem) {
                continue;
            }
            let file = open_at(
                &base,
                OsStr::new(name),
                libc::O_RDONLY | libc::O_NONBLOCK,
                0,
            )?;
            file.metadata()?.is_file().then_some(stem)
        } else {
            if !valid_name(name) {
                continue;
            }
            let child = match directory(&base, Path::new(name), false) {
                Ok(dir) => dir,
                Err(e)
                    if e.kind() == io::ErrorKind::NotFound
                        || e.raw_os_error() == Some(libc::ENOTDIR) =>
                {
                    continue
                }
                Err(e) => return Err(e),
            };
            let marker = if matches!(kind.shape, Shape::Skill) {
                "SKILL.md"
            } else {
                "agent.md"
            };
            match open_at(
                &child,
                OsStr::new(marker),
                libc::O_RDONLY | libc::O_NONBLOCK,
                0,
            ) {
                Ok(file) => file.metadata()?.is_file().then_some(name),
                Err(e) if e.kind() == io::ErrorKind::NotFound => None,
                Err(e) => return Err(e),
            }
        };
        if let Some(candidate) = candidate {
            if names.len() >= MAX_NAMES {
                return Err(invalid("Too many native configurations"));
            }
            names.push(candidate.to_owned());
        }
    }
    names.sort_by(|a, b| a.encode_utf16().cmp(b.encode_utf16()));
    Ok(names)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::os::unix::fs::symlink;

    fn volumes(root: &Path, profile: &str) -> Volumes {
        let mut scopes = Volumes::new();
        let physical = root.join(profile);
        let visible = Path::new("/opt/agclio/agent-data/profiles").join(profile);
        for (scope, host, guest) in [
            (
                Base::Gemini,
                physical.join("agy-home/.gemini"),
                PathBuf::from("/root/.gemini"),
            ),
            (Base::Dsh, physical.join("dsh"), visible.join("dsh")),
            (Base::Codex, physical.join("codex"), visible.join("codex")),
            (
                Base::Claude,
                physical.join("claude"),
                visible.join("claude"),
            ),
            (
                Base::OpenCodeConfig,
                physical.join("xdg/config"),
                visible.join("xdg/config"),
            ),
            (
                Base::AgentSkills,
                physical.join("runtime-skills/agclio-debian/agents/skills"),
                PathBuf::from("/root/.agents/skills"),
            ),
            (Base::Home, root.join("rootfs/root"), PathBuf::from("/root")),
            (
                Base::Workspace,
                root.join("workspaces/demo"),
                PathBuf::from("/opt/agclio/projects/demo"),
            ),
        ] {
            fs::create_dir_all(&host).unwrap();
            scopes.insert(
                scope,
                Volume {
                    directory: File::open(host).unwrap(),
                    visible_root: guest,
                },
            );
        }
        scopes
    }

    #[test]
    fn respects_observed_workspace_and_mount_boundaries() {
        let temp = tempfile::tempdir().unwrap();
        let scope = volumes(temp.path(), "work");
        let personal = volumes(temp.path(), "personal");
        let codex = save(
            &scope,
            "CODEX_USER_AGENTS",
            None,
            false,
            MISSING,
            "private work\n",
        )
        .unwrap();
        assert_eq!(
            codex.path,
            Path::new("/opt/agclio/agent-data/profiles/work/codex/AGENTS.md")
        );
        assert_eq!(
            inspect(&scope, "CODEX_USER_AGENTS", None, false)
                .unwrap()
                .text,
            "private work\n"
        );
        assert!(
            !inspect(&personal, "CODEX_USER_AGENTS", None, false)
                .unwrap()
                .exists
        );
        let workspace = save(&scope, "AGENTS_MD", None, true, MISSING, "workspace notes").unwrap();
        assert_eq!(
            workspace.path,
            Path::new("/opt/agclio/projects/demo/AGENTS.md")
        );
        assert!(!inspect(&scope, "AGENTS_MD", None, false).unwrap().exists);
        assert!(inspect(&scope, "CODEX_USER_AGENTS", None, true).is_err());
        assert!(inspect(&scope, "CLAUDE_PROJECT_MEMORY", None, false).is_err());
        assert!(inspect(&scope, "RULE", Some("../escape"), false).is_err());
        assert!(inspect(&scope, "MCP", Some("../escape"), false).is_err());
        let mut unavailable = volumes(temp.path(), "work");
        unavailable.remove(&Base::Workspace);
        assert!(inspect(&unavailable, "AGENTS_MD", None, true).is_err());
        unavailable.remove(&Base::Gemini);
        assert!(inspect(&unavailable, "MCP", None, false).is_err());
    }

    #[test]
    fn validates_and_compares_native_config_without_reformatting() {
        let temp = tempfile::tempdir().unwrap();
        let s = volumes(temp.path(), "work");
        let initial = inspect(&s, "MCP", None, false).unwrap();
        assert_eq!(initial.fingerprint, "MISSING");
        assert_eq!(initial.text, "{\n  \"mcpServers\": {}\n}\n");
        assert!(save(
            &s,
            "MCP",
            None,
            false,
            MISSING,
            r#"{"mcpServers":{"bad":"not an object"}}"#
        )
        .is_err());
        let raw = "{ // Keep comments, trailing comma and unknown keys\n\"mcpServers\":{\"foo\":{}}, \"unknown\":5,\n}";
        let saved = save(&s, "MCP", None, false, MISSING, raw).unwrap();
        assert!(saved.exists);
        assert_eq!(saved.text, raw);
        assert!(save(&s, "MCP", None, false, MISSING, "{}").is_err());
        let physical = temp
            .path()
            .join("work/agy-home/.gemini/config/mcp_config.json");
        fs::write(&physical, "{\"external\":true}").unwrap();
        assert!(save(&s, "MCP", None, false, &saved.fingerprint, "{}").is_err());
        assert_eq!(
            fs::read_to_string(&physical).unwrap(),
            "{\"external\":true}"
        );
        let current = inspect(&s, "MCP", None, false).unwrap();
        let after = save(&s, "MCP", None, false, &current.fingerprint, "{}").unwrap();
        assert_eq!(after.text, "{}");
        assert_ne!(after.fingerprint, current.fingerprint);
        assert_eq!(fs::read_dir(physical.parent().unwrap()).unwrap().count(), 1);
    }

    #[test]
    fn names_and_writes_remain_under_pinned_directories() {
        let temp = tempfile::tempdir().unwrap();
        let s = volumes(temp.path(), "work");
        let scope = temp.path().join("work/agy-home/.gemini/config");
        fs::create_dir_all(&scope).unwrap();
        let outside = temp.path().join("outside");
        fs::create_dir(&outside).unwrap();
        symlink(&outside, scope.join("rules")).unwrap();
        assert!(save(&s, "RULE", Some("test"), false, MISSING, "# confidential").is_err());
        assert!(!outside.join("test.md").exists());
        let outside_file = outside.join("foreign");
        fs::write(&outside_file, "not native config").unwrap();
        symlink(&outside_file, scope.join("mcp_config.json")).unwrap();
        assert!(inspect(&s, "MCP", None, false).is_err());
        assert!(save(&s, "MCP", None, false, MISSING, "{}").is_err());
        for name in ["zeta", "日本語 tools", "alpha"] {
            save(
                &s,
                "SHARED_AGENTS_SKILL",
                Some(name),
                false,
                MISSING,
                "# skill",
            )
            .unwrap();
        }
        assert_eq!(
            list_names(&s, "SHARED_AGENTS_SKILL", false).unwrap(),
            ["alpha", "zeta", "日本語 tools"]
        );
        assert!(list_names(&s, "MCP", false).is_err());
    }
    #[test]
    fn guest_plan_preserves_native_schema_and_paths() {
        let plan = GuestPlan::new("CLAUDE_PROJECT_MEMORY", None, true, false).unwrap();
        assert_eq!(plan.base, Base::Workspace);
        assert_eq!(
            plan.relative,
            Path::new(".claude/rules/agclio-project-memory.md")
        );
        let opencode = GuestPlan::new("OPENCODE_USER_JSON", None, false, false).unwrap();
        assert_eq!(opencode.base, Base::OpenCodeConfig);
        assert_eq!(opencode.relative, Path::new("opencode/opencode.json"));
        assert!(opencode.validate("{ bad").is_err());
        assert!(GuestPlan::new("AGENT_DIR_MD", Some("../escape"), true, false).is_err());
        assert_eq!(
            GuestPlan::new("SHARED_AGENTS_SKILL", None, false, true)
                .unwrap()
                .mode,
            "skill"
        );
        assert!(GuestPlan::new("MCP", None, false, true).is_err());
        let mcp = GuestPlan::new("MCP", None, true, false).unwrap();
        let missing = mcp
            .snapshot(PathBuf::from("/workspace/.agents/mcp_config.json"), None)
            .unwrap();
        assert!(!missing.exists);
        assert_eq!(missing.fingerprint, "MISSING");
        assert!(mcp
            .snapshot(
                PathBuf::from("/workspace/.agents/mcp_config.json"),
                Some(vec![0xff])
            )
            .is_err());
        assert_eq!(guest_names("NAME:YWJj\nNAME:YWJj\n").unwrap(), vec!["abc"]);
        assert!(guest_names("bad").is_err());
    }
    // These native paths were formerly asserted by the UI's duplicate path
    // resolver. They now test the only executable kind-to-path mapping.
    #[test]
    fn guest_native_paths_match_editor_contract() {
        let cases = [
            (
                "SKILL",
                Some("review"),
                false,
                Base::Gemini,
                "config/skills/review/SKILL.md",
            ),
            (
                "SKILL",
                Some("review"),
                true,
                Base::Workspace,
                ".agents/skills/review/SKILL.md",
            ),
            ("HOOKS", None, true, Base::Workspace, ".agents/hooks.json"),
            ("AGENTS_MD", None, true, Base::Workspace, "AGENTS.md"),
            (
                "CODEX_PROJECT_OVERRIDE",
                None,
                true,
                Base::Workspace,
                "AGENTS.override.md",
            ),
            (
                "CLAUDE_PROJECT_MD",
                None,
                true,
                Base::Workspace,
                "CLAUDE.md",
            ),
            (
                "CLAUDE_PROJECT_DIR_MD",
                None,
                true,
                Base::Workspace,
                ".claude/CLAUDE.md",
            ),
            (
                "CLAUDE_PROJECT_MEMORY",
                None,
                true,
                Base::Workspace,
                ".claude/rules/agclio-project-memory.md",
            ),
            (
                "AGENT_MD",
                Some("review"),
                false,
                Base::Gemini,
                "config/agents/review.md",
            ),
            (
                "AGENT_DIR_MD",
                Some("review"),
                true,
                Base::Workspace,
                ".agents/agents/review/agent.md",
            ),
            (
                "OPENCODE_USER_JSONC",
                None,
                false,
                Base::OpenCodeConfig,
                "opencode/opencode.jsonc",
            ),
        ];
        for (kind, name, workspace, base, relative) in cases {
            let plan = GuestPlan::new(kind, name, workspace, false).unwrap();
            assert_eq!(plan.base, base);
            assert_eq!(plan.relative, Path::new(relative));
        }
        assert!(GuestPlan::new("SETTINGS", None, true, false).is_err());
    }
}
