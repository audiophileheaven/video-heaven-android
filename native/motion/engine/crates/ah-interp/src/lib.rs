// SPDX-License-Identifier: GPL-3.0-or-later
//! Our own GPU motion interpolation.
//!
//! OpenGL 4.5 compute through glow, on whatever context the caller has
//! current (the player's, or the benchmark's headless EGL one). The split
//! that makes 4K at 165 Hz affordable:
//!
//! - **Once per source pair** ([`Engine::pair_steps`], meant to be
//!   time-sliced across the refreshes between two source frames): luma
//!   pyramid of the new frame, scene-cut and repeated-frame statistics, DIS
//!   optical flow in both directions (Kroeger et al. 2016; the shaders are
//!   ported from Futatabi, GPL-3+) with optional variational refinement,
//!   forward-backward consistency (visibility per side and a confidence
//!   value), and the decisions (cut, repeat, guard) written on the GPU.
//! - **Once per output frame** ([`Engine::output_steps`]): splat both flows
//!   to time t, push-pull hole filling, and the compose at output
//!   resolution (visibility weights, median fallback, cut hold, guard).
//!
//! Frames live in a ring of RGBA16F textures at output size (mpv renders
//! into them in the player; the benchmark uploads decoded frames).

use glow::HasContext;

#[cfg(feature = "capi")]
pub mod capi;
#[cfg(feature = "capi")]
pub mod keep;
pub mod live;
pub mod timer;

/// Tuning. Levels count down from the flow base (level 0 = flow_w x flow_h).
#[derive(Clone, Debug)]
pub struct Params {
    pub flow_w: i32,
    pub flow_h: i32,
    /// Coarsest pyramid level of the DIS search.
    pub coarsest: u32,
    /// Finest level the flow is computed at (0 = the flow base itself).
    pub finest: u32,
    pub patch_size: u32,
    pub overlap: f32,
    pub search_iters: u32,
    /// Variational refinement on levels >= this one (u32::MAX = off).
    pub vr_from: u32,
    /// Outer iterations of refinement per level: level + 1 (Futatabi) when None.
    pub vr_outer: Option<u32>,
    pub sor_iters: u32,
    pub vr_alpha: f32,
    pub vr_delta: f32,
    pub vr_gamma: f32,
    /// 1 = a source covers one target texel, 2 = the 2 x 2 around it.
    pub splat_footprint: i32,
    pub cut_threshold: f32,
    /// Soft cut: cut score, share of inconsistent flow pixels and warp
    /// residual ratio all at or above these (calibrated on 15 test windows,
    /// 2026-12-03: 4 pairs, each one better held).
    pub soft_cut: [f32; 3],
    /// Repeated frame: mean luma difference at the flow base below this
    /// (8-bit levels) ...
    pub repeat_mean: f32,
    /// ... and every 16 x 16 block's mean difference below this.
    pub repeat_block: f32,
    /// Blocks of 8 x 8 for it, not 16 x 16 (a flow base of half the size).
    pub small_blocks: bool,
    /// Variational refinement only on levels <= this one.
    pub vr_max: u32,
    /// The refinement at all. Off here keeps its textures, so that it can be
    /// switched back on (the guard's steps on a phone).
    pub refine: bool,
    /// Guard: warp residual / plain difference where the plain blend starts
    /// to take over, and where it has fully taken over ...
    pub fallback_lo: f32,
    pub fallback_hi: f32,
    /// ... scaled by how much the frames change at all (mean difference,
    /// 8-bit levels): a still picture needs no guard.
    pub dif_lo: f32,
    pub dif_hi: f32,
    /// Consistency threshold base, 1080p pixels (plus 5 % of the motion).
    pub thr_base: f32,
    /// Push-pull depth (levels below the flow level). Splats leave few
    /// holes, so a shallow pyramid is enough; deeper holes get the
    /// coarsest level's mean flow.
    pub fill_depth: i32,
    /// Luma difference ramp (0..1) for "both sides visible but disagree".
    pub mismatch_lo: f32,
    pub mismatch_hi: f32,
    /// The ring's texture format: RGBA16F (the benchmark's uploads) or
    /// RGB10_A2 (the player: half the memory; mpv dithers to 10 bits).
    pub frame_format: u32,
    /// Fix 1: pixels both frames agree on are shown as they are, and a warp
    /// sample landing on one for a pixel that moves is not trusted (ghost
    /// copies of text beside it).
    pub overlay: bool,
    /// The still mask's ramp, 8-bit levels: fully still at or below the
    /// first, moving from the second (over each texel's 3 x 3 neighbourhood).
    pub still_lo: f32,
    pub still_hi: f32,
    /// Which parts of fix 1 run (lab): 1 distrust samples on still pixels,
    /// 2 show still pixels with structure as they are, 4 distrusted samples
    /// fall back to the pixel's own frames instead of the median.
    pub overlay_bits: u32,
    /// Bit 8's gate: motion at mid-phase (output px) from which something
    /// moving cancels "keep", and the agreement scale (x mismatch ramp).
    pub keep_gate: [f32; 2],
    /// Fix 2: the guard per tile of 16 x 16 flow texels (smoothed over its
    /// neighbours) instead of one value for the whole frame.
    pub tile_guard: bool,
    /// Fix 3: per output pixel, the best of the four nearest flow texels'
    /// vectors (by how well its two samples agree) instead of their
    /// bilinear mix, which smears moving outlines.
    pub edges: bool,
    /// How much better (0..1, largest channel) a neighbour's vector must
    /// match than the bilinear one to be taken.
    pub edges_margin: f32,
    /// Fix 3's match: false one sample of the frames, true a 5-tap window
    /// on the flow base luma.
    pub edges_win: bool,
    /// Fix 3 only at motion boundaries: the nearest vectors' spread at
    /// mid-phase (output px) from which, and to which fully ([0, _] = everywhere).
    pub edges_gate: [f32; 2],
    /// Fix 4, anime mode (a setting, off by default): only what follows the
    /// camera (an affine model of the flow, fitted per pair) moves between two
    /// drawings; everything else shows the nearest drawing.
    pub anime: bool,
    /// Anime mode, Balanced: the characters' own motion is drawn too, in the
    /// tiles whose change the flow explains (the guard per tile, fix 2's map)
    /// and pairs the frame's guard trusts; the rest keeps its nearest drawing.
    pub anime_move: bool,
    /// Follows the camera fully below this deviation of the local flow from
    /// the model, holds its drawing above the second (flow-level px).
    pub anime_follow: [f32; 2],
    /// The model counts when this share of the trusted flow fits it.
    pub anime_share: f32,
    /// A texel fits the model within this (flow-level px, + 5 % of its motion).
    pub anime_inlier: f32,
    /// A tile's share of the frame's guard: none at or below this residual
    /// ratio, all of it from the second.
    pub tile_lo: f32,
    pub tile_hi: f32,
    /// The bench's compose: what the flow cannot explain shows the nearest
    /// real frame instead of a blend (the player passes its own choice).
    pub hold_unsure: bool,
}

impl Params {
    /// Flow at about 960 x 540 whatever the source (the design's default).
    pub fn standard(out_w: i32, out_h: i32) -> Self {
        Self::with_flow_width(out_w, out_h, 960)
    }
    /// Flow at about 1920 x 1080 ("high", 4090 class).
    pub fn high(out_w: i32, out_h: i32) -> Self {
        Self::with_flow_width(out_w, out_h, 1920)
    }
    /// For a phone's chip (measured in December 2026): the luma and
    /// the flow 480 wide (270 for a film on its side), three steps of the search, a short
    /// refinement on the coarser levels only. About a sixth of the desktop's work for
    /// a pair; keeps 91 % of what the desktop's engine gains over blending.
    pub fn phone(out_w: i32, out_h: i32) -> Self {
        let fw = if out_h > out_w { (480 * out_w / out_h.max(1)).max(64) } else { 480 };
        Self {
            search_iters: 3,
            vr_from: 1,
            vr_outer: Some(1),
            sor_iters: 3,
            splat_footprint: 1,
            fill_depth: 4,
            // (the smaller luma evens out: told on 540 pairs, none missed)
            repeat_block: 2.1,
            small_blocks: true,
            ..Self::with_flow_width(out_w, out_h, fw)
        }
    }
    /// The phone's lighter step: no refinement (86 % of the gain).
    pub fn light(&mut self) {
        self.refine = false;
    }
    pub fn with_flow_width(out_w: i32, out_h: i32, fw: i32) -> Self {
        let fw = fw.min(out_w);
        let fh = ((fw as f32) * out_h as f32 / out_w as f32).round() as i32;
        // coarsest level about 30 px wide
        let mut coarsest = 0;
        while (fw >> (coarsest + 1)) >= 30 {
            coarsest += 1;
        }
        Self {
            flow_w: fw,
            flow_h: fh,
            coarsest,
            finest: 0,
            patch_size: 8,
            overlap: 0.5,
            search_iters: 8,
            vr_from: 0,
            vr_outer: None,
            sor_iters: 5,
            vr_alpha: 1.0,
            vr_delta: 0.25,
            vr_gamma: 0.25,
            splat_footprint: 2,
            cut_threshold: 1.0,
            soft_cut: [0.8, 0.85, 0.7],
            repeat_mean: 0.3,
            repeat_block: 2.5,
            small_blocks: false,
            vr_max: 99,
            refine: true,
            // Anime's big jumps: the engine beats the blend while the warp
            // explains most of the change (residual ratio up to about 0.3) and
            // loses from about 0.4 on, so the blend takes over between 0.30 and
            // 0.40, once the frames differ by 8-16 levels on average (fitted on
            // 255 held-out pairs of 19 clips, 2026-12-03)
            fallback_lo: 0.30,
            fallback_hi: 0.40,
            dif_lo: 8.0,
            dif_hi: 16.0,
            thr_base: 0.5,
            fill_depth: 6,
            mismatch_lo: 0.04,
            mismatch_hi: 0.12,
            frame_format: glow::RGBA16F,
            // measured values
            overlay: true,
            still_lo: 4.0,
            still_hi: 10.0,
            // keep, gated by moving content (2 | 8); the sample distrust (1, 4,
            // 16) harmed live footage per pixel
            overlay_bits: 10,
            keep_gate: [0.25, 2.0],
            tile_guard: false,
            edges: false,
            edges_margin: 0.02,
            edges_win: false,
            edges_gate: [0.0, 0.0],
            anime: false,
            anime_move: false,
            anime_follow: [0.75, 2.0],
            anime_share: 0.3,
            anime_inlier: 1.0,
            tile_lo: 0.2,
            tile_hi: 0.35,
            hold_unsure: false,
        }
    }
}

/// Mirror of `State` in shaders/state.glsl (std430).
#[repr(C)]
#[derive(Clone, Copy, Debug)]
pub struct PairState {
    pub mad_sum: u32,
    pub blk_max: u32,
    pub npix: u32,
    pub incons: u32,
    pub res_sum: u32,
    pub dif_sum: u32,
    pub flow_n: u32,
    pub l0_dif_sum: u32,
    pub l0_n: u32,
    pub pad0: u32,
    pub pad2: u32,
    pub hist: [u32; 64],
    pub mad: f32,
    pub hist_dist: f32,
    pub cut_score: f32,
    pub incons_frac: f32,
    pub res_ratio: f32,
    pub mean_dif: f32,
    pub cut: u32,
    pub repeat_frame: u32,
    pub fallback: f32,
    pub pad1: u32,
}
const STATE_BYTES: usize = std::mem::size_of::<PairState>();

impl PairState {
    /// Mean |a - b| at the flow base, 8-bit levels.
    pub fn l0_mean(&self) -> f32 {
        self.l0_dif_sum as f32 / 256.0 / (self.l0_n.max(1)) as f32
    }
    /// Largest 16 x 16-block mean |a - b| at the flow base, 8-bit levels.
    pub fn block_max(&self) -> f32 {
        self.blk_max as f32 / 256.0
    }
}

/// Cadence rule for anime drawn on twos and threes (the scheduler's side,
/// on the CPU, from read-back pair statistics; it needs the next pair, so
/// the player's lookahead covers it). A frame repeats its predecessor when
/// its difference is far below both neighbouring pairs' differences, in the
/// mean and in the worst block, and small in absolute terms. Relative, like
/// decimation filters: compression noise and a small moving element make
/// real repeats differ by 0.1-0.5 levels on average and 5-9 in the worst
/// block, while slow live action has no such dips.
/// Each argument is (mean, block_max) of a pair; None at the window's edge.
/// Where mpv places the picture in a window (its vo.c rule, centred, no
/// pan): `aspect` the picture's display aspect (rotation applied),
/// `panscan` 0 (whole picture) .. 1 (fill the window, cropped), `scale` the
/// zoom (2^video-zoom). Returns (x, y, w, h); it may reach past the window.
pub fn video_rect(win_w: f32, win_h: f32, aspect: f32, panscan: f32, scale: f32) -> (f32, f32, f32, f32) {
    let (mut fw, mut fh) = (win_w, win_w / aspect.max(1e-6));
    if fh != win_h {
        let tw = win_h * aspect;
        if tw <= win_w {
            fw = tw;
            fh = win_h;
        }
    }
    let mut area = win_h - fh;
    if area.abs() < 0.5 {
        area = win_w - fw;
    }
    let w = (fw + area * panscan * fw / fh.max(1e-6)) * scale;
    let h = (fh + area * panscan) * scale;
    ((win_w - w) / 2.0, (win_h - h) / 2.0, w, h)
}

/// The blit that carries a frame's picture from one window size to another
/// with no stretch: the picture's rectangle in each (`old`, `new`, from
/// video_rect), clipped to both frames. None when nothing of it shows.
pub fn picture_blit(
    old: (f32, f32, f32, f32),
    new: (f32, f32, f32, f32),
    old_size: (i32, i32),
    new_size: (i32, i32),
) -> Option<([i32; 4], [i32; 4])> {
    // the new frame's visible part of the picture, then the old frame's
    // part it comes from (clipped to the old frame, carried back)
    let (sx, sy) = (old.2 / new.2.max(1e-6), old.3 / new.3.max(1e-6));
    let to_old = |x: f32, y: f32| (old.0 + (x - new.0) * sx, old.1 + (y - new.1) * sy);
    let to_new = |x: f32, y: f32| (new.0 + (x - old.0) / sx, new.1 + (y - old.1) / sy);
    let mut d0 = (new.0.max(0.0), new.1.max(0.0));
    let mut d1 = ((new.0 + new.2).min(new_size.0 as f32), (new.1 + new.3).min(new_size.1 as f32));
    let s0 = to_old(d0.0, d0.1);
    let s1 = to_old(d1.0, d1.1);
    let s0c = (s0.0.max(0.0), s0.1.max(0.0));
    let s1c = (s1.0.min(old_size.0 as f32), s1.1.min(old_size.1 as f32));
    d0 = to_new(s0c.0, s0c.1);
    d1 = to_new(s1c.0, s1c.1);
    let r = |v: f32| v.round() as i32;
    let (s, d) = ([r(s0c.0), r(s0c.1), r(s1c.0), r(s1c.1)], [r(d0.0), r(d0.1), r(d1.0), r(d1.1)]);
    (s[2] > s[0] && s[3] > s[1] && d[2] > d[0] && d[3] > d[1]).then_some((s, d))
}

pub fn repeat_by_cadence(prev: Option<(f32, f32)>, cur: (f32, f32), next: Option<(f32, f32)>) -> bool {
    const RATIO: f32 = 0.3;
    const BLOCK_CAP: f32 = 12.0;
    if cur.1 >= BLOCK_CAP {
        return false;
    }
    let mut any = false;
    for n in [prev, next].into_iter().flatten() {
        any = true;
        if cur.0 >= RATIO * n.0 || cur.1 >= RATIO * n.1 {
            return false;
        }
    }
    any
}

/// One unit of per-pair work (the scheduler may run any number per refresh).
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub enum Step {
    /// Luma at the flow base + mip chain, for the pair's newer frame.
    Gray,
    /// Cut / repeat statistics on the small grey copies.
    Stats,
    Sobel(u32),
    /// DIS search on level l, patch-row band b of n (bands let the
    /// scheduler spread a big level over several refreshes).
    Search(u32, u32, u32),
    /// Densification on level l, row band b of n.
    Densify(u32, u32, u32),
    /// Variational refinement: prewarp + derivatives.
    VrPrep(u32),
    /// Outer iteration i: diffusivity + the equation system.
    VrSys(u32, u32),
    /// Outer iteration i, SOR sweep k (red + black).
    VrSor(u32, u32, u32),
    VrAdd(u32),
    Consistency,
    Finalize,
    /// The still mask of the pair (fix 1), at output size / ms.
    Still,
    /// Anime mode (fix 4): the camera's affine motion, fitted twice.
    Camera,
}

impl Step {
    /// Coarse class name for reports.
    pub fn class(&self) -> &'static str {
        match self {
            Step::Gray => "gray + mips",
            Step::Stats => "cut/repeat stats",
            Step::Sobel(_) => "sobel",
            Step::Search(..) => "DIS search",
            Step::Densify(..) => "densify",
            Step::VrPrep(_) | Step::VrSys(..) | Step::VrSor(..) | Step::VrAdd(_) => "var. refinement",
            Step::Consistency => "fb consistency",
            Step::Finalize => "finalize",
            Step::Still => "still mask",
            Step::Camera => "camera fit",
        }
    }
}

/// Per-output-frame work.
#[derive(Clone, Copy, Debug, PartialEq)]
pub enum OutStep {
    Splat,
    Resolve,
    Fill,
    Compose,
}

impl OutStep {
    pub fn name(&self) -> &'static str {
        match self {
            OutStep::Splat => "splat",
            OutStep::Resolve => "resolve",
            OutStep::Fill => "push-pull fill",
            OutStep::Compose => "compose",
        }
    }
}

/// What compose should produce.
#[derive(Clone, Copy, Debug, PartialEq)]
pub enum Mode {
    /// The engine: motion-compensated, cut hold, guard.
    Ours = 0,
    /// Plain blend of the two frames (no flow).
    Blend = 1,
    /// Ours, but morphing even across a detected cut (to show what the hold saves).
    NoCutHold = 2,
}

/// What a pair of frames goes through, in the order of [`PAIR`].
struct Programs {
    gray: glow::Program,
    sobel: glow::Program,
    search: glow::Program,
    densify: glow::Program,
    prewarp: glow::Program,
    derivatives: glow::Program,
    diffusivity: glow::Program,
    equations: glow::Program,
    sor: glow::Program,
    add_flow: glow::Program,
    consistency: glow::Program,
    stats: glow::Program,
    repeat: glow::Program,
    finalize: glow::Program,
    splat: glow::Program,
    resolve: glow::Program,
    clear_u32: glow::Program,
    pull: glow::Program,
    push: glow::Program,
    compose: glow::Program,
    still: glow::Program,
    tiles: glow::Program,
    camera: glow::Program,
}

const PAIR: [(&str, &str); 23] = [
    ("gray", include_str!("shaders/gray.comp")),
    ("sobel", include_str!("shaders/sobel.comp")),
    ("motion_search", include_str!("shaders/motion_search.comp")),
    ("densify", include_str!("shaders/densify.comp")),
    ("prewarp", include_str!("shaders/prewarp.comp")),
    ("derivatives", include_str!("shaders/derivatives.comp")),
    ("diffusivity", include_str!("shaders/diffusivity.comp")),
    ("equations", include_str!("shaders/equations.comp")),
    ("sor", include_str!("shaders/sor.comp")),
    ("add_flow", include_str!("shaders/add_flow.comp")),
    ("consistency", include_str!("shaders/consistency.comp")),
    ("stats", include_str!("shaders/stats.comp")),
    ("repeat", include_str!("shaders/repeat.comp")),
    ("finalize", include_str!("shaders/finalize.comp")),
    ("splat", include_str!("shaders/splat.comp")),
    ("resolve", include_str!("shaders/resolve.comp")),
    ("clear_u32", include_str!("shaders/clear_u32.comp")),
    ("pull", include_str!("shaders/pull.comp")),
    ("push", include_str!("shaders/push.comp")),
    ("compose", include_str!("shaders/compose.comp")),
    ("still", include_str!("shaders/still.comp")),
    ("tiles", include_str!("shaders/tiles.comp")),
    ("camera", include_str!("shaders/camera.comp")),
];

impl Programs {
    fn from(v: &[glow::Program]) -> Self {
        let mut v = v.iter().copied();
        let mut n = || v.next().expect("a program for each name");
        Programs {
            gray: n(),
            sobel: n(),
            search: n(),
            densify: n(),
            prewarp: n(),
            derivatives: n(),
            diffusivity: n(),
            equations: n(),
            sor: n(),
            add_flow: n(),
            consistency: n(),
            stats: n(),
            repeat: n(),
            finalize: n(),
            splat: n(),
            resolve: n(),
            clear_u32: n(),
            pull: n(),
            push: n(),
            compose: n(),
            still: n(),
            tiles: n(),
            camera: n(),
        }
    }

    fn each(&self) -> [glow::Program; 23] {
        [self.gray, self.sobel, self.search, self.densify, self.prewarp, self.derivatives, self.diffusivity, self.equations, self.sor, self.add_flow, self.consistency, self.stats, self.repeat, self.finalize, self.splat, self.resolve, self.clear_u32, self.pull, self.push, self.compose, self.still, self.tiles, self.camera]
    }
}

/// The pair's programs on their way. Compiling them takes the driver 0.3 s on
/// a fast computer and several seconds on a slow one, the first time (later it
/// has them in its store): so it is done beside the film, not before its first
/// picture (the window stood still for 0.3 to 10 s at the very first start, for
/// an engine that was off).
pub struct Warming {
    /// The driver compiles on threads of its own and says when it is done.
    beside: bool,
    started: Vec<(glow::Shader, glow::Program)>,
    ready: Vec<glow::Program>,
}

impl Warming {
    /// Nothing is compiled yet ([`Warming::advance`]).
    pub unsafe fn begin(gl: &glow::Context) -> Self {
        let known = gl.supported_extensions();
        let beside = known.contains("GL_KHR_parallel_shader_compile") || known.contains("GL_ARB_parallel_shader_compile");
        if beside {
            unsafe { gl.max_shader_compiler_threads(u32::MAX) };
        }
        Self { beside, started: Vec::new(), ready: Vec::new() }
    }

    pub fn beside(&self) -> bool {
        self.beside
    }

    /// Hands programs to the driver and takes back what is done, for about
    /// `ms`. `rush`: before the first picture, as many as fit; otherwise one
    /// is handed over or taken at a call, because either costs the film a
    /// millisecond or two (all at once: 29). Where the driver compiles only
    /// while we wait, one program at least. True: all are there.
    pub unsafe fn advance(&mut self, gl: &glow::Context, ms: f64, rush: bool) -> Result<bool, String> {
        let t0 = std::time::Instant::now();
        while let Some((name, src)) = PAIR.get(self.ready.len()) {
            unsafe {
                if !self.beside {
                    self.ready.push(compute_program(gl, name, src)?);
                } else if let Some((name, src)) = PAIR.get(self.started.len()) {
                    self.started.push(start_program(gl, name, src)?);
                } else {
                    let (sh, p) = self.started[self.ready.len()];
                    if !gl.get_program_completion_status(p) {
                        return Ok(false);
                    }
                    finish_program(gl, name, sh, p)?;
                    self.ready.push(p);
                }
            }
            if !rush || t0.elapsed().as_secs_f64() * 1000.0 > ms {
                break;
            }
        }
        Ok(self.ready.len() == PAIR.len())
    }

    /// The window closes before they were done.
    unsafe fn destroy(self, gl: &glow::Context) {
        unsafe {
            for (sh, p) in self.started.iter().skip(self.ready.len()) {
                gl.delete_shader(*sh);
                gl.delete_program(*p);
            }
            for p in self.ready {
                gl.delete_program(p);
            }
        }
    }
}

const STATE_GLSL: &str = include_str!("shaders/state.glsl");
const DIALECT_GLSL: &str = include_str!("shaders/dialect.glsl");

/// OpenGL ES's version (310, 320), or none: OpenGL (shaders/dialect.glsl).
pub fn es_version(gl: &glow::Context) -> Option<u32> {
    let v = gl.version();
    v.is_embedded.then_some(if (v.major, v.minor) >= (3, 2) { 320 } else { 310 })
}

/// A shader as this driver takes it. Desktop: as it stands, its includes put
/// in. ES: its own version line first (nothing may stand before it).
fn source(es: Option<u32>, src: &str) -> String {
    let src = src.replace("#include \"state.glsl\"", STATE_GLSL).replace("#include \"dialect.glsl\"", DIALECT_GLSL);
    let Some(v) = es else { return src };
    let body = src.find("#version").and_then(|i| src[i..].find('\n').map(|j| i + j + 1)).unwrap_or(0);
    let atomics = if v < 320 { "#extension GL_OES_shader_image_atomic : require\n" } else { "" };
    format!("#version {v} es\n{atomics}{}", &src[body..])
}

/// One triangle over the whole target, for the passes ES draws.
fn whole_target(es: u32) -> String {
    format!("#version {es} es\nvoid main() {{\n\tgl_Position = vec4(gl_VertexID == 1 ? 3.0 : -1.0, gl_VertexID == 2 ? 3.0 : -1.0, 0.0, 1.0);\n}}\n")
}

/// ES draws the luma (it has no r16f images) and the player's picture.
fn drawn(es: Option<u32>, name: &str) -> bool {
    es.is_some() && (name == "gray" || name == "compose8")
}

/// Every shader as a driver of that kind gets it: name, kind for a checker
/// ("comp", "frag", "vert"), text.
pub fn sources(es: Option<u32>) -> Vec<(&'static str, &'static str, String)> {
    let player = with_define(include_str!("shaders/compose.comp"), "PLAYER");
    let mut v = Vec::new();
    for (name, src) in PAIR.iter().map(|&(n, s)| (n, s)).chain([("compose8", player.as_str())]) {
        if drawn(es, name) {
            v.push((name, "frag", source(es, &with_define(src, "DRAWN"))));
        } else {
            v.push((name, "comp", source(es, src)));
        }
    }
    if let Some(e) = es {
        v.push(("whole", "vert", whole_target(e)));
    }
    v
}

/// Compile and link, unasked how it went (asking waits for it).
unsafe fn start_program(gl: &glow::Context, name: &str, src: &str) -> Result<(glow::Shader, glow::Program), String> {
    let es = es_version(gl);
    unsafe {
        let p = gl.create_program()?;
        let sh = if drawn(es, name) {
            let vs = gl.create_shader(glow::VERTEX_SHADER)?;
            gl.shader_source(vs, &whole_target(es.unwrap_or(310)));
            gl.compile_shader(vs);
            gl.attach_shader(p, vs);
            gl.delete_shader(vs); // (goes with the program)
            let sh = gl.create_shader(glow::FRAGMENT_SHADER)?;
            gl.shader_source(sh, &source(es, &with_define(src, "DRAWN")));
            sh
        } else {
            let sh = gl.create_shader(glow::COMPUTE_SHADER)?;
            gl.shader_source(sh, &source(es, src));
            sh
        };
        gl.compile_shader(sh);
        gl.attach_shader(p, sh);
        gl.link_program(p);
        Ok((sh, p))
    }
}

unsafe fn finish_program(gl: &glow::Context, name: &str, sh: glow::Shader, p: glow::Program) -> Result<(), String> {
    unsafe {
        if !gl.get_shader_compile_status(sh) {
            return Err(format!("{name}: {}", gl.get_shader_info_log(sh)));
        }
        if !gl.get_program_link_status(p) {
            return Err(format!("{name} link: {}", gl.get_program_info_log(p)));
        }
        gl.detach_shader(p, sh);
        gl.delete_shader(sh);
        Ok(())
    }
}

unsafe fn compute_program(gl: &glow::Context, name: &str, src: &str) -> Result<glow::Program, String> {
    unsafe {
        let (sh, p) = start_program(gl, name, src)?;
        finish_program(gl, name, sh, p)?;
        Ok(p)
    }
}

/// The source with `#define NAME 1` right after its `#version` line.
fn with_define(src: &str, name: &str) -> String {
    // after the #version line (comments may come before it)
    let at = src.find("#version").and_then(|v| src[v..].find('\n').map(|e| v + e));
    match at {
        Some(i) => format!("{}\n#define {name} 1{}", &src[..i], &src[i..]),
        None => format!("#define {name} 1\n{src}"),
    }
}

/// The textures' formats, as shaders/dialect.glsl names them.
#[derive(Clone, Copy)]
struct Formats {
    flow: u32,
    fill: u32,
    vr2: u32,
    unit: u32,
    still: u32,
}

const DESKTOP: Formats = Formats { flow: glow::RG32F, fill: glow::RGBA32F, vr2: glow::RG32F, unit: glow::R16F, still: glow::RG8 };
const ES: Formats = Formats { flow: glow::RGBA16F, fill: glow::RGBA16F, vr2: glow::RGBA32F, unit: glow::RGBA8, still: glow::RGBA8 };

fn formats(gl: &glow::Context) -> Formats {
    if gl.version().is_embedded { ES } else { DESKTOP }
}

struct VrTex {
    i: glow::Texture,
    it: glow::Texture,
    ixy: glow::Texture,
    beta0: glow::Texture,
    diff: glow::Texture,
    g: glow::Texture,
    eq: glow::Texture,
    b: glow::Texture,
    /// ES changes nothing in place: the second half of `diff`, and the
    /// densified flow the refinement starts from.
    es: Option<(glow::Texture, glow::Texture)>,
}

struct Level {
    w: i32,
    h: i32,
    pw: i32,
    ph: i32,
    grad: glow::Texture,
    patch: glow::Texture,
    /// Dense flow at this level (None at the finest level: that one is the pair result).
    flow: Option<glow::Texture>,
    vr: Option<VrTex>,
}

pub struct FrameSlot {
    pub tex: glow::Texture,
    pub fbo: glow::Framebuffer,
    gray: glow::Texture,
    /// ES draws the luma.
    gray_fbo: Option<glow::Framebuffer>,
    /// Statistics of (previous frame, this frame), for cuts and repeated
    /// drawings in the player (one buffer per slot, read back later).
    pub stats: glow::Buffer,
}

struct PairResult {
    flow: glow::Texture,
    vis: glow::Texture,
    state: glow::Buffer,
    /// Fix 1: r = 1 where both frames agree, g = the same where there is
    /// structure (output size / ms, RG8).
    still: glow::Texture,
    /// Fix 2: per tile of 16 x 16 flow texels, the sums (R32UI, tw * 3 x th:
    /// residual | difference | count) and the guard (R16F, tw x th).
    tile_sums: glow::Texture,
    tile_guard: glow::Texture,
    /// Fix 4: the camera fit's partial sums (12 floats a workgroup) and its
    /// model (16 floats; see camera.comp).
    cam_part: glow::Buffer,
    cam: glow::Buffer,
}

/// The camera fit's histogram, in its partials buffer: 64 x 64 bins and the
/// trusted count (camera.comp).
const CAM_HIST: i32 = 64 * 64 + 1;

/// The camera fit's partials buffer: the sums (12 floats a workgroup) or
/// the histogram, whichever is larger.
fn cam_part_bytes(flw: i32, flh: i32) -> usize {
    let (gx, gy) = cam_groups(flw, flh);
    ((gx * gy * 12).max(CAM_HIST) * 4) as usize
}

/// The camera fit's workgroups over the flow level (16 x 8).
fn cam_groups(flw: i32, flh: i32) -> (i32, i32) {
    ((flw + 15) / 16, (flh + 7) / 8)
}

unsafe fn ssbo(gl: &glow::Context, bytes: usize) -> Result<glow::Buffer, String> {
    unsafe {
        let b = gl.create_buffer()?;
        gl.bind_buffer(glow::SHADER_STORAGE_BUFFER, Some(b));
        gl.buffer_data_u8_slice(glow::SHADER_STORAGE_BUFFER, &vec![0u8; bytes], glow::DYNAMIC_COPY);
        Ok(b)
    }
}

/// Guard tiles over the flow level: 16 x 16 texels each.
fn tile_count(flw: i32, flh: i32) -> (i32, i32) {
    ((flw + 15) / 16, (flh + 15) / 16)
}

/// Output pixels per still-mask texel, from the output's area: 1 up to
/// about 1.5 x 1080p, 2 up to about 6 x (4K), 3 beyond.
pub fn still_scale(out_w: i32, out_h: i32) -> i32 {
    let a = out_w as f64 * out_h as f64 / (1920.0 * 1080.0);
    if a <= 1.5 { 1 } else if a <= 6.0 { 2 } else { 3 }
}

/// The still mask's size: every output pixel inside a texel (rounded up).
pub fn still_size(out_w: i32, out_h: i32) -> (i32, i32) {
    let ms = still_scale(out_w, out_h);
    (((out_w + ms - 1) / ms).max(1), ((out_h + ms - 1) / ms).max(1))
}

/// A level of the filling pyramid, the finest first: as it was pulled from the finer one (the finest: as the
/// splat left it), and filled from the coarser one. The coarsest is filled as it was pulled: one texture, twice.
/// Each a texture of its own. As levels of one texture, one read while another is written (which the rules
/// allow), the whole flow was gone on a phone (Adreno 750, driver 0762.48.1), without an error.
type FillLevel = (glow::Texture, glow::Texture);

pub struct Engine {
    pub p: Params,
    pub out_w: i32,
    pub out_h: i32,
    /// Flow level size (where splat, fill and consistency run).
    pub flw: i32,
    pub flh: i32,
    pub stats_level: i32,
    /// None: only the plain picture can be drawn so far (Off, Smooth motion).
    progs: Option<Programs>,
    /// The player's compose: 8-bit output with one dither at the end, plus
    /// the guard's crossfade to Smooth motion and the "hold" choice.
    compose8: glow::Program,
    s_nearest: glow::Sampler,
    s_linear: glow::Sampler,
    s_linear_mip: glow::Sampler,
    levels: Vec<Level>,
    pub frames: Vec<FrameSlot>,
    /// Each result's tile map was computed for the pair it holds (Balanced
    /// draws only from those; a switch mid-play read maps never computed, or
    /// left from an older pair).
    tiles_ok: [bool; RESULTS],
    results: Vec<PairResult>,
    fill: Vec<FillLevel>,
    splat: glow::Texture,
    empty_array: glow::Texture,
    // the pair being computed
    s0: usize,
    s1: usize,
    res: usize,
    /// Stats into this buffer instead of the pair result's (frame stats).
    state_override: Option<glow::Buffer>,
    /// Bound in place of a pair result's state while the flow buffers are
    /// not allocated (Off, Smooth motion: the output pass only blends).
    dummy_state: glow::Buffer,
    /// OpenGL ES (the phone): what the passes' own vertex array and target
    /// framebuffer are for (`draw_into`).
    es: Option<Drawing>,
}

/// ES: for the passes that are drawn.
#[derive(Clone, Copy)]
struct Drawing {
    none: glow::VertexArray,
    fbo: glow::Framebuffer,
}

/// The flow's own buffers (allocated only while the Vision Engine runs).
struct Flow {
    levels: Vec<Level>,
    results: Vec<PairResult>,
    fill: Vec<FillLevel>,
    splat: glow::Texture,
}

/// The size-dependent half of the engine (rebuilt on a resize; the
/// programs stay).
struct Sized_ {
    flw: i32,
    flh: i32,
    stats_level: i32,
    levels: Vec<Level>,
    frames: Vec<FrameSlot>,
    results: Vec<PairResult>,
    fill: Vec<FillLevel>,
    splat: glow::Texture,
    empty_array: glow::Texture,
}

/// The barrier after each dispatch: only what the next GPU work reads
/// (images, textures, storage buffers, mip generation). Not
/// ALL_BARRIER_BITS: its client-buffer bits make the driver wait on the
/// CPU for everything queued before, mpv's frame and the compositor
/// included, which cost the player 50-90 us a step in steady playback.
pub const BARRIER: u32 = glow::SHADER_IMAGE_ACCESS_BARRIER_BIT
    | glow::TEXTURE_FETCH_BARRIER_BIT
    | glow::SHADER_STORAGE_BARRIER_BIT
    | glow::UNIFORM_BARRIER_BIT
    | glow::FRAMEBUFFER_BARRIER_BIT
    | glow::TEXTURE_UPDATE_BARRIER_BIT;

/// How many pair results the engine keeps: the pair on screen, the next
/// one being computed, and one more so a pair can be prepared early.
pub const RESULTS: usize = 3;

/// Options of the player's output pass ([`Engine::output8`]).
#[derive(Clone, Copy, Debug)]
pub struct Out8 {
    /// The engine's phase between the two frames.
    pub t: f32,
    /// Smooth motion's blend weight of the newer frame for this refresh.
    pub t_os: f32,
    /// 0 = the engine, 1 = Smooth motion (the guard's crossfade moves it).
    pub smooth_mix: f32,
    /// Areas the engine cannot follow: nearest real frame instead of a blend.
    pub hold_unsure: bool,
    /// Skip the flow entirely (a still, a cut being held, no pair yet):
    /// the plain blend at `t_os` (0 = the older frame exactly).
    pub plain: bool,
}

/// ES, before textures are deleted: what still draws into them goes to the chip
/// first (some drivers go on drawing into freed memory; ANGLE flushes here for the same reason).
unsafe fn sent(gl: &glow::Context) {
    if gl.version().is_embedded {
        unsafe { gl.flush() };
    }
}

/// Where the player's picture goes.
#[derive(Clone, Copy)]
enum Target {
    /// Stored into this RGBA8 texture (the desktop).
    Image(glow::Texture),
    /// Drawn into this place of a framebuffer (ES); true: ours alone.
    Drawn(Option<glow::Framebuffer>, [i32; 4], bool),
}

unsafe fn tex2d(gl: &glow::Context, fmt: u32, w: i32, h: i32, levels: i32) -> glow::Texture {
    unsafe {
        let t = gl.create_texture().unwrap();
        gl.bind_texture(glow::TEXTURE_2D, Some(t));
        gl.tex_storage_2d(glow::TEXTURE_2D, levels, fmt, w, h);
        gl.tex_parameter_i32(glow::TEXTURE_2D, glow::TEXTURE_MIN_FILTER, glow::NEAREST as i32);
        gl.tex_parameter_i32(glow::TEXTURE_2D, glow::TEXTURE_MAG_FILTER, glow::NEAREST as i32);
        t
    }
}

unsafe fn tex_array(gl: &glow::Context, fmt: u32, w: i32, h: i32) -> glow::Texture {
    unsafe {
        let t = gl.create_texture().unwrap();
        gl.bind_texture(glow::TEXTURE_2D_ARRAY, Some(t));
        gl.tex_storage_3d(glow::TEXTURE_2D_ARRAY, 1, fmt, w, h, 2);
        gl.tex_parameter_i32(glow::TEXTURE_2D_ARRAY, glow::TEXTURE_MIN_FILTER, glow::NEAREST as i32);
        gl.tex_parameter_i32(glow::TEXTURE_2D_ARRAY, glow::TEXTURE_MAG_FILTER, glow::NEAREST as i32);
        t
    }
}

unsafe fn sampler(gl: &glow::Context, min: u32, mag: u32) -> glow::Sampler {
    unsafe {
        let s = gl.create_sampler().unwrap();
        gl.sampler_parameter_i32(s, glow::TEXTURE_MIN_FILTER, min as i32);
        gl.sampler_parameter_i32(s, glow::TEXTURE_MAG_FILTER, mag as i32);
        gl.sampler_parameter_i32(s, glow::TEXTURE_WRAP_S, glow::CLAMP_TO_EDGE as i32);
        gl.sampler_parameter_i32(s, glow::TEXTURE_WRAP_T, glow::CLAMP_TO_EDGE as i32);
        s
    }
}

fn mip_count(w: i32, h: i32) -> i32 {
    32 - (w.max(h) as u32).leading_zeros() as i32
}

/// Rows [r0, r1) of band b of n over `rows` rows.
fn band(rows: i32, b: u32, n: u32) -> (i32, i32) {
    let r0 = (rows as i64 * b as i64 / n as i64) as i32;
    let r1 = (rows as i64 * (b as i64 + 1) / n as i64) as i32;
    (r0, r1)
}

fn groups(n: i32, local: u32) -> u32 {
    (n as u32).div_ceil(local)
}

impl Engine {
    /// Build every program and texture. `out_w` x `out_h` is the frame and
    /// output size (the window, as mpv renders into it).
    pub unsafe fn new(gl: &glow::Context, p: Params, out_w: i32, out_h: i32, ring: usize) -> Result<Self, String> {
        unsafe {
            let mut e = Self::new_plain(gl, p, out_w, out_h, ring)?;
            let mut w = Warming::begin(gl);
            e.wait_for(gl, &mut w)?;
            e.ensure_flow(gl)?;
            Ok(e)
        }
    }

    /// Only what draws the frames as they are: the one program of Off and
    /// Smooth motion, and the ring. The rest: [`Engine::take_programs`] (or
    /// [`Engine::wait_for`]), then [`Engine::ensure_flow`].
    pub unsafe fn new_plain(gl: &glow::Context, p: Params, out_w: i32, out_h: i32, ring: usize) -> Result<Self, String> {
        unsafe {
            let compose8 = compute_program(gl, "compose8", &with_define(include_str!("shaders/compose.comp"), "PLAYER"))?;
            let s_nearest = sampler(gl, glow::NEAREST, glow::NEAREST);
            let s_linear = sampler(gl, glow::LINEAR, glow::LINEAR);
            let s_linear_mip = sampler(gl, glow::LINEAR_MIPMAP_NEAREST, glow::LINEAR);
            let z = Self::alloc(gl, &p, out_w, out_h, ring, false)?;
            let dummy_state = gl.create_buffer()?;
            gl.bind_buffer(glow::SHADER_STORAGE_BUFFER, Some(dummy_state));
            gl.buffer_data_size(glow::SHADER_STORAGE_BUFFER, STATE_BYTES as i32, glow::DYNAMIC_READ);
            Ok(Self {
                p,
                out_w,
                out_h,
                flw: z.flw,
                flh: z.flh,
                stats_level: z.stats_level,
                progs: None,
                compose8,
                s_nearest,
                s_linear,
                s_linear_mip,
                levels: z.levels,
                frames: z.frames,
                results: z.results,
                fill: z.fill,
                splat: z.splat,
                empty_array: z.empty_array,
                s0: 0,
                s1: 1,
                res: 0,
                tiles_ok: [false; RESULTS],
                state_override: None,
                dummy_state,
                es: if gl.version().is_embedded {
                    Some(Drawing { none: gl.create_vertex_array()?, fbo: gl.create_framebuffer()? })
                } else {
                    None
                },
            })
        }
    }

    /// A pair of frames can be worked on (its buffers: [`Engine::has_flow`]).
    pub fn has_programs(&self) -> bool {
        self.progs.is_some()
    }

    /// All of them are there ([`Warming::advance`] said so).
    pub fn take_programs(&mut self, w: &mut Warming) {
        if self.progs.is_none() && w.ready.len() == PAIR.len() {
            self.progs = Some(Programs::from(&w.ready));
            w.ready.clear();
            w.started.clear();
        }
    }

    /// The same, waiting for the driver.
    pub unsafe fn wait_for(&mut self, gl: &glow::Context, w: &mut Warming) -> Result<(), String> {
        unsafe {
            // (asking for the result of one waits for that one)
            while self.progs.is_none() && w.ready.len() < PAIR.len() {
                let k = w.ready.len();
                match w.started.get(k).copied() {
                    Some((sh, p)) => {
                        finish_program(gl, PAIR[k].0, sh, p)?;
                        w.ready.push(p);
                    }
                    None => w.ready.push(compute_program(gl, PAIR[k].0, PAIR[k].1)?),
                }
            }
        }
        self.take_programs(w);
        Ok(())
    }

    fn pair(&self) -> &Programs {
        self.progs.as_ref().expect("the pair's programs (has_programs)")
    }

    /// New size or tuning: every texture is rebuilt, the programs stay
    /// (a resize must not recompile 21 shaders).
    pub unsafe fn resize(&mut self, gl: &glow::Context, p: Params, out_w: i32, out_h: i32, ring: usize) -> Result<(), String> {
        unsafe {
            let with_flow = self.has_flow();
            self.free_sized(gl);
            let z = Self::alloc(gl, &p, out_w, out_h, ring, with_flow)?;
            self.p = p;
            self.out_w = out_w;
            self.out_h = out_h;
            self.flw = z.flw;
            self.flh = z.flh;
            self.stats_level = z.stats_level;
            self.levels = z.levels;
            self.frames = z.frames;
            self.results = z.results;
            self.tiles_ok = [false; RESULTS];
            self.fill = z.fill;
            self.splat = z.splat;
            self.empty_array = z.empty_array;
            self.state_override = None;
            self.clear_splat(gl);
            Ok(())
        }
    }

    /// A new size, keeping the frames: each ring slot is scaled into its
    /// new texture (pair results are lost; the luma pyramids must be
    /// rebuilt by the caller with [`Engine::gray`]).
    /// `map`: the picture's blit (picture_blit) instead of stretching the
    /// whole frame; the rest is cleared to black.
    pub unsafe fn resize_keep(
        &mut self,
        gl: &glow::Context,
        p: Params,
        out_w: i32,
        out_h: i32,
        ring: usize,
        map: Option<Option<([i32; 4], [i32; 4])>>,
    ) -> Result<(), String> {
        unsafe {
            let z = Self::alloc(gl, &p, out_w, out_h, ring, self.has_flow())?;
            let (ow, oh) = (self.out_w, self.out_h);
            for (old, new) in self.frames.iter().zip(z.frames.iter()) {
                gl.bind_framebuffer(glow::READ_FRAMEBUFFER, Some(old.fbo));
                gl.bind_framebuffer(glow::DRAW_FRAMEBUFFER, Some(new.fbo));
                match map {
                    None => gl.blit_framebuffer(0, 0, ow, oh, 0, 0, out_w, out_h, glow::COLOR_BUFFER_BIT, glow::LINEAR),
                    Some(m) => {
                        gl.clear_color(0.0, 0.0, 0.0, 1.0);
                        gl.clear(glow::COLOR_BUFFER_BIT);
                        if let Some((s, d)) = m {
                            gl.blit_framebuffer(s[0], s[1], s[2], s[3], d[0], d[1], d[2], d[3], glow::COLOR_BUFFER_BIT, glow::LINEAR);
                        }
                    }
                }
            }
            gl.bind_framebuffer(glow::FRAMEBUFFER, None);
            self.free_sized(gl);
            self.p = p;
            self.out_w = out_w;
            self.out_h = out_h;
            self.flw = z.flw;
            self.flh = z.flh;
            self.stats_level = z.stats_level;
            self.levels = z.levels;
            self.frames = z.frames;
            self.results = z.results;
            self.tiles_ok = [false; RESULTS];
            self.fill = z.fill;
            self.splat = z.splat;
            self.empty_array = z.empty_array;
            self.state_override = None;
            self.clear_splat(gl);
            Ok(())
        }
    }

    unsafe fn clear_splat(&mut self, gl: &glow::Context) {
        if !self.has_flow() {
            return;
        }
        unsafe {
            gl.use_program(Some(self.pair().clear_u32));
            gl.bind_image_texture(0, Some(self.splat), 0, false, 0, glow::WRITE_ONLY, glow::R32UI);
            gl.dispatch_compute(groups(self.flw, 16), groups(self.flh, 8), 1);
            gl.memory_barrier(BARRIER);
        }
    }

    unsafe fn alloc(gl: &glow::Context, p: &Params, out_w: i32, out_h: i32, ring: usize, with_flow: bool) -> Result<Sized_, String> {
        unsafe {
            let f = formats(gl);
            let (fw, fh) = (p.flow_w, p.flow_h);
            let gray_levels = mip_count(fw, fh);
            let mut frames = Vec::new();
            for _ in 0..ring {
                frames.push(Self::alloc_slot(gl, p, out_w, out_h)?);
            }
            let fl = if with_flow { Self::alloc_flow(gl, p, out_w, out_h)? } else { Self::no_flow(gl) };
            let (flw, flh) = ((fw >> p.finest).max(1), (fh >> p.finest).max(1));
            let empty_array = tex_array(gl, f.flow, 1, 1);

            // small grey copies at about 1/8 of the frame (the prototype's scale)
            let target = (out_w as f32 / 8.0).max(1.0);
            let mut stats_level = 0;
            while stats_level + 1 < gray_levels
                && ((fw >> (stats_level + 1)) as f32 - target).abs() <= ((fw >> stats_level) as f32 - target).abs()
            {
                stats_level += 1;
            }
            Ok(Sized_ {
                flw,
                flh,
                stats_level,
                levels: fl.levels,
                frames,
                results: fl.results,
                fill: fl.fill,
                splat: fl.splat,
                empty_array,
            })
        }
    }

    /// Stand-ins while the flow is not allocated: no levels, no results,
    /// a 1 x 1 fill and splat.
    unsafe fn no_flow(gl: &glow::Context) -> Flow {
        unsafe {
            let fill = tex2d(gl, formats(gl).fill, 1, 1, 1);
            Flow {
                levels: Vec::new(),
                results: Vec::new(),
                fill: vec![(fill, fill)],
                splat: tex2d(gl, glow::R32UI, 1, 1, 1),
            }
        }
    }

    /// The flow's own buffers: the pyramid levels, the pair results, the
    /// output passes' fill and splat (the Vision Engine only).
    unsafe fn alloc_flow(gl: &glow::Context, p: &Params, out_w: i32, out_h: i32) -> Result<Flow, String> {
        unsafe {
            let f = formats(gl);
            let (fw, fh) = (p.flow_w, p.flow_h);
            let lw = |l: u32| (fw >> l).max(1);
            let lh = |l: u32| (fh >> l).max(1);
            let spacing = p.patch_size as f32 * (1.0 - p.overlap);
            let mut levels = Vec::new();
            for l in 0..=p.coarsest {
                let (w, h) = (lw(l), lh(l));
                let pw = 1 + (w as f32 / spacing).ceil() as i32;
                let ph = 1 + (h as f32 / spacing).ceil() as i32;
                let active = l >= p.finest;
                let vr = if active && l >= p.vr_from && l <= p.vr_max {
                    Some(VrTex {
                        i: tex_array(gl, glow::R32F, w, h),
                        it: tex_array(gl, glow::R32F, w, h),
                        ixy: tex_array(gl, f.vr2, w, h),
                        beta0: tex_array(gl, glow::R32F, w, h),
                        diff: tex_array(gl, f.vr2, w, h),
                        g: tex_array(gl, glow::R32F, w, h),
                        eq: tex_array(gl, glow::RGBA32F, w, h),
                        b: tex_array(gl, f.vr2, w, h),
                        es: gl.version().is_embedded.then(|| (tex_array(gl, f.vr2, w, h), tex_array(gl, f.flow, w, h))),
                    })
                } else {
                    None
                };
                levels.push(Level {
                    w,
                    h,
                    pw,
                    ph,
                    grad: tex_array(gl, glow::R32UI, w, h),
                    patch: tex_array(gl, glow::RGBA32F, pw, ph),
                    flow: if l > p.finest { Some(tex_array(gl, f.flow, w, h)) } else { None },
                    vr,
                });
            }
            let (flw, flh) = (lw(p.finest), lh(p.finest));
            let mut results = Vec::new();
            for _ in 0..RESULTS {
                let state = gl.create_buffer()?;
                gl.bind_buffer(glow::SHADER_STORAGE_BUFFER, Some(state));
                gl.buffer_data_size(glow::SHADER_STORAGE_BUFFER, STATE_BYTES as i32, glow::DYNAMIC_READ);
                let (sw, sh) = still_size(out_w, out_h);
                let (tw, th) = tile_count(lw(p.finest), lh(p.finest));
                results.push(PairResult {
                    flow: tex_array(gl, f.flow, flw, flh),
                    vis: tex_array(gl, f.unit, flw, flh),
                    state,
                    still: tex2d(gl, f.still, sw, sh, 1),
                    tile_sums: tex2d(gl, glow::R32UI, tw * 3, th, 1),
                    tile_guard: tex2d(gl, f.unit, tw, th, 1),
                    cam_part: ssbo(gl, cam_part_bytes(lw(p.finest), lh(p.finest)))?,
                    cam: ssbo(gl, 16 * 4)?,
                });
            }
            let fill_levels = mip_count(flw, flh).min(p.fill_depth + 1).max(1);
            let fill = (0..fill_levels)
                .map(|k| {
                    let one = || tex2d(gl, f.fill, (flw >> k).max(1), (flh >> k).max(1), 1);
                    let pulled = one();
                    (pulled, if k == fill_levels - 1 { pulled } else { one() })
                })
                .collect();
            let splat = tex2d(gl, glow::R32UI, flw, flh, 1);
            Ok(Flow { levels, results, fill, splat })
        }
    }

    /// Whether the flow's buffers are allocated.
    pub fn has_flow(&self) -> bool {
        !self.results.is_empty()
    }

    /// Allocate the flow's buffers (the Vision Engine switched on); a GL
    /// out-of-memory error leaves them off and is returned.
    pub unsafe fn ensure_flow(&mut self, gl: &glow::Context) -> Result<(), String> {
        unsafe {
            if self.has_flow() {
                return Ok(());
            }
            for _ in 0..16 {
                if gl.get_error() == glow::NO_ERROR {
                    break;
                }
            }
            let fl = Self::alloc_flow(gl, &self.p, self.out_w, self.out_h)?;
            let oom = gl.get_error() == glow::OUT_OF_MEMORY;
            let old = std::mem::replace(&mut self.levels, fl.levels);
            self.results = fl.results;
            self.tiles_ok = [false; RESULTS];
            self.delete_fill(gl);
            self.fill = fl.fill;
            gl.delete_texture(std::mem::replace(&mut self.splat, fl.splat));
            debug_assert!(old.is_empty());
            if oom {
                self.release_flow(gl);
                return Err("not enough video memory".into());
            }
            self.clear_splat(gl);
            Ok(())
        }
    }

    /// Free the flow's buffers (the Vision Engine switched off): the frames
    /// and their statistics stay.
    pub unsafe fn release_flow(&mut self, gl: &glow::Context) {
        unsafe {
            if !self.has_flow() {
                return;
            }
            self.free_flow(gl);
            let fl = Self::no_flow(gl);
            self.fill = fl.fill;
            self.splat = fl.splat;
        }
    }

    unsafe fn delete_fill(&mut self, gl: &glow::Context) {
        for (pulled, filled) in self.fill.drain(..) {
            unsafe {
                gl.delete_texture(pulled);
                if filled != pulled {
                    gl.delete_texture(filled);
                }
            }
        }
    }

    unsafe fn free_flow(&mut self, gl: &glow::Context) {
        unsafe {
            sent(gl);
            for l in self.levels.drain(..) {
                gl.delete_texture(l.grad);
                gl.delete_texture(l.patch);
                if let Some(t) = l.flow {
                    gl.delete_texture(t);
                }
                if let Some(v) = l.vr {
                    for t in [v.i, v.it, v.ixy, v.beta0, v.diff, v.g, v.eq, v.b].into_iter().chain(v.es.into_iter().flat_map(|(a, b)| [a, b])) {
                        gl.delete_texture(t);
                    }
                }
            }
            for r in self.results.drain(..) {
                gl.delete_texture(r.flow);
                gl.delete_texture(r.vis);
                gl.delete_buffer(r.state);
                gl.delete_texture(r.still);
                gl.delete_texture(r.tile_sums);
                gl.delete_texture(r.tile_guard);
                gl.delete_buffer(r.cam_part);
                gl.delete_buffer(r.cam);
            }
            self.delete_fill(gl);
            gl.delete_texture(self.splat);
        }
    }

    /// One frame slot: the frame (output size), its luma pyramid (flow
    /// size) and its statistics buffer.
    unsafe fn alloc_slot(gl: &glow::Context, p: &Params, out_w: i32, out_h: i32) -> Result<FrameSlot, String> {
        unsafe {
            let (fw, fh) = (p.flow_w, p.flow_h);
            let tex = tex2d(gl, p.frame_format, out_w, out_h, 1);
            let fbo = gl.create_framebuffer()?;
            gl.bind_framebuffer(glow::FRAMEBUFFER, Some(fbo));
            gl.framebuffer_texture_2d(glow::FRAMEBUFFER, glow::COLOR_ATTACHMENT0, glow::TEXTURE_2D, Some(tex), 0);
            let complete = gl.check_framebuffer_status(glow::FRAMEBUFFER) == glow::FRAMEBUFFER_COMPLETE;
            gl.bind_framebuffer(glow::FRAMEBUFFER, None);
            if !complete {
                gl.delete_framebuffer(fbo);
                gl.delete_texture(tex);
                return Err("frame FBO incomplete".into());
            }
            let gray = tex2d(gl, glow::R16F, fw, fh, mip_count(fw, fh));
            let stats = gl.create_buffer()?;
            gl.bind_buffer(glow::SHADER_STORAGE_BUFFER, Some(stats));
            gl.buffer_data_size(glow::SHADER_STORAGE_BUFFER, STATE_BYTES as i32, glow::DYNAMIC_READ);
            let gray_fbo = if gl.version().is_embedded {
                let b = gl.create_framebuffer()?;
                gl.bind_framebuffer(glow::FRAMEBUFFER, Some(b));
                gl.framebuffer_texture_2d(glow::FRAMEBUFFER, glow::COLOR_ATTACHMENT0, glow::TEXTURE_2D, Some(gray), 0);
                let ok = gl.check_framebuffer_status(glow::FRAMEBUFFER) == glow::FRAMEBUFFER_COMPLETE;
                gl.bind_framebuffer(glow::FRAMEBUFFER, None);
                if !ok {
                    return Err("this driver can't draw into 16-bit floats".into());
                }
                Some(b)
            } else {
                None
            };
            Ok(FrameSlot { tex, fbo, gray, gray_fbo, stats })
        }
    }

    unsafe fn free_slot(gl: &glow::Context, f: FrameSlot) {
        unsafe {
            sent(gl);
            gl.delete_framebuffer(f.fbo);
            if let Some(b) = f.gray_fbo {
                gl.delete_framebuffer(b);
            }
            gl.delete_texture(f.tex);
            gl.delete_texture(f.gray);
            gl.delete_buffer(f.stats);
        }
    }

    /// Grow the ring to `ring` slots, keeping every slot and its frame
    /// (new slots go at the end). A GL out-of-memory error undoes the
    /// slots added by this call and is returned.
    pub unsafe fn grow_ring(&mut self, gl: &glow::Context, ring: usize) -> Result<(), String> {
        unsafe {
            for _ in 0..16 {
                if gl.get_error() == glow::NO_ERROR {
                    break;
                }
            }
            let before = self.frames.len();
            while self.frames.len() < ring {
                let f = Self::alloc_slot(gl, &self.p, self.out_w, self.out_h);
                let oom = gl.get_error() == glow::OUT_OF_MEMORY;
                match f {
                    Ok(f) if !oom => self.frames.push(f),
                    other => {
                        if let Ok(f) = other {
                            Self::free_slot(gl, f);
                        }
                        while self.frames.len() > before {
                            let f = self.frames.pop().unwrap();
                            Self::free_slot(gl, f);
                        }
                        return Err("not enough video memory".into());
                    }
                }
            }
            Ok(())
        }
    }

    /// Shrink the ring to `ring` slots by freeing the last ones (the caller
    /// makes sure no frame sits in them).
    pub unsafe fn shrink_ring(&mut self, gl: &glow::Context, ring: usize) {
        unsafe {
            while self.frames.len() > ring.max(2) {
                let f = self.frames.pop().unwrap();
                Self::free_slot(gl, f);
            }
        }
    }

    /// Video memory of one frame slot (bytes, estimated from the formats).
    pub fn slot_bytes(&self) -> u64 {
        // (ES: the luma's 16 bits as on the desktop)
        let bpp = match self.p.frame_format {
            glow::RGBA16F => 8,
            glow::RGBA32F => 16,
            _ => 4,
        };
        let (fw, fh) = (self.p.flow_w as u64, self.p.flow_h as u64);
        self.out_w as u64 * self.out_h as u64 * bpp + fw * fh * 2 * 4 / 3 + STATE_BYTES as u64
    }

    /// Video memory of the flow's own buffers (bytes, estimated from the
    /// formats), allocated or not: the pyramid levels, the pair results,
    /// the output passes' fill and splat.
    pub fn flow_bytes(&self) -> u64 {
        let p = &self.p;
        let (fw, fh) = (p.flow_w, p.flow_h);
        let px = |w: i32, h: i32| w as u64 * h as u64;
        let spacing = p.patch_size as f32 * (1.0 - p.overlap);
        let mut b = 0u64;
        for l in 0..=p.coarsest {
            let (w, h) = ((fw >> l).max(1), (fh >> l).max(1));
            let pw = 1 + (w as f32 / spacing).ceil() as i32;
            let ph = 1 + (h as f32 / spacing).ceil() as i32;
            let a = px(w, h) * 2; // two layers
            b += a * 4 + px(pw, ph) * 2 * 16;
            if l > p.finest {
                b += a * 8;
            }
            if l >= p.finest && l >= p.vr_from && l <= p.vr_max {
                // i, it, beta0, g (R32F) + ixy, diff, b (RG32F) + eq (RGBA32F)
                b += a * (4 * 4 + 3 * 8 + 16) + if self.es.is_some() { a * (3 * 8 + 16 + 8) } else { 0 };
            }
        }
        let f = px((fw >> p.finest).max(1), (fh >> p.finest).max(1));
        let (sw, sh) = still_size(self.out_w, self.out_h);
        let still = sw as u64 * sh as u64;
        b += RESULTS as u64 * (f * 2 * 8 + f * 2 * 2 + still * 2);
        // the filling pyramid, pulled and filled, and the splat
        let texel = if self.es.is_some() { 8 } else { 16 };
        b += 2 * f * texel * 4 / 3 + f * 4;
        // (ES: visibility in four channels; a flow is 8 bytes a texel in both)
        b += if self.es.is_some() { f * 8 } else { 0 };
        b += RESULTS as u64 * (cam_part_bytes(f_w(self), f_h(self)) as u64 + 64);
        b
    }

    /// Delete every size-dependent texture and buffer.
    unsafe fn free_sized(&mut self, gl: &glow::Context) {
        unsafe {
            for f in self.frames.drain(..) {
                Self::free_slot(gl, f);
            }
            self.free_flow(gl);
            gl.delete_texture(self.empty_array);
        }
    }

    /// Delete everything (the GL context must be current).
    pub unsafe fn destroy(mut self, gl: &glow::Context) {
        unsafe {
            self.free_sized(gl);
            for pr in self.progs.iter().flat_map(|p| p.each()).chain([self.compose8]) {
                gl.delete_program(pr);
            }
            for sm in [self.s_nearest, self.s_linear, self.s_linear_mip] {
                gl.delete_sampler(sm);
            }
            gl.delete_buffer(self.dummy_state);
            if let Some(d) = self.es {
                gl.delete_vertex_array(d.none);
                gl.delete_framebuffer(d.fbo);
            }
        }
    }

    /// The state buffer the stats and decisions go to right now.
    fn cur_state(&self) -> glow::Buffer {
        // (lazily: without the flow's buffers there are no results)
        self.state_override.unwrap_or_else(|| self.results[self.res].state)
    }

    /// Cut and repeated-frame statistics between two slots whose luma
    /// pyramids exist, decided into slot `s1`'s own buffer (no flow; the
    /// player reads them back a refresh later to find repeated drawings).
    pub unsafe fn frame_stats(&mut self, gl: &glow::Context, s0: usize, s1: usize) {
        unsafe {
            let buf = self.frames[s1].stats;
            gl.bind_buffer(glow::SHADER_STORAGE_BUFFER, Some(buf));
            gl.buffer_sub_data_u8_slice(glow::SHADER_STORAGE_BUFFER, 0, &[0u8; STATE_BYTES]);
            let (o0, o1) = (self.s0, self.s1);
            self.s0 = s0;
            self.s1 = s1;
            self.state_override = Some(buf);
            self.run(gl, Step::Stats);
            self.finalize(gl);
            self.state_override = None;
            self.s0 = o0;
            self.s1 = o1;
        }
    }

    /// Read a slot's frame statistics (after [`Engine::frame_stats`]; call
    /// once a fence says the GPU is done, or it waits).
    pub unsafe fn read_frame_stats(&self, gl: &glow::Context, slot: usize) -> PairState {
        let mut buf = [0u8; STATE_BYTES];
        unsafe {
            gl.memory_barrier(glow::BUFFER_UPDATE_BARRIER_BIT);
            gl.bind_buffer(glow::SHADER_STORAGE_BUFFER, Some(self.frames[slot].stats));
            read_buffer(gl, &mut buf);
            std::ptr::read_unaligned(buf.as_ptr() as *const PairState)
        }
    }

    /// The pair result's decisions, if the caller knows the GPU is done.
    pub unsafe fn read_result_state(&self, gl: &glow::Context, res: usize) -> PairState {
        unsafe { self.read_state(gl, res) }
    }

    unsafe fn bind(&self, gl: &glow::Context, unit: u32, target: u32, tex: glow::Texture, s: glow::Sampler) {
        unsafe {
            gl.active_texture(glow::TEXTURE0 + unit);
            gl.bind_texture(target, Some(tex));
            gl.bind_sampler(unit, Some(s));
        }
    }

    /// What a pass only reads (dialect.glsl's READS): an image on the desktop
    /// (unit `img`), a texture in ES (unit `tex`).
    unsafe fn reads(&self, gl: &glow::Context, img: u32, tex: u32, t: glow::Texture, fmt: u32) {
        unsafe {
            if self.es.is_some() {
                self.bind(gl, tex, glow::TEXTURE_2D_ARRAY, t, self.s_nearest);
            } else {
                self.img(gl, img, t, 0, true, glow::READ_ONLY, fmt);
            }
        }
    }

    /// What it changes in place (INPLACE): in ES read from one texture and
    /// written to another; the desktop has them the same.
    unsafe fn in_place(&self, gl: &glow::Context, img: u32, tex: u32, from: glow::Texture, to: glow::Texture, fmt: u32) {
        unsafe {
            if self.es.is_some() {
                self.bind(gl, tex, glow::TEXTURE_2D_ARRAY, from, self.s_nearest);
                self.img(gl, img, to, 0, true, glow::WRITE_ONLY, fmt);
            } else {
                self.img(gl, img, to, 0, true, glow::READ_WRITE, fmt);
            }
        }
    }

    /// ES: the program in use, drawn over `rect` (x, y, w, h) of `fbo` (none:
    /// the surface). Blending, scissor, depth and the like are off (the caller's
    /// part; capi.rs sees to it). `ours`: what was in there is not needed, so a
    /// chip that draws in tiles need not read it back first.
    unsafe fn draw_into(&self, gl: &glow::Context, fbo: Option<glow::Framebuffer>, rect: [i32; 4], ours: bool) {
        let Some(d) = self.es else { return };
        unsafe {
            gl.bind_framebuffer(glow::DRAW_FRAMEBUFFER, fbo);
            if ours {
                gl.invalidate_framebuffer(glow::DRAW_FRAMEBUFFER, &[glow::COLOR_ATTACHMENT0]);
            }
            gl.viewport(rect[0], rect[1], rect[2], rect[3]);
            gl.bind_vertex_array(Some(d.none));
            gl.draw_arrays(glow::TRIANGLES, 0, 3);
            gl.bind_vertex_array(None);
        }
    }

    unsafe fn img(&self, gl: &glow::Context, unit: u32, tex: glow::Texture, level: i32, layered: bool, access: u32, fmt: u32) {
        unsafe { gl.bind_image_texture(unit, Some(tex), level, layered, 0, access, fmt) };
    }

    unsafe fn u1i(gl: &glow::Context, p: glow::Program, name: &str, v: i32) {
        unsafe { gl.uniform_1_i32(gl.get_uniform_location(p, name).as_ref(), v) };
    }
    unsafe fn u1u(gl: &glow::Context, p: glow::Program, name: &str, v: u32) {
        unsafe { gl.uniform_1_u32(gl.get_uniform_location(p, name).as_ref(), v) };
    }
    unsafe fn u1f(gl: &glow::Context, p: glow::Program, name: &str, v: f32) {
        unsafe { gl.uniform_1_f32(gl.get_uniform_location(p, name).as_ref(), v) };
    }
    unsafe fn u2f(gl: &glow::Context, p: glow::Program, name: &str, x: f32, y: f32) {
        unsafe { gl.uniform_2_f32(gl.get_uniform_location(p, name).as_ref(), x, y) };
    }
    unsafe fn u2i(gl: &glow::Context, p: glow::Program, name: &str, x: i32, y: i32) {
        unsafe { gl.uniform_2_i32(gl.get_uniform_location(p, name).as_ref(), x, y) };
    }

    unsafe fn dispatch(gl: &glow::Context, w: i32, h: i32, z: u32, lx: u32, ly: u32) {
        unsafe {
            gl.dispatch_compute(groups(w, lx), groups(h, ly), z);
            gl.memory_barrier(BARRIER);
        }
    }

    /// Luma at the flow base and its mip chain, for one frame slot. Part of
    /// the per-pair work (each new frame opens exactly one new pair).
    pub unsafe fn gray(&self, gl: &glow::Context, slot: usize) {
        unsafe {
            let pr = self.pair().gray;
            gl.use_program(Some(pr));
            self.bind(gl, 0, glow::TEXTURE_2D, self.frames[slot].tex, self.s_linear);
            let f = self.out_w as f32 / self.p.flow_w as f32;
            let taps = ((f / 2.0).round() as i32).max(1);
            Self::u2i(gl, pr, "taps", taps, taps);
            if self.es.is_some() {
                Self::u2i(gl, pr, "out_size", self.p.flow_w, self.p.flow_h);
                self.draw_into(gl, self.frames[slot].gray_fbo, [0, 0, self.p.flow_w, self.p.flow_h], true);
                gl.bind_framebuffer(glow::DRAW_FRAMEBUFFER, None);
            } else {
                self.img(gl, 0, self.frames[slot].gray, 0, false, glow::WRITE_ONLY, glow::R16F);
                Self::dispatch(gl, self.p.flow_w, self.p.flow_h, 1, 16, 8);
            }
            gl.bind_texture(glow::TEXTURE_2D, Some(self.frames[slot].gray));
            gl.generate_mipmap(glow::TEXTURE_2D);
            gl.memory_barrier(BARRIER);
        }
    }

    /// Hand the texture units back clean (the caller's renderer samples
    /// with its own texture parameters; a sampler object left on a unit
    /// would override them).
    pub unsafe fn release_units(gl: &glow::Context) {
        unsafe {
            for u in 0..9 {
                gl.active_texture(glow::TEXTURE0 + u);
                gl.bind_sampler(u, None);
                gl.bind_texture(glow::TEXTURE_2D, None);
                gl.bind_texture(glow::TEXTURE_2D_ARRAY, None);
            }
            gl.active_texture(glow::TEXTURE0);
            gl.bind_buffer(glow::SHADER_STORAGE_BUFFER, None);
            gl.use_program(None);
        }
    }

    /// Point the engine at a pair already begun (its state is kept): the
    /// player interleaves the slices of several pairs.
    pub fn select_pair(&mut self, s0: usize, s1: usize, res: usize) {
        self.s0 = s0;
        self.s1 = s1;
        self.res = res;
    }

    /// Choose the pair (frame slots) and the result buffer it is written to,
    /// and clear the pair's state. Call before running its steps.
    pub unsafe fn begin_pair(&mut self, gl: &glow::Context, s0: usize, s1: usize, res: usize) {
        self.s0 = s0;
        self.s1 = s1;
        self.res = res;
        self.tiles_ok[res] = false;
        unsafe {
            gl.bind_buffer(glow::SHADER_STORAGE_BUFFER, Some(self.results[res].state));
            gl.buffer_sub_data_u8_slice(glow::SHADER_STORAGE_BUFFER, 0, &[0u8; STATE_BYTES]);
            // no camera fit yet (anime mode; camera.comp's cam[11])
            gl.bind_buffer(glow::SHADER_STORAGE_BUFFER, Some(self.results[res].cam));
            gl.buffer_sub_data_u8_slice(glow::SHADER_STORAGE_BUFFER, 0, &[0u8; 64]);
        }
    }

    /// The per-pair work, in order. `with_gray` adds the newer frame's luma
    /// pyramid (true in steady playback; the bench may prepare frames apart).
    pub fn pair_steps(&self, with_gray: bool) -> Vec<Step> {
        let mut v = Vec::new();
        // the levels exist only with the flow's buffers
        if !self.has_flow() {
            return v;
        }
        if with_gray {
            v.push(Step::Gray);
        }
        v.push(Step::Stats);
        if self.p.overlay {
            v.push(Step::Still);
        }
        for l in (self.p.finest..=self.p.coarsest).rev() {
            let lv = &self.levels[l as usize];
            // about a quarter of a 960 x 540 level per band
            let nb = ((lv.w * lv.h) as u32).div_ceil(130_000).max(1);
            let nb_search = nb.min(lv.ph as u32);
            let nb_dense = nb.min(lv.h as u32);
            v.push(Step::Sobel(l));
            for b in 0..nb_search {
                v.push(Step::Search(l, b, nb_search));
            }
            for b in 0..nb_dense {
                v.push(Step::Densify(l, b, nb_dense));
            }
            if self.p.refine && l >= self.p.vr_from && l <= self.p.vr_max {
                v.push(Step::VrPrep(l));
                let outer = self.p.vr_outer.unwrap_or(l + 1);
                for i in 0..outer {
                    v.push(Step::VrSys(l, i));
                    for k in 0..self.p.sor_iters {
                        v.push(Step::VrSor(l, i, k));
                    }
                }
                v.push(Step::VrAdd(l));
            }
        }
        v.push(Step::Consistency);
        if self.p.anime {
            v.push(Step::Camera);
        }
        v.push(Step::Finalize);
        v
    }

    /// Drawn on OpenGL ES (the phone).
    pub fn on_es(&self) -> bool {
        self.es.is_some()
    }

    pub(crate) fn fill_texture(&self) -> glow::Texture {
        self.fill[0].0
    }

    /// The flow at t with its holes filled: what the last pass reads.
    fn filled(&self) -> glow::Texture {
        self.fill[0].1
    }

    pub fn output_steps(&self) -> [OutStep; 4] {
        [OutStep::Splat, OutStep::Resolve, OutStep::Fill, OutStep::Compose]
    }

    /// Where a level's flow goes before the refinement: its own place, or in ES
    /// a texture beside it (the refined one is then written to its place).
    fn dense_flow(&self, l: u32) -> glow::Texture {
        let refined = self.p.refine && l >= self.p.vr_from && l <= self.p.vr_max;
        match self.levels[l as usize].vr.as_ref().and_then(|v| v.es) {
            Some((_, dense)) if refined => dense,
            _ => self.level_flow(l),
        }
    }

    fn level_flow(&self, l: u32) -> glow::Texture {
        if l == self.p.finest { self.results[self.res].flow } else { self.levels[l as usize].flow.unwrap() }
    }

    pub unsafe fn run(&mut self, gl: &glow::Context, step: Step) {
        let (g0, g1) = (self.frames[self.s0].gray, self.frames[self.s1].gray);
        let st = self.cur_state();
        let f = formats(gl);
        unsafe {
            match step {
                Step::Gray => self.gray(gl, self.s1),
                Step::Stats => {
                    let pr = self.pair().stats;
                    gl.use_program(Some(pr));
                    // (texelFetch of a smaller level is undefined with a sampler that knows no levels)
                    self.bind(gl, 0, glow::TEXTURE_2D, g0, self.s_linear_mip);
                    self.bind(gl, 1, glow::TEXTURE_2D, g1, self.s_linear_mip);
                    gl.bind_buffer_base(glow::SHADER_STORAGE_BUFFER, 0, Some(st));
                    Self::u1i(gl, pr, "level", self.stats_level);
                    let w = (self.p.flow_w >> self.stats_level).max(1);
                    let h = (self.p.flow_h >> self.stats_level).max(1);
                    Self::dispatch(gl, w, h, 1, 16, 16);
                    let pr = self.pair().repeat;
                    gl.use_program(Some(pr));
                    Self::u1i(gl, pr, "small_blocks", self.p.small_blocks as i32);
                    Self::dispatch(gl, self.p.flow_w, self.p.flow_h, 1, 16, 16);
                }
                Step::Sobel(l) => {
                    let lv = &self.levels[l as usize];
                    let pr = self.pair().sobel;
                    gl.use_program(Some(pr));
                    // (a sampler with levels, as for Stats)
                    self.bind(gl, 0, glow::TEXTURE_2D, g0, self.s_linear_mip);
                    self.bind(gl, 1, glow::TEXTURE_2D, g1, self.s_linear_mip);
                    self.img(gl, 0, lv.grad, 0, true, glow::WRITE_ONLY, glow::R32UI);
                    Self::u1i(gl, pr, "level", l as i32);
                    Self::dispatch(gl, lv.w, lv.h, 2, 16, 8);
                }
                Step::Search(l, b, nb) => {
                    let lv = &self.levels[l as usize];
                    let pr = self.pair().search;
                    gl.use_program(Some(pr));
                    self.bind(gl, 0, glow::TEXTURE_2D_ARRAY, lv.grad, self.s_nearest);
                    self.bind(gl, 1, glow::TEXTURE_2D, g0, self.s_linear_mip);
                    self.bind(gl, 2, glow::TEXTURE_2D, g1, self.s_linear_mip);
                    let has_prev = l < self.p.coarsest;
                    let (prev, pw, ph) = if has_prev {
                        let pl = &self.levels[l as usize + 1];
                        (self.level_flow(l + 1), pl.w, pl.h)
                    } else {
                        (self.empty_array, 1, 1)
                    };
                    self.bind(gl, 3, glow::TEXTURE_2D_ARRAY, prev, self.s_linear);
                    self.img(gl, 0, lv.patch, 0, true, glow::WRITE_ONLY, glow::RGBA32F);
                    Self::u1i(gl, pr, "level", l as i32);
                    Self::u2f(gl, pr, "image_size", lv.w as f32, lv.h as f32);
                    Self::u2f(gl, pr, "inv_image_size", 1.0 / lv.w as f32, 1.0 / lv.h as f32);
                    Self::u2f(gl, pr, "prev_size", pw as f32, ph as f32);
                    Self::u1i(gl, pr, "has_prev", has_prev as i32);
                    Self::u1u(gl, pr, "patch_size", self.p.patch_size);
                    Self::u1u(gl, pr, "num_iterations", self.p.search_iters);
                    let (r0, r1) = band(lv.ph, b, nb);
                    Self::u1i(gl, pr, "row0", r0);
                    Self::dispatch(gl, lv.pw, r1 - r0, 2, 8, 8);
                }
                Step::Densify(l, b, nb) => {
                    let lv = &self.levels[l as usize];
                    let pr = self.pair().densify;
                    gl.use_program(Some(pr));
                    self.bind(gl, 0, glow::TEXTURE_2D, g0, self.s_linear_mip);
                    self.bind(gl, 1, glow::TEXTURE_2D, g1, self.s_linear_mip);
                    self.bind(gl, 2, glow::TEXTURE_2D_ARRAY, lv.patch, self.s_nearest);
                    self.img(gl, 0, self.dense_flow(l), 0, true, glow::WRITE_ONLY, f.flow);
                    Self::u1i(gl, pr, "level", l as i32);
                    let ps = self.p.patch_size as f32;
                    Self::u2f(gl, pr, "patch_size_norm", ps / lv.w as f32, ps / lv.h as f32);
                    let (r0, r1) = band(lv.h, b, nb);
                    Self::u1i(gl, pr, "row0", r0);
                    Self::dispatch(gl, lv.w, r1 - r0, 2, 16, 8);
                }
                Step::VrPrep(l) => {
                    let lv = &self.levels[l as usize];
                    let vr = lv.vr.as_ref().unwrap();
                    let pr = self.pair().prewarp;
                    gl.use_program(Some(pr));
                    self.bind(gl, 0, glow::TEXTURE_2D, g0, self.s_linear_mip);
                    self.bind(gl, 1, glow::TEXTURE_2D, g1, self.s_linear_mip);
                    self.reads(gl, 0, 2, self.dense_flow(l), f.flow);
                    self.img(gl, 1, vr.i, 0, true, glow::WRITE_ONLY, glow::R32F);
                    self.img(gl, 2, vr.it, 0, true, glow::WRITE_ONLY, glow::R32F);
                    self.img(gl, 3, vr.diff, 0, true, glow::WRITE_ONLY, f.vr2);
                    Self::u1i(gl, pr, "level", l as i32);
                    Self::dispatch(gl, lv.w, lv.h, 2, 16, 8);
                    let pr = self.pair().derivatives;
                    gl.use_program(Some(pr));
                    self.reads(gl, 0, 0, vr.i, glow::R32F);
                    self.img(gl, 1, vr.ixy, 0, true, glow::WRITE_ONLY, f.vr2);
                    self.img(gl, 2, vr.beta0, 0, true, glow::WRITE_ONLY, glow::R32F);
                    Self::dispatch(gl, lv.w, lv.h, 2, 16, 8);
                }
                Step::VrSys(l, _) => {
                    let lv = &self.levels[l as usize];
                    let vr = lv.vr.as_ref().unwrap();
                    let flow = self.dense_flow(l);
                    let pr = self.pair().diffusivity;
                    gl.use_program(Some(pr));
                    self.reads(gl, 0, 0, flow, f.flow);
                    self.reads(gl, 1, 1, vr.diff, f.vr2);
                    self.img(gl, 2, vr.g, 0, true, glow::WRITE_ONLY, glow::R32F);
                    Self::u1f(gl, pr, "alpha", self.p.vr_alpha);
                    Self::dispatch(gl, lv.w, lv.h, 2, 16, 8);
                    let pr = self.pair().equations;
                    gl.use_program(Some(pr));
                    self.reads(gl, 0, 0, vr.ixy, f.vr2);
                    self.reads(gl, 1, 1, vr.it, glow::R32F);
                    self.reads(gl, 2, 2, vr.diff, f.vr2);
                    self.reads(gl, 3, 3, flow, f.flow);
                    self.reads(gl, 4, 4, vr.beta0, glow::R32F);
                    self.reads(gl, 5, 5, vr.g, glow::R32F);
                    // (equations.comp's EQ_OUT and B_OUT)
                    let (eq, b) = if self.es.is_some() { (0, 1) } else { (6, 7) };
                    self.img(gl, eq, vr.eq, 0, true, glow::WRITE_ONLY, glow::RGBA32F);
                    self.img(gl, b, vr.b, 0, true, glow::WRITE_ONLY, f.vr2);
                    Self::u1f(gl, pr, "delta", self.p.vr_delta);
                    Self::u1f(gl, pr, "gamma", self.p.vr_gamma);
                    Self::dispatch(gl, lv.w, lv.h, 2, 16, 8);
                }
                Step::VrSor(l, _, _) => {
                    let lv = &self.levels[l as usize];
                    let vr = lv.vr.as_ref().unwrap();
                    let pr = self.pair().sor;
                    gl.use_program(Some(pr));
                    self.reads(gl, 0, 0, vr.eq, glow::RGBA32F);
                    self.reads(gl, 1, 1, vr.b, f.vr2);
                    self.reads(gl, 2, 2, vr.g, glow::R32F);
                    let loc = gl.get_uniform_location(pr, "phase");
                    // (ES: there and back, so that it ends where it began)
                    let there = vr.es.map_or(vr.diff, |x| x.0);
                    for (phase, from, to) in [(0, vr.diff, there), (1, there, vr.diff)] {
                        self.in_place(gl, 3, 3, from, to, f.vr2);
                        gl.uniform_1_i32(loc.as_ref(), phase);
                        let w = if self.es.is_some() { lv.w } else { (lv.w + 1) / 2 };
                        Self::dispatch(gl, w, lv.h, 2, 16, 8);
                    }
                }
                Step::VrAdd(l) => {
                    let lv = &self.levels[l as usize];
                    let vr = lv.vr.as_ref().unwrap();
                    gl.use_program(Some(self.pair().add_flow));
                    self.in_place(gl, 0, 0, self.dense_flow(l), self.level_flow(l), f.flow);
                    self.reads(gl, 1, 1, vr.diff, f.vr2);
                    Self::dispatch(gl, lv.w, lv.h, 2, 16, 8);
                }
                Step::Consistency => {
                    let (tw, th) = tile_count(self.flw, self.flh);
                    let r = &self.results[self.res];
                    if self.tiles_on() {
                        let pr = self.pair().tiles;
                        gl.use_program(Some(pr));
                        self.img(gl, 0, r.tile_sums, 0, false, glow::READ_WRITE, glow::R32UI);
                        self.img(gl, 1, r.tile_guard, 0, false, glow::WRITE_ONLY, f.unit);
                        Self::u1i(gl, pr, "phase", 0);
                        Self::u2i(gl, pr, "tiles", tw, th);
                        Self::dispatch(gl, tw, th, 1, 8, 8);
                    }
                    let pr = self.pair().consistency;
                    gl.use_program(Some(pr));
                    self.img(gl, 1, r.tile_sums, 0, false, glow::READ_WRITE, glow::R32UI);
                    Self::u1i(gl, pr, "tiles_w", if self.tiles_on() { tw } else { 0 });
                    self.bind(gl, 0, glow::TEXTURE_2D_ARRAY, self.results[self.res].flow, self.s_linear);
                    self.img(gl, 0, self.results[self.res].vis, 0, true, glow::WRITE_ONLY, f.unit);
                    self.bind(gl, 1, glow::TEXTURE_2D, g0, self.s_linear_mip);
                    self.bind(gl, 2, glow::TEXTURE_2D, g1, self.s_linear_mip);
                    gl.bind_buffer_base(glow::SHADER_STORAGE_BUFFER, 0, Some(st));
                    Self::u1f(gl, pr, "px_scale", 1920.0 / self.flw as f32);
                    Self::u1f(gl, pr, "thr_base", self.p.thr_base);
                    Self::u1i(gl, pr, "lod", self.p.finest as i32);
                    Self::dispatch(gl, self.flw, self.flh, 2, 16, 8);
                    if self.tiles_on() {
                        let pr = self.pair().tiles;
                        gl.use_program(Some(pr));
                        self.img(gl, 0, r.tile_sums, 0, false, glow::READ_WRITE, glow::R32UI);
                        self.img(gl, 1, r.tile_guard, 0, false, glow::WRITE_ONLY, f.unit);
                        Self::u1i(gl, pr, "phase", 1);
                        Self::u2i(gl, pr, "tiles", tw, th);
                        Self::u2f(gl, pr, "tile_ramp", self.p.tile_lo, self.p.tile_hi);
                        Self::u1f(gl, pr, "dif_lo", self.p.dif_lo);
                        Self::u1f(gl, pr, "dif_hi", self.p.dif_hi);
                        Self::dispatch(gl, tw, th, 1, 8, 8);
                        self.tiles_ok[self.res] = true;
                    }
                }
                Step::Finalize => self.finalize(gl),
                Step::Camera => {
                    let r = &self.results[self.res];
                    let pr = self.pair().camera;
                    gl.use_program(Some(pr));
                    self.bind(gl, 0, glow::TEXTURE_2D_ARRAY, r.flow, self.s_nearest);
                    self.bind(gl, 1, glow::TEXTURE_2D_ARRAY, r.vis, self.s_nearest);
                    gl.bind_buffer_base(glow::SHADER_STORAGE_BUFFER, 1, Some(r.cam_part));
                    gl.bind_buffer_base(glow::SHADER_STORAGE_BUFFER, 2, Some(r.cam));
                    let (gx, gy) = cam_groups(self.flw, self.flh);
                    Self::u1i(gl, pr, "groups", gx * gy);
                    // the start: the peak of the trusted flow's histogram
                    // (zero it, fill it in 64 x 32 tiles, find the peak)
                    for (phase, x, y) in [(2, (CAM_HIST + 127) / 128, 1), (3, (self.flw + 63) / 64, (self.flh + 31) / 32), (4, 1, 1)] {
                        Self::u1i(gl, pr, "phase", phase);
                        gl.dispatch_compute(x as u32, y as u32, 1);
                        gl.memory_barrier(BARRIER);
                    }
                    // then three fits, each to the texels near the model before it
                    for (pass, gate) in [(1, [8.0, 0.0]), (2, [3.0, 0.05]), (3, [self.p.anime_inlier, 0.05])] {
                        Self::u1i(gl, pr, "pass_n", pass);
                        Self::u2f(gl, pr, "gate", gate[0], gate[1]);
                        Self::u1i(gl, pr, "phase", 0);
                        gl.dispatch_compute(gx as u32, gy as u32, 1);
                        gl.memory_barrier(BARRIER);
                        Self::u1i(gl, pr, "phase", 1);
                        gl.dispatch_compute(1, 1, 1);
                        gl.memory_barrier(BARRIER);
                    }
                }
                Step::Still => {
                    let pr = self.pair().still;
                    gl.use_program(Some(pr));
                    self.bind(gl, 0, glow::TEXTURE_2D, self.frames[self.s0].tex, self.s_nearest);
                    self.bind(gl, 1, glow::TEXTURE_2D, self.frames[self.s1].tex, self.s_nearest);
                    // (a mip-complete sampler: still.comp fetches level 1)
                    self.bind(gl, 2, glow::TEXTURE_2D, g0, self.s_linear_mip);
                    let ms = still_scale(self.out_w, self.out_h);
                    let (sw, sh) = still_size(self.out_w, self.out_h);
                    self.img(gl, 0, self.results[self.res].still, 0, false, glow::WRITE_ONLY, f.still);
                    Self::u1i(gl, pr, "ms", ms);
                    Self::u2f(gl, pr, "still_ramp", self.p.still_lo, self.p.still_hi);
                    Self::dispatch(gl, sw, sh, 1, 16, 8);
                }
            }
        }
    }

    /// Turn the sums into decisions (also usable right after Stats).
    pub unsafe fn finalize(&self, gl: &glow::Context) {
        unsafe {
            let pr = self.pair().finalize;
            gl.use_program(Some(pr));
            gl.bind_buffer_base(glow::SHADER_STORAGE_BUFFER, 0, Some(self.cur_state()));
            Self::u1f(gl, pr, "cut_threshold", self.p.cut_threshold);
            Self::u1f(gl, pr, "repeat_mean", self.p.repeat_mean);
            Self::u1f(gl, pr, "repeat_block", self.p.repeat_block);
            Self::u1f(gl, pr, "fallback_lo", self.p.fallback_lo);
            Self::u1f(gl, pr, "fallback_hi", self.p.fallback_hi);
            Self::u1f(gl, pr, "dif_lo", self.p.dif_lo);
            Self::u1f(gl, pr, "dif_hi", self.p.dif_hi);
            Self::u1f(gl, pr, "flow_pixels", (2 * self.flw * self.flh) as f32);
            let [a, b, c] = self.p.soft_cut;
            gl.uniform_3_f32(gl.get_uniform_location(pr, "soft_cut").as_ref(), a, b, c);
            gl.dispatch_compute(1, 1, 1);
            gl.memory_barrier(BARRIER);
        }
    }

    /// Run the whole per-pair job at once.
    pub unsafe fn run_pair(&mut self, gl: &glow::Context, s0: usize, s1: usize, res: usize, with_gray: bool) {
        unsafe {
            self.begin_pair(gl, s0, s1, res);
            for s in self.pair_steps(with_gray) {
                self.run(gl, s);
            }
        }
    }

    /// One step of an output frame at phase `t` for the pair in result
    /// buffer `res` (frames `s0`, `s1`), written to `out` (RGBA16F, output size).
    pub unsafe fn run_out(&self, gl: &glow::Context, step: OutStep, s0: usize, s1: usize, res: usize, t: f32, mode: Mode, out: glow::Texture) {
        let r = &self.results[res];
        let f = formats(gl);
        unsafe {
            match step {
                OutStep::Splat => {
                    let pr = self.pair().splat;
                    gl.use_program(Some(pr));
                    self.bind(gl, 0, glow::TEXTURE_2D_ARRAY, r.flow, self.s_nearest);
                    self.bind(gl, 1, glow::TEXTURE_2D, self.frames[s0].gray, self.s_linear_mip);
                    self.bind(gl, 2, glow::TEXTURE_2D, self.frames[s1].gray, self.s_linear_mip);
                    self.img(gl, 0, self.splat, 0, false, glow::READ_WRITE, glow::R32UI);
                    Self::u1f(gl, pr, "t", t);
                    Self::u1i(gl, pr, "lod", self.p.finest as i32);
                    Self::u1i(gl, pr, "footprint", self.p.splat_footprint);
                    Self::dispatch(gl, self.flw, self.flh, 2, 16, 8);
                }
                OutStep::Resolve => {
                    gl.use_program(Some(self.pair().resolve));
                    self.bind(gl, 0, glow::TEXTURE_2D_ARRAY, r.flow, self.s_nearest);
                    self.img(gl, 0, self.splat, 0, false, glow::READ_WRITE, glow::R32UI);
                    self.img(gl, 1, self.fill[0].0, 0, false, glow::WRITE_ONLY, f.fill);
                    Self::dispatch(gl, self.flw, self.flh, 1, 16, 8);
                }
                OutStep::Fill => {
                    let size = |k: usize| ((self.flw >> k).max(1), (self.flh >> k).max(1));
                    gl.use_program(Some(self.pair().pull));
                    for k in 1..self.fill.len() {
                        self.bind(gl, 0, glow::TEXTURE_2D, self.fill[k - 1].0, self.s_nearest);
                        self.img(gl, 0, self.fill[k].0, 0, false, glow::WRITE_ONLY, f.fill);
                        let (w, h) = size(k);
                        Self::dispatch(gl, w, h, 1, 16, 8);
                    }
                    gl.use_program(Some(self.pair().push));
                    for k in (0..self.fill.len() - 1).rev() {
                        self.bind(gl, 0, glow::TEXTURE_2D, self.fill[k + 1].1, self.s_linear);
                        self.bind(gl, 1, glow::TEXTURE_2D, self.fill[k].0, self.s_nearest);
                        self.img(gl, 0, self.fill[k].1, 0, false, glow::WRITE_ONLY, f.fill);
                        let (w, h) = size(k);
                        Self::dispatch(gl, w, h, 1, 16, 8);
                    }
                }
                OutStep::Compose => {
                    let pr = self.pair().compose;
                    gl.use_program(Some(pr));
                    self.bind(gl, 0, glow::TEXTURE_2D, self.frames[s0].tex, self.s_linear);
                    self.bind(gl, 1, glow::TEXTURE_2D, self.frames[s1].tex, self.s_linear);
                    self.bind(gl, 2, glow::TEXTURE_2D, self.filled(), self.s_linear);
                    self.bind(gl, 3, glow::TEXTURE_2D_ARRAY, r.vis, self.s_linear);
                    self.bind(gl, 4, glow::TEXTURE_2D, r.still, self.s_linear);
                    self.bind(gl, 5, glow::TEXTURE_2D, r.tile_guard, self.s_linear);
                    self.bind(gl, 6, glow::TEXTURE_2D, self.frames[s0].gray, self.s_linear_mip);
                    self.bind(gl, 7, glow::TEXTURE_2D, self.frames[s1].gray, self.s_linear_mip);
                    self.bind(gl, 8, glow::TEXTURE_2D_ARRAY, r.flow, self.s_linear);
                    self.img(gl, 0, out, 0, false, glow::WRITE_ONLY, glow::RGBA16F);
                    gl.bind_buffer_base(glow::SHADER_STORAGE_BUFFER, 0, Some(r.state));
                    gl.bind_buffer_base(glow::SHADER_STORAGE_BUFFER, 2, Some(r.cam));
                    self.anime_uniforms(gl, pr, self.p.anime, res);
                    Self::u1f(gl, pr, "t", t);
                    Self::u2f(gl, pr, "flow_size", self.flw as f32, self.flh as f32);
                    Self::u1i(gl, pr, "mode", mode as i32);
                    Self::u2f(gl, pr, "mismatch", self.p.mismatch_lo, self.p.mismatch_hi);
                    Self::u1i(gl, pr, "overlay_on", if self.p.overlay { self.p.overlay_bits as i32 } else { 0 });
                    Self::u1i(gl, pr, "tile_on", self.p.tile_guard as i32);
                    Self::u1i(gl, pr, "unsure_hold", self.p.hold_unsure as i32);
                    Self::u1i(gl, pr, "edges_on", self.p.edges as i32);
                    Self::u1i(gl, pr, "edges_win", self.p.edges_win as i32);
                    Self::u2f(gl, pr, "edges_gate", self.p.edges_gate[0], self.p.edges_gate[1]);
                    Self::u2f(gl, pr, "gray_texel", 1.0 / self.p.flow_w as f32, 1.0 / self.p.flow_h as f32);
                    Self::u2f(gl, pr, "keep_gate", self.p.keep_gate[0], self.p.keep_gate[1]);
                    self.still_uv(gl, pr);
                    Self::u1f(gl, pr, "edges_margin", self.p.edges_margin);
                    Self::dispatch(gl, self.out_w, self.out_h, 1, 16, 8);
                }
            }
        }
    }

    /// A whole output frame.
    pub unsafe fn output(&self, gl: &glow::Context, s0: usize, s1: usize, res: usize, t: f32, mode: Mode, out: glow::Texture) {
        unsafe {
            if mode == Mode::Blend {
                self.run_out(gl, OutStep::Compose, s0, s1, res, t, mode, out);
                return;
            }
            for s in self.output_steps() {
                self.run_out(gl, s, s0, s1, res, t, mode, out);
            }
        }
    }

    /// The player's output: the picture at phase `o.t` between slots `s0`
    /// and `s1` (pair result `res`), written into `out`, an RGBA8 texture
    /// at output size, dithered once. With `o.plain`, no pair result, or
    /// Smooth motion fully faded in, no flow work runs: the blend at
    /// `o.t_os` (0 = the older frame exactly).
    pub unsafe fn output8(&self, gl: &glow::Context, s0: usize, s1: usize, res: Option<usize>, o: &Out8, out: glow::Texture) {
        unsafe {
            if let Some(d) = self.es {
                gl.bind_framebuffer(glow::DRAW_FRAMEBUFFER, Some(d.fbo));
                gl.framebuffer_texture_2d(glow::DRAW_FRAMEBUFFER, glow::COLOR_ATTACHMENT0, glow::TEXTURE_2D, Some(out), 0);
                self.output_to(gl, s0, s1, res, o, Target::Drawn(Some(d.fbo), [0, 0, self.out_w, self.out_h], true), false);
                gl.framebuffer_texture_2d(glow::DRAW_FRAMEBUFFER, glow::COLOR_ATTACHMENT0, glow::TEXTURE_2D, None, 0);
                gl.bind_framebuffer(glow::DRAW_FRAMEBUFFER, None);
            } else {
                self.output_to(gl, s0, s1, res, o, Target::Image(out), false);
            }
        }
    }

    /// ES: the same, drawn into `rect` (x, y, w, h) of a framebuffer (none: the
    /// surface to be shown), so that no copy of the picture is needed. `again`: the
    /// very picture made last (its motion at t is still there): the last pass alone.
    #[allow(clippy::too_many_arguments)]
    pub unsafe fn output_drawn(&self, gl: &glow::Context, s0: usize, s1: usize, res: Option<usize>, o: &Out8, fbo: Option<glow::Framebuffer>, rect: [i32; 4], again: bool) {
        unsafe { self.output_to(gl, s0, s1, res, o, Target::Drawn(fbo, rect, false), again) }
    }

    #[allow(clippy::too_many_arguments)]
    unsafe fn output_to(&self, gl: &glow::Context, s0: usize, s1: usize, res: Option<usize>, o: &Out8, to: Target, again: bool) {
        unsafe {
            let plain = o.plain || res.is_none() || o.smooth_mix >= 0.999 || !self.has_flow();
            let r = res.unwrap_or(0);
            if !again && !plain {
                for st in [OutStep::Splat, OutStep::Resolve, OutStep::Fill] {
                    self.run_out(gl, st, s0, s1, r, o.t, Mode::Ours, self.fill_texture());
                }
            }
            let pr = self.compose8;
            let (vis, state, still, guard, cam, flows) = self
                .results
                .get(r)
                .map(|rr| (rr.vis, rr.state, rr.still, rr.tile_guard, rr.cam, rr.flow))
                .unwrap_or((self.empty_array, self.dummy_state, self.fill_texture(), self.fill_texture(), self.dummy_state, self.empty_array));
            gl.use_program(Some(pr));
            self.bind(gl, 0, glow::TEXTURE_2D, self.frames[s0].tex, self.s_linear);
            self.bind(gl, 1, glow::TEXTURE_2D, self.frames[s1].tex, self.s_linear);
            self.bind(gl, 2, glow::TEXTURE_2D, self.filled(), self.s_linear);
            self.bind(gl, 3, glow::TEXTURE_2D_ARRAY, vis, self.s_linear);
            self.bind(gl, 4, glow::TEXTURE_2D, still, self.s_linear);
            self.bind(gl, 5, glow::TEXTURE_2D, guard, self.s_linear);
            self.bind(gl, 6, glow::TEXTURE_2D, self.frames[s0].gray, self.s_linear_mip);
            self.bind(gl, 7, glow::TEXTURE_2D, self.frames[s1].gray, self.s_linear_mip);
            self.bind(gl, 8, glow::TEXTURE_2D_ARRAY, flows, self.s_linear);
            if let Target::Image(out) = to {
                self.img(gl, 0, out, 0, false, glow::WRITE_ONLY, glow::RGBA8);
            }
            gl.bind_buffer_base(glow::SHADER_STORAGE_BUFFER, 0, Some(state));
            gl.bind_buffer_base(glow::SHADER_STORAGE_BUFFER, 2, Some(cam));
            self.anime_uniforms(gl, pr, self.p.anime && !plain, r);
            Self::u1f(gl, pr, "t", if plain { o.t_os } else { o.t });
            Self::u2f(gl, pr, "flow_size", self.flw as f32, self.flh as f32);
            Self::u1i(gl, pr, "mode", if plain { Mode::Blend as i32 } else { Mode::Ours as i32 });
            Self::u2f(gl, pr, "mismatch", self.p.mismatch_lo, self.p.mismatch_hi);
            Self::u1f(gl, pr, "smooth_mix", o.smooth_mix.clamp(0.0, 1.0));
            Self::u1f(gl, pr, "t_os", o.t_os);
            Self::u1i(gl, pr, "unsure_hold", o.hold_unsure as i32);
            Self::u1i(gl, pr, "overlay_on", if self.p.overlay && !plain { self.p.overlay_bits as i32 } else { 0 });
            Self::u1i(gl, pr, "tile_on", (self.p.tile_guard && !plain) as i32);
            Self::u1i(gl, pr, "edges_on", (self.p.edges && !plain) as i32);
            Self::u1i(gl, pr, "edges_win", self.p.edges_win as i32);
            Self::u2f(gl, pr, "edges_gate", self.p.edges_gate[0], self.p.edges_gate[1]);
            Self::u2f(gl, pr, "gray_texel", 1.0 / self.p.flow_w as f32, 1.0 / self.p.flow_h as f32);
            Self::u2f(gl, pr, "keep_gate", self.p.keep_gate[0], self.p.keep_gate[1]);
            self.still_uv(gl, pr);
            Self::u1f(gl, pr, "edges_margin", self.p.edges_margin);
            match to {
                Target::Image(_) => Self::dispatch(gl, self.out_w, self.out_h, 1, 16, 8),
                Target::Drawn(fbo, r, ours) => {
                    gl.uniform_4_i32(gl.get_uniform_location(pr, "out_rect").as_ref(), r[0], r[1], r[2], r[3]);
                    self.draw_into(gl, fbo, r, ours);
                }
            }
        }
    }

    /// The still mask covers whole texels past the output's edge: the
    /// output's uv scaled onto it (1 at sizes the scale divides).
    unsafe fn still_uv(&self, gl: &glow::Context, pr: glow::Program) {
        let ms = still_scale(self.out_w, self.out_h);
        let (sw, sh) = still_size(self.out_w, self.out_h);
        unsafe { Self::u2f(gl, pr, "still_uv", self.out_w as f32 / (sw * ms) as f32, self.out_h as f32 / (sh * ms) as f32) };
    }

    /// The guard per tile is computed: fix 2, or anime mode's balanced
    /// level (its map of where the flow explains the change).
    fn tiles_on(&self) -> bool {
        self.p.tile_guard || (self.p.anime && self.p.anime_move)
    }

    unsafe fn anime_uniforms(&self, gl: &glow::Context, pr: glow::Program, on: bool, res: usize) {
        unsafe {
            Self::u1i(gl, pr, "anime_on", on as i32);
            // Balanced only on a pair whose tile map was computed for it
            // (else it draws as Strict)
            let tiles = self.tiles_ok.get(res).copied().unwrap_or(false);
            Self::u1i(gl, pr, "anime_move", (on && self.p.anime_move && tiles) as i32);
            Self::u2f(gl, pr, "anime_follow", self.p.anime_follow[0], self.p.anime_follow[1]);
            Self::u1f(gl, pr, "anime_share", self.p.anime_share);
        }
    }

    /// A new RGBA16F texture at output size (for outputs).
    pub unsafe fn new_output(&self, gl: &glow::Context) -> glow::Texture {
        unsafe { tex2d(gl, glow::RGBA16F, self.out_w, self.out_h, 1) }
    }

    pub unsafe fn read_state(&self, gl: &glow::Context, res: usize) -> PairState {
        let mut buf = [0u8; STATE_BYTES];
        unsafe {
            gl.memory_barrier(glow::BUFFER_UPDATE_BARRIER_BIT);
            gl.bind_buffer(glow::SHADER_STORAGE_BUFFER, Some(self.results[res].state));
            read_buffer(gl, &mut buf);
            std::ptr::read_unaligned(buf.as_ptr() as *const PairState)
        }
    }

    /// The pair's final flows (both directions, pixels of the flow level),
    /// row-major, layer 0 then layer 1, two floats per texel.
    pub unsafe fn read_flow(&self, gl: &glow::Context, res: usize) -> Vec<f32> {
        unsafe { read_array_f32(gl, self.results[res].flow, glow::RG, self.flw, self.flh, 2) }
    }

    /// The pair's camera model (anime mode; see camera.comp).
    pub unsafe fn read_cam(&self, gl: &glow::Context, res: usize) -> [f32; 16] {
        let mut buf = [0u8; 64];
        unsafe {
            gl.memory_barrier(glow::BUFFER_UPDATE_BARRIER_BIT);
            gl.bind_buffer(glow::SHADER_STORAGE_BUFFER, Some(self.results[res].cam));
            read_buffer(gl, &mut buf);
        }
        let mut v = [0f32; 16];
        for (k, c) in buf.chunks_exact(4).enumerate() {
            v[k] = f32::from_le_bytes([c[0], c[1], c[2], c[3]]);
        }
        v
    }

    /// The pair's visibility maps (layer 0 = frame 0, layer 1 = frame 1).
    pub unsafe fn read_vis(&self, gl: &glow::Context, res: usize) -> Vec<f32> {
        unsafe { read_array_f32(gl, self.results[res].vis, glow::RED, self.flw, self.flh, 1) }
    }

    /// The filled flow at t of the last output frame (x, y, weight, 0).
    pub unsafe fn read_fill(&self, gl: &glow::Context) -> Vec<f32> {
        let mut v = vec![0f32; (self.flw * self.flh * 4) as usize];
        unsafe {
            if self.es.is_some() {
                return read_es(gl, self.filled(), None, 0, self.flw, self.flh, 4);
            }
            gl.bind_texture(glow::TEXTURE_2D, Some(self.filled()));
            gl.pixel_store_i32(glow::PACK_ALIGNMENT, 1);
            gl.get_tex_image(glow::TEXTURE_2D, 0, glow::RGBA, glow::FLOAT, glow::PixelPackData::Slice(Some(bytes_mut(&mut v))));
        }
        v
    }

    /// Luma pyramid level of a frame slot (for checks).
    pub unsafe fn read_gray(&self, gl: &glow::Context, slot: usize, level: i32) -> (i32, i32, Vec<f32>) {
        let (w, h) = ((self.p.flow_w >> level).max(1), (self.p.flow_h >> level).max(1));
        let mut v = vec![0f32; (w * h) as usize];
        unsafe {
            if self.es.is_some() {
                return (w, h, read_es(gl, self.frames[slot].gray, None, level, w, h, 1));
            }
            gl.bind_texture(glow::TEXTURE_2D, Some(self.frames[slot].gray));
            gl.pixel_store_i32(glow::PACK_ALIGNMENT, 1);
            gl.get_tex_image(glow::TEXTURE_2D, level, glow::RED, glow::FLOAT, glow::PixelPackData::Slice(Some(bytes_mut(&mut v))));
        }
        (w, h, v)
    }
}

/// The storage buffer bound, from its start (ES has no glGetBufferSubData).
unsafe fn read_buffer(gl: &glow::Context, buf: &mut [u8]) {
    unsafe {
        if !gl.version().is_embedded {
            gl.get_buffer_sub_data(glow::SHADER_STORAGE_BUFFER, 0, buf);
            return;
        }
        let p = gl.map_buffer_range(glow::SHADER_STORAGE_BUFFER, 0, buf.len() as i32, glow::MAP_READ_BIT);
        if !p.is_null() {
            std::ptr::copy_nonoverlapping(p, buf.as_mut_ptr(), buf.len());
            gl.unmap_buffer(glow::SHADER_STORAGE_BUFFER);
        }
    }
}

/// ES has no glGetTexImage: a texture's level (and layer) read through a
/// framebuffer, its first `n` channels.
unsafe fn read_es(gl: &glow::Context, tex: glow::Texture, layer: Option<i32>, level: i32, w: i32, h: i32, n: usize) -> Vec<f32> {
    let mut v = vec![0f32; (w * h * 4) as usize];
    unsafe {
        let Ok(b) = gl.create_framebuffer() else { return v };
        gl.bind_framebuffer(glow::READ_FRAMEBUFFER, Some(b));
        match layer {
            None => gl.framebuffer_texture_2d(glow::READ_FRAMEBUFFER, glow::COLOR_ATTACHMENT0, glow::TEXTURE_2D, Some(tex), level),
            Some(l) => gl.framebuffer_texture_layer(glow::READ_FRAMEBUFFER, glow::COLOR_ATTACHMENT0, Some(tex), level, l),
        }
        gl.pixel_store_i32(glow::PACK_ALIGNMENT, 1);
        let bytes = gl.get_framebuffer_attachment_parameter_i32(glow::READ_FRAMEBUFFER, glow::COLOR_ATTACHMENT0, glow::FRAMEBUFFER_ATTACHMENT_COMPONENT_TYPE) != glow::FLOAT as i32;
        if bytes {
            let mut u = vec![0u8; (w * h * 4) as usize];
            gl.read_pixels(0, 0, w, h, glow::RGBA, glow::UNSIGNED_BYTE, glow::PixelPackData::Slice(Some(&mut u)));
            v = u.iter().map(|x| *x as f32 / 255.0).collect();
        } else {
            gl.read_pixels(0, 0, w, h, glow::RGBA, glow::FLOAT, glow::PixelPackData::Slice(Some(bytes_mut(&mut v))));
        }
        gl.bind_framebuffer(glow::READ_FRAMEBUFFER, None);
        gl.delete_framebuffer(b);
    }
    v.chunks_exact(4).flat_map(|c| c[..n].to_vec()).collect()
}

unsafe fn read_array_f32(gl: &glow::Context, tex: glow::Texture, fmt: u32, w: i32, h: i32, n: usize) -> Vec<f32> {
    if gl.version().is_embedded {
        return (0..2).flat_map(|l| unsafe { read_es(gl, tex, Some(l), 0, w, h, n) }).collect();
    }
    let mut v = vec![0f32; (w * h * 2) as usize * n];
    unsafe {
        gl.bind_texture(glow::TEXTURE_2D_ARRAY, Some(tex));
        gl.pixel_store_i32(glow::PACK_ALIGNMENT, 1);
        gl.get_tex_image(glow::TEXTURE_2D_ARRAY, 0, fmt, glow::FLOAT, glow::PixelPackData::Slice(Some(bytes_mut(&mut v))));
    }
    v
}

fn f_w(e: &Engine) -> i32 {
    (e.p.flow_w >> e.p.finest).max(1)
}
fn f_h(e: &Engine) -> i32 {
    (e.p.flow_h >> e.p.finest).max(1)
}

fn bytes_mut(v: &mut [f32]) -> &mut [u8] {
    unsafe { std::slice::from_raw_parts_mut(v.as_mut_ptr() as *mut u8, std::mem::size_of_val(v)) }
}

/// Read an RGBA texture as 8-bit RGBA (rounded by the driver).
pub unsafe fn read_rgba8(gl: &glow::Context, tex: glow::Texture, w: i32, h: i32) -> Vec<u8> {
    if gl.version().is_embedded {
        return unsafe { read_es(gl, tex, None, 0, w, h, 4) }.iter().map(|x| (x.clamp(0.0, 1.0) * 255.0).round() as u8).collect();
    }
    let mut v = vec![0u8; (w * h * 4) as usize];
    unsafe {
        gl.bind_texture(glow::TEXTURE_2D, Some(tex));
        gl.pixel_store_i32(glow::PACK_ALIGNMENT, 1);
        gl.get_tex_image(glow::TEXTURE_2D, 0, glow::RGBA, glow::UNSIGNED_BYTE, glow::PixelPackData::Slice(Some(&mut v)));
    }
    v
}

#[cfg(test)]
mod tests {
    use super::*;

    /// mpv's placement (vo.c, centred): letterbox, pillarbox, fill.
    #[test]
    fn video_rect_like_mpv() {
        let a = 16.0 / 9.0;
        assert_eq!(video_rect(1920.0, 1080.0, a, 0.0, 1.0), (0.0, 0.0, 1920.0, 1080.0));
        let (x, y, w, h) = video_rect(1100.0, 960.0, a, 0.0, 1.0);
        assert!((x, w) == (0.0, 1100.0) && (h - 618.75).abs() < 1e-3 && (y - 170.625).abs() < 1e-3);
        let (x, y, w, h) = video_rect(1920.0, 800.0, a, 0.0, 1.0);
        assert!((y, h) == (0.0, 800.0) && (w - 1422.222).abs() < 1e-2 && (x - 248.889).abs() < 1e-2);
        // fill the window: cropped, never stretched
        let (x, y, w, h) = video_rect(1100.0, 960.0, a, 1.0, 1.0);
        assert!((y, h) == (0.0, 960.0) && (w / h - a).abs() < 1e-4 && x < 0.0);
        // zoom 2x about the centre
        let (x, y, w, h) = video_rect(1920.0, 1080.0, a, 0.0, 2.0);
        assert_eq!((x, y, w, h), (-960.0, -540.0, 3840.0, 2160.0));
    }

    /// A paused frame carried to a window of another shape keeps its
    /// picture's rectangle: no stretch, no shift.
    #[test]
    fn picture_blit_keeps_the_picture() {
        let a = 16.0 / 9.0;
        let (old, new) = (video_rect(1100.0, 960.0, a, 0.0, 1.0), video_rect(1920.0, 1080.0, a, 0.0, 1.0));
        assert_eq!(picture_blit(old, new, (1100, 960), (1920, 1080)), Some(([0, 171, 1100, 789], [0, 0, 1920, 1080])));
        assert_eq!(picture_blit(new, old, (1920, 1080), (1100, 960)), Some(([0, 0, 1920, 1080], [0, 171, 1100, 789])));
        // the same size: the whole frame, one to one
        assert_eq!(picture_blit(new, new, (1920, 1080), (1920, 1080)), Some(([0, 0, 1920, 1080], [0, 0, 1920, 1080])));
        // filled (cropped) to a wider window: only what both frames hold
        let (o, n) = (video_rect(1100.0, 960.0, a, 1.0, 1.0), video_rect(1920.0, 1080.0, a, 1.0, 1.0));
        let (s, d) = picture_blit(o, n, (1100, 960), (1920, 1080)).unwrap();
        assert!(s[0] == 0 && s[2] == 1100 && d[1] == 0 && d[3] == 1080 && d[0] > 0 && d[2] < 1920);
    }

    /// Values measured on test clips (mean, worst block), 2026-12-03.
    #[test]
    fn cadence_rule() {
        // an animated music video, on twos: a real repeat between two new
        // drawings
        assert!(repeat_by_cadence(Some((2.23, 56.6)), (0.29, 6.0), Some((6.15, 144.6))));
        // anime-25: near-exact repeat
        assert!(repeat_by_cadence(Some((22.09, 214.1)), (0.03, 0.9), Some((10.17, 167.5))));
        // live-25: slow live action, no dips: never a repeat
        assert!(!repeat_by_cadence(Some((0.59, 5.1)), (0.90, 7.8), Some((1.36, 13.9))));
        // a still section (everything small) is not a cadence repeat
        assert!(!repeat_by_cadence(Some((0.04, 5.0)), (0.07, 5.9), Some((0.05, 5.5))));
        // a held cel with a visible local change (worst block 156.8) is not a repeat
        assert!(!repeat_by_cadence(Some((35.90, 236.7)), (2.27, 156.8), Some((45.30, 243.2))));
        // no neighbours: no evidence
        assert!(!repeat_by_cadence(None, (0.01, 0.5), None));
    }

    #[test]
    fn bands_cover_rows() {
        for rows in [1, 7, 113, 540] {
            for n in 1..6 {
                let mut next = 0;
                for b in 0..n {
                    let (r0, r1) = band(rows, b, n);
                    assert_eq!(r0, next);
                    next = r1;
                }
                assert_eq!(next, rows);
            }
        }
    }

    #[test]
    fn state_layout_matches_glsl() {
        // 11 uints, 64 histogram bins, 6 floats, 2 uints, 1 float, 1 uint
        assert_eq!(STATE_BYTES, (11 + 64 + 6 + 2 + 1 + 1) * 4);
        let glsl = include_str!("shaders/state.glsl");
        let fields = glsl.lines().filter(|l| l.trim_start().starts_with("uint ") || l.trim_start().starts_with("float ")).count();
        // "uint pad0, pad2;" declares two fields on one line
        assert_eq!(fields + 1, std::mem::size_of::<PairState>() / 4 - 63);
    }
}
