#!/bin/sh
# Build only the upstream local Git executable, not a second Linux tool store.
# Usage: sh build.sh <patched-git-source-directory> <NDK LLVM bin directory> [jobs]
set -eu
src=$1
llvm=$2
jobs=${3:-2}
# The upstream Bionic target lacks POSIX pthread cancellation. Use its supported
# NO_PTHREADS build rather than faking successful cancellation or link stubs.
# No curl/SSH/GitHub capability is represented by this checkpoint-only binary.
make -C "$src" -j"$jobs" git \
    CC="$llvm/aarch64-linux-android28-clang" AR="$llvm/llvm-ar" RANLIB="$llvm/llvm-ranlib" \
    CFLAGS='-O2 -fPIE -DAGCLIO_ANDROID_NATIVE_GIT' LDFLAGS='-pie -Wl,-z,max-page-size=16384' \
    NO_RUST=YesPlease NO_CURL=YesPlease NO_OPENSSL=YesPlease NO_EXPAT=YesPlease \
    NO_GETTEXT=YesPlease NO_ICONV=YesPlease NO_PERL=YesPlease NO_PYTHON=YesPlease \
    NO_TCLTK=YesPlease NO_REGEX=YesPlease NO_PTHREADS=YesPlease \
    NO_LIBGEN_H=YesPlease NO_STRLCPY=YesPlease NO_STRLCAT=YesPlease NO_MEMMEM=YesPlease \
    prefix=/system gitexecdir=/system/bin
"$llvm/llvm-strip" --strip-unneeded "$src/git"
