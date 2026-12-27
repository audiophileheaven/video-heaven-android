# The motion engine on OpenGL ES (the phone)

One engine: the same shaders and the same Rust as on the desktop. `src/shaders/dialect.glsl` names what differs; in an ES
context the engine puts its own version line in front (`#version 320 es`, or `310 es` with `GL_OES_shader_image_atomic`).
The desktop's results are bit-identical to those before (`interp-bench prints`, 18 runs over three clips and six settings).

## What it needs

OpenGL ES 3.1 with `GL_OES_shader_image_atomic`, or 3.2; 16-bit floats that can be drawn into (core in 3.2). No other
extension. `GL_EXT_disjoint_timer_query` is used where it is there (the guard then knows the chip's time; without it the
steps are timed by waiting once at the start). At most four images, three storage blocks and nine textures a pass.

## What differs from the desktop

- Two-channel and 16-bit one-channel images do not exist in ES: flows are rgba16f, the refinement's own results rgba32f, visibility
  and guard rgba8. What a pass only reads comes in as a texture. The luma and the player's picture are drawn, not computed: the
  picture goes straight into the surface, scaled in the same pass.
- The picture against the desktop's, 18 runs: 42 to 84 dB, mean difference under 0.2 of 255 levels, the same decisions (cut, repeat, guard); the
  lowest are fast 3D animation. All of it is the 16-bit flow: with 32-bit formats ES gives the desktop's result to the last bit on
  NVIDIA. Mesa's software driver agrees with NVIDIA's just as closely (40 to 66 dB).

## Settings for a phone

`Params::phone`, what the C interface uses: luma and flow 480 wide, three steps of the search, a short refinement on the
coarser levels only. `light` (no refinement) from the start for films over 40 a second, and as the guard's first step down; then blending.
Scored by the lab on its windows at 1080p in ES (12 live and 3D, 3 anime; `interp-bench lab --es --height 1080`, `tools/es/summary.py`):

| | desktop | phone | light | blending | frames as they are |
|---|---|---|---|---|---|
| Mean error, live and 3D (of 255 levels) | 2.93 | 3.09 | 3.32 | 5.89 | 7.80 |
| Moving edges visibly wrong | 14.5 % | 14.8 % | 15.8 % | 29.7 % | 36.8 % |
| Of the desktop engine's gain over blending, mean of the windows | 100 % | 91 % | 86 % | 0 | |
| Mean error, anime | 9.04 | 9.13 | 8.79 | 9.71 | 11.81 |
| RTX 4090, a pair of frames | 2.54 ms | 0.45 ms | 0.31 ms | | |
| RTX 4090, a refresh | 0.12 ms | 0.06 ms | 0.06 ms | | |

Tried and left: 320 wide (75 % of the gain), two steps of the search (79 %), patches further apart (82 %), no still mask (68 %, logos and
subtitles smear); 640 wide without refinement (90 %) costs twice the texels for less than the refinement gives.

Most of those times is the desktop card's fixed cost of a small pass. The work itself (measured at two sizes): 0.11 ms a pair, 0.10 light,
0.04 a refresh, nearly all of that the last pass over the whole picture (about 11 texture reads a pixel). **An estimate** for a chip 20 to 27 times
weaker, 1080p on a 120 Hz screen: 16 to 22 % of its time for a film at 24, 23 to 31 % at 60, and on top the phone's own fixed cost
(about 57 small passes a pair, 21 light, 11 a refresh), which only the phone can tell: `ahi_measure`. If it is too much: a new picture every second refresh
(`every = 2`) halves the largest part.

## Taking it into an app

`tools/es/android.sh OUT` makes `OUT/libah_interp.so` (arm64, 0.6 MB, needs only libc, libm, libdl) and `OUT/ah_interp.h`, whose top says
how it is used. Everything runs on one thread, the one with the GL context: the app's own compositor thread is right.
The library loads GL through the function you give it (`eglGetProcAddress`). The GL state is as it was after each call
(`src/keep.rs`); image units 0 to 7 and storage blocks 0 to 2 are empty.

- The decoder's external texture (`GL_TEXTURE_EXTERNAL_OES`) cannot be taken as it is: draw it over the framebuffer from
  `ahi_frame_begin` (one pass at the video's size, colours as you want them on the screen).
- Frames have to come `ahi_ahead()` seconds early, so sound and picture need that much delay between them (the desktop: the
  same 0.125 s at 24 a second).
- The engine's size is the video's, but not larger than it is shown: a 4K film goes in scaled down to its place on the screen.
- `ahi_new` compiles 24 programs: 0.2 s here, seconds on a phone the first time. Do it while the plain picture still plays;
  Android's own shader cache makes the next start short.
- Licence: GPL-3.0-or-later (parts of the flow come from Futatabi).

## Checks

- `tools/es/check.sh`: every shader through glslang as OpenGL 4.5, ES 3.1 and ES 3.2 (stricter than NVIDIA's compiler).
- `tests/es/capi.sh [--es31]`, `MESA=1 tests/es/capi.sh --slow`: the C interface used as a phone does, in real time, against a moving
  pattern whose right picture is known; the GL state after every call; pause, flush, another size.
- `interp-bench ... --es`: any of the bench's commands in ES; `tools/es/compare.py A B` compares two `prints` runs.

Not checked: a real phone (Adreno's compiler, its times, its timers). There: `ahi_stats` for a line on the test page, `ahi_measure`
for the GPU time of every pass.
