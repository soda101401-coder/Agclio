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

#[path = "sources_cli.rs"]
mod cli;
pub use cli::{cli_release, extract_cli};
pub(super) use cli::require_codex_package;

#[path = "sources_rust_toolchain.rs"]
mod rust_toolchain;
pub use rust_toolchain::{extract_rust, rust_releases, stable_rust_version};

#[path = "sources_codex_acp.rs"]
mod codex_acp;
pub use codex_acp::{codex_acp_release, extract_codex_acp};

#[path = "sources_android_sdk.rs"]
mod android_sdk;
pub use android_sdk::{adapt_ndk_build, android_build_releases, extract_ndk_part, extract_sdk, google_sdk_release, ndk_donor_destination, ndk_releases, parse_android_build_releases, parse_google_sdk_release, validate_ndk};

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
