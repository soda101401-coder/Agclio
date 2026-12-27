use super::*;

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
