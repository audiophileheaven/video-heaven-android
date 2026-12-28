# The motion engine on OpenGL ES (the phone)

One engine: the same shaders and the same Rust as on the desktop. `src/shaders/dialect.glsl` names what differs; in an ES
context the engine puts its own version line in front (`#version 320 es`, or `310 es` with `GL_OES_shader_image_atomic`).
The desktop's results are bit-identical to those before (`interp-bench prints`, 18 runs over three clips and six settings).

## What it needs

OpenGL ES 3.1 with `GL_OES_shader_image_atomic`, or 3.2; 16-bit floats that can be drawn into (core in 3.2). No other
extension. More than the least a driver has to offer: 256 invocations in a group (128 are promised), two storage blocks in a
fragment shader (none are promised), and for anime mode's camera 22.5 KB of shared memory (16 are promised). Every phone chip of the last years should have
them; if one does not, `ahi_new` says so. At most three images, two storage blocks and nine textures a pass.
`GL_EXT_disjoint_timer_query` is used where it is there. Without it, or while it answers nonsense, missed refreshes count as the engine's doing.

## What differs from the desktop

- Two-channel and 16-bit one-channel images do not exist in ES: flows are rgba16f, the refinement's own results rgba32f, visibility
  and guard rgba8. What a pass only reads comes in as a texture. The luma and the player's picture are drawn, not computed: the
  picture goes straight into the surface, scaled in the same pass.
- Nothing is read and written in one pass: what the desktop changes in place goes from one texture to another (two places: `sor`,
  `add_flow`). The result is the same to the last bit; a chip that keeps its textures compressed might spoil it otherwise (Mesa's notes on this very chip).
- No difference any more: the levels of the fill (`pull`, `push`) are textures of their own on the desktop too, not levels of one texture. On one phone the flow
  was gone after `push` otherwise, without an error ("What a phone has room for", below).
- A phone's chip changes its clock with the load. So being over budget counts only while refreshes are missed too, and what the steps cost is learnt as it goes.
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

### What a phone has room for (28 Dec 2026)

Measured on one phone (Snapdragon 8 Gen 3, Adreno 750, driver 0762.48.1) with `interp-bench price`, by the clock on the wall, the chip at 1000 MHz:

| | a pair | a picture, 1080 lines | 1440 lines | gain kept, 13 windows | torn at drawn edges |
|---|---|---|---|---|---|
| `phone` | 4.4 ms | 1.2 ms | 1.8 ms | 82 % | 0.141 % |
| `phone`, the refinement on every level (`--phone --vr-from 0`) | 8.6 | 1.2 | | 89 % | 0.142 % |
| the phone's on a flow 640 wide | 6.4 to 6.7 | 1.3 | 2.0 | 82 % | 0.150 % |
| 960 wide | 15.7 to 16.8 | 1.8 | 2.4 | 88 % | 0.124 % |
| the desktop's settings | 56 to 75 | 2.5 | | 100 % | 0.105 % |

A film of 24 leaves 42 ms a pair, and the chip did not stay at 1000 MHz: after about two minutes of full work it ran at 366 to 422. So about 0.4 of its time lasts, and the desktop's settings are out of its reach.
**The size of a pair's pieces seems to be the limit, not its time.** In a player, at 120 a second and 1440 lines, `phone` held for more than seven minutes, also at 422 MHz (0 of 10,813 film pictures lost). With the refinement on every level it drew 95 to 101
at any clock, though the chip had a fifth of its time left: most likely a pass that runs long blocks the beats behind it (not measured pass by pass). By eye nobody told the two apart, nor 640 wide. So `phone` stays the only one; whoever wants a finer one cuts its passes into smaller pieces first.
"Torn": the share of the picture more than 48 levels off, 24 pictures of a drawn scene with a known truth; one scene alone scatters by half of that.

**On that phone nothing moved at all until 28 December:** the fill's levels were levels of one texture, and after the push the flow was gone, without an error. Every new picture was two frames laid
over each other, cut by blocks of one flow texel, while the counts said "made". Now each level is a texture of its own. Why the driver did it is not proven. Two things went away together: one level of a texture was read while another
of the same one was written (allowed), and `texelFetch` took smaller levels with a sampler that knows no levels (undefined). The second alone does not explain it: the last step of `push`
read level 0, where that is allowed, and lost the flow all the same; and `sobel` read smaller levels in the same way on the same phone, and the movement it led to was right. **So look, do not count:** a player should let the engine draw a known
movement once and read it back before it trusts a driver.

## Taking it into an app

`tools/es/android.sh OUT` makes `OUT/libah_interp.so` (arm64, 0.6 MB, needs only libc, libm, libdl) and `OUT/ah_interp.h`, whose top says
how it is used, in which order in a refresh. Everything runs on one thread, the one with the GL context: the app's own compositor thread is right.
The library loads GL through the function you give it (`eglGetProcAddress`). The GL state is as it was after each call
(`src/keep.rs`); image units 0 to 7 and storage blocks 0 to 2 are empty.

- The decoder's external texture (`GL_TEXTURE_EXTERNAL_OES`) cannot be taken as it is: draw it over the framebuffer from
  `ahi_frame_begin` (one pass at the video's size, colours as you want them on the screen).
- Frames have to come `ahi_ahead()` seconds early, so sound and picture need that much delay between them (the desktop: the
  same 0.125 s at 24 a second).
- The engine's size is the video's, but not larger than it is shown: a 4K film goes in scaled down to its place on the screen.
- 24 programs have to be compiled: 0.2 s here, perhaps seconds on a phone the first time. `ahi_new_beside` and `ahi_prepare` do it a part at a time
  beside the film, blended pictures meanwhile; `ahi_new` stands still until it is done. Android's own shader cache makes the next start short.
- After a seek the last picture stands in until the first new frame is there (`ahi_flush`). Another speed: `ahi_speed`, then `ahi_frame_rate`.
- Licence: GPL-3.0-or-later (parts of the flow come from Futatabi).

## Checks

- `tools/es/check.sh`: every shader through glslang as OpenGL 4.5, ES 3.1 and ES 3.2 (stricter than NVIDIA's compiler).
- `tests/es/capi.sh [--es31]`, `MESA=1 tests/es/capi.sh --slow`: the C interface used as a phone does, in real time, against a moving
  pattern whose right picture is known; the GL state after every call; pause, flush, another size.
- `interp-bench ... --es`: any of the bench's commands in ES; `tools/es/compare.py A B` compares two `prints` runs.

Checked on one real phone (above); its timers tell a whole pair and a whole picture, for single compute passes almost nothing. For another phone, without an app: `OUT/capi` from `tools/es/android.sh`, run in
`/data/local/tmp` over adb (`LD_LIBRARY_PATH=. ./capi`): everything `tests/es/capi.sh` checks, and the GPU time of every pass. In the app: `ahi_stats` for a line on the test page, `ahi_measure`.
If the picture is wrong only with the refinement (24 to 40 a second, not at 60), `sor` or `add_flow` is the place to look. Edges that stand double and are cut in blocks, at every rate and setting: `push`, no flow arrives at the picture.

Still open, and only a phone can answer it: its clock against its timers.
