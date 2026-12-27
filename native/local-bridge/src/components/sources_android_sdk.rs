use super::*;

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
