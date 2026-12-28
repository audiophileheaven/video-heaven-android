# The mpv core: how it is built

Nothing in `src/`, `dl/`, `work/` or `out/` is in the repository.

    native/fetch.sh            # check every file in dl/ against SHA256SUMS, unpack into src/ with our changes
    native/build.sh            # arm64-v8a, x86_64, armeabi-v7a; JOBS=10 at a time
    native/build.sh x86_64     # one of them

**You need** a Linux PC with bash, meson, ninja, cmake, make, nasm, pkg-config, python3, patch, tar, xz, and Android's NDK r30: `export ANDROID_NDK_HOME=/path/to/ndk/30.0.16248370`. About 6 GB of room, and 10 minutes
on a fast PC. The archive of the sources that is offered with each version brings everything else: nothing is downloaded. From a plain copy of the repository say `AHV_FETCH=1 native/fetch.sh`, and the projects' own archives are
downloaded and checked.

**To use what you built:** put the `.so` files in place of those in the app's package (`lib/<abi>/`), align it (`zipalign -P 16 4`), and sign it with a key of your own (`apksigner`). Android then takes it as another app's
version: the one from the store has to be removed first.

The result is `out/<abi>/*.so`, which the app's Gradle build picks up by itself.

## Our changes to the sources: `patches/`

`patches/<name>-NN-*.patch` is put on by `fetch.sh` when it unpacks; its sum is part of the build's stamp, so a changed patch means
another unpacking and another build. Each one is LGPL like the source it changes, and goes into the source bundle.

- `mpv-01-hwdec-interlaced`: a new option, `--hwdec-interlaced=no`: H.264 with fields (television) is decoded without the phone's chip,
  because only then can the comb lines be removed with all 50 pictures a second.
- `mpv-02-ao-heaven`: a sound output of our own, for the USB driver (`docs/USB-SOUND.md`).
- `mpv-03-es-compute`: compute shaders work under OpenGL ES (Clarity, `shaders/README.md`), and a paused picture is kept in 8 bits.
- `mpv-04-frame-second`: `ahv_next_second()`, which second of the film the next picture belongs to. For whoever holds several pictures at a time.
- `mpv-05-film-colours`: the colours a Matroska or WebM file names reach the decoder.
- `mpv-06-dolby-vision`: films made for Dolby Vision alone (profile 5) are converted with the numbers that come with each picture, and go to the software decoder, which hands them over (`--hwdec-dovi-alone=no`); `ahv_dovi_drawn()`
  says whether the picture on the screen was drawn so.
- `mpv-07-far-behind`: when such a film is too much for the processor, its decoder leaves pictures out, so that the picture stays with the sound.
- `ffmpeg-01-film-colours`: FFmpeg's MediaCodec part tells Android the film's colours before it opens the decoder, and the film's word goes before Android's answer. Without it Android guesses by size, BT.2020 for anything
  3840 wide, and ordinary 4K films come out too red wherever the decoder does not read the film's header.

## What is linked how (licences)

- `libavutil.so libswresample.so libswscale.so libavcodec.so libavfilter.so libavformat.so`: FFmpeg, LGPL-2.1-or-later (no
  `--enable-gpl`, no `--enable-version3`, no `--enable-nonfree`). The build stops if FFmpeg says otherwise about itself.
- `libmpv.so`: mpv with `-Dgpl=false`, LGPL-2.1-or-later. libplacebo (LGPL-2.1-or-later), libass, freetype, fontconfig,
  fribidi (LGPL-2.1-or-later), harfbuzz, libunibreak, libxml2 and dav1d are linked into it or into `libavcodec.so`.
- `libahv.so`: our own bridge (`jni/ahv_mpv.c`), linked to `libmpv.so` only.

All are separate files, so a user can replace them: what the LGPL asks. With a release we offer these sources and scripts.

## Left out on purpose

- **mbedTLS:** the app has no internet permission, so nothing would use it; and with it FFmpeg would become LGPL-3.0.
- **Lua:** only mpv's own scripts and on-screen controller need it; ours is the app.
- **Vulkan in libplacebo:** the compositor is OpenGL ES.

Both stay in `sources.tsv`, marked `off`: `WITH="lua mbedtls" native/fetch.sh`.
