mod apk;
mod elf;
mod executors;
mod rust_build;
mod util;
mod version;

use std::env;
use std::process;

fn print_usage() {
    eprintln!(
        "\
Agclio unified build orchestrator (cargo xtask)

Usage:
  cargo xtask <command> [options]

Commands:
  version            Validate version.json and export CI metadata / release notes
  verify-elf         Validate ARM64 Android ELF 16KB geometry, role, SONAME, and APK copy
  rust-android       Cross-compile agclio-runtime-core / agclio-local-bridge for ARM64 Android
  rust-test          Run Rust workspace unit tests and host process smoke tests
  rust-validate      Check workspace boundary, host targets, and optional Android NDK target
  linux-server       Build, test, and package Linux server binaries (x86_64 / aarch64)
  native-executors   Manage decoupled Crest, Termux JNI, PRoot, and Burrow bundles
                     (fingerprint | build | verify | package | prepare)
  apk                Assemble and verify ARM64 Android APK
                     (--mode debug|isolated-preview|release-fast|release)
"
    );
}

fn run() -> util::Result<()> {
    let args: Vec<String> = env::args().skip(1).collect();
    let Some(cmd) = args.first().map(String::as_str) else {
        print_usage();
        return Err("Missing command".to_string());
    };
    let rest = &args[1..];
    let root = util::repo_root()?;

    match cmd {
        "-h" | "--help" | "help" => {
            print_usage();
            Ok(())
        }
        "version" => version::run_version_cmd(&root, rest),
        "verify-elf" => elf::run_verify_elf_cmd(rest),
        "rust-android" => rust_build::run_rust_android_cmd(&root, rest),
        "rust-test" => rust_build::run_rust_test_cmd(&root, rest),
        "rust-validate" => rust_build::run_rust_validate_cmd(&root, rest),
        "linux-server" => rust_build::run_linux_server_cmd(&root, rest),
        "native-executors" => executors::run_native_executors_cmd(&root, rest),
        "apk" => apk::run_apk_cmd(&root, rest),
        other => {
            print_usage();
            Err(format!("Unknown xtask command: {other}"))
        }
    }
}

fn main() {
    if let Err(err) = run() {
        eprintln!("[xtask] ERROR: {err}");
        process::exit(1);
    }
}
