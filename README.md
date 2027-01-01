# Audiophile Heaven Video Player for Android

An audiophile video player for Android, made for the films and music videos on your own phone. It draws the picture with care, can send the sound past Android to a USB DAC, and stays out of the way while you watch. On the phone it is called **Video Heaven**. No adverts, no tracking, no account, and no permission to use the internet at all. It is free and open source.

![A music video playing on a phone held sideways, with the control bar at the bottom: time, seek line, play, playlist, subtitles, sound and more](pictures/player.jpg)

*Picture: Dance Gavin Dance, "Need Money" (Tree City Sessions), official video.*

**This is the source of version 0.7.0, a test version,** for Android 10 and newer. [What does not work yet](#what-does-not-work-yet) is written down below; please tell us what else you find.

## What It Does

- **Smooth motion, if you like:** new pictures between the film's own, up to 120 a second. Off until you choose it (More, Motion). It finds the sharpest picture your phone can hold; when it is too much, it does less by itself, and says so.
- **Plays what the phone itself may not:** MKV, MP4, WebM, AVI, MOV, TS and WMV, with H.264, HEVC, AV1, VP9 and older pictures, and with DTS, AC-3 and TrueHD sound.
- **Old television without comb lines.** The player looks at a few pictures of a video and finds out by itself whether it is interlaced. Films that are not are left alone.
- **Subtitles with their own look:** SRT, ASS, SSA and VTT, inside the film or as files beside it, with size, style and delay to choose.
- **Clarity, if you like:** smoother skies and dark walls, or more detail, drawn by two small networks that run on the phone itself.
- **A USB DAC driver of its own:** the film's sound goes to the DAC without Android's mixer in between, with a volume calculated with 64 bits. Off until you switch it on.
- **Speaks eleven languages:** English, German, French, Spanish, Italian, Portuguese of Brazil, Romanian, Japanese, Korean, and Chinese in simplified and in traditional letters. It follows your phone's language; Settings, Language chooses another, also while a film plays. It never asks where you are.
- And what you expect: a library by folders, search, chapters, speed, repeating a part, a sleep timer, a small window over other apps, sound with the screen off, and gestures. All of it also works without gestures, and with a keyboard or a mouse.

<p>
<img src="pictures/library.jpg" height="520" alt="The library: the phone's music videos by folder, with pictures, lengths and sizes">
<img src="pictures/more.jpg" height="520" alt="The panel More while a music video plays: speed, picture, clarity, motion, brightness, repeat a part, sleep timer">
</p>

*Pictures: official music videos of Dance Gavin Dance.*

## Get It

There is no app to download here, only its source. Google Play has the app in a closed test, which is not open to everybody yet. Until it is, you can [build it yourself](#building-it).

For a computer there is the [Audiophile Heaven Video Player](https://github.com/audiophileheaven/audiophile-heaven-video-player), for Linux, with a first version for Windows.

## What Does Not Work Yet

- **Films made for Dolby Vision alone** (profile 5, the kind made for streaming) have their right colours, but they are decoded without the phone's own chip: the colours need the numbers that come with each picture, and Android's decoders do not hand those over. A 4K film may be too much for a slower phone; the app says so when pictures get lost. Other kinds of Dolby Vision show the ordinary HDR picture they carry. (Dolby Vision is a trademark of Dolby Laboratories, who have nothing to do with this app and have not tested it.)
- **HDR screens.** HDR films play, but always converted to ordinary range. Nothing is sent to the screen as HDR.
- **Smooth motion** needs OpenGL ES 3.1; a phone without it does not offer it, nor one whose graphics make nothing of it (the app looks). Where something comes out from behind something else, edges can still look unclean for a moment.
- **The first time with a USB DAC:** headphones on the table, please, not on the head. DACs differ, and our driver begins quietly on purpose.
- DVD and Blu-ray menus, and addresses on the internet. It is made for files.
- **Words that sound odd in your language:** please tell us how you would say it. The page of numbers and the licences themselves stay English, and so does this page.

## Something Is Wrong?

[Open an issue](https://github.com/audiophileheaven/video-heaven-android/issues/new/choose), or write to audiophileheavenreviews@gmail.com. What helps most is the app's own page of numbers: open Settings, About, touch the version five times, then "Copy all of it". It holds what the phone is (maker, model, Android's version, screen), where the sound goes, and for each film you watched its name, when, and how it played. Read it before you send it, and take out what you want to keep to yourself; nothing leaves the phone by itself.

## Building It

You need a Linux PC with 14 GB of free memory and about 10 GB of room, and a folder whose path has no space in it. A fast PC needs under 3 minutes, others longer. (With less memory: `export AHV_MIN_GB=8 JOBS=4`.)

1. **Android's tools:** the SDK with platform 37.2 and build tools 36.1.0, and the NDK 30.0.16248370. Android's `sdkmanager` gets all three:

       sdkmanager "platforms;android-37.2" "build-tools;36.1.0" "ndk;30.0.16248370"

2. **A JDK**, 21 or newer, and **Gradle 9.9.3**. There is no Gradle wrapper here: it would be the only program in this source that nobody can read.
3. **Rust**, through `rustup`. The version, 1.100.1, and the phones' targets stand in `native/rust-toolchain.toml`; `rustup` fetches them by itself the first time.
4. From your Linux: `bash meson ninja cmake make nasm pkg-config python3 patch tar xz curl git`

Then say where Android's tools and the JDK are, and build:

    export JAVA_HOME=/path/to/jdk ANDROID_HOME=/path/to/android-sdk
    export ANDROID_NDK_HOME=$ANDROID_HOME/ndk/30.0.16248370
    export AHV_FETCH=1
    ./build.sh

`AHV_FETCH=1` lets it download the sources of mpv, FFmpeg and nine other libraries from their own projects; each is checked against `native/SHA256SUMS`. If you would rather have them from us, all in one file: unpack `heaven-video-0.7.0-sources.tar`, which lies beside this version's release, put its folder `native/dl` into `native` here, and leave `AHV_FETCH` out.

The app is then in `android/app/build/outputs/apk/release`. Android installs it once it is aligned and signed with a key of your own (both tools are in `$ANDROID_HOME/build-tools/36.1.0`):

    zipalign -P 16 4 android/app/build/outputs/apk/release/app-release-unsigned.apk video.apk
    apksigner sign --ks your.jks video.apk

A phone that already has the app from the store does not take yours over it: remove that one first, or give yours another `applicationId` in `android/app/build.gradle.kts`.

| Also | How |
|---|---|
| For Android's emulator | `./build.sh x86_64` |
| Without smooth motion, and so without the parts that come from Futatabi | `./build.sh arm64-v8a plain` |
| The tests of the app's own code | `gradle -p android :app:testDebugUnitTest` |

The same versions of the tools give the same app in any folder, byte for byte: until it is signed, what you build and what we build is one and the same file.

## Finding Your Way

| Folder | What is there |
|---|---|
| `android/app/src/main/java/.../video/core` | the players: `core/mpv` over our bridge to mpv, `core/droid` over Android's own decoders |
| `.../video/gl` | the drawing of the picture |
| `.../video/play` | what decides: playing, volume, outputs, habits |
| `.../video/ui`, `.../video/lib`, `.../video/subs` | the screens, the library of videos, subtitles |
| `native/jni`, `native/patches` | the bridge to mpv, and our changes to mpv and FFmpeg |
| `native/engine`, `native/usb` | Audiophile Heaven's USB sound driver, and what connects it to a film |
| `native/comb` | is a video interlaced: the rule, and the reader that shows it a few pictures |
| `native/motion` | smooth motion |
| `native/shaders`, `tools/clarity.py` | the two networks behind Clarity, and the script that fits them to a phone |

Some comments speak of papers (`docs/...`) and tools that are not part of this copy. The three files called `ENGINE` name the versions in our own repositories that these parts were taken from. Comments that were notes to ourselves are worded anew for this copy; the code is the same, line by line.

## Licence And Thanks

Free software, without any warranty: you may use it, look inside, change it and pass it on under the **GNU General Public License, version 3** or, if you prefer, any later one ([`LICENSE`](LICENSE)).

**Not under this licence:** the name Audiophile Heaven, the logo and the app's icon. A changed version needs a name, an icon and a package name of its own (section 7e of the GPL). The pictures on this page show frames of music videos; those belong to the band and its label and are here only to show the player.

The player stands on the work of others: [mpv](https://mpv.io) and [FFmpeg](https://ffmpeg.org), which read and decode everything; [libplacebo](https://code.videolan.org/videolan/libplacebo), [libass](https://github.com/libass/libass) and [dav1d](https://code.videolan.org/videolan/dav1d); Futatabi by Steinar H. Gunderson, where the motion engine began; ArtCNN and Anime4K, the networks behind Clarity. Who made what, and what we changed, is in [`BORROWED.md`](BORROWED.md).

Made by [Audiophile Heaven](https://www.audiophile-heaven.com).
