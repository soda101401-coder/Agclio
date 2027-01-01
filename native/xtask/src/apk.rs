use std::collections::HashSet;
use std::env;
use std::fs::{self, File};
use std::io::Read;
use std::path::{Path, PathBuf};
use std::process::Command;

use base64::Engine as _;
use zip::ZipArchive;

use crate::elf::{ElfRole, verify_elf_file, verify_stripped_copy};
use crate::executors::{read_lock, verify_agclio_rt_dir, verify_burrow_dir, verify_crest_dir, verify_host_git_dir, verify_termux_jni_dir};
use crate::util::{
    Result, StageTimer, android_sdk_dir, capture_cmd, is_f2fs, run_cmd, set_unix_mode,
    sha256_bytes, sha256_file, find_ndk_llvm_bin, install_if_changed, read_pinned_ndk_version,
    verify_ndk_dir,
};
use crate::version::{read_version, validate_version_format};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ApkMode {
    Debug,
    IsolatedPreview,
    ReleaseFast,
    Release,
}

impl ApkMode {
    pub fn parse(s: &str) -> Result<Self> {
        match s {
            "debug" => Ok(Self::Debug),
            "isolated-preview" => Ok(Self::IsolatedPreview),
            "release-fast" | "signed-fast" => Ok(Self::ReleaseFast),
            "release" | "signed-release" => Ok(Self::Release),
            other => Err(format!(
                "Unknown APK mode: {other} (expected debug|isolated-preview|release-fast|release)"
            )),
        }
    }

    pub fn is_signed_release(self) -> bool {
        matches!(self, Self::Release | Self::ReleaseFast)
    }

    pub fn gradle_variant(self) -> &'static str {
        if self.is_signed_release() {
            "Release"
        } else {
            "Debug"
        }
    }

    pub fn gradle_dir(self) -> &'static str {
        if self.is_signed_release() {
            "release"
        } else {
            "debug"
        }
    }

    pub fn expected_package(self) -> &'static str {
        match self {
            Self::Debug => "ai.antidev",
            Self::IsolatedPreview => "ai.antexec",
            Self::Release | Self::ReleaseFast => "com.agclio",
        }
    }
}

struct TempFileGuard(Option<PathBuf>);

impl Drop for TempFileGuard {
    fn drop(&mut self) {
        if let Some(path) = self.0.take() {
            let _ = fs::remove_file(path);
        }
    }
}

fn read_zip_entry(apk_path: &Path, entry_name: &str) -> Result<Vec<u8>> {
    let file = File::open(apk_path)
        .map_err(|e| format!("Failed to open APK {}: {e}", apk_path.display()))?;
    let mut archive = ZipArchive::new(file)
        .map_err(|e| format!("Failed to open APK zip {}: {e}", apk_path.display()))?;
    let mut entry = archive
        .by_name(entry_name)
        .map_err(|e| format!("Missing APK entry {entry_name}: {e}"))?;
    let mut buf = Vec::new();
    entry
        .read_to_end(&mut buf)
        .map_err(|e| format!("Failed to read APK entry {entry_name}: {e}"))?;
    Ok(buf)
}

fn list_zip_entries(apk_path: &Path) -> Result<Vec<String>> {
    let file = File::open(apk_path)
        .map_err(|e| format!("Failed to open APK {}: {e}", apk_path.display()))?;
    let mut archive = ZipArchive::new(file)
        .map_err(|e| format!("Failed to open APK zip {}: {e}", apk_path.display()))?;
    let mut names = Vec::with_capacity(archive.len());
    for i in 0..archive.len() {
        let entry = archive
            .by_index(i)
            .map_err(|e| format!("Failed to read zip entry {i}: {e}"))?;
        names.push(entry.name().to_string());
    }
    Ok(names)
}

fn verify_keystore_cert(
    keystore: &Path,
    alias: &str,
    expected_cert_sha256: &str,
) -> Result<()> {
    let output = Command::new("keytool")
        .args([
            "-exportcert",
            "-keystore",
        ])
        .arg(keystore)
        .args([
            "-storepass:env",
            "RELEASE_KEYSTORE_PASSWORD",
            "-alias",
            alias,
        ])
        .output()
        .map_err(|e| format!("Failed to run keytool: {e}"))?;
    if !output.status.success() {
        let stderr = String::from_utf8_lossy(&output.stderr);
        return Err(format!("keytool exportcert failed: {}", stderr.trim()));
    }
    let actual = sha256_bytes(&output.stdout);
    if actual != expected_cert_sha256 {
        return Err("Release keystore certificate does not match the Agclio signing certificate.".to_string());
    }
    Ok(())
}

fn apk_source_baseline(root: &Path) -> String {
    Command::new("git")
        .current_dir(root)
        .args(["rev-parse", "--verify", "HEAD"])
        .output()
        .ok()
        .filter(|output| output.status.success())
        .and_then(|output| String::from_utf8(output.stdout).ok())
        .map(|head| head.trim().to_owned())
        .filter(|head| head.len() == 40 && head.bytes().all(|b| b.is_ascii_hexdigit()))
        .map(|head| head[..12].to_ascii_lowercase())
        .unwrap_or_default()
}

/// Keep the exact original bridge for offline symbolication and stage only
/// the package copy. Neither the JNI cache nor Debug APK inputs are changed.
fn stage_release_rust_jni(
    root: &Path,
    sdk_dir: &Path,
    input_dir: &Path,
    runtime_core: &Path,
    local_bridge: &Path,
    output_dir: &Path,
) -> Result<(PathBuf, String)> {
    let ndk = sdk_dir.join("ndk").join(read_pinned_ndk_version(root)?);
    verify_ndk_dir(root, &ndk)?;
    let objcopy = find_ndk_llvm_bin(&ndk)?.join("llvm-objcopy");

    let stage = root.join("app/build/agclio-release-rust-jni");
    let abi = stage.join("arm64-v8a");
    fs::create_dir_all(&abi).map_err(|e| format!("Create release JNI staging: {e}"))?;
    if fs::canonicalize(input_dir).map_err(|e| e.to_string())?
        == fs::canonicalize(&stage).map_err(|e| e.to_string())?
    {
        return Err("Release staging cannot be its own original JNI input".to_string());
    }

    let original = fs::read(local_bridge).map_err(|e| format!("Read original bridge: {e}"))?;
    let original_sha = sha256_bytes(&original);
    let archive = output_dir.join("rust-symbols").join(format!("{original_sha}.so"));
    install_if_changed(local_bridge, &archive, 0o600)?;
    if sha256_file(&archive)? != original_sha {
        return Err("Original Rust symbol archive mismatch".to_string());
    }

    install_if_changed(runtime_core, &abi.join("libagclio_runtime_core.so"), 0o755)?;
    let packaged = abi.join("libagclio_local_bridge.so");
    run_cmd(
        Command::new(&objcopy)
            .arg("--strip-all")
            .arg(&archive)
            .arg(&packaged),
        "llvm-objcopy release bridge",
    )?;
    set_unix_mode(&packaged, 0o755)?;
    let stripped = fs::read(&packaged).map_err(|e| format!("Read release bridge: {e}"))?;
    verify_stripped_copy(&original, &stripped)?;
    println!("[xtask] Release bridge: {} -> {} bytes", original.len(), stripped.len());
    Ok((stage, original_sha))
}

pub fn run_apk_cmd(root: &Path, args: &[String]) -> Result<()> {
    let total_timer = StageTimer::start("apk-total");
    let mut mode = ApkMode::Debug;
    let mut chroot = false;
    let mut rust_jni_dir: Option<PathBuf> = env::var("AGCLIO_RUST_JNI_DIR")
        .ok()
        .filter(|s| !s.trim().is_empty())
        .map(PathBuf::from);
    let mut audit_ndk: Option<PathBuf> = None;
    let mut output_name: Option<String> = None;
    let mut watch_fs: Option<String> = None;
    let mut gradle_options: Vec<String> = Vec::new();

    let mut i = 0;
    while i < args.len() {
        let arg = args[i].as_str();
        match arg {
            "--mode" => {
                i += 1;
                let m = args.get(i).ok_or("--mode requires a value")?;
                mode = ApkMode::parse(m)?;
            }
            "--release" | "-r" => mode = ApkMode::Release,
            "--release-fast" => mode = ApkMode::ReleaseFast,
            "--isolated-preview" => mode = ApkMode::IsolatedPreview,
            "--chroot" => chroot = true,
            "--rust-jni-dir" => {
                i += 1;
                rust_jni_dir = Some(PathBuf::from(args.get(i).ok_or("--rust-jni-dir requires a path")?));
            }
            "--audit-ndk" => {
                i += 1;
                audit_ndk = Some(PathBuf::from(args.get(i).ok_or("--audit-ndk requires a path")?));
            }
            "--output-name" => {
                i += 1;
                output_name = Some(args.get(i).ok_or("--output-name requires a filename")?.clone());
            }
            "--watch-fs" | "--no-watch-fs" => watch_fs = Some(arg.to_string()),
            "--max-workers" => {
                i += 1;
                let w = args.get(i).ok_or("--max-workers requires a number")?;
                gradle_options.push(format!("--max-workers={w}"));
            }
            other if other.starts_with("--max-workers=") => {
                gradle_options.push(other.to_string());
            }
            "--offline"
            | "--profile"
            | "--configuration-cache"
            | "--no-configuration-cache"
            | "--build-cache"
            | "--no-build-cache"
            | "--no-parallel"
            | "--no-daemon" => gradle_options.push(arg.to_string()),
            other => return Err(format!("Unknown apk option: {other}")),
        }
        i += 1;
    }

    // 1. Preflight & signing setup
    let preflight_timer = StageTimer::start("signing-preflight");
    let sdk_dir = android_sdk_dir()?;
    let build_tools = sdk_dir.join("build-tools/36.0.0");
    let aapt2 = build_tools.join("aapt2");
    let apksigner = build_tools.join("apksigner");
    let zipalign = build_tools.join("zipalign");
    if !aapt2.is_file() {
        return Err(format!("Android SDK Build Tools 36.0.0 required (missing {})", aapt2.display()));
    }

    let expected_cert = fs::read_to_string(root.join(".github/release/android-release-signing-cert.sha256"))
        .map_err(|e| format!("Failed to read expected signing cert sha256: {e}"))?
        .trim()
        .to_lowercase();

    let mut temp_keystore_guard = TempFileGuard(None);
    let mut resolved_keystore: Option<PathBuf> = None;
    let release_alias = env::var("RELEASE_KEY_ALIAS")
        .ok()
        .filter(|s| !s.trim().is_empty())
        .unwrap_or_else(|| "antigem".to_string());

    if mode.is_signed_release() {
        if !apksigner.is_file() || !zipalign.is_file() {
            return Err("Release requires Android SDK Build Tools 36.0.0 (apksigner & zipalign)".to_string());
        }
        if env::var("RELEASE_KEYSTORE_PASSWORD")
            .map(|v| v.is_empty())
            .unwrap_or(true)
        {
            return Err("Release requires RELEASE_KEYSTORE_PASSWORD in the environment".to_string());
        }

        let ks_path = if let Ok(explicit) = env::var("ANTIGEM_KEYSTORE")
            && !explicit.trim().is_empty()
        {
            PathBuf::from(explicit)
        } else if let Ok(b64) = env::var("RELEASE_KEYSTORE_BASE64")
            && !b64.trim().is_empty()
        {
            let decoded = base64::engine::general_purpose::STANDARD
                .decode(b64.trim().replace('\n', "").replace('\r', ""))
                .map_err(|e| format!("Failed to decode RELEASE_KEYSTORE_BASE64: {e}"))?;
            let tmp = env::temp_dir().join(format!("agclio-release-{}.jks", std::process::id()));
            fs::write(&tmp, decoded)
                .map_err(|e| format!("Failed to write temp keystore: {e}"))?;
            set_unix_mode(&tmp, 0o600)?;
            temp_keystore_guard = TempFileGuard(Some(tmp.clone()));
            tmp
        } else {
            root.join("app/release.jks")
        };

        if !ks_path.is_file() {
            return Err(format!("Release keystore not found: {}", ks_path.display()));
        }
        verify_keystore_cert(&ks_path, &release_alias, &expected_cert)?;
        resolved_keystore = Some(ks_path);
    }
    preflight_timer.finish();

    // 2. Verify native inputs
    let native_timer = StageTimer::start("native-inputs");
    let rust_jni_dir = rust_jni_dir
        .ok_or("ARM64 builds require --rust-jni-dir or AGCLIO_RUST_JNI_DIR")?;
    if !rust_jni_dir.is_absolute() {
        return Err("--rust-jni-dir must be an absolute path".to_string());
    }
    let runtime_core = rust_jni_dir.join("arm64-v8a/libagclio_runtime_core.so");
    let local_bridge = rust_jni_dir.join("arm64-v8a/libagclio_local_bridge.so");
    let crest_dir = root.join("app/build/crest");
    let crest_so = crest_dir.join("jniLibs/arm64-v8a/libcrest_chroot.so");
    let termux_dir = root.join("app/build/termux-jni");
    let termux_so = termux_dir.join("jniLibs/arm64-v8a/libtermux.so");
    let burrow_dir = root.join("app/build/burrow");
    let burrow_so = burrow_dir.join("jniLibs/arm64-v8a/libburrow.so");
    let agclio_rt_dir = root.join("app/build/agclio-rt");
    let agclio_rt_so = agclio_rt_dir.join("jniLibs/arm64-v8a/libagclio_rt.so");

    let host_git_dir = root.join("app/build/host-git");
    let host_git_so = host_git_dir.join("jniLibs/arm64-v8a/libagclio_git.so");
    for lib in [&runtime_core, &local_bridge, &crest_so, &termux_so, &burrow_so, &agclio_rt_so, &host_git_so] {
        if !lib.is_file() {
            return Err(format!("Missing ARM64 runtime input: {}", lib.display()));
        }
    }

    let lock = read_lock(root)?;
    verify_elf_file(&runtime_core, ElfRole::Pie, None, None)?;
    verify_elf_file(&local_bridge, ElfRole::Pie, None, None)?;
    verify_crest_dir(&lock, &crest_dir)?;
    verify_termux_jni_dir(&lock, &termux_dir)?;
    verify_burrow_dir(&lock, &burrow_dir)?;
    verify_agclio_rt_dir(root, &lock, &agclio_rt_dir)?;
    verify_host_git_dir(&lock, &host_git_dir)?;
    native_timer.finish();

    // 3. Version metadata & Gradle build
    let version = read_version(root)?;
    validate_version_format(&version)?;
    println!(
        "[xtask] Building Agclio APK mode={:?} version=v{} (code={})",
        mode, version.version_name, version.version_code
    );

    let output_dir = root.join("output");
    fs::create_dir_all(&output_dir)
        .map_err(|e| format!("Failed to create {}: {e}", output_dir.display()))?;

    let (packaged_jni_dir, original_symbol_sha) = if mode.is_signed_release() {
        let (stage, digest) = stage_release_rust_jni(
            root, &sdk_dir, &rust_jni_dir, &runtime_core, &local_bridge, &output_dir,
        )?;
        (stage, Some(digest))
    } else {
        (rust_jni_dir, None)
    };
    let packaged_bridge = packaged_jni_dir.join("arm64-v8a/libagclio_local_bridge.so");

    let mut gradle_cmd = Command::new("sh");
    gradle_cmd.env("AGCLIO_SOURCE_COMMIT", apk_source_baseline(root));
    gradle_cmd
        .current_dir(root)
        .arg(root.join("gradlew"))
        .arg("-p")
        .arg(root)
        .arg(format!(":app:assemble{}", mode.gradle_variant()))
        .arg("-Pabi=arm64")
        .arg(format!("-PrustRuntimeJniDir={}", packaged_jni_dir.display()));

    if mode == ApkMode::ReleaseFast {
        gradle_cmd.arg("-PagclioDisableR8=true");
    }
    if mode == ApkMode::IsolatedPreview {
        gradle_cmd.arg("-PisolatedRuntimePreview=true");
    }
    if chroot {
        gradle_cmd.arg("-Pchroot=true");
    }
    if let Some(wfs) = watch_fs {
        gradle_cmd.arg(wfs);
    } else if is_f2fs(root) {
        gradle_cmd.arg("--watch-fs");
    }
    for opt in &gradle_options {
        gradle_cmd.arg(opt);
    }
    if let Some(ks) = &resolved_keystore {
        gradle_cmd.env("ANTIGEM_KEYSTORE", ks);
        gradle_cmd.env("RELEASE_KEY_ALIAS", &release_alias);
    }

    let gradle_timer = StageTimer::start(format!("gradle-{}", mode.gradle_dir()));
    run_cmd(&mut gradle_cmd, "gradlew assemble")?;
    gradle_timer.finish();

    // 4. Verify built APK
    let verify_timer = StageTimer::start("apk-verification");
    let archive_base = if chroot { "Agclio-chroot" } else { "Agclio" };
    let built_apk = root
        .join("app/build/outputs/apk")
        .join(mode.gradle_dir())
        .join(format!("{archive_base}-{}.apk", mode.gradle_dir()));
    if !built_apk.is_file() {
        return Err(format!("Built APK not found at {}", built_apk.display()));
    }

    let entries = list_zip_entries(&built_apk)?;
    fs::write(output_dir.join("apk-entries.txt"), format!("{}\n", entries.join("\n")))
        .map_err(|e| format!("Failed to write apk-entries.txt: {e}"))?;
    let entry_set: HashSet<&str> = entries.iter().map(String::as_str).collect();
    if !entry_set.contains("classes.dex") {
        return Err("APK missing classes.dex".to_string());
    }
    // The bundled Termux am client and rooted chroot script were retired from Android.
    for retired in ["assets/bin/am.apk", "assets/chroot/chrootctl.sh"] {
        if entry_set.contains(retired) {
            return Err(format!("Retired runtime asset found in APK: {retired}"));
        }
    }
    for retired in [
        "assets/bin/agy_ide_bridge",
        "assets/bin/agy_ide_bridge.xz",
        "assets/bin/agy_ide_bridge.sha256",
        "assets/bin/agy_ide_bridge_linux",
        "assets/bin/agy_ide_bridge_linux.xz",
    ] {
        if entry_set.contains(retired) {
            return Err(format!("Retired Go Bridge asset found in APK: {retired}"));
        }
    }

    verify_elf_file(&runtime_core, ElfRole::Pie, None, Some(&built_apk))?;
    verify_elf_file(&packaged_bridge, ElfRole::Pie, None, Some(&built_apk))?;

    if read_zip_entry(&built_apk, "lib/arm64-v8a/libcrest_chroot.so")? != fs::read(&crest_so).map_err(|e| e.to_string())? {
        return Err("APK libcrest_chroot.so differs from verified input".to_string());
    }
    if read_zip_entry(&built_apk, "lib/arm64-v8a/libtermux.so")? != fs::read(&termux_so).map_err(|e| e.to_string())? {
        return Err("APK libtermux.so differs from verified input".to_string());
    }
    for name in ["LICENSE", "NOTICE", "source.txt"] {
        let in_apk = read_zip_entry(&built_apk, &format!("assets/crest/{name}"))?;
        let on_disk = fs::read(crest_dir.join("assets/crest").join(name))
            .map_err(|e| format!("Failed to read assets/crest/{name}: {e}"))?;
        if in_apk != on_disk {
            return Err(format!("APK assets/crest/{name} differs from verified input"));
        }
    }
    if read_zip_entry(&built_apk, "lib/arm64-v8a/libburrow.so")?
        != fs::read(&burrow_so).map_err(|e| e.to_string())?
    {
        return Err("APK libburrow.so differs from verified input".to_string());
    }
    for name in ["LICENSE", "source.txt"] {
        let in_apk = read_zip_entry(&built_apk, &format!("assets/burrow/{name}"))?;
        let on_disk = fs::read(burrow_dir.join("assets/burrow").join(name))
            .map_err(|e| format!("Failed to read assets/burrow/{name}: {e}"))?;
        if in_apk != on_disk {
            return Err(format!("APK assets/burrow/{name} differs from verified input"));
        }
    }
    if read_zip_entry(&built_apk, "lib/arm64-v8a/libagclio_rt.so")?
        != fs::read(&agclio_rt_so).map_err(|e| e.to_string())?
    {
        return Err("APK libagclio_rt.so differs from verified input".to_string());
    }
    {
        let in_apk = read_zip_entry(&built_apk, "assets/agclio-rt/source.txt")?;
        let on_disk = fs::read(agclio_rt_dir.join("assets/agclio-rt/source.txt"))
            .map_err(|e| format!("Failed to read assets/agclio-rt/source.txt: {e}"))?;
        if in_apk != on_disk {
            return Err("APK assets/agclio-rt/source.txt differs from verified input".to_string());
        }
    }

    if read_zip_entry(&built_apk, "lib/arm64-v8a/libagclio_git.so")? != fs::read(&host_git_so).map_err(|e| e.to_string())? {
        return Err("APK local Android Git differs from verified input".into());
    }
    for name in ["COPYING", "source.txt"] {
        let actual = read_zip_entry(&built_apk, &format!("assets/host-git/{name}"))?;
        let expected = fs::read(host_git_dir.join("assets/host-git").join(name)).map_err(|e| e.to_string())?;
        if actual != expected { return Err(format!("APK Host Git notice mismatch: {name}")); }
    }

    let badging = capture_cmd(
        Command::new(&aapt2).args(["dump", "badging"]).arg(&built_apk),
        "aapt2 dump badging",
    )?;
    fs::write(output_dir.join("apk-badging.txt"), &badging)
        .map_err(|e| format!("Failed to write apk-badging.txt: {e}"))?;
    let expected_pkg_line = format!(
        "package: name='{}' versionCode='{}' versionName='{}'",
        mode.expected_package(),
        version.version_code,
        version.version_name
    );
    if !badging.contains(&expected_pkg_line) {
        return Err(format!("APK badging mismatch; expected `{expected_pkg_line}`"));
    }
    if !badging.lines().any(|l| l.trim() == "native-code: 'arm64-v8a'") {
        return Err("APK badging missing native-code: 'arm64-v8a'".to_string());
    }

    if mode.is_signed_release() {
        run_cmd(
            Command::new(&zipalign)
                .args(["-c", "-P", "16", "4"])
                .arg(&built_apk),
            "zipalign 16KB check",
        )?;
        let cert_info = capture_cmd(
            Command::new(&apksigner)
                .args(["verify", "--verbose", "--print-certs"])
                .arg(&built_apk),
            "apksigner verify",
        )?;
        fs::write(output_dir.join("apk-signature.txt"), &cert_info)
            .map_err(|e| format!("Failed to write apk-signature.txt: {e}"))?;
        let actual_cert = cert_info
            .lines()
            .find_map(|l| l.strip_prefix("Signer #1 certificate SHA-256 digest: "))
            .map(|s| s.trim().to_lowercase())
            .ok_or("Failed to parse Signer #1 certificate SHA-256 digest")?;
        if actual_cert != expected_cert {
            return Err("Built APK certificate does not match the Agclio signing certificate.".to_string());
        }
    }

    if mode == ApkMode::Release {
        let mut audit_cmd = Command::new("python3");
        audit_cmd
            .current_dir(root)
            .arg(root.join("native/runtime-core/verify_apk_native.py"))
            .arg(&built_apk);
        if let Some(ndk) = &audit_ndk {
            audit_cmd.arg("--ndk").arg(ndk).args(["--api", "35"]);
        }
        let inventory = capture_cmd(&mut audit_cmd, "verify_apk_native.py")?;
        fs::write(output_dir.join("native-inventory.json"), inventory)
            .map_err(|e| format!("Failed to write native-inventory.json: {e}"))?;

    }

    let suffix = match (chroot, mode) {
        (true, ApkMode::Release) => "-chroot",
        (false, ApkMode::Release) => "",
        (true, ApkMode::ReleaseFast) => "-chroot-fast",
        (false, ApkMode::ReleaseFast) => "-fast",
        (true, ApkMode::IsolatedPreview) => "-chroot-isolated-preview",
        (false, ApkMode::IsolatedPreview) => "-isolated-preview",
        (true, ApkMode::Debug) => "-chroot-debug",
        (false, ApkMode::Debug) => "-debug",
    };
    let final_name = output_name
        .unwrap_or_else(|| format!("Agclio-v{}{suffix}.apk", version.version_name));
    let final_apk = output_dir.join(&final_name);
    fs::copy(&built_apk, &final_apk)
        .map_err(|e| format!("Failed to copy built APK to {}: {e}", final_apk.display()))?;

    fs::copy(host_git_dir.join("host-git-source.tar.gz"), output_dir.join("host-git-source.tar.gz"))
        .map_err(|e| format!("Copy GPLv2 corresponding Git source: {e}"))?;
    let apk_sha = sha256_file(&final_apk)?;
    if let Some(digest) = original_symbol_sha {
        let symbols = output_dir.join("rust-symbols");
        let archive = symbols.join(format!("{digest}.so"));
        if sha256_file(&archive)? != digest {
            return Err("Original Rust symbol archive changed".to_string());
        }
        let record = serde_json::json!({
            "apk_sha256": apk_sha,
            "apk_name": final_name,
            "original_bridge": format!("{digest}.so"),
            "original_bridge_sha256": digest,
            "packaged_bridge_sha256": sha256_file(&packaged_bridge)?,
            "source_commit": apk_source_baseline(root),
        });
        fs::write(symbols.join(format!("apk-{apk_sha}.json")), format!("{record}\n"))
            .map_err(|e| format!("Write Rust symbol manifest: {e}"))?;
    }
    fs::write(output_dir.join("SHA256SUMS"), format!("{apk_sha}  {final_name}\n"))
        .map_err(|e| format!("Failed to write SHA256SUMS: {e}"))?;

    verify_timer.finish();
    drop(temp_keystore_guard);
    println!("[xtask] APK ready: {} (sha256={apk_sha})", final_apk.display());
    total_timer.finish();
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_apk_modes_and_packages() {
        assert_eq!(ApkMode::parse("debug").unwrap().expected_package(), "ai.antidev");
        assert_eq!(ApkMode::parse("isolated-preview").unwrap().expected_package(), "ai.antexec");
        assert_eq!(ApkMode::parse("release-fast").unwrap().expected_package(), "com.agclio");
        assert_eq!(ApkMode::parse("signed-fast").unwrap(), ApkMode::ReleaseFast);
        assert_eq!(ApkMode::parse("release").unwrap().expected_package(), "com.agclio");
        assert_eq!(ApkMode::parse("signed-release").unwrap(), ApkMode::Release);
        assert!(ApkMode::ReleaseFast.is_signed_release());
        assert!(!ApkMode::Debug.is_signed_release());
    }
}
