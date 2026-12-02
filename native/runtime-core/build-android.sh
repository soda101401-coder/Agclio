#!/usr/bin/env bash
set -euo pipefail
exec bash "$(dirname "$0")/../../scripts/build-rust-android.sh" runtime-core "$@"
