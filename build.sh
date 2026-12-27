#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# The whole app from this folder:  ./build.sh [arm64-v8a|x86_64] [plain]        What it needs: README.md, "Building it".
#   arm64-v8a is every phone of the last years, x86_64 is Android's emulator and some tablets. "plain": without smooth motion.
set -euo pipefail
cd "$(dirname "$0")"; ROOT=$(pwd -P); A=${1:-arm64-v8a}; PLAIN=${2:-}
case $A in arm64-v8a) R=aarch64-linux-android ;; x86_64) R=x86_64-linux-android ;; *) echo "no such kind of phone: $A"; exit 1 ;; esac
[[ -z $PLAIN || $PLAIN == plain ]] || { echo "the second word can only be: plain"; exit 1; }
[[ $ROOT != *[[:space:]]* ]] || { echo "this folder's path has a space in it; the build does not take that: $ROOT"; exit 1; }
for v in JAVA_HOME ANDROID_HOME ANDROID_NDK_HOME; do [[ -d "${!v:-}" ]] || { echo "$v does not name a folder (README.md, \"Building it\")"; exit 1; }; done
for t in "${GRADLE:=gradle}" cargo rustc meson ninja cmake make nasm pkg-config python3 patch tar xz; do command -v "$t" >/dev/null || { echo "missing: $t (README.md, \"Building it\")"; exit 1; }; done
[[ -d "$(cd native && rustc --print sysroot)/lib/rustlib/$R" ]] || { echo "Rust has no target for this phone: rustup target add $R"; exit 1; }

echo "1/3 mpv, FFmpeg and the bridge to them"
native/fetch.sh
native/build.sh "$A"

echo "2/3 the libraries written in Rust"
native/rust.sh usb "$A"
native/rust.sh comb "$A"
[[ -n $PLAIN ]] || native/rust.sh motion "$A"

echo "3/3 the app"
S=("-Pabi=$A"); [[ -z $PLAIN ]] || S+=(-Pmotion=false)
"$GRADLE" -p android :app:assembleRelease "${S[@]}"
ls -la android/app/build/outputs/apk/release/*.apk
