use super::*;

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
