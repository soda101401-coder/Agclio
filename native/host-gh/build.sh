#!/bin/sh
# Reproduce the upstream CLI Android/Bionic supply experiment. This does not
# install anything or touch profile credentials, and is not an APK build step.
# Usage: build.sh <official-gh-checkout> <NDK LLVM bin> <output> [jobs]
set -eu
src=$(cd "$1" && pwd)
llvm=$(cd "$2" && pwd)
out=$3
jobs=${4:-2}
revision=2f28d66fec4786d7e0fe6e549407932b73435b81
[ "$(git -C "$src" rev-parse HEAD)" = "$revision" ]
[ "$(git -C "$src" status --porcelain --untracked-files=no)" = "" ]
[ "$(go env GOVERSION)" = go1.27.5 ]
export GOTOOLCHAIN=local GOOS=android GOARCH=arm64 CGO_ENABLED=1
export CC="$llvm/aarch64-linux-android28-clang"
export CGO_CFLAGS='-O2 -fPIE' CGO_LDFLAGS='-Wl,-z,max-page-size=16384'
mkdir -p "$(dirname "$out")"
out=$(cd "$(dirname "$out")" && pwd)/$(basename "$out")
cd "$src"
go build -p "$jobs" -mod=readonly -trimpath -buildmode=pie \
    -ldflags='-s -w -linkmode=external -extldflags=-Wl,-z,max-page-size=16384 -X github.com/cli/cli/v2/internal/build.Version=2.108.0 -X github.com/cli/cli/v2/internal/build.Date=2026-12-16' \
    -o "$out" ./cmd/gh
"$llvm/llvm-readelf" -h -l -d "$out"
