# Borrowed Code

What in this source, and in the app that is built from it, was made by others: who made it, under which licence, and what we changed. All of it fits the GNU General Public License, version 3 or later, which the app as a whole is under. Every ported file keeps its copyright notice.

The licences' full texts are in `android/app/src/main/assets/licenses`, and the app shows them under Settings, Licences.

## In This Source

### Futatabi (part of Nageru): GPL-3.0-or-later

© 2015 Steinar H. Gunderson <steinar+nageru@gunderson.no>. Nageru 2.3.4, folder `futatabi/`, read at https://sources.debian.org/src/nageru/2.3.4-1/futatabi/

Its search for movement is the base of our smooth motion (`native/motion`). The passes were written anew as compute shaders, for OpenGL and OpenGL ES; the top of each file says what changed. Text of the licence: `LICENSE`.

| Our file (`native/motion/engine/crates/ah-interp/src/shaders/`) | Ported from (`futatabi/`) | What it does |
|---|---|---|
| `sobel.comp` | `sobel.frag` | Packed luma + gradients for the DIS search |
| `motion_search.comp` | `motion_search.vert`, `motion_search.frag` | DIS inverse search per patch |
| `densify.comp` | `densify.vert`, `densify.frag` | Patch flows to dense flow (gather instead of blending; the mean-difference sign corrected) |
| `prewarp.comp` | `prewarp.frag` | Variational refinement: warp, I and I_t |
| `derivatives.comp` | `derivatives.frag` | Variational refinement: I_x, I_y, beta_0 |
| `diffusivity.comp` | `diffusivity.frag` | Variational refinement: smoothness weight |
| `equations.comp` | `equations.vert`, `equations.frag` | Variational refinement: the 2x2 system per pixel (full float, no packing) |
| `sor.comp` | `sor.vert`, `sor.frag` | Red-black SOR solver |
| `add_flow.comp` | `add_base_flow.frag` | Base flow + differential flow |
| `compose.comp` (occlusion reasoning only) | `blend.frag` | Idea of weighting each side by whether the pixel is visible there; the compose itself is ours |

Taken as ideas, not as code: the working points and the weights of the refinement (`flow.h`, `flow.cpp`), and laying both movements onto the time between two pictures with a priority for the better match (`splat.vert`, `splat.frag`).
The original DIS code (OF_DIS, Kroeger et al.) is not used: its terms are for "scientific or personal use only".

### ArtCNN: MIT

© 2024 João Chrisóstomo, Kacper Michajłow. https://github.com/Artoriuz/ArtCNN, commit 0837e53, model C4F16 DS. Behind the choice Detail under Clarity.
The original, unchanged: `native/shaders/artcnn`, with its licence. What the app uses is made of it by `tools/clarity.py` (`assets/clarity/detail.glsl`); what that changes, and why, is in `native/shaders/README.md`.

### Anime4K: MIT

© 2019-2021 bloc97. https://github.com/bloc97/Anime4K, commit 7684e95, Restore CNN M. Behind the choice Drawn under Clarity.
The original, unchanged: `native/shaders/anime4k`, with its licence. Made into `assets/clarity/drawn.glsl` in the same way.

### mpv and FFmpeg, as far as our patches quote them: LGPL-2.1-or-later

`native/patches` holds our changes to mpv 0.42.0 and FFmpeg 9.1. They are under the licence of what they change. What each one does: `native/README.md`.

### Manrope and JetBrains Mono: SIL Open Font License 1.1

© 2018 The Manrope Project Authors, © 2020 The JetBrains Mono Project Authors. `android/app/src/main/res/font`, texts beside the other licences.

### Ideas, not code, in the USB sound driver

Written anew in our own code; named here because the design is theirs.

| Where (`native/engine/crates/heaven-usb/src`) | Whose design | Its licence |
|---|---|---|
| `uac/`: the order of steps, checking the clock, reading the feedback, filling the packets | Flick, https://github.com/moss-apps/Flick, `rust/src/uac2` | MIT |

## In The App, Downloaded While It Is Built

| What | Version | Licence | Where from |
|---|---|---|---|
| FFmpeg, with our patch | 9.1 | LGPL-2.1-or-later | https://ffmpeg.org/releases/ffmpeg-9.1.tar.xz |
| mpv, with our patches | 0.42.0 | LGPL-2.1-or-later | https://github.com/mpv-player/mpv/archive/refs/tags/v0.42.0.tar.gz |
| libplacebo | 7.387.0 | LGPL-2.1-or-later | https://code.videolan.org/videolan/libplacebo.git |
| libass | 0.17.5 | ISC | https://github.com/libass/libass/releases/download/0.17.5/libass-0.17.5.tar.xz |
| dav1d | 1.5.4 | BSD-2-Clause | https://downloads.videolan.org/pub/videolan/dav1d/1.5.4/dav1d-1.5.4.tar.xz |
| FreeType | 2.15.0 | FreeType License. Portions of this software are copyright © The FreeType Project (www.freetype.org). All rights reserved | https://download.savannah.gnu.org/releases/freetype/freetype-2.15.0.tar.xz |
| Fontconfig | 2.18.4 | MIT-like | https://gitlab.freedesktop.org/fontconfig/fontconfig.git |
| FriBidi | 1.0.18 | LGPL-2.1-or-later | https://github.com/fribidi/fribidi/releases/download/v1.0.18/fribidi-1.0.18.tar.xz |
| HarfBuzz | 15.2.0 | MIT-like ("Old MIT") | https://github.com/harfbuzz/harfbuzz/releases/download/15.2.0/harfbuzz-15.2.0.tar.xz |
| libunibreak | 8.0.1 | zlib | https://github.com/adah1972/libunibreak/releases/download/libunibreak_8_0_1/libunibreak-8.0.1.tar.gz |
| libxml2 | 2.15.4 | MIT | https://download.gnome.org/sources/libxml2/2.15/libxml2-2.15.4.tar.xz |
| Jetpack Compose, AndroidX, Kotlin, kotlinx-coroutines | `android/gradle/libs.versions.toml` | Apache-2.0 | Google's Maven, Maven Central |
| rtrb and libc, for the USB sound driver | `native/Cargo.lock` | MIT (both offer Apache-2.0 too): each with its address and its text in `assets/licenses/sound-engine.txt` | crates.io |
| glow and slotmap, for smooth motion | `native/motion/engine/Cargo.lock` | MIT, Apache-2.0 or Zlib; Zlib | crates.io |

mpv is built without its GPL parts (`-Dgpl=false`), FFmpeg without `--enable-gpl`, `--enable-version3` and `--enable-nonfree`; the build stops if one of them says otherwise. Both are library files of their own in the app, so that anybody can put in another build (`native/README.md`).
