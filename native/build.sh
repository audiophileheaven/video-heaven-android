#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Build the mpv core for Android: native/build.sh [abi ...]   (default: arm64-v8a x86_64 armeabi-v7a)
# Each library is built once per ABI in its own numbered folder under work/<abi>/, installed into work/<abi>/prefix, and
# the app's .so files land in out/<abi>/. A finished step leaves a stamp named after its version and options: change either
# and only that step (and what comes after it) runs again. JOBS=10 by default. Nothing here deletes anything: old build
# folders under work/ can be thrown away by hand.
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# (our own toolchain's places when they are known; anybody else says where the NDK is, r30: ANDROID_NDK_HOME=/path/ndk/30.0.16248370)
[[ ! -f "$HERE/../env.sh" ]] || source "$HERE/../env.sh"
[[ -d "${ANDROID_NDK_HOME:-}/toolchains/llvm" ]] || { echo "ANDROID_NDK_HOME does not name an Android NDK"; exit 1; }
SRC="$HERE/src"; JOBS="${JOBS:-10}"; API=29
TC="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64"
for t in meson ninja cmake nasm pkg-config python3 make; do command -v $t >/dev/null || { echo "missing tool: $t"; exit 1; }; done
[[ -d "$SRC/mpv" ]] || { echo "no sources: run native/fetch.sh first"; exit 1; }
[[ $(nice) -ge 10 ]] || renice -n 10 $$ >/dev/null
# (libplacebo and mpv ask git which version they are: the repository around them would answer, or none. So built from the source archive or here: the same bytes)
export GIT_DIR=/nonexistent

# (its version, and a sum of our own changes to it: patches/<name>-*.patch)
version() {
  awk -F'\t' -v n="$1" '$1 == n {print $2}' "$HERE/sources.tsv"
  # (the unpacked source must be that one: a stamp once said "patched" of a library that was not)
  if ls "$HERE/patches/$1"-*.patch >/dev/null 2>&1 && [[ "$(cat "$SRC/$1/.unpacked" 2>/dev/null)" != "$(cat "$HERE/patches/$1"-*.patch | sha256sum | cut -c1-12)" ]]; then
    echo "$1: the source is not the patched one, run native/fetch.sh" >&2; kill $$; fi
  ! ls "$HERE/patches/$1"-*.patch >/dev/null 2>&1 || echo "patched $(cat "$HERE/patches/$1"-*.patch | sha256sum | cut -c1-12)"
}

setup() { # abi
  ABI=$1
  case $ABI in
    arm64-v8a)   TRIPLE=aarch64-linux-android; CLANG=$TRIPLE;                  CPU=aarch64; FAM=aarch64; FFARCH=aarch64 ;;
    x86_64)      TRIPLE=x86_64-linux-android;  CLANG=$TRIPLE;                  CPU=x86_64;  FAM=x86_64;  FFARCH=x86_64 ;;
    armeabi-v7a) TRIPLE=arm-linux-androideabi; CLANG=armv7a-linux-androideabi; CPU=armv7;   FAM=arm;     FFARCH=arm ;;
    *) echo "unknown abi $ABI"; exit 1 ;;
  esac
  W="$HERE/work/$ABI"; P="$W/prefix"; OUT="$HERE/out/$ABI"
  mkdir -p "$W/bin" "$P/lib/pkgconfig" "$P/include" "$OUT"
  export CC="$TC/bin/$CLANG$API-clang" CXX="$TC/bin/$CLANG$API-clang++" AR="$TC/bin/llvm-ar" NM="$TC/bin/llvm-nm" RANLIB="$TC/bin/llvm-ranlib" STRIP="$TC/bin/llvm-strip"
  # only what we built ourselves may be found, never the PC's own libraries
  export PKG_CONFIG_LIBDIR="$P/lib/pkgconfig" PKG_CONFIG_PATH=
  # 16 KB pages (Android 15 phones); this PC's paths stay out of the binaries
  CF="-fPIC -O3 -fstack-protector-strong -D_FORTIFY_SOURCE=2 -ffunction-sections -fdata-sections -ffile-prefix-map=$HERE=. -DNDEBUG"
  LF="-Wl,-z,max-page-size=16384 -Wl,-z,noexecstack -Wl,--gc-sections"
  [[ $ABI == armeabi-v7a ]] && CF="$CF -mfpu=neon -mfloat-abi=softfp"
  # fontconfig wants gperf only to make one small lookup table; ours does that job (this PC has none)
  ln -sf "$HERE/tools/gperf.py" "$W/bin/gperf"
  export PATH="$W/bin:$PATH"
  list() { python3 -c 'import sys; print("[" + ", ".join(repr(a) for a in sys.argv[1:]) + "]")' "$@"; }
  cat > "$W/cross.ini" <<INI
[binaries]
c = '$CC'
cpp = '$CXX'
ar = '$AR'
nm = '$NM'
strip = '$STRIP'
pkg-config = 'pkg-config'
nasm = 'nasm'
[built-in options]
c_args = $(list $CF)
cpp_args = $(list $CF)
c_link_args = $(list $LF)
cpp_link_args = $(list $LF -static-libstdc++)
buildtype = 'release'
default_library = 'static'
prefix = '$P'
libdir = 'lib'
wrap_mode = 'nodownload'
[host_machine]
system = 'android'
cpu_family = '$FAM'
cpu = '$CPU'
endian = 'little'
INI
}

DIRTY=
CHAIN=
# (mpv asks the git repository around it for its version: that is ours, not its)
export GIT_CEILING_DIRECTORIES="$SRC"
step() { # name, options that change the build, function
  local n=$1 key dir log; key="$(version "$n") $2 API$API $CF after:$CHAIN"
  # (each step's stamp holds a sum of all before it: a library built anew makes everything after it new)
  CHAIN=$(echo "$key" | sha256sum | cut -c1-12)
  if [[ "$(cat "$W/$n.done" 2>/dev/null)" == "$key" && -z "$DIRTY" ]]; then echo "  $n: there"; return; fi
  echo "  $n $(version "$n")"
  dir=$(mktemp -d "$W/$n.XXXXXX"); log="$W/$n.log"
  # (a child shell of its own, so a failing line inside the function stops the step)
  if ! (cd "$dir" && set -e && "$3") > "$log" 2>&1; then echo "FAILED: $n for $ABI, log $log"; tail -25 "$log"; exit 1; fi
  echo "$key" > "$W/$n.done"; DIRTY=1
}
mes() { local n=$1; shift; meson setup . "$SRC/$n" --cross-file "$W/cross.ini" "$@"; ninja -j "$JOBS"; meson install --no-rebuild; }

b_dav1d()      { mes dav1d -Denable_tools=false -Denable_tests=false -Denable_examples=false; }
b_freetype()   { mes freetype -Dharfbuzz=disabled -Dbrotli=disabled -Dbzip2=disabled -Dpng=disabled -Dzlib=system; }
b_fribidi()    { mes fribidi -Ddocs=false -Dbin=false -Dtests=false; }
b_harfbuzz()   { mes harfbuzz -Dfreetype=enabled -Dglib=disabled -Dgobject=disabled -Dcairo=disabled -Dicu=disabled -Dtests=disabled -Ddocs=disabled -Dutilities=disabled; }
b_unibreak()   { "$SRC/libunibreak/configure" --host="$TRIPLE" --prefix="$P" --enable-static --disable-shared CFLAGS="$CF"; make -j "$JOBS"; make install; }
b_libxml2()    { mes libxml2 -Dminimum=true -Dsax1=enabled -Dpush=enabled -Dpython=disabled; }
b_fontconfig() {
  meson setup . "$SRC/fontconfig" --cross-file "$W/cross.ini" -Ddefault-fonts-dirs=/system/fonts -Dxml-backend=libxml2 -Dtests=disabled -Dtools=disabled -Ddoc=disabled -Dcache-build=disabled -Dnls=disabled
  # (it looks for its settings where the app says, FONTCONFIG_FILE; these are only its last resort)
  sed -i "s#$P#/system#g" meson-config.h
  ninja -j "$JOBS"
  meson install --no-rebuild
}
b_libass()     { mes libass -Dcheckasm=disabled -Dprofile=disabled -Dcompare=disabled -Dfuzz=disabled -Dfontconfig=enabled -Dlibunibreak=enabled -Dasm="$([[ $ABI == armeabi-v7a ]] && echo disabled || echo enabled)" -Dtest=disabled; }
b_placebo()    { mes libplacebo -Dvulkan=disabled -Dopengl=enabled -Dd3d11=disabled -Dglslang=disabled -Dshaderc=disabled -Dlcms=disabled -Ddovi=enabled -Dlibdovi=disabled -Ddemos=false -Dtests=false; }

# FFmpeg and mpv keep their build settings as text inside: without this PC's folders
# (whatever they are called: a path up to its last part goes, so the same text is left in every folder)
clean() { sed -i -E -e "s#($(dirname "$HERE")|$(dirname "$ANDROID_NDK_HOME"))/([^ \";]*/)?##g" -e 's#/home/[^ ";]*/##g' "$@"; }

FF_OPTS="--disable-gpl --disable-nonfree --disable-version3 --disable-network --disable-programs --disable-doc --disable-avdevice --disable-static --enable-shared --enable-jni --enable-mediacodec --enable-libdav1d --enable-zlib --disable-vulkan --disable-encoders --enable-encoder=png,mjpeg --disable-muxers --enable-muxer=matroska,mov,mp4,image2 --disable-bzlib --disable-lzma --disable-iconv --disable-debug"
b_ffmpeg() {
  local extra=()
  [[ $ABI == armeabi-v7a ]] && extra=(--cpu=armv7-a --enable-neon)
  "$SRC/ffmpeg/configure" --prefix="$P" --target-os=android --arch=$FFARCH --enable-cross-compile --sysroot="$TC/sysroot" \
    --cc="$CC" --cxx="$CXX" --ar="$AR" --nm="$NM" --ranlib="$RANLIB" --strip="$STRIP" \
    --pkg-config=pkg-config --pkg-config-flags=--static --enable-pic --extra-cflags="$CF" --extra-ldflags="$LF" "${extra[@]}" $FF_OPTS
  # the licence as built, in FFmpeg's own words: the build stops if it is not the LGPL 2.1
  grep -q 'FFMPEG_LICENSE "LGPL version 2.1 or later"' config.h || { echo "NOT LGPL 2.1:"; grep FFMPEG_LICENSE config.h; return 1; }
  clean config.h
  make -j "$JOBS"
  make install
}

b_mpv() {
  meson setup . "$SRC/mpv" --cross-file "$W/cross.ini" -Dgpl=false -Dlibmpv=true -Dcplayer=false -Ddefault_library=shared -Dbuild-date=false -Dlua=disabled -Djavascript=disabled -Dmanpage-build=disabled -Dhtml-build=disabled \
    -Dgl=enabled -Degl-android=enabled -Dplain-gl=enabled -Dvulkan=disabled -Dandroid-media-ndk=enabled -Daudiotrack=enabled -Daaudio=enabled -Dopensles=disabled \
    -Dlibarchive=disabled -Dlibbluray=disabled -Ddvdnav=disabled -Dcdda=disabled -Drubberband=disabled -Duchardet=disabled -Dzimg=disabled -Dlcms2=disabled -Diconv=disabled -Djpeg=disabled -Dvapoursynth=disabled \
    -Dc_link_args="$LF -Wl,-z,defs -Wl,--exclude-libs,ALL -lc++_static -lc++abi"
  grep -q '#define HAVE_GPL 0' config.h || { echo "NOT the LGPL build of mpv"; return 1; }
  clean config.h
  # (meson writes an empty "-rpath," here, and the linker then takes the next setting for a folder)
  sed -i 's/ -Wl,-rpath, / /g' build.ninja
  ninja -j "$JOBS"
  meson install --no-rebuild
}

bridge() { "$CC" $CF -std=c11 -Wall -Wextra -Werror -shared -I"$P/include" -o "$OUT/libahv.so" "$HERE/jni/ahv_mpv.c" "$HERE/jni/ahv_usb.c" $LF -Wl,-z,defs -L"$P/lib" -lmpv -llog -ldl; }

[[ $# -gt 0 ]] || set -- arm64-v8a x86_64 armeabi-v7a
for abi in "$@"; do
  avail=$(awk '/MemAvailable/{print int($2/1048576)}' /proc/meminfo)
  [[ $avail -ge ${AHV_MIN_GB:-14} ]] || { echo "only $avail GB of memory free: later"; exit 1; }
  echo "== $abi"
  setup "$abi"; DIRTY=; CHAIN=
  step dav1d "" b_dav1d
  step freetype "" b_freetype
  step fribidi "" b_fribidi
  step harfbuzz "" b_harfbuzz
  step libunibreak "" b_unibreak
  step libxml2 "" b_libxml2
  step fontconfig "clean" b_fontconfig
  step libass "" b_libass
  step libplacebo "no git" b_placebo
  step ffmpeg "$FF_OPTS clean" b_ffmpeg
  step mpv "clean defs" b_mpv
  for l in avutil swresample swscale avcodec avfilter avformat mpv; do cp -L "$P/lib/lib$l.so" "$OUT/"; done
  bridge
  "$STRIP" --strip-unneeded "$OUT"/*.so
  python3 -I "$HERE/tools/check-so.py" "$OUT" "$(dirname "$HERE")" "$ANDROID_NDK_HOME"
  du -sh "$OUT"
done
