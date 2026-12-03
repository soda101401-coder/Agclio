#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "${BASH_SOURCE[0]}")/.."
cargo test --locked --manifest-path native/Cargo.toml --workspace
cargo build --locked --manifest-path native/Cargo.toml --workspace
target=$(cargo metadata --locked --no-deps --format-version 1 --manifest-path native/Cargo.toml | python3 -c 'import json,sys; print(json.load(sys.stdin)["target_directory"])')
python3 native/runtime-core/smoke.py "$target/debug/agclio-runtime-core"
python3 native/local-bridge/smoke.py "$target/debug/agclio-local-bridge" "$target/debug/agclio-runtime-core"
