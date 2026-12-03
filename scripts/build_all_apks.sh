#!/usr/bin/env bash
set -euo pipefail

# -----------------------------------------------------------------------------
# AntiGem APK Build & Output Packager
# Builds the Go-free ARM64 app. --chroot preserves the historical package suffix;
# rooted chroot terminals and system management do not require a bundled Bridge.
# -----------------------------------------------------------------------------

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
OUTPUT_DIR="${ROOT_DIR}/output"

MODE="debug"
CHROOT=""
ISOLATED_PREVIEW=false
AUDIT_NDK=""
WATCH_FS=""
GRADLE_OPTIONS=()
started=$SECONDS
stage=arguments
trap 'printf "[build] FAILED stage=%s line=%s elapsed=%ss\n" "$stage" "$LINENO" "$((SECONDS-started))" >&2' ERR
begin_stage() { stage=$1; stage_started=$SECONDS; printf "[build] %s started\n" "$stage"; }
end_stage() { printf "[build] %s completed in %ss\n" "$stage" "$((SECONDS-stage_started))"; }
RUST_JNI_DIR="${AGCLIO_RUST_JNI_DIR:-}"
PROOT_DIR="${AGCLIO_PROOT_DIR:-}"
for arg in "$@"; do
    case "$arg" in
        --release|-r) MODE="release" ;;
        --x86_64) echo "Go-free x86_64 APK is unavailable until its native Rust runtime is packaged." >&2; exit 1 ;;
        --chroot) CHROOT="true" ;;
        --isolated-preview) ISOLATED_PREVIEW=true ;;
        --audit-ndk=*) AUDIT_NDK="${arg#*=}" ;;
        --watch-fs|--no-watch-fs) WATCH_FS="$arg" ;;
        --rust-jni-dir=*) RUST_JNI_DIR="${arg#*=}" ;;
        --proot-dir=*) PROOT_DIR="${arg#*=}" ;;
        --offline|--profile|--configuration-cache|--no-configuration-cache|--build-cache|--no-build-cache) GRADLE_OPTIONS+=("$arg") ;;
        --max-workers=*|--no-parallel|--no-daemon) GRADLE_OPTIONS+=("$arg") ;;
        *) printf "Unknown build option: %s\n" "$arg" >&2; exit 2 ;;
    esac
done
begin_stage signing-preflight
if [[ "$MODE" == release && "$ISOLATED_PREVIEW" == true ]]; then
    echo "Isolated preview is a debug APK." >&2
    exit 2
fi
SDK_DIR=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
AAPT2="$SDK_DIR/build-tools/36.0.0/aapt2"
if [[ -z "$SDK_DIR" || ! -x "$AAPT2" ]]; then
    echo "Android SDK Build Tools 36.0.0 are required." >&2
    exit 1
fi
if [[ "$MODE" == release ]]; then
    export ANTIGEM_KEYSTORE="${ANTIGEM_KEYSTORE:-${ROOT_DIR}/app/release.jks}"
    export RELEASE_KEY_ALIAS="${RELEASE_KEY_ALIAS:-antigem}"
    if [[ ! -r "$ANTIGEM_KEYSTORE" || ! -f "$ANTIGEM_KEYSTORE" || -z "${RELEASE_KEYSTORE_PASSWORD:-}" ]]; then
        echo "Release requires a readable keystore and RELEASE_KEYSTORE_PASSWORD inside the build shell." >&2
        exit 1
    fi

    APKSIGNER="$SDK_DIR/build-tools/36.0.0/apksigner"
    ZIPALIGN="$SDK_DIR/build-tools/36.0.0/zipalign"
    if [[ -z "$SDK_DIR" || ! -x "$APKSIGNER" || ! -x "$ZIPALIGN" ]]; then
        echo "Release requires Android SDK Build Tools 36.0.0 for APK signature verification." >&2
        exit 1
    fi

    EXPECTED_CERT=$(<"${ROOT_DIR}/.github/release/antigem-cn-cert.sha256")
    if ! KEYSTORE_CERT=$(keytool -exportcert -keystore "$ANTIGEM_KEYSTORE" \
        -storepass:env RELEASE_KEYSTORE_PASSWORD -alias "$RELEASE_KEY_ALIAS" | sha256sum) ||
        [[ "${KEYSTORE_CERT%% *}" != "$EXPECTED_CERT" ]]; then
        echo "Release keystore certificate does not match the AntiGem CN signing certificate." >&2
        exit 1
    fi
fi

end_stage
begin_stage native-inputs
if [[ "$RUST_JNI_DIR" != /* ]]; then
    echo "ARM64 builds require an absolute --rust-jni-dir or AGCLIO_RUST_JNI_DIR." >&2
    exit 1
fi
RUNTIME_CORE="$RUST_JNI_DIR/arm64-v8a/libagclio_runtime_core.so"
LOCAL_BRIDGE="$RUST_JNI_DIR/arm64-v8a/libagclio_local_bridge.so"
CREST_DIR="$ROOT_DIR/app/build/crest"
CREST="$CREST_DIR/jniLibs/arm64-v8a/libcrest_chroot.so"
TERMUX_JNI="$ROOT_DIR/app/build/termux-jni/jniLibs/arm64-v8a/libtermux.so"
# Check supplied inputs before spending time building PRoot.
for library in "$RUNTIME_CORE" "$LOCAL_BRIDGE" "$CREST" "$TERMUX_JNI"; do
    if [[ ! -s "$library" || ! -r "$library" ]]; then
        printf 'Missing ARM64 runtime input: %s\n' "$library" >&2
        exit 1
    fi
done
# Reuse a verified source bundle for this exact source identity. Keep the
# cache outside the checkout; the builder itself publishes atomically.
if [[ -z "$PROOT_DIR" ]]; then
    sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
    ndk=${ANDROID_NDK_HOME:-"$sdk/ndk/28.2.13676358"}
    cache_root=${AGCLIO_NATIVE_CACHE_DIR:-"${XDG_CACHE_HOME:-$HOME/.cache}/agclio/native"}
    [[ "$cache_root" == /* ]] || { echo "Native cache must use an absolute path" >&2; exit 1; }
    mkdir -p "$cache_root"
    cache_root=$(cd "$cache_root" && pwd -P)
    case "$cache_root/" in
        "$ROOT_DIR/"*) echo "Native cache must be outside the checkout" >&2; exit 1 ;;
    esac
    cache_key=$(
        cd "$ROOT_DIR"
        {
            printf '%s\n' 'enhanced-v1'
            sha256sum native/proot/source-lock.json native/proot/talloc-cross-answers.txt \
                native/proot/patches/*.patch scripts/build-proot-source.py \
                scripts/verify-proot-bundle.py scripts/proot_source_identity.py \
                native/runtime-core/verify_elf.py
            grep -E '^[[:space:]]*minSdk[[:space:]]*=' app/build.gradle.kts
        } | sha256sum | cut -d ' ' -f 1
    )
    entry="$cache_root/proot-$cache_key"
    command -v flock >/dev/null || { echo "Install flock or specify --proot-dir with a verified bundle" >&2; exit 1; }
    (
        flock -x 9
        if [[ ! -e "$entry" ]]; then
            stage=$(mktemp -d "$cache_root/.proot-stage.XXXXXXXX")
            trap 'rm -rf -- "$stage"' EXIT
            python3 "$ROOT_DIR/scripts/build-proot-source.py" "$stage/bundle" --profile enhanced --ndk "$ndk" --jobs "${AGCLIO_NATIVE_JOBS:-$(nproc)}"
            sha256sum "$stage/bundle/assets/proot/provenance.json" | cut -d ' ' -f 1 > "$stage/provenance.sha256"
            digest=$(<"$stage/provenance.sha256")
            python3 "$ROOT_DIR/scripts/verify-proot-bundle.py" "$stage/bundle" --profile enhanced --provenance-sha256 "$digest"
            mv -T "$stage" "$entry"
            trap - EXIT
        else
            echo "Reusing locked PRoot bundle: $entry"
        fi
    ) 9>"$entry.lock"
    PROOT_DIR="$entry/bundle"
    PROOT_DIGEST=$(<"$entry/provenance.sha256")
else
    [[ "$PROOT_DIR" == /* ]] || { echo "PRoot source bundle must use an absolute path" >&2; exit 1; }
    PROOT_DIGEST=${AGCLIO_PROOT_SHA256:-$(sha256sum "$PROOT_DIR/assets/proot/provenance.json" | cut -d ' ' -f 1)}
fi
# PRoot verification includes the complete required native file set.
python3 "$ROOT_DIR/scripts/verify-proot-bundle.py" "$PROOT_DIR" --profile enhanced --provenance-sha256 "$PROOT_DIGEST"
python3 "$ROOT_DIR/native/runtime-core/verify_elf.py" "$RUNTIME_CORE"
python3 "$ROOT_DIR/native/runtime-core/verify_elf.py" "$LOCAL_BRIDGE"
bash "$ROOT_DIR/scripts/build-crest-executor.sh" --verify "$CREST_DIR"
end_stage

verify_runtime_apk() {
    local apk=$1 name
    unzip -Z1 "$apk" > "$OUTPUT_DIR/apk-entries.txt"
    grep -Fxq classes.dex "$OUTPUT_DIR/apk-entries.txt"
    grep -Fxq assets/bin/am.apk "$OUTPUT_DIR/apk-entries.txt"
    if grep -Exq 'assets/bin/(agy_ide_bridge|agy_ide_bridge\.xz|agy_ide_bridge\.sha256|agy_ide_bridge_linux|agy_ide_bridge_linux\.xz)' "$OUTPUT_DIR/apk-entries.txt"; then
        echo "Retired Go Bridge asset in APK." >&2
        return 1
    fi
    python3 "$ROOT_DIR/native/runtime-core/verify_elf.py" "$RUNTIME_CORE" "$apk"
    python3 "$ROOT_DIR/native/runtime-core/verify_elf.py" "$LOCAL_BRIDGE" "$apk"
    python3 "$ROOT_DIR/scripts/verify-proot-bundle.py" "$PROOT_DIR" --profile enhanced --provenance-sha256 "$PROOT_DIGEST" --apk "$apk"
    unzip -p "$apk" lib/arm64-v8a/libcrest_chroot.so | cmp - "$CREST"
    unzip -p "$apk" lib/arm64-v8a/libtermux.so | cmp - "$TERMUX_JNI"
    for name in LICENSE NOTICE source.txt; do
        unzip -p "$apk" "assets/crest/$name" | cmp - "$CREST_DIR/assets/crest/$name"
    done
    "$AAPT2" dump badging "$apk" > "$OUTPUT_DIR/apk-badging.txt"
    grep -Fq "package: name='$EXPECTED_PACKAGE' versionCode='$VERSION_CODE' versionName='$VERSION_NAME'" "$OUTPUT_DIR/apk-badging.txt"
    grep -Fxq "native-code: 'arm64-v8a'" "$OUTPUT_DIR/apk-badging.txt"
    if [[ "$MODE" == release ]]; then
        local -a audit_args=()
        if [[ -n "$AUDIT_NDK" ]]; then audit_args=(--ndk "$AUDIT_NDK" --api 35); fi
        python3 "$ROOT_DIR/native/runtime-core/verify_apk_native.py" "$apk" "${audit_args[@]}" > "$OUTPUT_DIR/native-inventory.json"
    fi
}


# file names: the arm64 build has none of these suffixes (the in-app updater asks for the name of its own build)
SUFFIX=""
ARCHIVE="antiGem"
EXPECTED_PACKAGE=ai.antidev
if [[ "$MODE" == release ]]; then EXPECTED_PACKAGE=ai.antigcn; fi
GRADLE_ARGS=(-Pabi=arm64 "${GRADLE_OPTIONS[@]}")
GRADLE_ARGS+=("-PrustRuntimeJniDir=$RUST_JNI_DIR" -PprootProfile=enhanced "-PprootCandidateDir=$PROOT_DIR" "-PprootProvenanceSha256=$PROOT_DIGEST")
# The phone's adev setup disables file watching. On local F2FS, retaining
# Gradle's file snapshots avoids rescanning app inputs in the same daemon.
if [[ -z "$WATCH_FS" && "$(stat -f -c %T "$ROOT_DIR" 2>/dev/null)" == f2fs ]]; then
    WATCH_FS=--watch-fs
fi
if [[ -n "$WATCH_FS" ]]; then
    GRADLE_ARGS+=("$WATCH_FS")
fi
if [[ "$ISOLATED_PREVIEW" == true ]]; then
    EXPECTED_PACKAGE=ai.antexec
    GRADLE_ARGS+=(-PisolatedRuntimePreview=true)
fi
if [[ "${CHROOT}" == "true" ]]; then
    SUFFIX="-chroot"
    ARCHIVE="antiGem-chroot"
    GRADLE_ARGS+=(-Pchroot=true)
fi

echo "================================================================="
echo "🚀 Building AntiGem Packages in [${MODE^^}] mode for arm64${SUFFIX:+ (${SUFFIX#-})}"
echo "================================================================="

# The Gradle build and artifact naming use the same version metadata.
version=$(python3 - "$ROOT_DIR/version.json" <<'PY'
import json, pathlib, sys
path = pathlib.Path(sys.argv[1])
v = json.loads(path.read_text()) if path.exists() else {}
print(v.get("version_name", "1.0.0"))
print(v.get("version_code", 1))
PY
)
VERSION_NAME=${version%%$'\n'*}
VERSION_CODE=${version##*$'\n'}
echo "📦 Version Name: v${VERSION_NAME} (Code: ${VERSION_CODE})"
mkdir -p "$OUTPUT_DIR"

begin_stage "gradle-$MODE"
"$ROOT_DIR/gradlew" -p "$ROOT_DIR" ":app:assemble${MODE^}" "${GRADLE_ARGS[@]}"
end_stage

begin_stage "$MODE-verification"
apk="$ROOT_DIR/app/build/outputs/apk/$MODE/$ARCHIVE-$MODE.apk"
verify_runtime_apk "$apk"
artifact_suffix="$SUFFIX"
if [[ "$MODE" == release ]]; then
    "$ZIPALIGN" -c -P 16 4 "$apk"
    CERT_INFO=$("$APKSIGNER" verify --verbose --print-certs "$apk")
    printf '%s\n' "$CERT_INFO" > "$OUTPUT_DIR/apk-signature.txt"
    ACTUAL_CERT=$(sed -n 's/^Signer #1 certificate SHA-256 digest: //p' <<< "$CERT_INFO")
    if [[ "${ACTUAL_CERT,,}" != "$EXPECTED_CERT" ]]; then
        echo "Built APK certificate does not match the AntiGem CN signing certificate." >&2
        exit 1
    fi
    tar -czf "$OUTPUT_DIR/Agclio-v$VERSION_NAME-proot-source.tar.gz" -C "$PROOT_DIR" sources assets/proot
elif [[ "$ISOLATED_PREVIEW" == true ]]; then
    artifact_suffix+="-isolated-preview"
else
    artifact_suffix+="-debug"
fi
cp "$apk" "$OUTPUT_DIR/AntiGem-v$VERSION_NAME$artifact_suffix.apk"
end_stage

echo ""
echo "================================================================="
printf "[build] Total elapsed: %ss\n" "$((SECONDS-started))"
echo "✅ Build Complete! Generated Artifacts in: ${OUTPUT_DIR}"
echo "================================================================="
ls -lh "${OUTPUT_DIR}"/* 2>/dev/null || true
echo "================================================================="
