use crate::components::{
    extract::{
        clean_slash_path, is_safe_rel_path, unpack_tar_gz, unpack_zip_prefixed,
        validate_aarch64_elf, validate_cli_elf, write_bounded_executable, write_tool_binary,
        MAX_ARCHIVE_ENTRIES, MAX_TOOL_EXPANDED,
    },
    store::{
        entrypoint_for, is_cli_tool, is_valid_segment, is_valid_sha1, is_valid_sha256,
        is_valid_sha512, require_executable, ARM64_MUSL_CLI_TARGET, TOOL_TARGET, X64_CLI_TARGET,
    },
};
use base64::Engine as _;
use flate2::read::GzDecoder;
use quick_xml::{events::Event, Reader as XmlReader};
use regex::Regex;
use reqwest::{redirect::Policy, Client};
use serde::Deserialize;
use std::{
    collections::{HashMap, HashSet},
    fs::{self, File, OpenOptions},
    io::{self, Read, Write},
    os::unix::fs::{symlink, PermissionsExt},
    path::Path,
    time::Duration,
};
use tar::{Archive, EntryType};
use url::Url;
use zip::ZipArchive;

pub const MAX_TOOL_ARCHIVE: u64 = 256 << 20;
pub const MAX_NDK_ARCHIVE: u64 = 1 << 30;
pub const RUST_HOST: &str = "aarch64-unknown-linux-gnu";
pub const ANDROID_BUILD_TAG: &str = "platform-tools-36.0.0";
pub const ANDROID_BUILD_COMMANDS: &[&str] = &["aapt2", "aidl", "zipalign", "split-select"];
pub const SDK_REPOSITORY: &str = "https://dl.google.com/android/repository/";
pub const NDK_REVISION: &str = "28.2.13676358";
pub const NDK_BASE: &str = "ndk/28.2.13676358";
pub const NDK_GUEST_TOOLCHAIN: &str = "ndk/28.2.13676358/toolchains/llvm/prebuilt/linux-aarch64";
pub const NDK_DONOR_PREFIX: &str = "toolchains/llvm/prebuilt/linux-x86_64/";
pub const NDK_HOST_URL: &str = "https://github.com/zhuwanhong/android-sdk-linux-arm64/releases/download/v1.0.0/android-ndk-28.2.13676358-linux-aarch64-ours.tar.gz";
pub const NDK_HOST_SHA: &str = "4c0b810194744c7b542e72a0daf456c0b3eb460b565d83ab032ceb59e5735c39";

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ToolRelease {
    pub version: String,
    pub url: String,
    pub sha: String,
    pub prefix: String,
}

#[derive(Clone, Copy)]
pub struct SdkPackageSpec {
    pub package_id: &'static str,
    pub directory: &'static str,
    pub filename_pattern: &'static str,
    pub java_only: bool,
}

pub fn sdk_package_spec(name: &str) -> Option<SdkPackageSpec> {
    match name {
        "android-ndk-28" => Some(SdkPackageSpec {
            package_id: "ndk;28.2.13676358",
            directory: "ndk/28.2.13676358",
            filename_pattern: r"^android-ndk-r28c-linux\.zip$",
            java_only: true,
        }),
        "android-platform-36" => Some(SdkPackageSpec {
            package_id: "platforms;android-36",
            directory: "platforms/android-36",
            filename_pattern: r"^platform-36_r[0-9]+\.zip$",
            java_only: false,
        }),
        "android-platform-37-1" => Some(SdkPackageSpec {
            package_id: "platforms;android-37.1",
            directory: "platforms/android-37.1",
            filename_pattern: r"^platform-37\.1_r[0-9]+\.zip$",
            java_only: false,
        }),
        "android-java-tools" => Some(SdkPackageSpec {
            package_id: "build-tools;36.0.0",
            directory: "build-tools/36.0.0",
            filename_pattern: r"^build-tools_r36(?:\.0\.0)?_linux\.zip$",
            java_only: true,
        }),
        _ => None,
    }
}

pub fn github_source(name: &str) -> Option<(&'static str, &'static str)> {
    match name {
        "codex" => Some((
            "openai/codex",
            r"^codex-package-aarch64-unknown-linux-musl\.tar\.gz$",
        )),
        "git" => Some((
            "desktop/dugite-native",
            r"^dugite-native-v[0-9.]+-[a-f0-9]+-ubuntu-arm64\.tar\.gz$",
        )),
        "cmake" => Some((
            "Kitware/CMake",
            r"^cmake-[0-9.]+-linux-aarch64\.tar\.gz$",
        )),
        "ninja" => Some(("ninja-build/ninja", r"^ninja-linux-aarch64\.zip$")),
        "gradle" => Some((
            "gradle/gradle-distributions",
            r"^gradle-[0-9.]+-bin\.zip$",
        )),
        "uv" => Some(("astral-sh/uv", r"^uv-aarch64-unknown-linux-gnu\.tar\.gz$")),
        "bun" => Some(("oven-sh/bun", r"^bun-linux-aarch64\.zip$")),
        "python" => Some((
            "astral-sh/python-build-standalone",
            r"^cpython-3\.12\.[0-9]+\+[0-9]+-aarch64-unknown-linux-gnu-install_only_stripped\.tar\.gz$",
        )),
        "java" => Some((
            "adoptium/temurin21-binaries",
            r"^OpenJDK21U-jdk_aarch64_linux_hotspot_[0-9._]+\.tar\.gz$",
        )),
        "rg" => Some((
            "BurntSushi/ripgrep",
            r"^ripgrep-[0-9.]+-aarch64-unknown-linux-gnu\.tar\.gz$",
        )),
        "jq" => Some(("jqlang/jq", r"^jq-linux-arm64$")),
        "fd" => Some((
            "sharkdp/fd",
            r"^fd-v[0-9.]+-aarch64-unknown-linux-gnu\.tar\.gz$",
        )),
        _ => None,
    }
}

pub fn versioned_tool(name: &str) -> bool {
    matches!(name, "node" | "go")
}

pub fn build_http_client() -> Result<Client, String> {
    Client::builder()
        .timeout(Duration::from_secs(20 * 60))
        .user_agent("agclio-local-bridge/1.0")
        .redirect(Policy::custom(|attempt| {
            if attempt.previous().len() >= 10 || attempt.url().scheme() != "https" {
                attempt.error("unsafe redirect")
            } else {
                attempt.follow()
            }
        }))
        .build()
        .map_err(|e| format!("failed to build HTTP client: {e}"))
}

pub async fn tool_text(client: &Client, url: &str) -> Result<String, String> {
    let mut req = client.get(url);
    if url.starts_with("https://api.github.com/") {
        req = req.header("Accept", "application/vnd.github+json");
        if let Some(token) = std::env::var("GITHUB_TOKEN")
            .ok()
            .or_else(|| std::env::var("GH_TOKEN").ok())
            .map(|value| value.trim().to_owned())
            .filter(|value| !value.is_empty())
        {
            req = req.bearer_auth(token);
        }
    }
    let mut resp = req
        .send()
        .await
        .map_err(|e| format!("request failed for {url}: {e}"))?;
    if !resp.status().is_success() {
        return Err(format!("HTTP {}: {url}", resp.status().as_u16()));
    }
    const LIMIT: usize = 8 << 20;
    let mut buf = Vec::new();
    while let Some(chunk) = resp
        .chunk()
        .await
        .map_err(|e| format!("read failed for {url}: {e}"))?
    {
        if buf.len().saturating_add(chunk.len()) > LIMIT {
            return Err("download exceeds limit".to_owned());
        }
        buf.extend_from_slice(&chunk);
    }
    String::from_utf8(buf).map_err(|e| format!("invalid UTF-8 from {url}: {e}"))
}

pub fn node_choices(body: &str) -> Result<Vec<ToolRelease>, String> {
    #[derive(Deserialize)]
    struct NodeVersion {
        version: String,
        lts: serde_json::Value,
        files: Vec<String>,
    }
    let versions: Vec<NodeVersion> =
        serde_json::from_str(body).map_err(|e| format!("invalid Node index JSON: {e}"))?;
    let node_re = Regex::new(r"^v[0-9]+\.[0-9]+\.[0-9]+$").unwrap();
    let mut out = Vec::new();
    let mut seen = HashSet::new();
    for v in versions {
        if !v.lts.is_string() || !node_re.is_match(&v.version) || !seen.insert(v.version.clone()) {
            continue;
        }
        if v.files.iter().any(|f| f == "linux-arm64") {
            let prefix = format!("node-{}-linux-arm64", v.version);
            out.push(ToolRelease {
                url: format!("https://nodejs.org/dist/{}/{prefix}.tar.gz", v.version),
                version: v.version,
                sha: String::new(),
                prefix,
            });
        }
    }
    Ok(out)
}

pub fn go_choices(body: &str) -> Result<Vec<ToolRelease>, String> {
    #[derive(Deserialize)]
    struct GoFile {
        filename: String,
        os: String,
        arch: String,
        kind: String,
        sha256: String,
    }
    #[derive(Deserialize)]
    struct GoVersion {
        version: String,
        stable: bool,
        files: Vec<GoFile>,
    }
    let versions: Vec<GoVersion> =
        serde_json::from_str(body).map_err(|e| format!("invalid Go index JSON: {e}"))?;
    let go_re = Regex::new(r"^go[0-9]+\.[0-9]+(\.[0-9]+)?$").unwrap();
    let mut out = Vec::new();
    let mut seen = HashSet::new();
    for v in versions {
        if !v.stable || !go_re.is_match(&v.version) || !seen.insert(v.version.clone()) {
            continue;
        }
        let expected_file = format!("{}.linux-arm64.tar.gz", v.version);
        if let Some(f) = v.files.into_iter().find(|f| {
            f.os == "linux"
                && f.arch == "arm64"
                && f.kind == "archive"
                && f.filename == expected_file
                && is_valid_sha256(&f.sha256)
        }) {
            out.push(ToolRelease {
                version: v.version,
                url: format!("https://go.dev/dl/{}", f.filename),
                sha: f.sha256,
                prefix: "go".to_owned(),
            });
        }
    }
    Ok(out)
}

pub async fn online_tool_versions(
    client: &Client,
    name: &str,
) -> Result<Vec<ToolRelease>, String> {
    let mut out = match name {
        "node" => {
            let body = tool_text(client, "https://nodejs.org/dist/index.json").await?;
            node_choices(&body)?
        }
        "go" => {
            let body = tool_text(client, "https://go.dev/dl/?mode=json&include=all").await?;
            go_choices(&body)?
        }
        _ => {
            return Err(format!(
                "online version selection is not supported for {name}"
            ))
        }
    };
    if out.is_empty() {
        return Err(format!("no compatible releases for {name}"));
    }
    out.truncate(20);
    Ok(out)
}

pub async fn resolve_tool_version(
    client: &Client,
    name: &str,
    requested: &str,
) -> Result<ToolRelease, String> {
    let choices = online_tool_versions(client, name).await?;
    for mut rel in choices {
        if !requested.is_empty() && rel.version != requested {
            continue;
        }
        if name == "node" {
            let sums_url = format!("https://nodejs.org/dist/{}/SHASUMS256.txt", rel.version);
            let sums = tool_text(client, &sums_url).await?;
            let expected_file = format!("{}.tar.gz", rel.prefix);
            for line in sums.lines() {
                let mut fields = line.split_whitespace();
                if let (Some(sum), Some(file), None) =
                    (fields.next(), fields.next(), fields.next())
                {
                    if file == expected_file && is_valid_sha256(sum) {
                        rel.sha = sum.to_owned();
                        break;
                    }
                }
            }
            if rel.sha.is_empty() {
                return Err("Node checksum missing".to_owned());
            }
        }
        return Ok(rel);
    }
    Err("requested version is not in the compatible release list".to_owned())
}

pub fn parse_github_tool_release(name: &str, repo: &str, pattern: &str, body: &str) -> Result<ToolRelease, String> {
    #[derive(Deserialize)]
    struct GhAsset {
        name: String,
        #[serde(default)]
        digest: String,
        browser_download_url: String,
    }
    #[derive(Deserialize)]
    struct GhRelease {
        tag_name: String,
        assets: Vec<GhAsset>,
    }
    let release: GhRelease =
        serde_json::from_str(body).map_err(|e| format!("invalid GitHub release JSON: {e}"))?;
    if !is_valid_segment(&release.tag_name) {
        return Err("invalid release tag".to_owned());
    }
    let re = Regex::new(pattern).map_err(|e| e.to_string())?;
    let expected_prefix = format!(
        "https://github.com/{}/releases/download/",
        repo.to_ascii_lowercase()
    );
    for a in release.assets {
        let Some(sha) = a.digest.strip_prefix("sha256:") else {
            continue;
        };
        if !re.is_match(&a.name)
            || !is_valid_sha256(sha)
            || !a.browser_download_url.to_ascii_lowercase().starts_with(&expected_prefix)
        {
            continue;
        }
        let mut version = release.tag_name.clone();
        let mut prefix = a.name.strip_suffix(".tar.gz").unwrap_or(&a.name).to_owned();
        match name {
            "python" => {
                if let Some((left, _)) = a.name.split_once("-aarch64-") {
                    version = left.strip_prefix("cpython-").unwrap_or(left).to_owned();
                }
                prefix = "python".to_owned();
            }
            "java" => prefix = release.tag_name.clone(),
            "bun" => prefix = "bun-linux-aarch64".to_owned(),
            "jq" | "ninja" | "git" => prefix = String::new(),
            "gradle" => {
                prefix = a.name.strip_suffix("-bin.zip").unwrap_or(&a.name).to_owned();
            }
            _ => {}
        }
        if !is_valid_segment(&version) {
            return Err("invalid version".to_owned());
        }
        return Ok(ToolRelease {
            version,
            url: a.browser_download_url,
            sha: sha.to_owned(),
            prefix,
        });
    }
    Err(format!("no verified ARM64 asset for {name}"))
}

pub fn github_release_repo(name: &str, target: &str) -> Option<&'static str> {
    match name {
        "codex" => Some("openai/codex"),
        "gh" => Some("cli/cli"),
        "agy" if target == ARM64_MUSL_CLI_TARGET => Some("google-antigravity/antigravity-cli"),
        _ => github_source(name).map(|(repo, _)| repo),
    }
}

/// Resolves the latest release tag via `https://github.com/{repo}/releases/latest` redirect,
/// avoiding GitHub REST API anonymous rate limits (HTTP 403/429) during update checks.
pub async fn github_latest_tag_via_redirect(client: &Client, repo: &str) -> Result<String, String> {
    let url = format!("https://github.com/{repo}/releases/latest");
    let resp = client
        .head(&url)
        .send()
        .await
        .map_err(|e| format!("redirect check failed for {url}: {e}"))?;
    if !resp.status().is_success() {
        return Err(format!("HTTP {}: {url}", resp.status().as_u16()));
    }
    let final_url = resp.url().as_str();
    let tag = final_url
        .rsplit_once("/releases/tag/")
        .map(|(_, tag)| tag.split(['?', '#']).next().unwrap_or(tag))
        .unwrap_or("")
        .trim();
    if tag.is_empty() || !is_valid_segment(tag) {
        return Err(format!("could not resolve release tag from {final_url}"));
    }
    Ok(tag.to_owned())
}

pub async fn github_tool(client: &Client, name: &str) -> Result<ToolRelease, String> {
    let (repo, pattern) =
        github_source(name).ok_or_else(|| format!("unknown tool {name}"))?;
    let url = format!("https://api.github.com/repos/{repo}/releases/latest");
    let body = tool_text(client, &url).await?;
    parse_github_tool_release(name, repo, pattern, &body)
}

fn codex_cli_target(target: &str) -> Result<&'static str, String> {
    match target {
        TOOL_TARGET | ARM64_MUSL_CLI_TARGET => Ok("aarch64-unknown-linux-musl"),
        X64_CLI_TARGET => Ok("x86_64-unknown-linux-musl"),
        _ => Err(format!("unsupported CLI target {target}")),
    }
}

fn opencode_cli_target(target: &str) -> &str {
    #[cfg(target_arch = "x86_64")]
    if target == X64_CLI_TARGET && !std::arch::is_x86_feature_detected!("avx2") {
        return "linux-x64-baseline";
    }
    target
}

pub async fn cli_release(client: &Client, name: &str, target: &str) -> Result<ToolRelease, String> {
    let codex_target = codex_cli_target(target)?;
    match name {
        "agy" if target == ARM64_MUSL_CLI_TARGET => {
            let repo = "google-antigravity/antigravity-cli";
            let body = tool_text(client, &format!("https://api.github.com/repos/{repo}/releases/latest")).await?;
            parse_github_tool_release(name, repo, r"^agy_cli_linux_arm64_musl\.tar\.gz$", &body)
        }
        "agy" => {
            let arch = if target == X64_CLI_TARGET { "amd64" } else { "arm64" };
            let manifest_url = format!("https://antigravity-cli-auto-updater-974169037036.us-central1.run.app/manifests/linux_{arch}.json");
            let raw = tool_text(client, &manifest_url).await?;
            #[derive(Deserialize)]
            struct AgyManifest {
                #[serde(alias = "Version")]
                version: String,
                #[serde(alias = "URL")]
                url: String,
                #[serde(alias = "SHA512")]
                sha512: String,
            }
            let manifest: AgyManifest = serde_json::from_str(&raw)
                .map_err(|e| format!("invalid AGY manifest JSON: {e}"))?;
            let parsed = Url::parse(&manifest.url)
                .map_err(|_| "invalid AGY publisher manifest".to_owned())?;
            if parsed.scheme() != "https"
                || parsed.host_str().is_none()
                || !parsed.username().is_empty()
                || parsed.password().is_some()
                || !is_valid_segment(&manifest.version)
                || !is_valid_sha512(&manifest.sha512)
            {
                return Err("invalid AGY publisher manifest".to_owned());
            }
            Ok(ToolRelease {
                version: manifest.version,
                url: manifest.url,
                sha: format!("sha512:{}", manifest.sha512),
                prefix: String::new(),
            })
        }
        "codex" => {
            let repo = "openai/codex";
            let pattern = format!(r"^codex-package-{}\.tar\.gz$", regex::escape(codex_target));
            let body = tool_text(client, &format!("https://api.github.com/repos/{repo}/releases/latest")).await?;
            parse_github_tool_release(name, repo, &pattern, &body)
        }
        "gh" => {
            let repo = "cli/cli";
            let arch = if target == X64_CLI_TARGET { "amd64" } else { "arm64" };
            let pattern = format!(r"^gh_[0-9.]+_linux_{arch}\.tar\.gz$");
            let body = tool_text(client, &format!("https://api.github.com/repos/{repo}/releases/latest")).await?;
            if let Ok(rel) = parse_github_tool_release(name, repo, &pattern, &body) {
                return Ok(rel);
            }
            gh_release_via_checksums(client, repo, &pattern, &body).await
        }
        "claude" => {
            const BASE: &str = "https://downloads.claude.ai/claude-code-releases";
            let version = tool_text(client, &format!("{BASE}/latest"))
                .await?
                .trim()
                .to_owned();
            if !is_valid_segment(&version) {
                return Err("invalid Claude release".to_owned());
            }
            let raw = tool_text(client, &format!("{BASE}/{version}/manifest.json")).await?;
            #[derive(Deserialize)]
            struct ClaudePlatform {
                checksum: String,
            }
            #[derive(Deserialize)]
            struct ClaudeManifest {
                platforms: HashMap<String, ClaudePlatform>,
            }
            let manifest: ClaudeManifest = serde_json::from_str(&raw)
                .map_err(|e| format!("invalid Claude manifest: {e}"))?;
            let sha = manifest
                .platforms
                .get(target)
                .map(|p| p.checksum.as_str())
                .unwrap_or("");
            if !is_valid_sha256(sha) {
                return Err("missing Claude publisher checksum".to_owned());
            }
            Ok(ToolRelease {
                url: format!("{BASE}/{version}/{target}/claude"),
                version,
                sha: sha.to_owned(),
                prefix: String::new(),
            })
        }
        "opencode" => {
            let raw = tool_text(client, "https://opencode.ai/update/api/latest/cli/npm").await?;
            #[derive(Deserialize, Default)]
            struct OpenCodeMeta {
                #[serde(default)]
                package: String,
            }
            #[derive(Deserialize)]
            struct OpenCodeLatest {
                version: String,
                #[serde(default)]
                package: String,
                #[serde(default)]
                metadata: OpenCodeMeta,
            }
            let latest: OpenCodeLatest = serde_json::from_str(&raw)
                .map_err(|e| format!("invalid OpenCode latest JSON: {e}"))?;
            let mut pkg = if !latest.metadata.package.is_empty() {
                latest.metadata.package
            } else if !latest.package.is_empty() {
                latest.package
            } else {
                "@opencode/cli".to_owned()
            };
            if !is_valid_segment(&latest.version) || pkg != "@opencode/cli" {
                return Err("invalid OpenCode release metadata".to_owned());
            }
            pkg.push('-');
            pkg.push_str(opencode_cli_target(target));
            let encoded_pkg = pkg.replace('/', "%2F");
            let meta_url = format!(
                "https://registry.npmjs.org/{encoded_pkg}/{}",
                latest.version
            );
            let raw = tool_text(client, &meta_url).await?;
            #[derive(Deserialize)]
            struct NpmDist {
                tarball: String,
                integrity: String,
            }
            #[derive(Deserialize)]
            struct NpmMeta {
                dist: NpmDist,
            }
            let meta: NpmMeta = serde_json::from_str(&raw)
                .map_err(|e| format!("invalid npm metadata JSON: {e}"))?;
            let Some(b64) = meta.dist.integrity.strip_prefix("sha512-") else {
                return Err("missing verified OpenCode release".to_owned());
            };
            let digest = base64::engine::general_purpose::STANDARD
                .decode(b64)
                .map_err(|_| "missing verified OpenCode release".to_owned())?;
            if digest.len() != 64 || !meta.dist.tarball.starts_with("https://registry.npmjs.org/") {
                return Err("missing verified OpenCode release".to_owned());
            }
            Ok(ToolRelease {
                version: latest.version,
                url: meta.dist.tarball,
                sha: format!("sha512:{}", hex::encode(digest)),
                prefix: String::new(),
            })
        }
        _ => Err(format!("unknown CLI {name}")),
    }
}

async fn gh_release_via_checksums(
    client: &Client,
    repo: &str,
    pattern: &str,
    body: &str,
) -> Result<ToolRelease, String> {
    #[derive(Deserialize)]
    struct GhAsset {
        name: String,
        browser_download_url: String,
    }
    #[derive(Deserialize)]
    struct GhRelease {
        tag_name: String,
        assets: Vec<GhAsset>,
    }
    let release: GhRelease =
        serde_json::from_str(body).map_err(|e| format!("invalid GitHub release JSON: {e}"))?;
    if !is_valid_segment(&release.tag_name) {
        return Err("invalid release tag".to_owned());
    }
    let re = Regex::new(pattern).map_err(|e| e.to_string())?;
    let expected_prefix = format!(
        "https://github.com/{}/releases/download/",
        repo.to_ascii_lowercase()
    );
    let version_num = release.tag_name.strip_prefix('v').unwrap_or(&release.tag_name);
    let checksum_name = format!("gh_{version_num}_checksums.txt");
    let archive_asset = release
        .assets
        .iter()
        .find(|a| {
            re.is_match(&a.name)
                && a.browser_download_url
                    .to_ascii_lowercase()
                    .starts_with(&expected_prefix)
        })
        .ok_or_else(|| "no matching GitHub CLI archive asset".to_owned())?;
    let checksum_asset = release
        .assets
        .iter()
        .find(|a| {
            a.name == checksum_name
                && a.browser_download_url
                    .to_ascii_lowercase()
                    .starts_with(&expected_prefix)
        })
        .ok_or_else(|| format!("missing {checksum_name} in GitHub CLI release"))?;
    let checksums = tool_text(client, &checksum_asset.browser_download_url).await?;
    let sha = checksums
        .lines()
        .find_map(|line| {
            let mut parts = line.split_whitespace();
            let digest = parts.next()?.to_ascii_lowercase();
            let file = parts.next()?;
            (file == archive_asset.name && is_valid_sha256(&digest)).then_some(digest)
        })
        .ok_or_else(|| format!("missing checksum for {}", archive_asset.name))?;
    let url = archive_asset.browser_download_url.clone();
    let prefix = archive_asset
        .name
        .strip_suffix(".tar.gz")
        .unwrap_or(&archive_asset.name)
        .to_owned();
    Ok(ToolRelease {
        version: release.tag_name,
        url,
        sha,
        prefix,
    })
}

/// The same standalone package contract applies to downloaded and locally captured Codex.
pub(super) fn require_codex_package(root: &Path, expected_version: Option<&str>, expected_target: &str) -> io::Result<()> {
    #[derive(Deserialize)]
    struct CodexMeta {
        #[serde(alias = "Version")]
        version: String,
        #[serde(alias = "Target")]
        target: String,
        #[serde(alias = "Entrypoint")]
        entrypoint: String,
    }
    let manifest = root.join("codex-package.json");
    let info = fs::symlink_metadata(&manifest)?;
    if !info.is_file() || !(1..=64 * 1024).contains(&info.len()) {
        return Err(io::Error::new(io::ErrorKind::InvalidData, "invalid Codex standalone package metadata"));
    }
    let raw = fs::read(manifest)?;
    let metadata: CodexMeta = serde_json::from_slice(&raw)
        .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))?;
    if !is_valid_segment(&metadata.version)
        || expected_version.is_some_and(|v| metadata.version != v.strip_prefix("rust-v").unwrap_or(v))
        || metadata.target != expected_target
        || metadata.entrypoint != "bin/codex"
    {
        return Err(io::Error::new(io::ErrorKind::InvalidData, "invalid Codex standalone package metadata"));
    }
    for entry in ["bin/codex", "codex-path/rg", "codex-resources/bwrap"] {
        let path = root.join(entry);
        require_executable(&path)?;
        if fs::metadata(&path)?.len() == 0 {
            return Err(io::Error::new(io::ErrorKind::InvalidData, "empty Codex package resource"));
        }
    }
    Ok(())
}

pub fn extract_cli(name: &str, rel: &ToolRelease, archive: &Path, stage: &Path, target: &str) -> io::Result<()> {
    match name {
        "codex" => {
            unpack_tar_gz(archive, stage, "")?;
            require_codex_package(stage, Some(&rel.version), codex_cli_target(target).map_err(io::Error::other)?)?;
        }
        "claude" => {
            let mut input = File::open(archive)?;
            write_bounded_executable(&mut input, &stage.join(name), MAX_TOOL_EXPANDED)?;
        }
        "opencode" | "agy" | "gh" => {
            let expected_entry = match name {
                "agy" => "antigravity".to_owned(),
                "gh" => {
                    if rel.prefix.is_empty() {
                        "bin/gh".to_owned()
                    } else {
                        format!("{}/bin/gh", rel.prefix)
                    }
                }
                _ => "package/bin/opencode".to_owned(),
            };
            let file = File::open(archive)?;
            let gz = GzDecoder::new(file);
            let mut tar = Archive::new(gz);
            let mut found = false;
            for entry_res in tar.entries()? {
                let mut entry = entry_res?;
                let raw_name = entry.path()?.to_string_lossy().into_owned();
                let trimmed = raw_name.strip_prefix("./").unwrap_or(&raw_name);
                if trimmed != expected_entry.as_str() {
                    continue;
                }
                let size = entry.header().size()?;
                if found
                    || entry.header().entry_type() != EntryType::Regular
                    || size == 0
                    || size > MAX_TOOL_EXPANDED
                {
                    return Err(io::Error::new(
                        io::ErrorKind::InvalidData,
                        format!("invalid {name} executable"),
                    ));
                }
                write_bounded_executable(&mut entry, &stage.join(name), size)?;
                found = true;
            }
            if !found {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidData,
                    format!("missing {name} executable"),
                ));
            }
        }
        _ => {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("unknown CLI {name}"),
            ))
        }
    }
    validate_cli_elf(&stage.join(entrypoint_for(name)), target)
}

pub fn stable_rust_version(manifest: &str) -> Result<String, String> {
    let re = Regex::new(r"^([0-9]+\.[0-9]+\.[0-9]+)($| )").unwrap();
    let mut in_rust = false;
    for raw_line in manifest.lines() {
        let line = raw_line.trim();
        if line.starts_with('[') {
            in_rust = line == "[pkg.rust]";
            continue;
        }
        if !in_rust {
            continue;
        }
        if let Some((k, v)) = line.split_once('=') {
            if k.trim() != "version" {
                continue;
            }
            let val = v.trim();
            if val.len() >= 2 && val.starts_with('"') && val.ends_with('"') {
                let inner = &val[1..val.len() - 1];
                if let Some(caps) = re.captures(inner) {
                    return Ok(caps[1].to_owned());
                }
            }
            break;
        }
    }
    Err("official stable Rust version not found".to_owned())
}

pub async fn rust_releases(client: &Client) -> Result<Vec<ToolRelease>, String> {
    const BASE: &str = "https://static.rust-lang.org/dist/";
    let manifest = tool_text(client, &format!("{BASE}channel-rust-stable.toml")).await?;
    let version = stable_rust_version(&manifest)?;
    let mut releases = Vec::new();
    for component in ["rustc", "cargo", "rust-std"] {
        let prefix = format!("{component}-{version}-{RUST_HOST}");
        let file = format!("{prefix}.tar.gz");
        let body = tool_text(client, &format!("{BASE}{file}.sha256")).await?;
        let mut fields = body.split_whitespace();
        let sum = fields.next().unwrap_or("");
        if !is_valid_sha256(sum) {
            return Err(format!("Rust checksum missing for {component}"));
        }
        if let Some(fname) = fields.next() {
            if fname.strip_prefix('*').unwrap_or(fname) != file {
                return Err("Rust checksum filename mismatch".to_owned());
            }
        }
        releases.push(ToolRelease {
            version: version.clone(),
            url: format!("{BASE}{file}"),
            sha: sum.to_owned(),
            prefix,
        });
    }
    Ok(releases)
}

pub fn extract_rust(rel: &ToolRelease, archive: &Path, stage: &Path) -> io::Result<()> {
    let mut component = "";
    for name in ["rustc", "cargo", "rust-std"] {
        if rel.prefix == format!("{name}-{}-{RUST_HOST}", rel.version) {
            component = name;
            break;
        }
    }
    if component.is_empty() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "unexpected Rust archive",
        ));
    }
    let dir_name = if component == "rust-std" {
        format!("rust-std-{RUST_HOST}")
    } else {
        component.to_owned()
    };
    let temp = stage.join(format!(".rust-payload-{component}"));
    fs::create_dir_all(&temp)?;
    let result = (|| -> io::Result<()> {
        unpack_tar_gz(archive, &temp, &rel.prefix)?;
        let payload = temp.join(&dir_name);
        let meta = fs::symlink_metadata(&payload)?;
        if !meta.file_type().is_dir() {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                format!("missing Rust component {dir_name}"),
            ));
        }
        merge_rust_payload(&payload, stage)
    })();
    let _ = fs::remove_dir_all(&temp);
    result
}

fn merge_rust_payload(src: &Path, dst: &Path) -> io::Result<()> {
    for entry in fs::read_dir(src)? {
        let entry = entry?;
        let name = entry.file_name().to_string_lossy().into_owned();
        if name == "manifest.in" {
            continue;
        }
        if name == ".agclio-source-sha256" {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "reserved Rust entry",
            ));
        }
        let from = entry.path();
        let to = dst.join(&name);
        let src_meta = fs::symlink_metadata(&from)?;
        if src_meta.file_type().is_dir() {
            match fs::symlink_metadata(&to) {
                Ok(m) if m.file_type().is_dir() => {}
                Ok(_) => {
                    return Err(io::Error::new(
                        io::ErrorKind::AlreadyExists,
                        format!("Rust directory collision: {}", to.display()),
                    ))
                }
                Err(e) if e.kind() == io::ErrorKind::NotFound => {
                    fs::create_dir(&to)?;
                    let _ = fs::set_permissions(&to, fs::Permissions::from_mode(0o700));
                }
                Err(e) => return Err(e),
            }
            merge_rust_payload(&from, &to)?;
        } else {
            if fs::symlink_metadata(&to).is_ok() {
                return Err(io::Error::new(
                    io::ErrorKind::AlreadyExists,
                    format!("Rust file collision: {}", to.display()),
                ));
            }
            fs::rename(&from, &to)?;
        }
    }
    Ok(())
}

const CODEX_ACP_LAUNCHER: &str = r#"#!/bin/sh
set -e
if [ -z "${CODEX_PATH:-}" ]; then
    CODEX_PATH=$(command -v codex) || { echo "Install a compatible Codex CLI first." >&2; exit 127; }
    export CODEX_PATH
fi
if ! command -v node >/dev/null 2>&1; then
    echo "Install shared Node.js or a compatible guest Node.js first." >&2
    exit 127
fi
base=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
exec node "$base/lib/index.mjs" "$@"
"#;

pub async fn codex_acp_release(client: &Client) -> Result<ToolRelease, String> {
    let raw = tool_text(
        client,
        "https://registry.npmjs.org/@agentclientprotocol%2fcodex-acp/latest",
    )
    .await?;
    #[derive(Deserialize)]
    struct Dist {
        tarball: String,
        integrity: String,
    }
    #[derive(Deserialize)]
    struct Meta {
        name: String,
        version: String,
        dist: Dist,
    }
    let meta: Meta =
        serde_json::from_str(&raw).map_err(|e| format!("invalid Codex ACP JSON: {e}"))?;
    if meta.name != "@agentclientprotocol/codex-acp"
        || !is_valid_segment(&meta.version)
        || !meta
            .dist
            .tarball
            .starts_with("https://registry.npmjs.org/@agentclientprotocol/codex-acp/-/")
        || !meta.dist.integrity.starts_with("sha512-")
    {
        return Err("invalid Codex ACP package metadata".to_owned());
    }
    let digest = base64::engine::general_purpose::STANDARD
        .decode(meta.dist.integrity.trim_start_matches("sha512-"))
        .map_err(|_| "invalid Codex ACP integrity".to_owned())?;
    if digest.len() != 64 {
        return Err("invalid Codex ACP integrity".to_owned());
    }
    Ok(ToolRelease {
        version: meta.version,
        url: meta.dist.tarball,
        sha: format!("sha512:{}", hex::encode(digest)),
        prefix: String::new(),
    })
}

pub fn extract_codex_acp(rel: &ToolRelease, archive: &Path, stage: &Path) -> io::Result<()> {
    let file = File::open(archive)?;
    let gz = GzDecoder::new(file);
    let mut tar = Archive::new(gz);
    fs::create_dir_all(stage.join("lib"))?;
    let mut seen = HashSet::new();
    #[derive(Deserialize, Default)]
    struct PkgManifest {
        #[serde(default)]
        name: String,
        #[serde(default)]
        version: String,
        #[serde(default, rename = "type")]
        pkg_type: String,
        #[serde(default)]
        bin: HashMap<String, String>,
        #[serde(default)]
        dependencies: HashMap<String, String>,
    }
    let mut manifest = PkgManifest::default();

    for entry_res in tar.entries()? {
        let mut entry = entry_res?;
        let name = entry.path()?.to_string_lossy().into_owned();
        if !matches!(
            name.as_str(),
            "package/dist/index.js" | "package/package.json" | "package/LICENSE"
        ) {
            continue;
        }
        let size = entry.header().size()?;
        if !seen.insert(name.clone())
            || entry.header().entry_type() != EntryType::Regular
            || size == 0
            || size > (64 << 20)
        {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "invalid Codex ACP entry",
            ));
        }
        if name == "package/package.json" {
            if size > (1 << 20) {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidData,
                    "invalid Codex ACP manifest size",
                ));
            }
            let mut raw = Vec::new();
            entry.read_to_end(&mut raw)?;
            manifest = serde_json::from_slice(&raw)
                .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))?;
            continue;
        }
        let dest = if name == "package/LICENSE" {
            stage.join("LICENSE")
        } else {
            stage.join("lib").join("index.mjs")
        };
        let mut out = OpenOptions::new()
            .create_new(true)
            .write(true)
            .open(&dest)?;
        fs::set_permissions(&dest, fs::Permissions::from_mode(0o600))?;
        let n = io::copy(&mut entry, &mut out)?;
        out.flush()?;
        if n != size {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "incomplete adapter bundle",
            ));
        }
    }
    let codex_dep = manifest
        .dependencies
        .get("@openai/codex")
        .map(String::as_str)
        .unwrap_or("");
    if !seen.contains("package/dist/index.js")
        || manifest.name != "@agentclientprotocol/codex-acp"
        || manifest.version != rel.version
        || manifest.pkg_type != "module"
        || manifest.bin.get("codex-acp").map(String::as_str) != Some("dist/index.js")
        || codex_dep.is_empty()
    {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "unsupported Codex ACP package layout",
        ));
    }
    fs::create_dir_all(stage.join("bin"))?;
    fs::write(
        stage.join("lib").join("codex-version"),
        format!("{codex_dep}\n"),
    )?;
    let launcher = stage.join("bin").join("codex-acp");
    fs::write(&launcher, CODEX_ACP_LAUNCHER)?;
    fs::set_permissions(&launcher, fs::Permissions::from_mode(0o700))?;
    Ok(())
}

pub fn parse_android_build_releases(body: &str) -> Result<Vec<ToolRelease>, String> {
    const PREFIX: &str = "https://github.com/commit451/android-arm-build-tools/releases/download/";
    #[derive(Deserialize)]
    struct GhAsset {
        name: String,
        #[serde(default)]
        digest: String,
        browser_download_url: String,
    }
    #[derive(Deserialize)]
    struct GhRelease {
        tag_name: String,
        assets: Vec<GhAsset>,
    }
    let release: GhRelease = serde_json::from_str(body)
        .map_err(|e| format!("invalid Android build tools JSON: {e}"))?;
    if release.tag_name != ANDROID_BUILD_TAG {
        return Err("invalid Android build tools release".to_owned());
    }
    let expected_prefix = format!("{PREFIX}{}/", release.tag_name.to_ascii_lowercase());
    let mut results = Vec::new();
    for &command in ANDROID_BUILD_COMMANDS {
        let mut found = false;
        for a in &release.assets {
            if a.name != command {
                continue;
            }
            let Some(sha) = a.digest.strip_prefix("sha256:") else {
                return Err(format!("unverified Android tool {command}"));
            };
            if !is_valid_sha256(sha)
                || !a
                    .browser_download_url
                    .to_ascii_lowercase()
                    .starts_with(&expected_prefix)
            {
                return Err(format!("unverified Android tool {command}"));
            }
            results.push(ToolRelease {
                version: release.tag_name.clone(),
                url: a.browser_download_url.clone(),
                sha: sha.to_owned(),
                prefix: command.to_owned(),
            });
            found = true;
            break;
        }
        if !found {
            return Err(format!("missing ARM64 Android tool {command}"));
        }
    }
    Ok(results)
}

pub async fn android_build_releases(client: &Client) -> Result<Vec<ToolRelease>, String> {
    let url = format!(
        "https://api.github.com/repos/Commit451/android-arm-build-tools/releases/tags/{ANDROID_BUILD_TAG}"
    );
    let body = tool_text(client, &url).await?;
    parse_android_build_releases(&body)
}

pub fn parse_google_sdk_release(body: &str, spec: SdkPackageSpec) -> Result<ToolRelease, String> {
    let mut reader = XmlReader::from_str(body);
    reader.config_mut().trim_text(true);
    let file_re = Regex::new(spec.filename_pattern).map_err(|e| e.to_string())?;
    let limit = if spec.package_id.starts_with("ndk;") {
        MAX_NDK_ARCHIVE
    } else {
        MAX_TOOL_ARCHIVE
    };

    let mut in_matching_pkg = false;
    let mut license_ok = false;
    let mut channel_ok = false;
    let mut in_archive = false;
    let mut in_complete = false;
    let mut host_os = String::new();
    let mut host_arch = String::new();
    let mut url_str = String::new();
    let mut size: u64 = 0;
    let mut checksum_type = String::new();
    let mut checksum_val = String::new();
    let mut current_tag = String::new();

    let mut buf = Vec::new();
    loop {
        match reader.read_event_into(&mut buf) {
            Ok(Event::Start(e)) => {
                let tag = String::from_utf8_lossy(e.local_name().as_ref()).into_owned();
                if tag == "remotePackage" {
                    in_matching_pkg = e
                        .attributes()
                        .flatten()
                        .any(|a| a.key.as_ref() == b"path" && a.value.as_ref() == spec.package_id.as_bytes());
                    license_ok = false;
                    channel_ok = false;
                } else if in_matching_pkg {
                    if tag == "uses-license" {
                        if e.attributes()
                            .flatten()
                            .any(|a| a.key.as_ref() == b"ref" && a.value.as_ref() == b"android-sdk-license")
                        {
                            license_ok = true;
                        }
                    } else if tag == "channelRef" {
                        if e.attributes()
                            .flatten()
                            .any(|a| a.key.as_ref() == b"ref" && a.value.as_ref() == b"channel-0")
                        {
                            channel_ok = true;
                        }
                    } else if tag == "archive" {
                        in_archive = true;
                        host_os.clear();
                        host_arch.clear();
                        url_str.clear();
                        size = 0;
                        checksum_type.clear();
                        checksum_val.clear();
                    } else if in_archive && tag == "complete" {
                        in_complete = true;
                    } else if in_complete && tag == "checksum" {
                        for a in e.attributes().flatten() {
                            if a.key.as_ref() == b"type" {
                                checksum_type = String::from_utf8_lossy(&a.value).into_owned();
                            }
                        }
                    }
                    current_tag = tag;
                }
            }
            Ok(Event::Empty(e)) if in_matching_pkg => {
                let tag = String::from_utf8_lossy(e.local_name().as_ref()).into_owned();
                if tag == "uses-license"
                    && e.attributes()
                        .flatten()
                        .any(|a| a.key.as_ref() == b"ref" && a.value.as_ref() == b"android-sdk-license")
                {
                    license_ok = true;
                } else if tag == "channelRef"
                    && e.attributes()
                        .flatten()
                        .any(|a| a.key.as_ref() == b"ref" && a.value.as_ref() == b"channel-0")
                {
                    channel_ok = true;
                }
            }
            Ok(Event::Text(e)) if in_matching_pkg && in_archive => {
                let text = e.unescape().map(|s| s.into_owned()).unwrap_or_default();
                match current_tag.as_str() {
                    "host-os" => host_os = text,
                    "host-arch" => host_arch = text,
                    "url" if in_complete => url_str = text,
                    "size" if in_complete => size = text.trim().parse().unwrap_or(0),
                    "checksum" if in_complete => checksum_val = text.trim().to_owned(),
                    _ => {}
                }
            }
            Ok(Event::End(e)) => {
                let tag = String::from_utf8_lossy(e.local_name().as_ref()).into_owned();
                if tag == "complete" {
                    in_complete = false;
                } else if tag == "archive" && in_matching_pkg {
                    in_archive = false;
                    let host_ok = if spec.java_only {
                        host_os == "linux"
                            && (host_arch.is_empty() || host_arch == "x64" || host_arch == "x86_64")
                    } else {
                        host_os.is_empty() && host_arch.is_empty()
                    };
                    if license_ok
                        && channel_ok
                        && host_ok
                        && file_re.is_match(&url_str)
                        && size > 0
                        && size <= limit
                        && checksum_type == "sha1"
                        && is_valid_sha1(&checksum_val)
                    {
                        let base_ver = url_str.strip_suffix(".zip").unwrap_or(&url_str);
                        let version = format!("{base_ver}-{}", &checksum_val[..12]);
                        return Ok(ToolRelease {
                            version,
                            url: format!("{SDK_REPOSITORY}{url_str}"),
                            sha: format!("sha1:{checksum_val}"),
                            prefix: String::new(),
                        });
                    }
                } else if tag == "remotePackage" {
                    in_matching_pkg = false;
                }
                current_tag.clear();
            }
            Ok(Event::Eof) => break,
            Err(e) => return Err(format!("invalid Google SDK XML: {e}")),
            _ => {}
        }
        buf.clear();
    }
    Err(format!(
        "no verified stable Google SDK package for {}",
        spec.package_id
    ))
}

pub async fn google_sdk_release(client: &Client, name: &str) -> Result<ToolRelease, String> {
    let spec = sdk_package_spec(name).ok_or_else(|| format!("unknown SDK package {name}"))?;
    let body = tool_text(client, &format!("{SDK_REPOSITORY}repository2-3.xml")).await?;
    parse_google_sdk_release(&body, spec)
}

pub fn extract_sdk(spec: SdkPackageSpec, archive: &Path, stage: &Path) -> io::Result<()> {
    let file = File::open(archive)?;
    let mut zip = ZipArchive::new(file)
        .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))?;
    if zip.len() > MAX_ARCHIVE_ENTRIES {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "SDK archive entry limit",
        ));
    }
    let sentinel = if spec.java_only {
        "lib/d8.jar"
    } else {
        "android.jar"
    };
    let suffix = format!("/{sentinel}");
    let mut prefix = String::new();
    for i in 0..zip.len() {
        let entry = zip
            .by_index(i)
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))?;
        if entry.is_dir() {
            continue;
        }
        if let Some(root) = entry.name().strip_suffix(&suffix) {
            if root.is_empty()
                || root.contains('/')
                || root == "."
                || root == ".."
                || root.contains('\\')
            {
                continue;
            }
            if !prefix.is_empty() && prefix != root {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidData,
                    "ambiguous SDK archive root",
                ));
            }
            prefix = root.to_owned();
        }
    }
    if prefix.is_empty() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "SDK package sentinel missing",
        ));
    }
    let dest_root = stage.join(spec.directory);
    fs::create_dir_all(&dest_root)?;
    if !spec.java_only {
        return unpack_zip_prefixed(zip, &dest_root, &prefix);
    }

    let allowed: HashSet<&str> = [
        "d8",
        "apksigner",
        "lib/d8.jar",
        "lib/apksigner.jar",
        "core-lambda-stubs.jar",
        "NOTICE.txt",
        "source.properties",
    ]
    .into_iter()
    .collect();
    let expected_prefix = format!("{prefix}/");
    let mut seen = HashSet::new();
    let mut total: u64 = 0;

    for i in 0..zip.len() {
        let mut entry = zip
            .by_index(i)
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))?;
        let name = entry.name().to_owned();
        let Some(rel) = name.strip_prefix(&expected_prefix) else {
            continue;
        };
        if !allowed.contains(rel) {
            continue;
        }
        let size = entry.size();
        if !seen.insert(rel.to_owned())
            || !is_safe_rel_path(rel)
            || entry.is_dir()
            || size > MAX_TOOL_EXPANDED.saturating_sub(total)
        {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "invalid SDK Java entry",
            ));
        }
        total += size;
        let dest = dest_root.join(rel);
        if let Some(parent) = dest.parent() {
            fs::create_dir_all(parent)?;
        }
        let mode = if rel == "d8" || rel == "apksigner" {
            0o700
        } else {
            0o600
        };
        let mut out = OpenOptions::new()
            .create_new(true)
            .write(true)
            .open(&dest)?;
        fs::set_permissions(&dest, fs::Permissions::from_mode(mode))?;
        let n = io::copy(&mut entry.by_ref().take(size + 1), &mut out)?;
        out.flush()?;
        if n != size {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                format!("SDK Java entry size mismatch: {n}"),
            ));
        }
    }
    for req in [
        "d8",
        "apksigner",
        "lib/d8.jar",
        "lib/apksigner.jar",
        "core-lambda-stubs.jar",
    ] {
        if !seen.contains(req) {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                format!("SDK Java resource missing: {req}"),
            ));
        }
    }
    Ok(())
}

pub async fn ndk_releases(client: &Client) -> Result<Vec<ToolRelease>, String> {
    let mut donor = google_sdk_release(client, "android-ndk-28").await?;
    let sha1_hex = donor.sha.strip_prefix("sha1:").unwrap_or(&donor.sha);
    let version = format!("{NDK_REVISION}-v1.0.0-build2-{}", &sha1_hex[..12]);
    donor.version = version.clone();
    donor.prefix = "ndk-official".to_owned();
    Ok(vec![
        ToolRelease {
            version,
            url: NDK_HOST_URL.to_owned(),
            sha: NDK_HOST_SHA.to_owned(),
            prefix: "ndk-arm64".to_owned(),
        },
        donor,
    ])
}

pub fn extract_ndk_part(rel: &ToolRelease, archive: &Path, stage: &Path) -> io::Result<()> {
    match rel.prefix.as_str() {
        "ndk-arm64" => unpack_tar_gz(archive, stage, ""),
        "ndk-official" => extract_ndk_donor(archive, stage),
        _ => Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "unexpected NDK package",
        )),
    }
}

pub fn ndk_donor_destination(raw: &str) -> Option<String> {
    let name = raw.trim_end_matches('/');
    let rel = name.strip_prefix("android-ndk-r28c/")?;
    if rel.is_empty()
        || clean_slash_path(rel) != rel
        || rel.contains('\\')
        || rel.starts_with('/')
    {
        return None;
    }
    if matches!(rel, "source.properties" | "NOTICE" | "NOTICE.toolchain" | "ndk-build" | "meta" | "build" | "sources")
        || rel.starts_with("meta/")
        || rel.starts_with("build/")
        || rel.starts_with("sources/")
    {
        return Some(format!("{NDK_BASE}/{rel}"));
    }
    let payload = rel.strip_prefix(NDK_DONOR_PREFIX)?;
    if payload == "sysroot"
        || payload == "lib/clang"
        || payload.starts_with("sysroot/")
        || payload.starts_with("lib/clang/")
    {
        return Some(format!("{NDK_GUEST_TOOLCHAIN}/{payload}"));
    }
    None
}

fn ndk_safe_parent(stage: &Path, relative: &str) -> io::Result<()> {
    let parent = match relative.rfind('/') {
        Some(idx) => &relative[..idx],
        None => return Ok(()),
    };
    let mut cur = stage.to_path_buf();
    for part in parent.split('/') {
        if part.is_empty() || part == "." {
            continue;
        }
        cur.push(part);
        match fs::symlink_metadata(&cur) {
            Ok(m) if m.file_type().is_dir() => {}
            Ok(_) => {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidData,
                    format!("unsafe NDK parent {}", cur.display()),
                ))
            }
            Err(e) if e.kind() == io::ErrorKind::NotFound => {
                fs::create_dir(&cur)?;
                let _ = fs::set_permissions(&cur, fs::Permissions::from_mode(0o700));
            }
            Err(e) => return Err(e),
        }
    }
    Ok(())
}

fn extract_ndk_donor(archive: &Path, stage: &Path) -> io::Result<()> {
    let file = File::open(archive)?;
    let mut zip = ZipArchive::new(file)
        .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))?;
    if zip.len() > MAX_ARCHIVE_ENTRIES {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "NDK archive entry limit",
        ));
    }
    let mut links = Vec::new();
    let mut seen = HashSet::new();
    let mut total: u64 = 0;

    for i in 0..zip.len() {
        let mut entry = zip
            .by_index(i)
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))?;
        let raw_name = entry.name().to_owned();
        let Some(rel) = ndk_donor_destination(&raw_name) else {
            continue;
        };
        if !seen.insert(rel.clone()) {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                format!("duplicate NDK entry {rel}"),
            ));
        }
        ndk_safe_parent(stage, &rel)?;
        let dest = stage.join(&rel);
        if raw_name.ends_with('/') || entry.is_dir() {
            match fs::symlink_metadata(&dest) {
                Ok(m) if m.file_type().is_dir() => {}
                Ok(_) => {
                    return Err(io::Error::new(
                        io::ErrorKind::AlreadyExists,
                        "NDK directory collision",
                    ))
                }
                Err(e) if e.kind() == io::ErrorKind::NotFound => {
                    fs::create_dir(&dest)?;
                    let _ = fs::set_permissions(&dest, fs::Permissions::from_mode(0o700));
                }
                Err(e) => return Err(e),
            }
            continue;
        }
        let unix_mode = entry.unix_mode().unwrap_or(0o600);
        if (unix_mode & 0o170000) == 0o120000 {
            if entry.size() > 4096 {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidData,
                    "NDK link too long",
                ));
            }
            let mut target = String::new();
            entry.take(4097).read_to_string(&mut target)?;
            let rel_dir = Path::new(&rel)
                .parent()
                .map(|p| p.to_string_lossy().into_owned())
                .unwrap_or_default();
            let resolved = clean_slash_path(&format!("{rel_dir}/{target}"));
            if target.is_empty()
                || target.starts_with('/')
                || target.contains('\\')
                || !resolved.starts_with(&format!("{NDK_BASE}/"))
            {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidData,
                    format!("unsafe NDK link {rel}"),
                ));
            }
            links.push((dest, target));
            continue;
        }
        let size = entry.size();
        if size > MAX_TOOL_EXPANDED.saturating_sub(total) {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "invalid or oversized NDK entry",
            ));
        }
        total += size;
        let is_script =
            rel == format!("{NDK_BASE}/ndk-build") || rel.starts_with(&format!("{NDK_BASE}/build/"));
        let mode = if is_script && ((unix_mode & 0o111) != 0 || rel == format!("{NDK_BASE}/ndk-build"))
        {
            0o700
        } else {
            0o600
        };
        let mut out = OpenOptions::new()
            .create_new(true)
            .write(true)
            .open(&dest)?;
        fs::set_permissions(&dest, fs::Permissions::from_mode(mode))?;
        let n = io::copy(&mut entry.by_ref().take(size + 1), &mut out)?;
        out.flush()?;
        drop(out);
        if n != size {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "NDK entry size mismatch",
            ));
        }
        if is_script {
            let mut check = File::open(&dest)?;
            let mut magic = [0u8; 4];
            if check.read(&mut magic)? == 4 && &magic == b"\x7fELF" {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidData,
                    "unexpected host ELF in NDK build scripts",
                ));
            }
        }
    }
    for (dest, target) in links {
        symlink(&target, &dest)?;
    }
    Ok(())
}

fn edit_ndk_file(root: &Path, relative: &str, edits: &[(&str, &str)]) -> io::Result<()> {
    let filename = root.join(relative);
    let meta = fs::symlink_metadata(&filename)?;
    if !meta.file_type().is_file() || meta.len() > (4 << 20) {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            format!("invalid NDK build script {relative}"),
        ));
    }
    let mut body = fs::read_to_string(&filename)?;
    for &(old, replacement) in edits {
        if body.matches(old).count() != 1 {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                format!("NDK r28c adaptation anchor mismatch: {relative}"),
            ));
        }
        body = body.replacen(old, replacement, 1);
    }
    fs::write(&filename, body)?;
    fs::set_permissions(&filename, meta.permissions())?;
    Ok(())
}

pub fn adapt_ndk_build(stage: &Path) -> io::Result<()> {
    let root = stage.join(NDK_BASE);
    edit_ndk_file(
        &root,
        "build/tools/ndk_bin_common.sh",
        &[
            (
                "  arm64) HOST_ARCH=arm64;;",
                "  arm64) HOST_ARCH=arm64;;\n  aarch64) HOST_ARCH=aarch64;;",
            ),
            (
                "  HOST_TAG=darwin-x86_64\nfi",
                "  HOST_TAG=darwin-x86_64\nfi\n\nif [ \"$HOST_TAG\" = linux-arm64 ]; then\n  HOST_TAG=linux-aarch64\nfi",
            ),
        ],
    )?;
    for filename in [
        "build/cmake/android.toolchain.cmake",
        "build/cmake/android-legacy.toolchain.cmake",
    ] {
        edit_ndk_file(
            &root,
            filename,
            &[(
                "  set(ANDROID_HOST_TAG linux-x86_64)",
                "  if(CMAKE_HOST_SYSTEM_PROCESSOR MATCHES \"^(aarch64|arm64)$\")\n    set(ANDROID_HOST_TAG linux-aarch64)\n  else()\n    set(ANDROID_HOST_TAG linux-x86_64)\n  endif()",
            )],
        )?;
    }
    edit_ndk_file(
        &root,
        "build/core/init.mk",
        &[
            (
                "    HOST_ARCH := x86\n    HOST_ARCH64 := x86_64",
                "    HOST_ARCH := x86\n    HOST_ARCH64 := x86_64\n    ifeq ($(HOST_OS_BASE),linux)\n        ifneq (,$(filter aarch64 arm64,$(shell uname -m)))\n            HOST_ARCH := aarch64\n            HOST_ARCH64 := aarch64\n        endif\n    endif",
            ),
            (
                "    HOST_PYTHON := python",
                "    HOST_PYTHON := $(shell command -v python3 2>/dev/null || command -v python 2>/dev/null)\n    ifeq ($(strip $(HOST_PYTHON)),)\n        $(error ndk-build requires Python)\n    endif",
            ),
        ],
    )?;
    require_executable(&root.join("ndk-build"))?;
    symlink(
        "linux-aarch64",
        root.join("toolchains/llvm/prebuilt/linux-x86_64"),
    )?;
    Ok(())
}

pub fn validate_ndk(stage: &Path) -> io::Result<()> {
    let root = stage.join(NDK_BASE);
    let props = fs::read_to_string(root.join("source.properties"))?;
    let revision_ok = props.lines().any(|line| {
        line.split_once('=')
            .is_some_and(|(k, v)| k.trim() == "Pkg.Revision" && v.trim() == NDK_REVISION)
    });
    if !revision_ok {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "NDK revision mismatch",
        ));
    }
    let tc = fs::canonicalize(stage.join(NDK_GUEST_TOOLCHAIN))?;
    for name in ["clang", "ld.lld"] {
        let binary = fs::canonicalize(tc.join("bin").join(name))?;
        if !binary.starts_with(&tc) {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                format!("NDK host tool missing or escaped: {name}"),
            ));
        }
        validate_aarch64_elf(&binary)?;
    }
    for rel in [
        "sysroot/usr/include/stdio.h",
        "sysroot/usr/lib/aarch64-linux-android",
        "lib/clang",
    ] {
        fs::metadata(tc.join(rel)).map_err(|_| {
            io::Error::new(
                io::ErrorKind::NotFound,
                format!("NDK target data missing: {rel}"),
            )
        })?;
    }
    Ok(())
}

pub fn extract_standard_tool(
    name: &str,
    rel: &ToolRelease,
    archive: &Path,
    stage: &Path,
) -> io::Result<()> {
    match name {
        "codex-acp" => extract_codex_acp(rel, archive, stage),
        "bun" | "ninja" => {
            let file = File::open(archive)?;
            let mut zip = ZipArchive::new(file)
                .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))?;
            let expected = if name == "bun" {
                format!("{}/bun", rel.prefix)
            } else {
                name.to_owned()
            };
            for i in 0..zip.len() {
                let mut entry = zip
                    .by_index(i)
                    .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))?;
                if entry.name() != expected || entry.is_dir() {
                    continue;
                }
                if entry.size() > MAX_TOOL_EXPANDED {
                    return Err(io::Error::new(
                        io::ErrorKind::InvalidData,
                        "zip exceeds limit",
                    ));
                }
                return write_tool_binary(&mut entry, stage, name);
            }
            Err(io::Error::new(
                io::ErrorKind::NotFound,
                format!("missing {name} executable"),
            ))
        }
        "gradle" => {
            let zip = ZipArchive::new(File::open(archive)?)
                .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))?;
            unpack_zip_prefixed(zip, stage, &rel.prefix)
        }
        "jq" => {
            let mut f = File::open(archive)?;
            write_tool_binary(&mut f, stage, name)
        }
        _ => {
            unpack_tar_gz(archive, stage, &rel.prefix)?;
            if name == "git" {
                for req in [
                    "libexec/git-core/git-remote-https",
                    "share/git-core/templates",
                    "ssl/cacert.pem",
                ] {
                    fs::metadata(stage.join(req)).map_err(|e| {
                        io::Error::new(
                            io::ErrorKind::NotFound,
                            format!("missing Git bundle resource {req}: {e}"),
                        )
                    })?;
                }
            }
            if matches!(name, "rg" | "fd" | "uv") {
                let bin = stage.join("bin");
                fs::create_dir_all(&bin)?;
                let commands: &[&str] = if name == "uv" {
                    &["uv", "uvx"]
                } else {
                    &[name]
                };
                for &cmd in commands {
                    fs::rename(stage.join(cmd), bin.join(cmd))?;
                }
            }
            Ok(())
        }
    }
}

pub async fn dsh_release(client: &Client) -> Result<ToolRelease, String> {
    let raw = tool_text(
        client,
        "https://registry.npmjs.org/@deepseek-ai%2fdsh/latest",
    )
    .await?;
    #[derive(Deserialize)]
    struct Dist {
        tarball: String,
        integrity: String,
    }
    #[derive(Deserialize)]
    struct Meta {
        name: String,
        version: String,
        dist: Dist,
    }
    let meta: Meta =
        serde_json::from_str(&raw).map_err(|e| format!("invalid DSH JSON: {e}"))?;
    if meta.name != "@deepseek-ai/dsh"
        || !is_valid_segment(&meta.version)
        || !meta
            .dist
            .tarball
            .starts_with("https://registry.npmjs.org/@deepseek-ai/dsh/-/")
        || !meta.dist.integrity.starts_with("sha512-")
    {
        return Err("invalid DSH package metadata".to_owned());
    }
    let digest = base64::engine::general_purpose::STANDARD
        .decode(meta.dist.integrity.trim_start_matches("sha512-"))
        .map_err(|_| "invalid DSH integrity".to_owned())?;
    if digest.len() != 64 {
        return Err("invalid DSH integrity".to_owned());
    }
    Ok(ToolRelease {
        version: meta.version,
        url: meta.dist.tarball,
        sha: format!("sha512:{}", hex::encode(digest)),
        prefix: String::new(),
    })
}

pub async fn latest_tool(client: &Client, name: &str, target: &str) -> Result<ToolRelease, String> {
    if name == "codex-acp" {
        return codex_acp_release(client).await;
    }
    if name == "dsh" {
        return dsh_release(client).await;
    }
    if is_cli_tool(name) {
        return cli_release(client, name, target).await;
    }
    if versioned_tool(name) {
        return resolve_tool_version(client, name, "").await;
    }
    github_tool(client, name).await
}
