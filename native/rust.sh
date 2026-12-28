#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# The app's libraries that are written in Rust:  native/rust.sh usb|comb|motion arm64-v8a|x86_64 [sim]
#   usb      native/usb over the sound engine in native/engine: a film's sound to a USB DAC      -> native/out/<abi>/libahusb.so
#   comb     native/comb over the rule in native/comb/engine: is a video interlaced (after native/build.sh, whose FFmpeg it reads with)
#                                                                                                -> native/out/<abi>/libah_comb.so, libahv_comb.so
#   motion   native/motion over the engine in native/motion/engine: smooth motion. Only an app built with -Pmotion=true takes it in
#                                                                                                -> native/motion/out/<abi>/libah_interp.so, libahv_motion.so
# Wants ANDROID_NDK_HOME (r30) and cargo with the phone's target (rustup target add aarch64-linux-android). "sim": with pretend DACs, for tests only.
# The same source and the same versions of the tools give the same files in every folder: no path of the computer is in them.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")"; HERE=$(pwd -P); ROOT=$(dirname "$HERE"); WHAT=${1:-}; A=${2:-}
[[ -d "${ANDROID_NDK_HOME:-}/toolchains/llvm" ]] || { echo "ANDROID_NDK_HOME does not name an Android NDK"; exit 1; }
[[ $ROOT != *[[:space:]]* ]] || { echo "this folder's path has a space in it; the build does not take that: $ROOT"; exit 1; }
case $A in arm64-v8a) R=aarch64-linux-android ;; x86_64) R=x86_64-linux-android ;; *) echo "no such kind of phone: $A"; exit 1 ;; esac
TC="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin"; U=${R//-/_}; U=${U^^}; CC="$TC/${R}29-clang"
export CARGO_HOME=${CARGO_HOME:-$HOME/.cargo} CARGO_TARGET_DIR=${CARGO_TARGET_DIR:-$HERE/work/cargo}
export "CARGO_TARGET_${U}_LINKER=$CC" "CC_${R//-/_}=$CC" "AR_${R//-/_}=$TC/llvm-ar"
# where the parts from crates.io lie is said the same way everywhere; Android 15 wants pages of 16 KB
flags() { export RUSTFLAGS="--remap-path-prefix=$ROOT=app --remap-path-prefix=$CARGO_HOME=app/cargo -Clink-arg=-Wl,-z,max-page-size=16384 -Clink-arg=-Wl,-soname,$1"; }
CARGO=(cargo); JOBS=(-j "${CARGO_BUILD_JOBS:-6}" --locked)
case $WHAT in
  usb)
    O=$HERE/out/$A; mkdir -p "$O"; flags libahusb.so
    "${CARGO[@]}" build "${JOBS[@]}" --release --manifest-path usb/Cargo.toml --target "$R" ${3:+--features sim}
    "$TC/llvm-strip" --strip-unneeded -o "$O/libahusb.so" "$CARGO_TARGET_DIR/$R/release/libahusb.so" ;;
  comb)
    O=$HERE/out/$A; E=$HERE/comb/engine; P=$HERE/work/$A/prefix; flags libah_comb.so
    [[ -f $P/include/libavformat/avformat.h && -f $O/libavformat.so ]] || { echo "native/build.sh $A comes first"; exit 1; }
    "${CARGO[@]}" rustc "${JOBS[@]}" --manifest-path comb/engine/Cargo.toml -p ah-comb --lib --profile capi --features capi --crate-type cdylib --target "$R"
    "$TC/llvm-strip" --strip-unneeded -o "$O/libah_comb.so" "$CARGO_TARGET_DIR/$R/capi/libah_comb.so"
    "$CC" -std=c11 -O2 -fPIC -shared -Wall -Wextra -Werror -D_FILE_OFFSET_BITS=64 -ffile-prefix-map="$ROOT"=. -I"$P/include" -I"$E/crates/ah-comb/include" -o "$O/libahv_comb.so" comb/reader.c comb/jni.c -L"$O" -lah_comb -lavformat -lavcodec -lavutil -lm -Wl,-z,defs -Wl,-z,max-page-size=16384 -Wl,-soname,libahv_comb.so
    "$TC/llvm-strip" --strip-unneeded "$O/libahv_comb.so" ;;
  motion)
    O=$HERE/motion/out/$A; I=$HERE/motion/engine/crates/ah-interp/include; mkdir -p "$O"; flags libah_interp.so
    "${CARGO[@]}" rustc "${JOBS[@]}" --manifest-path motion/engine/Cargo.toml -p ah-interp --lib --profile capi --features capi --crate-type cdylib --target "$R"
    "$TC/llvm-strip" --strip-unneeded -o "$O/libah_interp.so" "$CARGO_TARGET_DIR/$R/capi/libah_interp.so"
    "$CC" -std=c11 -O2 -fPIC -shared -Wall -Wextra -Werror -ffile-prefix-map="$ROOT"=. -I"$I" -o "$O/libahv_motion.so" "$HERE/motion/ahv_motion.c" "$HERE/motion/ahv_moves.c" -L"$O" -lah_interp -lEGL -lGLESv3 -lm -Wl,-z,defs -Wl,-z,max-page-size=16384
    "$TC/llvm-strip" --strip-unneeded "$O/libahv_motion.so" ;;
  *) sed -n 3,11p "$0"; exit 1 ;;
esac
for l in "$O"/libah{usb,_comb,v_comb,_interp,v_motion}.so; do
  [[ -f $l ]] || continue
  ! grep -qaF -e "$ROOT" -e "$CARGO_HOME" "$l" || { echo "a path of this computer is in $l"; exit 1; }
  ls -la "$l"
done
