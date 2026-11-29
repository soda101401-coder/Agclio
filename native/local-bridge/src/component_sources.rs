//! Publisher-owned release resolution. Requests never accept URLs or digests from UI.
use base64::{Engine, engine::general_purpose::STANDARD};
use regex::Regex;
use reqwest::{Client, Url};
use serde::Deserialize;
use serde_json::Value;
use std::{io, time::Duration};

pub(crate) type Result<T> = std::result::Result<T, Box<dyn std::error::Error + Send + Sync>>;
pub(crate) const MAX_ARCHIVE: u64 = 256 << 20;
pub(crate) const LARGE_ARCHIVE: u64 = 1 << 30;
pub(crate) const MAX_EXPANDED: u64 = 2 << 30;

pub(crate) fn invalid(message: &str) -> io::Error { io::Error::other(message) }
pub(crate) fn hex(bytes: &[u8]) -> String { bytes.iter().map(|b| format!("{b:02x}")).collect() }
pub(crate) fn digest_ok(value: &str, len: usize) -> bool {
    value.len() == len && value.bytes().all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}
pub(crate) fn https(value: &str) -> Result<Url> {
    let url = Url::parse(value)?;
    if url.scheme() != "https" || url.host_str().is_none() || !url.username().is_empty() || url.password().is_some() {
        return Err(invalid("Invalid publisher HTTPS URL").into());
    }
    Ok(url)
}
pub(crate) fn client() -> Result<Client> {
    Ok(Client::builder()
        .user_agent("Agclio-component-manager")
        .connect_timeout(Duration::from_secs(20))
        .timeout(Duration::from_secs(20 * 60))
        .redirect(reqwest::redirect::Policy::custom(|attempt| {
            if attempt.previous().len() >= 10 || https(attempt.url().as_str()).is_err() {
                attempt.error("unsafe publisher redirect")
            } else { attempt.follow() }
        })).build()?)
}
async fn text(client: &Client, url: &str) -> Result<String> {
    let mut response = client.get(https(url)?).send().await?.error_for_status()?;
    let mut bytes = Vec::new();
    while let Some(chunk) = response.chunk().await? {
        if bytes.len() + chunk.len() > 8 << 20 { return Err(invalid("publisher metadata exceeds limit").into()); }
        bytes.extend_from_slice(&chunk);
    }
    Ok(String::from_utf8(bytes)?)
}
async fn json(client: &Client, url: &str) -> Result<Value> {
    Ok(serde_json::from_str(&text(client, url).await?)?)
}
fn field<'a>(v: &'a Value, key: &str) -> Result<&'a str> {
    v[key].as_str().filter(|s| !s.is_empty()).ok_or_else(|| invalid("missing publisher metadata").into())
}
fn matches(pattern: &str, value: &str) -> bool { Regex::new(pattern).is_ok_and(|r| r.is_match(value)) }
fn version(value: &str) -> Result<&str> {
    if crate::component_store::valid_segment(value) { Ok(value) } else { Err(invalid("invalid publisher version").into()) }
}

#[derive(Clone, Debug)]
pub(crate) struct Release {
    pub version: String,
    pub url: String,
    pub sha: String,
    pub prefix: String,
}
impl Release {
    fn new(version_: &str, url: &str, sha: &str, prefix: &str) -> Result<Self> {
        version(version_)?;
        https(url)?;
        let valid = if let Some(s) = sha.strip_prefix("sha512:") { digest_ok(s, 128) }
            else if let Some(s) = sha.strip_prefix("sha1:") { digest_ok(s, 40) }
            else { digest_ok(sha, 64) };
        if !valid { return Err(invalid("invalid publisher digest").into()); }
        Ok(Self { version: version_.into(), url: url.into(), sha: sha.into(), prefix: prefix.into() })
    }
    pub fn digest(&self) -> &str { self.sha.split_once(':').map_or(&self.sha, |(_, s)| s) }
}

fn github_spec(tool: &str) -> Option<(&'static str, &'static str)> {
    Some(match tool {
        "codex" => ("openai/codex", r"^codex-package-aarch64-unknown-linux-musl\.tar\.gz$"),
        "git" => ("desktop/dugite-native", r"^dugite-native-v[0-9.]+-[a-f0-9]+-ubuntu-arm64\.tar\.gz$"),
        "cmake" => ("Kitware/CMake", r"^cmake-[0-9.]+-linux-aarch64\.tar\.gz$"),
        "ninja" => ("ninja-build/ninja", r"^ninja-linux-aarch64\.zip$"),
        "gradle" => ("gradle/gradle-distributions", r"^gradle-[0-9.]+-bin\.zip$"),
        "uv" => ("astral-sh/uv", r"^uv-aarch64-unknown-linux-gnu\.tar\.gz$"),
        "bun" => ("oven-sh/bun", r"^bun-linux-aarch64\.zip$"),
        "python" => ("astral-sh/python-build-standalone", r"^cpython-3\.12\.[0-9]+\+[0-9]+-aarch64-unknown-linux-gnu-install_only_stripped\.tar\.gz$"),
        "java" => ("adoptium/temurin21-binaries", r"^OpenJDK21U-jdk_aarch64_linux_hotspot_[0-9._]+\.tar\.gz$"),
        "rg" => ("BurntSushi/ripgrep", r"^ripgrep-[0-9.]+-aarch64-unknown-linux-gnu\.tar\.gz$"),
        "jq" => ("jqlang/jq", r"^jq-linux-arm64$"),
        "fd" => ("sharkdp/fd", r"^fd-v[0-9.]+-aarch64-unknown-linux-gnu\.tar\.gz$"),
        _ => return None,
    })
}
fn github_asset<'a>(asset: &'a Value, repo: &str) -> Result<(&'a str, &'a str)> {
    let sha = field(asset, "digest")?.strip_prefix("sha256:").ok_or_else(|| invalid("missing GitHub digest"))?;
    let url = field(asset, "browser_download_url")?;
    if !digest_ok(sha, 64) || !url.to_ascii_lowercase().starts_with(&format!("https://github.com/{}/releases/download/", repo.to_ascii_lowercase())) {
        return Err(invalid("invalid GitHub asset").into());
    }
    Ok((url, sha))
}
async fn github(client: &Client, tool: &str) -> Result<Release> {
    let (repo, pattern) = github_spec(tool).ok_or_else(|| invalid("unknown publisher"))?;
    let release = json(client, &format!("https://api.github.com/repos/{repo}/releases/latest")).await?;
    let tag = version(field(&release, "tag_name")?)?;
    for asset in release["assets"].as_array().ok_or_else(|| invalid("missing GitHub assets"))? {
        let name = field(asset, "name")?;
        if !matches(pattern, name) { continue; }
        let Ok((url, sha)) = github_asset(asset, repo) else { continue; };
        let prefix = match tool {
            "python" => "python",
            "java" => tag,
            "bun" => "bun-linux-aarch64",
            "jq" | "ninja" | "git" | "codex" => "",
            "gradle" => name.trim_end_matches("-bin.zip"),
            _ => name.trim_end_matches(".tar.gz"),
        };
        let ver = if tool == "python" { name.trim_start_matches("cpython-").split("-aarch64-").next().unwrap_or("") } else { tag };
        return Release::new(ver, url, sha, prefix);
    }
    Err(invalid("no verified ARM64 publisher asset").into())
}

fn node_versions(body: &Value) -> Vec<String> {
    body.as_array().into_iter().flatten().filter_map(|v| {
        let ver = v["version"].as_str()?;
        if v["lts"].is_string() && matches(r"^v[0-9]+\.[0-9]+\.[0-9]+$", ver)
            && v["files"].as_array()?.iter().any(|s| s == "linux-arm64") { Some(ver.into()) } else { None }
    }).collect()
}
fn go_versions(body: &Value) -> Vec<Release> {
    body.as_array().into_iter().flatten().filter_map(|v| {
        let ver = v["version"].as_str()?;
        if v["stable"] != true || !matches(r"^go[0-9]+\.[0-9]+(\.[0-9]+)?$", ver) { return None; }
        let file = format!("{ver}.linux-arm64.tar.gz");
        let asset = v["files"].as_array()?.iter().find(|f| f["os"] == "linux" && f["arch"] == "arm64"
            && f["kind"] == "archive" && f["filename"] == file && f["sha256"].as_str().is_some_and(|s| digest_ok(s, 64)))?;
        Release::new(ver, &format!("https://go.dev/dl/{file}"), asset["sha256"].as_str()?, "go").ok()
    }).collect()
}
fn recent(mut list: Vec<String>) -> Vec<String> {
    let mut seen = std::collections::HashSet::new();
    list.retain(|v| seen.insert(v.clone()));
    list.truncate(20);
    list
}
pub(crate) async fn versions(client: &Client, tool: &str) -> Result<Vec<String>> {
    let result = match tool {
        "node" => node_versions(&json(client, "https://nodejs.org/dist/index.json").await?),
        "go" => go_versions(&json(client, "https://go.dev/dl/?mode=json&include=all").await?).into_iter().map(|r| r.version).collect(),
        _ => return Err(invalid("online version selection not supported").into()),
    };
    let result = recent(result);
    if result.is_empty() { return Err(invalid("no compatible releases").into()); }
    Ok(result)
}
async fn versioned(client: &Client, tool: &str, requested: Option<&str>) -> Result<Release> {
    let versions = versions(client, tool).await?;
    let selected = requested.unwrap_or(&versions[0]);
    if !versions.iter().any(|v| v == selected) { return Err(invalid("requested release is not compatible").into()); }
    if tool == "go" {
        return go_versions(&json(client, "https://go.dev/dl/?mode=json&include=all").await?).into_iter()
            .find(|r| r.version == selected).ok_or_else(|| invalid("Go release changed").into());
    }
    let prefix = format!("node-{selected}-linux-arm64");
    let file = format!("{prefix}.tar.gz");
    let sums = text(client, &format!("https://nodejs.org/dist/{selected}/SHASUMS256.txt")).await?;
    let sha = sums.lines().find_map(|line| {
        let mut fields = line.split_whitespace();
        let sum = fields.next()?;
        (fields.next()? == file && digest_ok(sum, 64)).then_some(sum)
    }).ok_or_else(|| invalid("Node checksum missing"))?;
    Release::new(selected, &format!("https://nodejs.org/dist/{selected}/{file}"), sha, &prefix)
}

async fn npm(client: &Client, tool: &str) -> Result<Release> {
    let (meta, expected, prefix) = if tool == "codex-acp" {
        (json(client, "https://registry.npmjs.org/@agentclientprotocol%2fcodex-acp/latest").await?,
         "@agentclientprotocol/codex-acp", "https://registry.npmjs.org/@agentclientprotocol/codex-acp/-/")
    } else {
        let latest = json(client, "https://opencode.ai/update/api/latest/cli/npm").await?;
        let ver = version(field(&latest, "version")?)?;
        let package = latest["metadata"]["package"].as_str().filter(|s| !s.is_empty())
            .or_else(|| latest["package"].as_str().filter(|s| !s.is_empty())).unwrap_or("@opencode/cli");
        if package != "@opencode/cli" { return Err(invalid("unexpected OpenCode package").into()); }
        let meta = json(client, &format!("https://registry.npmjs.org/@opencode%2fcli-linux-arm64/{ver}")).await?;
        if meta["version"] != ver { return Err(invalid("OpenCode version mismatch").into()); }
        (meta, "@opencode/cli-linux-arm64", "https://registry.npmjs.org/")
    };
    if meta["name"] != expected { return Err(invalid("unexpected npm package").into()); }
    let dist = &meta["dist"];
    let integrity = field(dist, "integrity")?.strip_prefix("sha512-").ok_or_else(|| invalid("missing npm integrity"))?;
    let sha = STANDARD.decode(integrity)?;
    let url = field(dist, "tarball")?;
    if !url.starts_with(prefix) || sha.len() != 64 { return Err(invalid("invalid npm distribution").into()); }
    Release::new(field(&meta, "version")?, url, &format!("sha512:{}", hex(&sha)), "")
}
async fn sdk(client: &Client, tool: &str) -> Result<Release> {
    #[derive(Deserialize)]
    struct Repository { #[serde(rename="remotePackage", default)] packages: Vec<Package> }
    #[derive(Deserialize)]
    struct Package {
        #[serde(rename="@path")] path: String,
        #[serde(rename="uses-license")] license: Option<Ref>,
        #[serde(rename="channelRef")] channel: Option<Ref>,
        archives: Option<Archives>,
    }
    #[derive(Deserialize)] struct Ref { #[serde(rename="@ref")] value: String }
    #[derive(Deserialize)] struct Archives { #[serde(rename="archive", default)] entries: Vec<Archive> }
    #[derive(Deserialize)] struct Archive {
        #[serde(rename="host-os", default)] os: String,
        #[serde(rename="host-arch", default)] arch: String,
        complete: Option<Complete>,
    }
    #[derive(Deserialize)] struct Complete { url: String, size: u64, checksum: Checksum }
    #[derive(Deserialize)] struct Checksum { #[serde(rename="@type", default)] kind: String, #[serde(rename="$text")] value: String }
    let (id, pattern, host) = match tool {
        "android-platform-36" => ("platforms;android-36", r"^platform-36_r[0-9]+\.zip$", false),
        "android-platform-37-1" => ("platforms;android-37.1", r"^platform-37\.1_r[0-9]+\.zip$", false),
        "android-java-tools" => ("build-tools;36.0.0", r"^build-tools_r36(?:\.0\.0)?_linux\.zip$", true),
        "android-ndk-28" => ("ndk;28.2.13676358", r"^android-ndk-r28c-linux\.zip$", true),
        _ => return Err(invalid("unknown SDK package").into()),
    };
    let base = "https://dl.google.com/android/repository/";
    let doc: Repository = quick_xml::de::from_str(&text(client, &format!("{base}repository2-3.xml")).await?)?;
    for p in doc.packages {
        if p.path != id || !p.license.is_some_and(|r| r.value == "android-sdk-license")
            || !p.channel.is_some_and(|r| r.value == "channel-0") { continue; }
        for a in p.archives.into_iter().flat_map(|a| a.entries) {
            if host { if a.os != "linux" || !matches!(a.arch.as_str(), "" | "x64" | "x86_64") { continue; } }
            else if !a.os.is_empty() || !a.arch.is_empty() { continue; }
            let Some(c) = a.complete else { continue; };
            let sum = c.checksum.value.trim();
            let limit = if tool == "android-ndk-28" { LARGE_ARCHIVE } else { MAX_ARCHIVE };
            if !matches(pattern, &c.url) || c.size == 0 || c.size > limit || c.checksum.kind != "sha1" || !digest_ok(sum, 40) { continue; }
            return Release::new(&format!("{}-{}", c.url.trim_end_matches(".zip"), &sum[..12]), &format!("{base}{}", c.url), &format!("sha1:{sum}"), "");
        }
    }
    Err(invalid("no verified stable Google SDK package").into())
}
pub(crate) const RUST_HOST: &str = "aarch64-unknown-linux-gnu";
pub(crate) const ANDROID_BUILD_COMMANDS: &[&str] = &["aapt2", "aidl", "zipalign", "split-select"];
pub(crate) async fn resolve(client: &Client, tool: &str, requested: Option<&str>, license: bool) -> Result<Vec<Release>> {
    if requested.is_some() && !matches!(tool, "node" | "go") { return Err(invalid("requested version unsupported").into()); }
    if matches!(tool, "android-platform-36" | "android-platform-37-1" | "android-java-tools" | "android-ndk-28") && !license {
        return Err(invalid("explicit Google SDK license acceptance required").into());
    }
    let single = match tool {
        "node" | "go" => versioned(client, tool, requested).await?,
        "agy" => {
            let m = json(client, "https://antigravity-cli-auto-updater-974169037036.us-central1.run.app/manifests/linux_arm64.json").await?;
            Release::new(field(&m, "version")?, field(&m, "url")?, &format!("sha512:{}", field(&m, "sha512")?), "")?
        }
        "claude" => {
            let base = "https://downloads.claude.ai/claude-code-releases";
            let raw = text(client, &format!("{base}/latest")).await?;
            let ver = version(raw.trim())?;
            let m = json(client, &format!("{base}/{ver}/manifest.json")).await?;
            let sha = field(&m["platforms"]["linux-arm64"], "checksum")?;
            if !digest_ok(sha, 64) { return Err(invalid("Claude checksum missing").into()); }
            Release::new(ver, &format!("{base}/{ver}/linux-arm64/claude"), sha, "")?
        }
        "opencode" | "codex-acp" => npm(client, tool).await?,
        "android-platform-36" | "android-platform-37-1" | "android-java-tools" => sdk(client, tool).await?,
        "android-ndk-28" => {
            let mut donor = sdk(client, tool).await?;
            let ver = format!("28.2.13676358-v1.0.0-build2-{}", &donor.digest()[..12]);
            donor.version = ver.clone();
            donor.prefix = "ndk-official".into();
            return Ok(vec![Release::new(&ver,
                "https://github.com/zhuwanhong/android-sdk-linux-arm64/releases/download/v1.0.0/android-ndk-28.2.13676358-linux-aarch64-ours.tar.gz",
                "4c0b810194744c7b542e72a0daf456c0b3eb460b565d83ab032ceb59e5735c39", "ndk-arm64")?, donor]);
        }
        "android-build-tools" => {
            let tag = "platform-tools-36.0.0";
            let repo = "Commit451/android-arm-build-tools";
            let m = json(client, &format!("https://api.github.com/repos/{repo}/releases/tags/{tag}")).await?;
            if m["tag_name"] != tag { return Err(invalid("unexpected Android build tools revision").into()); }
            let mut result = Vec::new();
            for command in ANDROID_BUILD_COMMANDS {
                let a = m["assets"].as_array().and_then(|items| items.iter().find(|v| v["name"] == *command))
                    .ok_or_else(|| invalid("missing Android tool"))?;
                let (url, sha) = github_asset(a, repo)?;
                if !url.to_ascii_lowercase().starts_with(&format!("https://github.com/{}/releases/download/{tag}/", repo.to_ascii_lowercase())) { return Err(invalid("wrong Android tool tag").into()); }
                result.push(Release::new(tag, url, sha, command)?);
            }
            return Ok(result);
        }
        "rust" => {
            let base = "https://static.rust-lang.org/dist/";
            let body = text(client, &format!("{base}channel-rust-stable.toml")).await?;
            let mut in_rust = false;
            let mut ver = None;
            for line in body.lines().map(str::trim) {
                if line.starts_with('[') { in_rust = line == "[pkg.rust]"; continue; }
                if !in_rust { continue; }
                if let Some((key, val)) = line.split_once('=') {
                    if key.trim() != "version" { continue; }
                    let v = val.trim().trim_matches('"').split_whitespace().next().unwrap_or("");
                    if matches(r"^[0-9]+\.[0-9]+\.[0-9]+$", v) { ver = Some(v); }
                    break;
                }
            }
            let ver = ver.ok_or_else(|| invalid("stable Rust version missing"))?;
            let mut result = Vec::new();
            for component in ["rustc", "cargo", "rust-std"] {
                let prefix = format!("{component}-{ver}-{RUST_HOST}");
                let file = format!("{prefix}.tar.gz");
                let sums = text(client, &format!("{base}{file}.sha256")).await?;
                let mut fields = sums.split_whitespace();
                let sha = fields.next().filter(|v| digest_ok(v, 64)).ok_or_else(|| invalid("Rust checksum missing"))?;
                if fields.next().is_some_and(|s| s.trim_start_matches('*') != file) { return Err(invalid("Rust checksum filename mismatch").into()); }
                result.push(Release::new(ver, &format!("{base}{file}"), sha, &prefix)?);
            }
            return Ok(result);
        }
        _ => github(client, tool).await?,
    };
    Ok(vec![single])
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn version_sources_reject_unsupported_releases() {
        let v = serde_json::json!([{"version":"v1.2.3","lts":"stable","files":["linux-arm64"]},
            {"version":"v2.0.0","lts":false,"files":["linux-arm64"]}, {"version":"../bad","lts":"yes","files":["linux-arm64"]}]);
        assert_eq!(node_versions(&v), vec!["v1.2.3"]);
        let g = serde_json::json!([{"version":"go1.2.3","stable":true,"files":[{"os":"linux","arch":"arm64","kind":"archive",
            "filename":"go1.2.3.linux-arm64.tar.gz","sha256":"a".repeat(64)}]}]);
        assert_eq!(go_versions(&g).len(), 1);
        assert!(Release::new("../bad", "https://example.org", &"a".repeat(64), "").is_err());
        assert!(https("http://example.org").is_err());
        assert!(https("https://user@example.org").is_err());
    }
}
