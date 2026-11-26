#!/usr/bin/env bash
set -euo pipefail

# -----------------------------------------------------------------------------
# AntiGem APK Build & Output Packager
# Builds the app (ai.antigcn for release). --x86_64 builds the x86_64 APK instead of the arm64 one (gradle -Pabi=x86_64);
# --chroot builds the arm64 APK with the Ubuntu chroot's Linux bridge (gradle -Pchroot=true). The normal arm64 release
# leaves that bridge out; the x86_64 APK always has it. Debug builds have it unless gradle -Pchroot=false.
# -----------------------------------------------------------------------------

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
OUTPUT_DIR="${ROOT_DIR}/output"

MODE="debug"
ABI="arm64"
CHROOT=""
WATCH_FS=""
for arg in "$@"; do
    case "$arg" in
        --release|-r) MODE="release" ;;
        --x86_64) ABI="x86_64" ;;
        --chroot) CHROOT="true" ;;
        --watch-fs|--no-watch-fs) WATCH_FS="$arg" ;;
    esac
done
if [[ "$MODE" == release ]]; then
    export ANTIGEM_KEYSTORE="${ANTIGEM_KEYSTORE:-${ROOT_DIR}/app/release.jks}"
    export RELEASE_KEY_ALIAS="${RELEASE_KEY_ALIAS:-antigem}"
    if [[ ! -r "$ANTIGEM_KEYSTORE" || ! -f "$ANTIGEM_KEYSTORE" || -z "${RELEASE_KEYSTORE_PASSWORD:-}" ]]; then
        echo "Release requires a readable keystore and RELEASE_KEYSTORE_PASSWORD inside the build shell." >&2
        exit 1
    fi

    SDK_DIR=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
    APKSIGNER="$SDK_DIR/build-tools/36.0.0/apksigner"
    if [[ -z "$SDK_DIR" || ! -x "$APKSIGNER" ]]; then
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

# file names: the arm64 build has none of these suffixes (the in-app updater asks for the name of its own build)
SUFFIX=""
ARCHIVE="antiGem"
BRIDGE_ARCH="arm64"
GRADLE_ARGS=(-Pabi="${ABI}")
# The phone's adev setup disables file watching. On local F2FS, retaining
# Gradle's file snapshots avoids rescanning app inputs in the same daemon.
if [[ -z "$WATCH_FS" && "$(stat -f -c %T "$ROOT_DIR" 2>/dev/null)" == f2fs ]]; then
    WATCH_FS=--watch-fs
fi
if [[ -n "$WATCH_FS" ]]; then
    GRADLE_ARGS+=("$WATCH_FS")
fi
if [[ "${ABI}" == "x86_64" ]]; then
    SUFFIX="-x86_64"
    ARCHIVE="antiGem-x86_64"
    BRIDGE_ARCH="amd64"
elif [[ "${CHROOT}" == "true" ]]; then
    SUFFIX="-chroot"
    ARCHIVE="antiGem-chroot"
    GRADLE_ARGS+=(-Pchroot=true)
fi

echo "================================================================="
echo "🚀 Building AntiGem Packages in [${MODE^^}] mode for ${ABI}${SUFFIX:+ (${SUFFIX#-})}"
echo "================================================================="

# Extract version from version.json
VERSION_NAME="1.0.0"
VERSION_CODE="1"
if [[ -f "${ROOT_DIR}/version.json" ]]; then
    VERSION_NAME=$(python3 -c "import json; print(json.load(open('${ROOT_DIR}/version.json')).get('version_name', '1.0.0'))" 2>/dev/null || echo "1.0.0")
    VERSION_CODE=$(python3 -c "import json; print(json.load(open('${ROOT_DIR}/version.json')).get('version_code', 1))" 2>/dev/null || echo "1")
fi

echo "📦 Version Name: v${VERSION_NAME} (Code: ${VERSION_CODE})"
mkdir -p "${OUTPUT_DIR}"

APKS_SRC="${ROOT_DIR}/app/build/outputs/apk"
if [[ "${MODE}" == "release" ]]; then
    echo "🔨 Compiling Release (:app:assembleRelease)..."
    "${ROOT_DIR}/gradlew" -p "${ROOT_DIR}" :app:assembleRelease "${GRADLE_ARGS[@]}"
    RELEASE_APK="${APKS_SRC}/release/${ARCHIVE}-release.apk"
    CERT_INFO=$("$APKSIGNER" verify --print-certs "$RELEASE_APK")
    ACTUAL_CERT=$(sed -n 's/^Signer #1 certificate SHA-256 digest: //p' <<< "$CERT_INFO")
    if [[ "${ACTUAL_CERT,,}" != "$EXPECTED_CERT" ]]; then
        echo "Built APK certificate does not match the AntiGem CN signing certificate." >&2
        exit 1
    fi
    # the release asset; the in-app updater downloads releases/download/v<version>/AntiGem-v<version><suffix>.apk
    cp "$RELEASE_APK" "${OUTPUT_DIR}/AntiGem-v${VERSION_NAME}${SUFFIX}.apk"
else
    echo "🔨 Compiling Debug (:app:assembleDebug)..."
    "${ROOT_DIR}/gradlew" -p "${ROOT_DIR}" :app:assembleDebug "${GRADLE_ARGS[@]}"
    cp "${APKS_SRC}/debug/${ARCHIVE}-debug.apk" "${OUTPUT_DIR}/AntiGem-v${VERSION_NAME}${SUFFIX}-debug.apk"

    # the APK ships the bridge xz-compressed; the uncompressed build is kept under app/build
    if [[ -f "${ROOT_DIR}/app/build/intermediates/agyIdeBridge/agy_ide_bridge" ]]; then
        cp "${ROOT_DIR}/app/build/intermediates/agyIdeBridge/agy_ide_bridge" "${OUTPUT_DIR}/agy_ide_bridge-v${VERSION_NAME}-android-${BRIDGE_ARCH}"
    fi
fi

echo ""
echo "================================================================="
echo "✅ Build Complete! Generated Artifacts in: ${OUTPUT_DIR}"
echo "================================================================="
ls -lh "${OUTPUT_DIR}"/* 2>/dev/null || true
echo "================================================================="
