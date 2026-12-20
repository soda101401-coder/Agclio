use crate::components::{
    extract::{unpack_tar_gz, unpack_zip_prefixed, validate_cli_elf},
    sources::{
        adapt_ndk_build, go_choices, ndk_donor_destination, node_choices,
        parse_android_build_releases, parse_github_tool_release, parse_google_sdk_release,
        sdk_package_spec, stable_rust_version, ToolRelease,
    },
    store::{Key, Store, TOOL_TARGET},
    workspace::ToolWorkspace,
};
use flate2::{write::GzEncoder, Compression};
use std::{
    fs::{self, File},
    io::Write,
    os::unix::fs::PermissionsExt,
};
use tar::Builder;
use tempfile::TempDir;
use zip::{write::SimpleFileOptions, ZipWriter};

const SAMPLE_SHA256: &str = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
const SAMPLE_SHA256_B: &str = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";

#[tokio::test]
async fn store_publish_activate_inventory_and_deactivate() {
    let tmp = TempDir::new().unwrap();
    let store = Store::new(tmp.path());
    let stage = tmp.path().join(".stage-test-node");
    fs::create_dir_all(stage.join("bin")).unwrap();
    let bin = stage.join("bin/node");
    fs::write(&bin, b"#!/bin/sh\necho hi\n").unwrap();
    fs::set_permissions(&bin, fs::Permissions::from_mode(0o700)).unwrap();
    fs::write(stage.join(".agclio-source-sha256"), format!("{SAMPLE_SHA256}\n")).unwrap();

    let key = Key {
        name: "node".to_owned(),
        target: TOOL_TARGET.to_owned(),
        version: "local-fixture".to_owned(),
    };
    store.publish(&key, &stage).unwrap();

    let active_path = store.active("node", TOOL_TARGET).unwrap();
    assert!(active_path.ends_with("node/linux-arm64/local-fixture/bin/node"));

    let inv = store.inventory_tool("node");
    assert_eq!(inv.active.as_deref(), Some("local-fixture"));
    assert_eq!(inv.releases.len(), 1);
    assert!(inv.bytes > 0);

    store.deactivate("node", TOOL_TARGET).unwrap();
    let inv2 = store.inventory_tool("node");
    assert_eq!(inv2.active, None);
    assert_eq!(inv2.releases.len(), 1);

    let version = crate::components::install_tool_version(&store, "node", &key.version, |line| {
        assert_eq!(line, format!("Reusing node {}", key.version));
    })
    .await
    .unwrap();
    assert_eq!(version, key.version);
    assert_eq!(store.active("node", TOOL_TARGET).unwrap(), active_path);
}

#[test]
fn workspace_lock_and_interrupted_cleanup() {
    let tmp = TempDir::new().unwrap();
    let store = Store::new(tmp.path());

    // Pre-create interrupted artifacts and an unrelated generic .stage- dir.
    let interrupted_stage = tmp.path().join(".stage-tool-node--old");
    let unrelated_stage = tmp.path().join(".stage-unrelated");
    fs::create_dir_all(&interrupted_stage).unwrap();
    fs::create_dir_all(&unrelated_stage).unwrap();
    let work_dir = tmp.path().join(".tool-work/node");
    fs::create_dir_all(&work_dir).unwrap();
    let partial = work_dir.join(".partial-123");
    let cached_keep = work_dir.join(format!("archive-{SAMPLE_SHA256}"));
    let cached_drop = work_dir.join(format!("archive-{SAMPLE_SHA256_B}"));
    fs::write(&partial, b"partial").unwrap();
    fs::write(&cached_keep, b"keep").unwrap();
    fs::write(&cached_drop, b"drop").unwrap();

    let ws = ToolWorkspace::open(&store, "node").unwrap();
    assert!(!interrupted_stage.exists());
    assert!(unrelated_stage.exists());
    assert!(!partial.exists());

    // Second concurrent lock on same tool must fail with WouldBlock.
    let second = ToolWorkspace::open(&store, "node");
    assert!(second.is_err());

    ws.keep_archives(&[ToolRelease {
        version: "v22.14.0".to_owned(),
        url: "https://nodejs.org/dist/v22.14.0/node-v22.14.0-linux-arm64.tar.gz".to_owned(),
        sha: SAMPLE_SHA256.to_owned(),
        prefix: "node-v22.14.0-linux-arm64".to_owned(),
    }])
    .unwrap();
    assert!(cached_keep.exists());
    assert!(!cached_drop.exists());

    ws.clear_archives().unwrap();
    assert!(!cached_keep.exists());
}

#[test]
fn parsers_enforce_official_metadata_and_digests() {
    let node_json = r#"[
        {"version":"v23.0.0","lts":false,"files":["linux-arm64"]},
        {"version":"v22.14.0","lts":"Jod","files":["linux-arm64","linux-x64"]},
        {"version":"v20.18.0","lts":"Iron","files":["linux-x64"]}
    ]"#;
    let nodes = node_choices(node_json).unwrap();
    assert_eq!(nodes.len(), 1);
    assert_eq!(nodes[0].version, "v22.14.0");

    let go_json = format!(
        r#"[
            {{"version":"go1.24.1","stable":true,"files":[{{"filename":"go1.24.1.linux-arm64.tar.gz","os":"linux","arch":"arm64","kind":"archive","sha256":"{SAMPLE_SHA256}"}}]}},
            {{"version":"go1.25rc1","stable":false,"files":[]}}
        ]"#
    );
    let gos = go_choices(&go_json).unwrap();
    assert_eq!(gos.len(), 1);
    assert_eq!(gos[0].version, "go1.24.1");

    let gh_missing_digest = r#"{
        "tag_name":"v1.0.0",
        "assets":[{"name":"jq-linux-arm64","digest":"","browser_download_url":"https://github.com/jqlang/jq/releases/download/v1.0.0/jq-linux-arm64"}]
    }"#;
    assert!(parse_github_tool_release("jq", "jqlang/jq", r"^jq-linux-arm64$", gh_missing_digest).is_err());

    let rust_manifest = "[pkg.rust]\nversion = \"1.86.0 (05f9846f8 2025-03-31)\"\n";
    assert_eq!(stable_rust_version(rust_manifest).unwrap(), "1.86.0");

    let build_tools_json = format!(
        r#"{{
            "tag_name": "platform-tools-36.0.0",
            "assets": [
                {{"name":"aapt2","digest":"sha256:{SAMPLE_SHA256}","browser_download_url":"https://github.com/Commit451/android-arm-build-tools/releases/download/platform-tools-36.0.0/aapt2"}},
                {{"name":"aidl","digest":"sha256:{SAMPLE_SHA256}","browser_download_url":"https://github.com/Commit451/android-arm-build-tools/releases/download/platform-tools-36.0.0/aidl"}},
                {{"name":"zipalign","digest":"sha256:{SAMPLE_SHA256}","browser_download_url":"https://github.com/Commit451/android-arm-build-tools/releases/download/platform-tools-36.0.0/zipalign"}},
                {{"name":"split-select","digest":"sha256:{SAMPLE_SHA256}","browser_download_url":"https://github.com/Commit451/android-arm-build-tools/releases/download/platform-tools-36.0.0/split-select"}}
            ]
        }}"#
    );
    assert_eq!(parse_android_build_releases(&build_tools_json).unwrap().len(), 4);

    let sdk_xml = r#"<sdk:sdk-repository>
        <remotePackage path="platforms;android-36">
            <uses-license ref="android-sdk-license"/>
            <channelRef ref="channel-0"/>
            <archives><archive><complete>
                <size>12345</size>
                <checksum type="sha1">0123456789abcdef0123456789abcdef01234567</checksum>
                <url>platform-36_r01.zip</url>
            </complete></archive></archives>
        </remotePackage>
    </sdk:sdk-repository>"#;
    let rel = parse_google_sdk_release(sdk_xml, sdk_package_spec("android-platform-36").unwrap()).unwrap();
    assert_eq!(rel.version, "platform-36_r01-0123456789ab");
    assert_eq!(rel.sha, "sha1:0123456789abcdef0123456789abcdef01234567");

    assert_eq!(
        ndk_donor_destination("android-ndk-r28c/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/include/stdio.h").as_deref(),
        Some("ndk/28.2.13676358/toolchains/llvm/prebuilt/linux-aarch64/sysroot/usr/include/stdio.h")
    );
    assert_eq!(
        ndk_donor_destination("android-ndk-r28c/toolchains/llvm/prebuilt/linux-x86_64/bin/clang"),
        None
    );
}

#[test]
fn tar_and_zip_extraction_rejects_traversal_and_symlink_escape() {
    let tmp = TempDir::new().unwrap();
    let archive_path = tmp.path().join("bad.tar.gz");
    {
        let f = File::create(&archive_path).unwrap();
        let enc = GzEncoder::new(f, Compression::fast());
        let mut tar = Builder::new(enc);
        let mut hdr = tar::Header::new_gnu();
        hdr.set_entry_type(tar::EntryType::Symlink);
        hdr.set_size(0);
        hdr.set_cksum();
        tar.append_link(&mut hdr, "pkg/bin/escape", "../../../etc/passwd").unwrap();
        tar.finish().unwrap();
    }
    let stage = tmp.path().join("stage");
    fs::create_dir_all(&stage).unwrap();
    assert!(unpack_tar_gz(&archive_path, &stage, "pkg").is_err());

    let zip_path = tmp.path().join("bad.zip");
    {
        let f = File::create(&zip_path).unwrap();
        let mut zip = ZipWriter::new(f);
        zip.start_file("gradle-8/../../evil.txt", SimpleFileOptions::default()).unwrap();
        zip.write_all(b"evil").unwrap();
        zip.finish().unwrap();
    }
    let stage2 = tmp.path().join("stage2");
    fs::create_dir_all(&stage2).unwrap();
    let zip = zip::ZipArchive::new(File::open(zip_path).unwrap()).unwrap();
    assert!(unpack_zip_prefixed(zip, &stage2, "gradle-8").is_err());
}

#[test]
fn elf_validation_rejects_non_elf_and_accepts_aarch64_static_elf() {
    let tmp = TempDir::new().unwrap();
    let bad = tmp.path().join("not-elf");
    fs::write(&bad, b"#!/bin/sh\n").unwrap();
    fs::set_permissions(&bad, fs::Permissions::from_mode(0o700)).unwrap();
    assert!(validate_cli_elf(&bad, TOOL_TARGET).is_err());

    // Minimal valid ELF64 LE AArch64 ET_DYN with 0 program headers
    let mut elf = [0u8; 64];
    elf[0..4].copy_from_slice(b"\x7fELF");
    elf[4] = 2; // ELFCLASS64
    elf[5] = 1; // ELFDATA2LSB
    elf[16..18].copy_from_slice(&3u16.to_le_bytes()); // ET_DYN
    elf[18..20].copy_from_slice(&183u16.to_le_bytes()); // EM_AARCH64
    elf[54..56].copy_from_slice(&56u16.to_le_bytes()); // e_phentsize
    elf[56..58].copy_from_slice(&0u16.to_le_bytes()); // e_phnum
    let good = tmp.path().join("aarch64-elf");
    fs::write(&good, &elf).unwrap();
    fs::set_permissions(&good, fs::Permissions::from_mode(0o700)).unwrap();
    assert!(validate_cli_elf(&good, TOOL_TARGET).is_ok());
    use crate::components::store::X64_CLI_TARGET;
    assert!(validate_cli_elf(&good, X64_CLI_TARGET).is_err());
    elf[18..20].copy_from_slice(&62u16.to_le_bytes()); // EM_X86_64
    let x64 = tmp.path().join("x64-elf");
    fs::write(&x64, &elf).unwrap();
    fs::set_permissions(&x64, fs::Permissions::from_mode(0o700)).unwrap();
    assert!(validate_cli_elf(&x64, X64_CLI_TARGET).is_ok());
    assert!(validate_cli_elf(&x64, TOOL_TARGET).is_err());
}

fn arm64_cli_elf(interpreter: &[u8]) -> Vec<u8> {
    let mut elf = [0u8; 120];
    elf[..6].copy_from_slice(b"\x7fELF\x02\x01");
    elf[16..18].copy_from_slice(&3u16.to_le_bytes());
    elf[18..20].copy_from_slice(&183u16.to_le_bytes());
    elf[32..40].copy_from_slice(&64u64.to_le_bytes());
    elf[54..56].copy_from_slice(&56u16.to_le_bytes());
    elf[56..58].copy_from_slice(&1u16.to_le_bytes());
    elf[64..68].copy_from_slice(&3u32.to_le_bytes());
    elf[72..80].copy_from_slice(&120u64.to_le_bytes());
    elf[96..104].copy_from_slice(&(interpreter.len() as u64).to_le_bytes());
    [elf.as_slice(), interpreter].concat()
}

#[test]
fn arm64_cli_variants_require_the_matching_dynamic_loader() {
    use crate::components::store::ARM64_MUSL_CLI_TARGET;
    let tmp = TempDir::new().unwrap();
    let binary = tmp.path().join("cli");
    for (interpreter, matching, other) in [
        (&b"/lib/ld-musl-aarch64.so.1\0"[..], ARM64_MUSL_CLI_TARGET, TOOL_TARGET),
        (&b"/lib/ld-linux-aarch64.so.1\0"[..], TOOL_TARGET, ARM64_MUSL_CLI_TARGET),
    ] {
        fs::write(&binary, arm64_cli_elf(interpreter)).unwrap();
        fs::set_permissions(&binary, fs::Permissions::from_mode(0o700)).unwrap();
        assert!(validate_cli_elf(&binary, matching).is_ok());
        assert!(validate_cli_elf(&binary, other).is_err());
    }
}

#[test]
fn server_cli_target_does_not_change_android_component_target() {
    use crate::components::store::X64_CLI_TARGET;
    let tmp = TempDir::new().unwrap();
    let android = Store::new(tmp.path());
    let server = Store::for_server(tmp.path());
    for tool in ["codex", "claude", "opencode", "agy"] {
        assert_eq!(android.target_for(tool), TOOL_TARGET);
        assert_eq!(server.target_for(tool), if cfg!(all(target_os = "linux", target_arch = "x86_64")) { X64_CLI_TARGET } else { TOOL_TARGET });
    }
    assert_eq!(server.target_for("android-ndk-28"), TOOL_TARGET);
}

#[test]
fn ndk_build_adaptation_replaces_exact_anchors() {
    let tmp = TempDir::new().unwrap();
    let root = tmp.path().join("ndk/28.2.13676358");
    fs::create_dir_all(root.join("build/tools")).unwrap();
    fs::create_dir_all(root.join("build/cmake")).unwrap();
    fs::create_dir_all(root.join("build/core")).unwrap();
    fs::create_dir_all(root.join("toolchains/llvm/prebuilt/linux-aarch64")).unwrap();
    fs::write(
        root.join("build/tools/ndk_bin_common.sh"),
        "  arm64) HOST_ARCH=arm64;;\n  HOST_TAG=darwin-x86_64\nfi\n",
    )
    .unwrap();
    fs::write(
        root.join("build/cmake/android.toolchain.cmake"),
        "  set(ANDROID_HOST_TAG linux-x86_64)\n",
    )
    .unwrap();
    fs::write(
        root.join("build/cmake/android-legacy.toolchain.cmake"),
        "  set(ANDROID_HOST_TAG linux-x86_64)\n",
    )
    .unwrap();
    fs::write(
        root.join("build/core/init.mk"),
        "    HOST_ARCH := x86\n    HOST_ARCH64 := x86_64\n    HOST_PYTHON := python\n",
    )
    .unwrap();
    let ndk_build = root.join("ndk-build");
    fs::write(&ndk_build, "#!/bin/sh\n").unwrap();
    fs::set_permissions(&ndk_build, fs::Permissions::from_mode(0o700)).unwrap();

    adapt_ndk_build(tmp.path()).unwrap();
    let alias = fs::read_link(root.join("toolchains/llvm/prebuilt/linux-x86_64")).unwrap();
    assert_eq!(alias.to_string_lossy(), "linux-aarch64");
}

#[test]
fn multi_target_inventory_keeps_targets_independent() {
    let tmp = TempDir::new().unwrap();
    let store = Store::new(tmp.path());
    for (target, ver, interpreter) in [
        ("linux-arm64", "1.0.0", &b"/lib/ld-linux-aarch64.so.1\0"[..]),
        ("linux-arm64-musl", "2.0.0", &b"/lib/ld-musl-aarch64.so.1\0"[..]),
    ] {
        let stage = tmp.path().join(format!(".stage-{target}"));
        fs::create_dir_all(&stage).unwrap();
        let bin = stage.join("agy");
        fs::write(&bin, arm64_cli_elf(interpreter)).unwrap();
        fs::set_permissions(&bin, fs::Permissions::from_mode(0o700)).unwrap();
        fs::write(stage.join(".agclio-source-sha256"), format!("{}\n", "a".repeat(64))).unwrap();
        let key = Key {
            name: "agy".to_owned(),
            target: target.to_owned(),
            version: ver.to_owned(),
        };
        store.publish(&key, &stage).unwrap();
    }
    let inv = store.inventory_tool("agy");
    assert_eq!(inv.active.as_deref(), Some("1.0.0"));
    assert_eq!(inv.targets.len(), 2);
    assert_eq!(inv.targets[0].target, "linux-arm64");
    assert_eq!(inv.targets[0].active.as_deref(), Some("1.0.0"));
    assert_eq!(inv.targets[1].target, "linux-arm64-musl");
    assert_eq!(inv.targets[1].active.as_deref(), Some("2.0.0"));
    // Deactivating one target leaves the other target intact.
    store.deactivate("agy", "linux-arm64").unwrap();
    let after = store.inventory_tool("agy");
    assert_eq!(after.active, None);
    let musl = after.targets.iter().find(|t| t.target == "linux-arm64-musl").unwrap();
    assert_eq!(musl.active.as_deref(), Some("2.0.0"));
}
