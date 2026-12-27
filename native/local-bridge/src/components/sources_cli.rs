use super::*;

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
pub(in super::super) fn require_codex_package(root: &Path, expected_version: Option<&str>, expected_target: &str) -> io::Result<()> {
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
