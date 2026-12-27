// SPDX-License-Identifier: GPL-3.0-or-later
//! The engine inside a player (D27). The caller renders each decoded frame
//! into a ring slot and tells us when it should be seen; at every screen
//! refresh it asks for the picture at that refresh's time. In between:
//!
//! - **Timeline.** Frame times are mpv's target times plus the lookahead
//!   (the sound is delayed by the same amount), placed on an even grid of
//!   the frame duration with a slew-limited correction, so the motion phase
//!   never jitters with the decoder's timer. Pause freezes the clock; the
//!   picture glides to the nearest real frame and back on a spring.
//! - **Drawings.** Each frame's statistics against its predecessor (cut,
//!   repeat) come back a refresh later through a fence. A frame that
//!   repeats its predecessor (anime on twos and threes: the GPU's absolute
//!   test or the cadence rule) is not a new drawing, so motion runs between
//!   the real drawing times.
//! - **Pairs.** The flow between two drawings is sliced over the refreshes
//!   before it is needed, under a per-refresh allowance measured with GPU
//!   timestamps (OpenGL has no async compute: one burst would miss a
//!   refresh).
//! - **Output.** The in-between picture at the exact phase, dithered once
//!   into the compositor's 8-bit video texture. Cuts hold the old frame;
//!   what the flow cannot explain blends or holds (the setting).
//! - **Guard.** Late refreshes, lost frames, pairs not ready in time, GPU
//!   time over budget or an output rate below the screen's step the engine
//!   down (standard flow, then fast flow, then Smooth motion: the same
//!   whole-frame blend mpv makes, crossfaded on a critically damped
//!   spring), and the reason is kept for the information card. "0 dropped"
//!   alone proves nothing: the output rate is measured too.

use std::collections::VecDeque;

use glow::HasContext;

use crate::{Engine, Out8, PairState, Params, Step, repeat_by_cadence, RESULTS};

/// The viewer's choices (settings window, "Interpolated").
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct LiveSettings {
    /// 0 off (each frame at its time), 1 Smooth motion (whole frames, the
    /// refresh where two meet blended; no new frames), 2 the Vision Engine.
    /// Every mode runs through the same ring and timeline, so switching
    /// never touches the sound.
    pub mode: u8,
    /// 0 full, 1 medium, 2 light: how far each new frame may move away
    /// from the nearest real one (the nearest-frame bias of TV dejudder).
    pub smoothness: u8,
    /// A new picture every refresh (1) or every second refresh (2).
    pub every: u32,
    /// Cut detection: 0 careful, 1 normal, 2 bold.
    pub cuts: u8,
    /// What the flow cannot explain: the nearest real frame (true) or a
    /// blend of the two (false).
    pub hold_unsure: bool,
    /// Anime mode (fix 4): only what follows the camera moves; every
    /// drawing keeps its own timing (Params.anime).
    pub anime: bool,
    /// Anime mode, balanced: a character's own motion is drawn too where the
    /// flow explains it (Params.anime_move); off = strict.
    pub anime_move: bool,
    /// A card too slow even for the blend may show each frame whole
    /// (level 3); else it never goes below the blend.
    pub may_stop: bool,
}

impl Default for LiveSettings {
    fn default() -> Self {
        Self { mode: 2, smoothness: 0, every: 1, cuts: 1, hold_unsure: false, anime: false, anime_move: false, may_stop: false }
    }
}

/// Live numbers for the information card and the host test.
#[derive(Clone, Debug, Default)]
pub struct LiveStats {
    /// 0 the engine at standard flow, 1 at fast flow, 2 Smooth motion, 3
    /// neither: each frame whole at its time, as Off (a card too slow for
    /// more).
    pub level: u8,
    /// Why the guard stepped back ("" when it never did in this file).
    pub reason: String,
    /// Pictures made in the last second, and what the screen asks for.
    pub out_fps: f64,
    pub expected_fps: f64,
    /// Source frames that arrived in the last second.
    pub src_fps: f64,
    /// Of the last second's pictures: made by the engine, holds (cuts,
    /// repeated drawings, unsure frames held), Smooth motion or waiting.
    pub share_made: f64,
    pub share_held: f64,
    pub share_smooth: f64,
    /// The engine's GPU time per refresh (slices + output), last second.
    pub gpu_ms: f64,
    pub gpu_ms_p95: f64,
    pub gpu_ms_max: f64,
    /// Since the file (or the engine) started.
    pub made: u64,
    pub held: u64,
    pub smooth: u64,
    pub outputs: u64,
    pub late: u64,
    /// Late refreshes the engine's own work caused (the guard counts these).
    pub late_ours: u64,
    pub dropped: u64,
    pub flow_late: u64,
    pub fallbacks: u64,
    /// Steps back up after clean seconds.
    pub recoveries: u64,
    pub cuts: u64,
    pub repeats: u64,
    /// Worst distance between a frame's placed time and the time mpv gave
    /// it (the timeline smoothing's error; mpv's own A/V offset adds).
    pub place_worst_ms: f64,
    pub gpu_ms_worst: f64,
    /// Frames held, and how far the newest and oldest are from the
    /// refresh's time (ms; diagnostics).
    pub ring_len: usize,
    pub newest_ms: f64,
    pub oldest_ms: f64,
    /// Frames still waiting for their statistics, and undecided ones.
    pub pending_stats: usize,
    pub shift_s: f64,
    pub paused: bool,
    pub t_s: f64,
    /// Pairs planned again because a drawing decision changed, and
    /// refreshes that had to rush a pair (diagnostics).
    pub replans: u64,
    pub rushed: u64,
    /// Planned slice per refresh over the last second (ms).
    pub slice_p95: f64,
    pub slice_max: f64,
    /// Output passes actually run (an unchanged picture is not drawn
    /// again), against `outputs`, the refreshes shown.
    pub drawn: u64,
}

/// A critically damped spring (no overshoot, starts from rest).
#[derive(Clone, Copy, Debug, Default)]
struct Spring {
    x: f64,
    v: f64,
}

impl Spring {
    /// Its exact course, for any `dt`. (It went in small steps, at most 64:
    /// the first refresh after a few still seconds of a pause made them so
    /// long that it flew off instead of settling. The paused picture could
    /// turn to its neighbour, and the player drew on for up to 13 s;
    /// found on 22 Dec.)
    fn step(&mut self, target: f64, omega: f64, dt: f64) {
        let d = self.x - target;
        let b = self.v + omega * d;
        let e = (-omega * dt.max(0.0)).exp();
        self.x = target + (d + b * dt) * e;
        self.v = (self.v - omega * b * dt) * e;
    }
    fn settled(&self, target: f64) -> bool {
        (self.x - target).abs() < 1e-3 && self.v.abs() < 1e-2
    }
}

/// The display clock: each refresh's presentation time on an even grid of
/// the refresh period (rendering start times jitter; the grid does not).
#[derive(Clone, Debug, Default)]
pub struct DisplayClock {
    last_now: Option<f64>,
    t: f64,
}

impl DisplayClock {
    /// `now`: when this refresh's rendering starts; returns the time the
    /// picture is seen and the refreshes missed since the last call.
    pub fn tick(&mut self, now: f64, period: f64) -> (f64, u32) {
        let target = now + period;
        let Some(last) = self.last_now else {
            self.last_now = Some(now);
            self.t = target;
            return (self.t, 0);
        };
        self.last_now = Some(now);
        let n = ((now - last) / period).round().max(1.0);
        self.t += n * period;
        let err = target - self.t;
        if err.abs() > 2.0 * period {
            // a stall or a sleep: start the grid again
            self.t = target;
        } else {
            self.t += err.clamp(-0.0002, 0.0002) * 0.25 + err * 0.02;
        }
        (self.t, (n as u32).saturating_sub(1).min(1000))
    }
    pub fn reset(&mut self) {
        self.last_now = None;
    }
}

struct Frame {
    slot: usize,
    seq: u64,
    /// Media time (seconds in the file), when the caller knows it.
    pts: Option<f64>,
    /// Display time on our clock (seconds).
    t: f64,
    /// False for a still (paused, a redraw): its time is set from the next
    /// timed frame.
    timed: bool,
    fence: Option<glow::Fence>,
    /// (mean, worst block) difference to the predecessor, GPU repeat, cut.
    st: Option<(f32, f32, bool, bool)>,
    /// Repeats its predecessor (not a new drawing); None = not decided.
    repeat: Option<bool>,
    counted: bool,
    /// Luma pyramid and statistics made (only the Vision Engine needs them).
    analysed: bool,
}

struct Job {
    a: u64,
    b: u64,
    res: usize,
    next: usize,
    started: bool,
    done: bool,
    fence: Option<glow::Fence>,
    st: Option<PairState>,
    late_counted: bool,
}

/// Where a refresh's picture goes.
#[derive(Clone, Copy, PartialEq, Debug)]
pub enum Place {
    /// An RGBA8 texture at the engine's size (the desktop's compositor).
    Texture(glow::Texture),
    /// ES: drawn into x, y, w, h of a framebuffer (none: the surface), at any
    /// size: the picture is scaled in the same pass.
    Drawn(Option<glow::Framebuffer>, [i32; 4]),
}

/// How a step's GPU time is measured.
#[derive(Clone, Copy, PartialEq)]
enum Clock {
    /// Time stamps (the desktop).
    Stamps,
    /// ES with timers: the time a step took (its time stamps may be of no use).
    Elapsed,
    /// ES without: by waiting for it.
    Wait,
}

/// Everything the output pass reads: equal keys draw the same picture.
#[derive(Clone, Copy, PartialEq, Debug)]
struct OutKey {
    a: u64,
    b: Option<u64>,
    res: Option<usize>,
    t: u32,
    t_os: u32,
    mix: u32,
    hold: bool,
    out: Place,
}

#[derive(Clone, Copy, PartialEq)]
enum Kind {
    Made,
    Held,
    Smooth,
}

#[derive(Clone, Copy, PartialEq)]
enum Ev {
    Late,
    FlowLate,
    Dropped,
}

pub struct Live {
    pub e: Engine,
    ring: usize,
    /// The ring size asked for: slots above it are freed as they empty.
    want_ring: usize,
    /// What the output texture holds (an unchanged picture is not drawn
    /// again: a paused still, a frame held across refreshes).
    last_out: Option<OutKey>,
    /// The step list needs making once the flow's buffers are back (a
    /// resize or a tuning change while the engine was off).
    steps_stale: bool,
    s: LiveSettings,
    base: Params,
    level: u8,
    frames: VecDeque<Frame>,
    jobs: Vec<Job>,
    steps: Vec<Step>,
    costs: Vec<f64>,
    calibrated: bool,
    /// Each step's calibrated cost (standard flow), so a change to fast
    /// flow needs no new calibration (and no burst).
    step_costs: std::collections::HashMap<Step, f64>,
    /// Wall time of the last refresh's engine work (ms): a late refresh
    /// after one that took this long is the engine's doing.
    last_work_ms: f64,
    /// No late counted until then (a calibration burst, a cooldown).
    quiet_until: f64,
    /// A gap the engine did not cause (a stall elsewhere, a hidden
    /// window): pairs late right after it are not the engine's fault.
    last_gap_at: f64,
    /// Guard: when it last stepped down or back up, and whether it stays
    /// down for this file (it tripped again soon after a recovery).
    last_trip_at: f64,
    last_recover_at: f64,
    last_event_at: f64,
    stay_down: bool,
    /// Clean seconds before the guard tries a step back up: longer each time
    /// a card that is too slow failed at it.
    up_after: f64,
    /// The smoothness setting, eased (a change never jumps mid-motion).
    keep: Spring,
    /// Measured slice time over planned (the CPU submits the many small
    /// dispatches slower in steady playback than in the calibration burst).
    cost_scale: f64,
    seq: u64,
    /// Nominal frame duration (s); 0 = unknown, estimated from arrivals.
    dur: f64,
    last_t: Option<f64>,
    gaps: VecDeque<f64>,
    // pause: the clock stops; `shift` keeps frame times continuous after
    shift: f64,
    paused_since: Option<f64>,
    t_frozen: f64,
    last_t_out: f64,
    glide: Spring,
    glide_goal: f64,
    smooth: Spring,
    refresh_n: u64,
    // GPU timestamps of each refresh's work: (start, end) query pairs
    /// GL_TIME_ELAPSED queries of each refresh's work and of the frame
    /// pushed before it (timestamps would also count the tail of mpv's own
    /// render on NVIDIA), and whether it was a calibration burst
    queries: VecDeque<(glow::Query, Option<glow::Query>, bool, Option<glow::Query>)>,
    push_query: Option<glow::Query>,
    out_query: Option<glow::Query>,
    burst: bool,
    last_spent: f64,
    spare: Vec<glow::Query>,
    gpu: VecDeque<(f64, f64)>,
    events: VecDeque<(f64, Ev)>,
    slices: VecDeque<(f64, f64)>,
    outs: VecDeque<(f64, Kind)>,
    arrivals: VecDeque<f64>,
    segment_start: f64,
    cooldown_until: f64,
    over_budget_since: Option<f64>,
    shown_pts: Option<f64>,
    /// The frame shown (its sequence number), for still_target.
    shown_seq: u64,
    pub stats: LiveStats,
    /// GPU budget of the engine's own work per refresh (ms).
    pub budget_ms: f64,
    /// The pair's programs on their way (none: not asked for yet, or there).
    warming: Option<crate::Warming>,
    /// Every step has run once and is measured; until then, how far that is.
    ran: bool,
    trial: Option<Trial>,
    /// The driver refused one of its programs.
    cannot: bool,
    /// AH_LIVE_DEBUG: slow refreshes and the slice plan on stderr.
    debug: bool,
    clock: Clock,
    /// The settings for a size: Params::standard, or a phone's.
    make: fn(i32, i32) -> Params,
    /// The guard's first step down: `fast`, or Params::light on a phone.
    less: fn(&mut Params),
    /// The lighter settings from the start (films of 50 and more a second).
    light: bool,
    /// GPU ms of a pair's work in one refresh: at most, and at most when a pair
    /// is late.
    pub slice_caps: (f64, f64),
}

const MIN_SLICE_MS: f64 = 0.25;
const MAX_SLICE_MS: f64 = 1.5;
const MAX_LATE_MS: f64 = 4.0;
const UP_AFTER_S: f64 = 10.0;
/// Programs in the driver's store are there in 3 to 20 ms; what takes longer
/// is being compiled, and nobody waits for that before the first picture.
const FROM_STORE_S: f64 = 0.06;

/// A step costs its GPU time or the time to submit it, which is longer for the
/// many small dispatches of the coarse levels (the GPU then waits for the CPU);
/// a little headroom because the slices run next to mpv's own work.
fn step_cost(gpu_ms: f64, cpu_ms: f64) -> f64 {
    gpu_ms.max(cpu_ms).max(0.002) * 1.15
}

/// ES: EXT_disjoint_timer_query's word that the chip changed its clock or was
/// taken away meanwhile: the times since the last question are worth nothing.
const GPU_DISJOINT: u32 = 0x8FBB;

/// A time a pass can have taken (Mesa's software driver answers with 30 hours;
/// a phone's may as well): one second at most.
fn believable(ns: u64) -> bool {
    ns < 1_000_000_000
}

/// The engine's steps run for the first time (`Live::trial_part`): 0 each once,
/// 1 the output, 2 each measured, 3 and 4 the same for anime mode's own.
struct Trial {
    phase: u8,
    steps: Vec<Step>,
    k: usize,
    /// (two time stamps, or one query of the time it took; the processor's ms)
    asked: Vec<(Step, glow::Query, Option<glow::Query>, f64)>,
}

fn fast(p: &mut Params) {
    // one refinement pass per level: 1.3 against 2.0 ms a pair (research §10)
    p.vr_outer = Some(1);
}

/// The guard's next step down, and back up. Smooth motion alone (mode 1) has
/// one step only: to each frame whole.
fn down(level: u8, mode: u8) -> u8 {
    if mode == 1 { 3 } else { (level + 1).min(3) }
}

fn up(level: u8, mode: u8) -> u8 {
    if mode == 1 { 0 } else { level.saturating_sub(1) }
}

impl Live {
    /// The engine at output size `w` x `h`, with `ring` frame slots in
    /// `frame_format` (RGB10_A2 in the player: mpv dithers to 10 bits, we
    /// dither once more to the screen's 8). `engine`: the Vision Engine is on.
    /// It is there at once if the driver has its programs in its store;
    /// otherwise the picture comes first and it follows ([`Live::warm`]).
    pub unsafe fn new(gl: &glow::Context, w: i32, h: i32, ring: usize, engine: bool) -> Result<Self, String> {
        unsafe { Self::with(gl, w, h, ring, engine, Params::standard, fast) }
    }

    /// The same with settings of one's own for each size.
    pub unsafe fn with(gl: &glow::Context, w: i32, h: i32, ring: usize, engine: bool, make: fn(i32, i32) -> Params, less: fn(&mut Params)) -> Result<Self, String> {
        let clock = if !gl.version().is_embedded {
            Clock::Stamps
        } else if gl.supported_extensions().contains("GL_EXT_disjoint_timer_query") {
            Clock::Elapsed
        } else {
            Clock::Wait
        };
        let mut base = make(w, h);
        base.frame_format = glow::RGB10_A2;
        let mut e = unsafe { Engine::new_plain(gl, base.clone(), w, h, ring)? };
        let mut warming = None;
        if engine {
            let t0 = std::time::Instant::now();
            let mut way = unsafe { crate::Warming::begin(gl) };
            // (a program the driver refuses: `warm` meets it again, and says so)
            while !unsafe { way.advance(gl, 4.0, true) }.unwrap_or(true) && t0.elapsed().as_secs_f64() < FROM_STORE_S {
                std::thread::sleep(std::time::Duration::from_millis(1));
            }
            e.take_programs(&mut way);
            warming = (!e.has_programs()).then_some(way);
        }
        let steps = e.pair_steps(false);
        let mut l = Self {
            e,
            ring,
            want_ring: ring,
            last_out: None,
            steps_stale: false,
            s: LiveSettings::default(),
            base,
            level: 0,
            frames: VecDeque::new(),
            jobs: Vec::new(),
            costs: vec![0.02; steps.len()],
            steps,
            calibrated: false,
            step_costs: std::collections::HashMap::new(),
            last_work_ms: 0.0,
            quiet_until: 0.0,
            last_gap_at: -10.0,
            last_trip_at: -100.0,
            last_recover_at: -100.0,
            last_event_at: -100.0,
            stay_down: false,
            up_after: UP_AFTER_S,
            keep: Spring { x: 1.0, v: 0.0 },
            cost_scale: 1.0,
            seq: 0,
            dur: 0.0,
            last_t: None,
            gaps: VecDeque::new(),
            shift: 0.0,
            paused_since: None,
            t_frozen: 0.0,
            last_t_out: 0.0,
            glide: Spring::default(),
            glide_goal: 0.0,
            smooth: Spring::default(),
            refresh_n: 0,
            queries: VecDeque::new(),
            burst: false,
            push_query: None,
            out_query: None,
            last_spent: 0.0,
            spare: Vec::new(),
            gpu: VecDeque::new(),
            events: VecDeque::new(),
            slices: VecDeque::new(),
            outs: VecDeque::new(),
            arrivals: VecDeque::new(),
            segment_start: 0.0,
            cooldown_until: 0.0,
            over_budget_since: None,
            shown_pts: None,
            shown_seq: 0,
            stats: LiveStats::default(),
            budget_ms: 2.5,
            warming,
            ran: false,
            trial: None,
            cannot: false,
            debug: std::env::var_os("AH_LIVE_DEBUG").is_some(),
            clock,
            make,
            less,
            light: false,
            slice_caps: (MAX_SLICE_MS, MAX_LATE_MS),
        };
        l.apply_params();
        if l.e.has_programs() {
            unsafe {
                if let Err(e) = l.prepare_engine(gl) {
                    l.destroy(gl);
                    return Err(e);
                }
                // (before the first picture: all of it now)
                while !l.trial_part(gl, true) {}
            }
        }
        Ok(l)
    }

    /// Every step once, on two slots of the ring, and what each costs here: the
    /// driver finishes each program at its first dispatch, and the plan of the
    /// work needs the costs, so neither falls into the first pair. A part of it
    /// at every call, so that the film plays on; `wait`: as much as there is.
    /// True: done.
    unsafe fn trial_part(&mut self, gl: &glow::Context, wait: bool) -> bool {
        let t0 = std::time::Instant::now();
        let mut t = self.trial.take().unwrap_or_else(|| Trial { phase: 0, steps: self.e.pair_steps(true), k: 0, asked: Vec::new() });
        // anime mode's camera fit too (phases 3, 4), when the setting is off
        // now: its program compiled and its cost known before it is switched
        // on; and Balanced's tile map, inside the consistency step: the costs
        // measured with it, a little more than Off and Strict need
        let (anime, mv) = (self.e.p.anime, self.e.p.anime_move);
        let mut did = 0;
        loop {
            // what the steps before cost
            if let Some(&(_, a, b, _)) = t.asked.last() {
                let last = b.unwrap_or(a);
                if !wait && unsafe { gl.get_query_parameter_u32(last, glow::QUERY_RESULT_AVAILABLE) } == 0 {
                    break;
                }
                for (st, a, b, cpu) in t.asked.drain(..) {
                    let (mut from, mut to) = (0u64, 0u64);
                    unsafe {
                        gl.get_query_parameter_u64_with_offset(a, glow::QUERY_RESULT, &mut from as *mut u64 as usize);
                        gl.delete_query(a);
                        match b {
                            Some(b) => {
                                gl.get_query_parameter_u64_with_offset(b, glow::QUERY_RESULT, &mut to as *mut u64 as usize);
                                gl.delete_query(b);
                            }
                            None => (from, to) = (0, from),
                        }
                    }
                    let ns = to.saturating_sub(from);
                    let ns = if self.clock == Clock::Elapsed && !believable(ns) { 0 } else { ns };
                    self.step_costs.insert(st, step_cost(ns as f64 / 1e6, cpu));
                }
            }
            if t.phase > 4 {
                break;
            }
            if t.phase >= 3 {
                (self.e.p.anime, self.e.p.anime_move) = (true, true);
            }
            while t.k < t.steps.len() && (wait && t.asked.len() < 64 || !wait && did < 4 && t0.elapsed().as_secs_f64() < 0.0008) {
                let st = t.steps[t.k];
                unsafe {
                    if t.k == 0 {
                        self.e.begin_pair(gl, 0, 1, 0);
                    }
                    if matches!(t.phase, 2 | 4) && self.clock != Clock::Stamps {
                        let c = std::time::Instant::now();
                        if self.clock == Clock::Wait {
                            gl.finish();
                            let c = std::time::Instant::now();
                            self.e.run(gl, st);
                            gl.finish();
                            self.step_costs.insert(st, step_cost(0.0, c.elapsed().as_secs_f64() * 1000.0));
                        } else if let Ok(a) = gl.create_query() {
                            gl.begin_query(glow::TIME_ELAPSED, a);
                            self.e.run(gl, st);
                            gl.end_query(glow::TIME_ELAPSED);
                            t.asked.push((st, a, None, c.elapsed().as_secs_f64() * 1000.0));
                        }
                    } else if matches!(t.phase, 2 | 4) {
                        if let (Ok(a), Ok(b)) = (gl.create_query(), gl.create_query()) {
                            gl.query_counter(a, glow::TIMESTAMP);
                            let c = std::time::Instant::now();
                            self.e.run(gl, st);
                            gl.query_counter(b, glow::TIMESTAMP);
                            t.asked.push((st, a, Some(b), c.elapsed().as_secs_f64() * 1000.0));
                        }
                    } else {
                        self.e.run(gl, st);
                    }
                }
                t.k += 1;
                did += 1;
            }
            (self.e.p.anime, self.e.p.anime_move) = (anime, mv);
            if t.k < t.steps.len() {
                if wait { continue } else { break }
            }
            if !t.asked.is_empty() {
                if wait { continue } else { break }
            }
            // the next phase
            t.k = 0;
            t.phase += 1;
            match t.phase {
                1 => unsafe {
                    // the output passes, into a small scratch texture (stores
                    // outside it are dropped by the GL)
                    t.steps.clear();
                    if let Ok(x) = gl.create_texture() {
                        gl.bind_texture(glow::TEXTURE_2D, Some(x));
                        gl.tex_storage_2d(glow::TEXTURE_2D, 1, glow::RGBA8, 16, 16);
                        let o = Out8 { t: 0.5, t_os: 0.0, smooth_mix: 0.0, hold_unsure: false, plain: false };
                        self.e.output8(gl, 0, 1, Some(0), &o, x);
                        gl.delete_texture(x);
                    }
                },
                2 => t.steps = self.e.pair_steps(false),
                3 => t.steps = if anime && mv { Vec::new() } else { vec![Step::Consistency, Step::Camera] },
                4 => {
                    (self.e.p.anime, self.e.p.anime_move) = (true, true);
                    let all = self.e.pair_steps(false);
                    (self.e.p.anime, self.e.p.anime_move) = (anime, mv);
                    t.steps = if anime && mv {
                        Vec::new()
                    } else {
                        all.into_iter().filter(|s| *s == Step::Consistency || !self.step_costs.contains_key(s)).collect()
                    };
                }
                _ => {}
            }
            if !wait {
                break;
            }
        }
        if t.phase > 4 && t.asked.is_empty() {
            self.ran = true;
            self.calibrated = true;
            self.rebuild_steps();
            unsafe { Engine::release_units(gl) };
        } else {
            self.trial = Some(t);
        }
        self.ran
    }

    /// All of the trial that is left, waiting for the driver.
    pub unsafe fn finish_trial(&mut self, gl: &glow::Context) {
        while !unsafe { self.trial_part(gl, true) } {}
    }

    /// Every pass measured with the frames in the first two slots: "name ms"
    /// lines, the pair's by kind, then the picture's own (for tuning on a
    /// device; it waits for the driver).
    pub unsafe fn measure(&mut self, gl: &glow::Context) -> String {
        if !self.e.has_flow() || !self.ran {
            return String::new();
        }
        let timed = self.clock != Clock::Wait;
        let one = |f: &mut dyn FnMut()| unsafe {
            gl.finish();
            let c = std::time::Instant::now();
            let q = if timed { gl.create_query().ok() } else { None };
            if let Some(q) = q {
                gl.begin_query(glow::TIME_ELAPSED, q);
            }
            f();
            if let Some(q) = q {
                gl.end_query(glow::TIME_ELAPSED);
                let mut ns: u64 = 0;
                gl.get_query_parameter_u64_with_offset(q, glow::QUERY_RESULT, &mut ns as *mut u64 as usize);
                gl.delete_query(q);
                if ns > 0 && believable(ns) {
                    return ns as f64 / 1e6;
                }
            }
            gl.finish();
            c.elapsed().as_secs_f64() * 1000.0
        };
        let mut by: Vec<(&'static str, f64)> = Vec::new();
        let mut add = |name: &'static str, ms: f64| match by.iter_mut().find(|x| x.0 == name) {
            Some(x) => x.1 += ms,
            None => by.push((name, ms)),
        };
        const ROUNDS: usize = 5;
        // (a result nobody shows: the last of the three, begun anew)
        let res = (0..RESULTS).rev().find(|r| !self.jobs.iter().any(|j| j.res == *r)).unwrap_or(RESULTS - 1);
        let kept = (self.e.s0, self.e.s1, self.e.res);
        unsafe {
            for _ in 0..ROUNDS {
                self.e.begin_pair(gl, 0, 1, res);
                for st in self.e.pair_steps(true) {
                    let e = &mut self.e;
                    add(st.class(), one(&mut || e.run(gl, st)));
                }
                for st in self.e.output_steps() {
                    if st != crate::OutStep::Compose {
                        let (e, none) = (&self.e, self.e.fill_texture());
                        add(st.name(), one(&mut || e.run_out(gl, st, 0, 1, res, 0.5, crate::Mode::Ours, none)));
                    }
                }
                if let Ok(t) = gl.create_texture() {
                    gl.bind_texture(glow::TEXTURE_2D, Some(t));
                    gl.tex_storage_2d(glow::TEXTURE_2D, 1, glow::RGBA8, self.e.out_w, self.e.out_h);
                    let o = |plain| Out8 { t: 0.5, t_os: 0.5, smooth_mix: 0.0, hold_unsure: false, plain };
                    let e = &self.e;
                    // (with the splat and the fill in it: taken off below)
                    add("picture, whole", one(&mut || e.output8(gl, 0, 1, Some(res), &o(false), t)));
                    add("picture, blended only", one(&mut || e.output8(gl, 0, 1, None, &o(true), t)));
                    gl.delete_texture(t);
                }
            }
            (self.e.s0, self.e.s1, self.e.res) = kept;
            Engine::release_units(gl);
        }
        by.iter().map(|(n, ms)| format!("{n} {:.3}\n", ms / ROUNDS as f64)).collect()
    }

    unsafe fn drop_trial(&mut self, gl: &glow::Context) {
        for (_, a, b, _) in self.trial.take().map(|t| t.asked).unwrap_or_default() {
            unsafe {
                gl.delete_query(a);
                if let Some(b) = b {
                    gl.delete_query(b);
                }
            }
        }
    }

    /// The Vision Engine is switched on, its buffers are there, but not every
    /// step has run yet: a few of them now ([`Live::prepare_engine`] came
    /// before). True: it can draw.
    pub unsafe fn try_out(&mut self, gl: &glow::Context) -> bool {
        self.ran || unsafe { self.trial_part(gl, false) }
    }

    /// The driver cannot compile it: it stays off, the plain picture stays.
    pub unsafe fn give_up_engine(&mut self, gl: &glow::Context) {
        self.cannot = true;
        if let Some(w) = self.warming.take() {
            unsafe { w.destroy(gl) };
        }
    }

    pub fn cannot(&self) -> bool {
        self.cannot
    }

    /// The Vision Engine can be switched on (its buffers: `prepare_engine`).
    pub fn has_programs(&self) -> bool {
        self.e.has_programs()
    }

    /// Gets its programs ready beside the film, a little at every call.
    /// `wanted`: it is switched on and waited for; otherwise nothing is done
    /// on a driver that could only do it by standing still. True: there.
    pub unsafe fn warm(&mut self, gl: &glow::Context, wanted: bool) -> Result<bool, String> {
        unsafe {
            if self.e.has_programs() {
                return Ok(true);
            }
            if self.cannot {
                return Ok(false);
            }
            if self.warming.is_none() {
                self.warming = Some(crate::Warming::begin(gl));
            }
            let Some(way) = self.warming.as_mut() else { return Ok(false) };
            if (way.beside() || wanted) && way.advance(gl, 1.0, false)? {
                self.e.take_programs(way);
                self.warming = None;
            }
            Ok(self.e.has_programs())
        }
    }

    /// The Vision Engine's own buffers are allocated (the ring and its
    /// frames are always there).
    pub fn has_buffers(&self) -> bool {
        self.e.has_flow()
    }

    /// And every step of it has run once: it can draw.
    pub fn engine_ready(&self) -> bool {
        self.e.has_flow() && self.ran
    }

    /// Video memory the Vision Engine's own buffers take (bytes, estimated).
    pub fn flow_bytes(&self) -> u64 {
        self.e.flow_bytes()
    }

    /// Allocate the Vision Engine's buffers (it is switched on); an error
    /// when the video memory is short, and then it stays off.
    pub unsafe fn prepare_engine(&mut self, gl: &glow::Context) -> Result<(), String> {
        unsafe {
            if !self.e.has_programs() {
                let mut way = match self.warming.take() {
                    Some(w) => w,
                    None => crate::Warming::begin(gl),
                };
                if let Err(e) = self.e.wait_for(gl, &mut way) {
                    way.destroy(gl);
                    return Err(e);
                }
            }
            self.e.ensure_flow(gl)?;
            if !self.ran {
                // (its steps run once each first: `try_out`)
                if self.steps_stale {
                    self.rebuild_steps();
                }
            } else if self.steps_stale {
                self.rebuild_steps();
                // a new flow size while the engine was off: its steps are
                // measured now, once (on two slots of the ring), rather
                // than in a burst at the first pair
                if !self.calibrated {
                    self.measure_steps(gl, 0, 1, 0);
                    if self.level == 0 {
                        self.step_costs = self.steps.iter().copied().zip(self.costs.iter().copied()).collect();
                    }
                    Engine::release_units(gl);
                }
            }
            if self.step_costs.is_empty() {
                self.calibrated = false;
            }
            Ok(())
        }
    }

    /// The playback speed changed: the frames held keep their media times,
    /// so their display times are stretched around now by old / new speed
    /// (each frame's time to go scales with the speed); none is dropped
    /// (review 2026-12-03: dropping them jumped ahead, then froze).
    pub fn retime(&mut self, ratio: f64) {
        if !(ratio.is_finite() && ratio > 0.0) || (ratio - 1.0).abs() < 1e-9 {
            return;
        }
        let now = self.last_t_out;
        for f in self.frames.iter_mut() {
            f.t = now + (f.t - now) * ratio;
        }
        self.last_t = self.last_t.map(|t| now + (t - now) * ratio);
        self.gaps.clear();
    }

    /// Free the Vision Engine's buffers (it is switched off, or a fall-back
    /// mode runs): Off and Smooth motion need only the ring.
    pub unsafe fn release_engine(&mut self, gl: &glow::Context) {
        unsafe {
            for j in self.jobs.drain(..) {
                if let Some(x) = j.fence {
                    gl.delete_sync(x);
                }
            }
            self.e.release_flow(gl);
            self.last_out = None;
            self.drop_trial(gl);
        }
    }

    /// Frame slots in the ring.
    pub fn ring(&self) -> usize {
        self.ring
    }

    /// Another number of frame slots, keeping the frames held: more at once
    /// (the Vision Engine switched on, a faster source; an error when the
    /// video memory is short, and then nothing changes), fewer as the last
    /// slots come free.
    pub unsafe fn set_ring(&mut self, gl: &glow::Context, ring: usize) -> Result<(), String> {
        let ring = ring.max(2);
        self.want_ring = ring;
        if ring > self.ring {
            unsafe { self.e.grow_ring(gl, ring)? };
            self.ring = ring;
        } else {
            unsafe { self.shrink_free(gl) };
        }
        Ok(())
    }

    /// The ring size asked for (the slots in use may still be more).
    pub fn want_ring(&self) -> usize {
        self.want_ring
    }

    unsafe fn shrink_free(&mut self, gl: &glow::Context) {
        while self.ring > self.want_ring {
            let last = self.ring - 1;
            if self.frames.iter().any(|f| f.slot == last) {
                break;
            }
            unsafe { self.e.shrink_ring(gl, last) };
            self.ring = last;
        }
    }

    /// Video memory one more frame slot takes (bytes, estimated).
    pub fn slot_bytes(&self) -> u64 {
        self.e.slot_bytes()
    }

    /// The output texture was made again: the next refresh draws.
    pub fn invalidate_output(&mut self) {
        self.last_out = None;
    }

    pub fn size(&self) -> (i32, i32) {
        (self.e.out_w, self.e.out_h)
    }

    /// A new output size: textures rebuilt, programs kept; the frames held
    /// are gone (the caller shows mpv's next frame as it comes).
    pub unsafe fn resize(&mut self, gl: &glow::Context, w: i32, h: i32) -> Result<(), String> {
        unsafe {
            let old_size = self.size();
            self.last_out = None;
            self.drop_all(gl);
            let old_flow = (self.base.flow_w, self.base.flow_h);
            self.base = (self.make)(w, h);
            self.base.frame_format = glow::RGB10_A2;
            let mut p = self.base.clone();
            self.tune(&mut p);
            self.drop_trial(gl);
            self.e.resize(gl, p, w, h, self.ring)?;
            if (self.base.flow_w, self.base.flow_h) != old_flow {
                // another flow size: other steps, costs learnt again
                self.step_costs.clear();
                self.rebuild_steps();
            } else {
                self.rescale_still(old_size, (w, h));
            }
            Ok(())
        }
    }

    /// A new output size, keeping the frames held (scaled into the new
    /// size), so a fullscreen toggle keeps both the motion and the sync;
    /// the pairs are made again. The flow keeps its learnt costs.
    /// `still`: paused. The frames are kept whatever the new shape: they
    /// stand in until the caller's exact frame at the new size lands
    /// (dropped, a paused picture would go black and stay
    /// so). `place`: the picture's display aspect, panscan and zoom; with
    /// it the picture is carried to where mpv puts it at the new size, with
    /// no stretch (without it the whole frame is scaled).
    pub unsafe fn resize_keep(&mut self, gl: &glow::Context, w: i32, h: i32, still: bool, place: Option<(f32, f32, f32)>) -> Result<(), String> {
        unsafe {
            // frames carry the old window's letterbox: scaled into a window
            // of another shape they would stretch, so they go while playing
            // (the next frame shows at once, held until its time)
            let (ow, oh) = self.size();
            let same_shape = ((ow as f64 / oh.max(1) as f64) / (w as f64 / h.max(1) as f64) - 1.0).abs() < 0.01;
            if !same_shape && !still {
                return self.resize(gl, w, h);
            }
            for j in self.jobs.drain(..) {
                if let Some(x) = j.fence {
                    gl.delete_sync(x);
                }
            }
            self.last_out = None;
            let old_flow = (self.base.flow_w, self.base.flow_h);
            self.base = (self.make)(w, h);
            self.base.frame_format = glow::RGB10_A2;
            let mut p = self.base.clone();
            self.tune(&mut p);
            let map = place.map(|(aspect, panscan, scale)| {
                let old = crate::video_rect(ow as f32, oh as f32, aspect, panscan, scale);
                let new = crate::video_rect(w as f32, h as f32, aspect, panscan, scale);
                crate::picture_blit(old, new, (ow, oh), (w, h))
            });
            self.drop_trial(gl);
            self.e.resize_keep(gl, p, w, h, self.ring, map)?;
            // luma and statistics only for frames the Vision Engine analysed
            // (Off and Smooth motion need neither; frames not analysed get
            // both if the engine is switched on later)
            for f in self.frames.iter().filter(|f| f.analysed) {
                self.e.gray(gl, f.slot);
            }
            // the statistics buffers are new: measure every held pair again
            // (decisions already made stay)
            for i in 0..self.frames.len() {
                if let Some(x) = self.frames[i].fence.take() {
                    gl.delete_sync(x);
                }
                if i == 0 || !self.frames[i].analysed || !self.frames[i - 1].analysed {
                    continue;
                }
                let (a, b) = (self.frames[i - 1].slot, self.frames[i].slot);
                self.e.frame_stats(gl, a, b);
                gl.memory_barrier(glow::BUFFER_UPDATE_BARRIER_BIT);
                self.frames[i].fence = gl.fence_sync(glow::SYNC_GPU_COMMANDS_COMPLETE, 0).ok();
            }
            if (self.base.flow_w, self.base.flow_h) != old_flow {
                // a different flow size (a window narrower than the flow
                // base): the step list and its costs change
                self.step_costs.clear();
                self.rebuild_steps();
            } else {
                self.rescale_still((ow, oh), (w, h));
            }
            Engine::release_units(gl);
            Ok(())
        }
    }

    /// The viewer's settings (cheap: only uniforms and the CPU-side phase).
    pub fn configure(&mut self, s: LiveSettings) {
        if s != self.s {
            self.s = s;
            self.apply_params();
            if self.level >= 3 && !self.s.may_stop {
                self.rearm();
            }
        }
    }

    fn tune(&self, p: &mut Params) {
        // cut detection: careful treats big uncertain jumps as cuts sooner
        // and hands more to the safe blend; bold follows more of the motion
        match self.s.cuts {
            0 => {
                p.cut_threshold = 0.8;
                p.soft_cut = [0.65, 0.75, 0.6];
                p.fallback_lo = 0.22;
                p.fallback_hi = 0.32;
                p.dif_lo = 5.0;
                p.dif_hi = 12.0;
            }
            2 => {
                p.cut_threshold = 1.25;
                p.soft_cut = [0.95, 0.92, 0.8];
                p.fallback_lo = 0.45;
                p.fallback_hi = 0.65;
                p.dif_lo = 10.0;
                p.dif_hi = 20.0;
            }
            _ => {}
        }
        if self.level >= 1 || self.light {
            (self.less)(p);
        }
        p.anime = self.s.anime;
        p.anime_move = self.s.anime && self.s.anime_move;
    }

    fn apply_params(&mut self) {
        let mut p = self.base.clone();
        self.tune(&mut p);
        // (anime mode adds the camera fit to every pair)
        let steps_change = p.vr_outer != self.e.p.vr_outer || p.refine != self.e.p.refine || p.anime != self.e.p.anime;
        self.e.p = p;
        if steps_change {
            self.rebuild_steps();
            // pairs not yet finished restart with the new step list
            self.jobs.retain(|j| j.done);
        }
    }

    /// The pair's step list and costs for the engine's current size and
    /// tuning. Without the flow's buffers (Off, Smooth motion) the list
    /// cannot be made (it reads the pyramid levels): it is marked stale
    /// and made when the engine is switched on (review 2026-12-03: a
    /// resize with Motion off crashed here).
    /// The still mask's cost grows with the output, not the flow (Build A
    /// review): scaled by its area when the flow's size, and so the other
    /// steps' costs, stay.
    fn rescale_still(&mut self, old: (i32, i32), new: (i32, i32)) {
        let (a, b) = (crate::still_size(old.0, old.1), crate::still_size(new.0, new.1));
        let k = (b.0 as f64 * b.1 as f64) / (a.0 as f64 * a.1 as f64).max(1.0);
        if let Some(c) = self.step_costs.get_mut(&Step::Still) {
            *c *= k;
        }
        for (s, c) in self.steps.iter().zip(self.costs.iter_mut()) {
            if *s == Step::Still {
                *c *= k;
            }
        }
    }

    fn rebuild_steps(&mut self) {
        if !self.e.has_flow() {
            self.steps_stale = true;
            return;
        }
        self.steps_stale = false;
        self.steps = self.e.pair_steps(false);
        if self.steps.iter().all(|s| self.step_costs.contains_key(s)) && !self.step_costs.is_empty() {
            // known (fast flow's steps are a subset of standard's): no
            // calibration burst
            self.costs = self.steps.iter().map(|s| self.step_costs[s]).collect();
        } else if self.step_costs.is_empty() {
            self.costs = vec![0.02; self.steps.len()];
            self.calibrated = false;
        } else {
            let avg = self.step_costs.values().sum::<f64>() / self.step_costs.len() as f64;
            self.costs = self.steps.iter().map(|s| self.step_costs.get(s).copied().unwrap_or(avg)).collect();
        }
    }

    /// The lighter settings from now on, or not.
    pub fn set_light(&mut self, light: bool) {
        if light != self.light {
            self.light = light;
            self.apply_params();
        }
    }

    /// The nominal frame duration (seconds) from the file's frame rate and
    /// the speed; 0 when unknown.
    pub fn set_frame_duration(&mut self, dur: f64) {
        if dur > 0.0 && (dur - self.dur).abs() > 1e-6 {
            self.dur = dur;
        }
    }

    /// Forget every frame (seek, new file). The guard's level and reason
    /// stay for the file; `new_file` resets them too.
    pub unsafe fn reset(&mut self, gl: &glow::Context, now: f64, new_file: bool) {
        unsafe { self.drop_all(gl) };
        self.last_out = None;
        // a smaller ring asked for: every slot is free now
        unsafe { self.shrink_free(gl) };
        self.last_t = None;
        self.gaps.clear();
        self.segment_start = now;
        self.glide = Spring::default();
        if new_file {
            // (a card that could do none of it stutters no more in every
            // new file: it starts there, and tries again after a while)
            self.level = if self.level >= 3 { 3 } else { 0 };
            self.stay_down = false;
            self.last_trip_at = if self.level >= 3 { now } else { -100.0 };
            self.last_recover_at = -100.0;
            self.smooth = Spring::default();
            self.apply_params();
            let keep_budget = self.budget_ms;
            let reason = if self.level >= 3 { std::mem::take(&mut self.stats.reason) } else { String::new() };
            self.stats = LiveStats { reason, ..LiveStats::default() };
            self.budget_ms = keep_budget;
            self.events.clear();
            self.outs.clear();
            self.gpu.clear();
            self.arrivals.clear();
            self.cooldown_until = 0.0;
        }
    }

    unsafe fn drop_all(&mut self, gl: &glow::Context) {
        unsafe {
            for f in self.frames.drain(..) {
                if let Some(x) = f.fence {
                    gl.delete_sync(x);
                }
            }
            for j in self.jobs.drain(..) {
                if let Some(x) = j.fence {
                    gl.delete_sync(x);
                }
            }
        }
    }

    pub fn has_frames(&self) -> bool {
        !self.frames.is_empty()
    }

    /// A free slot for the next frame (the oldest unneeded one when full;
    /// a frame not yet shown that has to go counts as dropped).
    pub unsafe fn alloc_slot(&mut self, gl: &glow::Context, now: f64) -> usize {
        for s in 0..self.ring {
            if !self.frames.iter().any(|f| f.slot == s) {
                return s;
            }
        }
        let f = self.frames.pop_front().expect("ring full means frames");
        if f.t > self.last_t_out + 1e-4 {
            self.stats.dropped += 1;
            self.event(now, Ev::Dropped);
        }
        unsafe {
            if let Some(x) = f.fence {
                gl.delete_sync(x);
            }
        }
        unsafe { self.drop_jobs_with(gl, f.seq) };
        f.slot
    }

    unsafe fn drop_jobs_with(&mut self, gl: &glow::Context, seq: u64) {
        let mut kept = Vec::with_capacity(self.jobs.len());
        for j in self.jobs.drain(..) {
            if j.a == seq || j.b == seq {
                if let Some(x) = j.fence {
                    unsafe { gl.delete_sync(x) };
                }
            } else {
                kept.push(j);
            }
        }
        self.jobs = kept;
    }

    pub fn slot_fbo(&self, slot: usize) -> glow::Framebuffer {
        self.e.frames[slot].fbo
    }

    /// The caller rendered a frame into `slot`. `raw`: when it should be
    /// seen on the caller's clock (None for a still: paused, a redraw).
    pub unsafe fn push_frame(&mut self, gl: &glow::Context, slot: usize, raw: Option<f64>, pts: Option<f64>, now: f64) {
        self.arrivals.push_back(now);
        let t = match raw {
            Some(r) => self.place(r - self.shift, now),
            None => self.last_t_out,
        };
        // a still replaces what is shown: the newest frame is the picture
        if raw.is_none() {
            unsafe { self.drop_all(gl) };
            self.last_t = None;
        }
        // a still before this timed frame: one frame duration earlier
        if raw.is_some() {
            let d = if self.dur > 0.0 { self.dur } else { 1.0 / 24.0 };
            for f in self.frames.iter_mut().rev() {
                if !f.timed {
                    f.t = t - d;
                    f.timed = true;
                }
            }
        }
        self.seq += 1;
        let analyse = self.s.mode == 2 && self.level < 3 && self.e.has_programs();
        unsafe {
            let timed = self.clock != Clock::Wait;
            let q = self.spare.pop().unwrap_or_else(|| gl.create_query().unwrap());
            if timed {
                gl.begin_query(glow::TIME_ELAPSED, q);
            }
            if analyse {
                self.e.gray(gl, slot);
                if let Some(prev) = self.frames.back() {
                    self.e.frame_stats(gl, prev.slot, slot);
                }
            }
            if timed {
                gl.end_query(glow::TIME_ELAPSED);
            }
            if let Some(old) = self.push_query.replace(q) {
                self.spare.push(old);
            }
        }
        let fence = if self.frames.is_empty() || !analyse {
            None
        } else {
            unsafe {
                gl.memory_barrier(glow::BUFFER_UPDATE_BARRIER_BIT);
                gl.fence_sync(glow::SYNC_GPU_COMMANDS_COMPLETE, 0).ok()
            }
        };
        unsafe { Engine::release_units(gl) };
        self.frames.push_back(Frame {
            slot,
            seq: self.seq,
            pts,
            t,
            timed: raw.is_some(),
            fence,
            st: None,
            repeat: if self.frames.is_empty() { Some(false) } else { None },
            counted: false,
            analysed: analyse,
        });
    }

    /// Place a timed frame on the grid: the previous placed time plus a
    /// whole number of frame durations, pulled toward mpv's time by at most
    /// 0.5 ms a frame. A jump of more than half a frame starts a new grid.
    fn place(&mut self, raw: f64, now: f64) -> f64 {
        let t = match self.last_t {
            None => raw,
            Some(last) => {
                let gap = raw - last;
                if gap > 0.0 && gap < 1.0 {
                    self.gaps.push_back(gap);
                    if self.gaps.len() > 16 {
                        self.gaps.pop_front();
                    }
                }
                let d = if self.dur > 0.0 {
                    self.dur
                } else {
                    let mut g: Vec<f64> = self.gaps.iter().copied().collect();
                    g.sort_by(|a, b| a.partial_cmp(b).unwrap());
                    g.get(g.len() / 2).copied().unwrap_or(gap)
                };
                let k = (gap / d).round();
                if k < 1.0 || (gap - k * d).abs() > 0.5 * d || k > 8.0 {
                    raw
                } else {
                    if k > 1.0 && now - self.segment_start > 1.0 {
                        // mpv let frames go before they reached us
                        self.stats.dropped += (k - 1.0) as u64;
                        self.event(now, Ev::Dropped);
                    }
                    let pred = last + k * d;
                    pred + (raw - pred).clamp(-0.0005, 0.0005)
                }
            }
        };
        let off = (t - raw).abs() * 1000.0;
        if now - self.segment_start > 1.0 && off > self.stats.place_worst_ms {
            self.stats.place_worst_ms = off;
        }
        self.last_t = Some(t);
        t
    }

    /// Pause stops the clock (the picture glides to the nearest real
    /// frame); play shifts every held frame by the pause's length.
    pub fn set_paused(&mut self, paused: bool, now: f64) {
        match (paused, self.paused_since) {
            (true, None) => {
                self.paused_since = Some(now);
                self.t_frozen = self.last_t_out;
            }
            (false, Some(since)) => {
                self.shift += now - since;
                self.paused_since = None;
            }
            _ => {}
        }
    }

    /// Still moving on its own (the pause glide, the guard's crossfade).
    pub fn animating(&self) -> bool {
        let smooth_target = if self.level >= 2 { 1.0 } else { 0.0 };
        !self.smooth.settled(smooth_target) || !self.glide.settled(self.glide_goal)
    }

    /// Note frames mpv dropped (its own counter), for the guard.
    pub fn note_dropped(&mut self, n: u64, now: f64) {
        if n > 0 && now - self.segment_start > 1.0 {
            self.stats.dropped += n;
            self.event(now, Ev::Dropped);
        }
    }

    /// Read back what the GPU has finished: frame statistics (repeated
    /// drawings, cuts) and pair decisions.
    unsafe fn poll(&mut self, gl: &glow::Context) {
        unsafe {
            for i in 0..self.frames.len() {
                if let Some(x) = self.frames[i].fence {
                    if gl.get_sync_status(x) == glow::SIGNALED {
                        gl.delete_sync(x);
                        self.frames[i].fence = None;
                        let p = self.e.read_frame_stats(gl, self.frames[i].slot);
                        self.frames[i].st = Some((p.l0_mean(), p.block_max(), p.repeat_frame != 0, p.cut != 0));
                    }
                }
            }
            for j in self.jobs.iter_mut() {
                if let Some(x) = j.fence {
                    if gl.get_sync_status(x) == glow::SIGNALED {
                        gl.delete_sync(x);
                        j.fence = None;
                        j.st = Some(self.e.read_state(gl, j.res));
                    }
                }
            }
        }
        // repeated drawings: the GPU's absolute test, or the cadence rule
        // with both neighbours. A decision is made once, when the next
        // frame's statistics are in (the lookahead holds four or five
        // frames, so that is long before the pair is needed); until then
        // the frame counts as a drawing and no pair is planned past it.
        let n = self.frames.len();
        for i in 1..n {
            if self.frames[i].repeat.is_some() {
                continue;
            }
            let Some(cur) = self.frames[i].st else { continue };
            let Some(next) = self.frames.get(i + 1).and_then(|f| f.st) else { continue };
            let prev = self.frames[i - 1].st.map(|s| (s.0, s.1));
            let rep = !cur.3 && (cur.2 || repeat_by_cadence(prev, (cur.0, cur.1), Some((next.0, next.1))));
            self.frames[i].repeat = Some(rep);
        }
    }

    /// A frame that is (or, before its decision, looks like) a new drawing.
    fn looks_new(&self, i: usize) -> bool {
        match self.frames[i].repeat {
            Some(r) => !r,
            None => match self.frames[i].st {
                None => false,
                Some(cur) => {
                    let prev = if i > 0 { self.frames[i - 1].st.map(|s| (s.0, s.1)) } else { None };
                    cur.3 || !(cur.2 || repeat_by_cadence(prev, (cur.0, cur.1), None))
                }
            },
        }
    }

    fn anchor_after(&self, i: usize) -> Option<usize> {
        (i + 1..self.frames.len()).find(|&k| self.frames[k].repeat != Some(true))
    }

    /// The picture for one refresh, into `out` (the compositor's RGBA8
    /// video texture). `t_out` is when it will be seen (DisplayClock), on
    /// the same clock as the frame times; `missed` refreshes since the last
    /// call. Returns false when there is nothing to show yet or this
    /// refresh keeps the last picture (every second refresh).
    pub unsafe fn render(&mut self, gl: &glow::Context, now: f64, t_out: f64, period: f64, missed: u32, playing: bool, out: glow::Texture) -> bool {
        unsafe { self.render_to(gl, now, t_out, period, missed, playing, Place::Texture(out)) }
    }

    /// The same, to any place.
    pub unsafe fn render_to(&mut self, gl: &glow::Context, now: f64, t_out: f64, period: f64, missed: u32, playing: bool, out: Place) -> bool {
        let timed = self.clock != Clock::Wait;
        unsafe {
            self.refresh_n += 1;
            let render_start = std::time::Instant::now();
            if playing && missed > 0 && now - self.segment_start > 0.5 {
                if missed > 30 {
                    // a long gap (the window hidden, the system asleep): not
                    // a late picture, and nothing the engine did
                    self.last_gap_at = now;
                } else {
                    self.stats.late += missed as u64;
                    // the engine's doing only when its own work in the
                    // refresh before took a large part of the refresh;
                    // one guard event per late refresh, however long
                    if self.last_work_ms >= 0.5 * period * 1000.0 && now >= self.quiet_until {
                        self.stats.late_ours += missed as u64;
                        self.event(now, Ev::Late);
                    } else {
                        self.last_gap_at = now;
                    }
                }
            }
            let t = if self.paused_since.is_some() { self.t_frozen } else { t_out - self.shift };
            self.last_t_out = t;
            if self.ring > self.want_ring {
                self.shrink_free(gl);
            }
            // (the caller prepares the engine's buffers before mode 2)
            let engine = self.s.mode == 2 && self.level < 3 && self.e.has_flow();
            // Off: chosen, or the last step of the guard
            let whole = self.s.mode == 0 || self.level >= 3;
            if engine && self.frames.iter().any(|f| !f.analysed) {
                // switched on mid-play: the frames held get their luma and
                // statistics now (a few dispatches; the pairs follow)
                for i in 0..self.frames.len() {
                    if self.frames[i].analysed {
                        continue;
                    }
                    self.e.gray(gl, self.frames[i].slot);
                    if i > 0 {
                        let (a0, b0) = (self.frames[i - 1].slot, self.frames[i].slot);
                        self.e.frame_stats(gl, a0, b0);
                        gl.memory_barrier(glow::BUFFER_UPDATE_BARRIER_BIT);
                        if let Some(x) = self.frames[i].fence.take() {
                            gl.delete_sync(x);
                        }
                        self.frames[i].fence = gl.fence_sync(glow::SYNC_GPU_COMMANDS_COMPLETE, 0).ok();
                    }
                    self.frames[i].analysed = true;
                    self.frames[i].repeat = if i == 0 { Some(false) } else { None };
                }
            }
            if !engine {
                for j in self.jobs.drain(..) {
                    if let Some(x) = j.fence {
                        gl.delete_sync(x);
                    }
                }
            }
            self.poll(gl);
            let q0 = self.spare.pop().unwrap_or_else(|| gl.create_query().unwrap());
            if timed {
                gl.begin_query(glow::TIME_ELAPSED, q0);
            }
            let c0 = std::time::Instant::now();
            let mut c_work = c0;

            // the current drawing A (the last anchor at or before t) and the next one B
            let mut ai = None;
            for (k, f) in self.frames.iter().enumerate() {
                if f.t <= t + 1e-6 && f.repeat != Some(true) {
                    ai = Some(k);
                }
                if f.t > t + 1e-6 {
                    break;
                }
            }
            // frames before A are done with
            if let Some(a) = ai {
                for _ in 0..a {
                    if let Some(f) = self.frames.pop_front() {
                        if let Some(x) = f.fence {
                            gl.delete_sync(x);
                        }
                        self.drop_jobs_with(gl, f.seq);
                    }
                }
                ai = Some(0);
            } else if !self.frames.is_empty() {
                // nothing due yet (the first frame after a seek or a start
                // arrives a lookahead early): show it at once, held
                ai = Some(0);
            }
            for f in self.frames.iter_mut() {
                if f.t <= t && !f.counted {
                    f.counted = true;
                    if f.repeat == Some(true) {
                        self.stats.repeats += 1;
                    }
                }
            }
            let bi = ai.and_then(|a| self.anchor_after(a));

            // pairs: (A, B), then (B, C) and (C, D) while results are free
            let mut want: Vec<(usize, usize)> = Vec::new();
            if let (Some(a), Some(b)) = (ai, bi) {
                want.push((a, b));
                let mut x = b;
                while want.len() < RESULTS {
                    let Some(y) = self.anchor_after(x) else { break };
                    // the frames between must be decided; the pair's own end
                    // may still wait for its next frame, if the one-sided
                    // check (the GPU's test, or the cadence rule against the
                    // previous pair only) already says it is a new drawing
                    if (x + 1..y).any(|k| self.frames[k].repeat.is_none()) || !self.looks_new(y) {
                        break;
                    }
                    want.push((x, y));
                    x = y;
                }
            }
            let want_seq: Vec<(u64, u64)> = want.iter().map(|&(a, b)| (self.frames[a].seq, self.frames[b].seq)).collect();
            // pairs that no longer fit the drawings (a decision changed) go
            let mut kept = Vec::new();
            for j in self.jobs.drain(..) {
                if want_seq.contains(&(j.a, j.b)) {
                    kept.push(j);
                } else {
                    if j.started && !j.done {
                        self.stats.replans += 1;
                    }
                    if let Some(x) = j.fence {
                        gl.delete_sync(x);
                    }
                }
            }
            self.jobs = kept;
            let active = engine && (self.level < 2 || !self.smooth.settled(1.0));
            if active {
                for &(a, b) in &want_seq {
                    if !self.jobs.iter().any(|j| j.a == a && j.b == b) {
                        let used: Vec<usize> = self.jobs.iter().map(|j| j.res).collect();
                        if let Some(res) = (0..RESULTS).find(|r| !used.contains(r)) {
                            self.jobs.push(Job { a, b, res, next: 0, started: false, done: false, fence: None, st: None, late_counted: false });
                        }
                    }
                }
                // in the order they are needed
                self.jobs.sort_by(|x, y| x.a.cmp(&y.a));
                c_work = std::time::Instant::now();
                self.work(gl, t, period, now);
            }

            // ---- the picture ----
            // the work and the picture are measured apart (debug split)
            let c_pic = std::time::Instant::now();
            let q_out = self.spare.pop().unwrap_or_else(|| gl.create_query().unwrap());
            if timed {
                gl.end_query(glow::TIME_ELAPSED);
                gl.begin_query(glow::TIME_ELAPSED, q_out);
            }
            if let Some(old) = self.out_query.replace(q_out) {
                self.spare.push(old);
            }
            let every = self.s.every.max(1) as u64;
            let show = self.refresh_n % every == 0 || self.paused_since.is_some();
            // (after a still, or a stall, the springs go on from where they
            // stood: they do not arrive in one refresh)
            let dt = period * missed.min(3) as f64 + period;
            let smooth_target = if self.level >= 2 { 1.0 } else { 0.0 };
            self.smooth.step(smooth_target, 2.0 * std::f64::consts::PI * 1.2, dt);
            // the smoothness setting eases every refresh, drawn or not
            let keep_target = match self.s.smoothness {
                1 => 0.65,
                2 => 0.35,
                _ => 1.0,
            };
            self.keep.step(keep_target, 2.0 * std::f64::consts::PI * 2.0, dt);
            let mut drew = false;
            if show {
                if let Some(a) = ai {
                    let (s0, ta, aseq) = (self.frames[a].slot, self.frames[a].t, self.frames[a].seq);
                    let (s1, tb, bseq) = match bi {
                        Some(b) => (self.frames[b].slot, self.frames[b].t, Some(self.frames[b].seq)),
                        None => (s0, ta + 1.0, None),
                    };
                    let span = (tb - ta).max(1e-6);
                    let u = ((t - ta) / span).clamp(0.0, 1.0);
                    // pause: glide to the nearest real frame, and back on play
                    let g_target = if self.paused_since.is_some() { u.round() - u } else { 0.0 };
                    self.glide_goal = g_target;
                    self.glide.step(g_target, 2.0 * std::f64::consts::PI * 2.5, dt);
                    // there, for the eye: exactly there, or its last trace makes a
                    // new picture of every refresh for seconds more
                    if self.paused_since.is_some() && self.glide.settled(g_target) {
                        self.glide = Spring { x: g_target, v: 0.0 };
                    }
                    let ud = (u + self.glide.x).clamp(0.0, 1.0);
                    // the real frame a pause settles on (for the caller's resync)
                    // (Off shows A until B's time, so a pause keeps A)
                    let near = if u.round() >= 1.0 && !whole { bi.unwrap_or(a) } else { a };
                    self.shown_pts = self.frames[near].pts;
                    self.shown_seq = self.frames[near].seq;
                    // smoothness: pull toward the nearest real frame
                    let keep = self.keep.x.clamp(0.0, 1.0);
                    let r = ud.round();
                    let ue = r + (ud - r) * keep;
                    // Smooth motion's weight of B for the refresh [t, t + every * period]
                    let w = (period * every as f64 / span).min(1.0);
                    let t_os = if whole {
                        // Off: each frame whole, at its time
                        0.0
                    } else if self.paused_since.is_some() {
                        ud.round()
                    } else {
                        ((ud + w - 1.0) / w).clamp(0.0, 1.0)
                    };
                    let job = bseq.and_then(|bs| self.jobs.iter_mut().find(|j| j.a == aseq && j.b == bs));
                    let (res, kind) = match job {
                        Some(j) if j.done => {
                            let held = j.st.map(|p| p.cut != 0 || p.repeat_frame != 0 || (self.s.hold_unsure && p.fallback > 0.5)).unwrap_or(false);
                            if j.st.map(|p| p.cut != 0).unwrap_or(false) && !j.late_counted {
                                j.late_counted = true;
                                self.stats.cuts += 1;
                            }
                            (Some(j.res), if held { Kind::Held } else { Kind::Made })
                        }
                        Some(j) => {
                            if playing && !j.late_counted && now - self.segment_start > 0.5 {
                                j.late_counted = true;
                                self.stats.flow_late += 1;
                                // after a stall elsewhere the slices could not run
                                if now - self.last_gap_at > 0.5 && now >= self.quiet_until {
                                    // (fields, not self.event: a job is borrowed here)
                                    self.events.push_back((now, Ev::FlowLate));
                                    self.last_event_at = now;
                                }
                            }
                            (None, Kind::Smooth)
                        }
                        None => (None, if bi.is_none() { Kind::Held } else { Kind::Smooth }),
                    };
                    let o = Out8 {
                        t: ue as f32,
                        t_os: t_os as f32,
                        smooth_mix: if res.is_some() { self.smooth.x as f32 } else { 1.0 },
                        hold_unsure: self.s.hold_unsure,
                        plain: res.is_none() || bi.is_none(),
                    };
                    // the same picture as the texture already holds (a
                    // frame shown for several refreshes, a paused still) is
                    // not drawn again (no GPU work for a
                    // picture that does not change)
                    let plain = o.plain || res.is_none() || o.smooth_mix >= 0.999;
                    let key = if plain {
                        OutKey {
                            a: aseq,
                            b: if o.t_os > 0.0 { bseq } else { None },
                            res: None,
                            t: 0,
                            t_os: o.t_os.to_bits(),
                            mix: 0,
                            hold: false,
                            out,
                        }
                    } else {
                        OutKey {
                            a: aseq,
                            b: bseq,
                            res,
                            t: o.t.to_bits(),
                            t_os: o.t_os.to_bits(),
                            mix: o.smooth_mix.to_bits(),
                            hold: o.hold_unsure,
                            out,
                        }
                    };
                    if self.last_out != Some(key) {
                        match out {
                            Place::Texture(t) => self.e.output8(gl, s0, s1, res, &o, t),
                            Place::Drawn(fbo, rect) => self.e.output_drawn(gl, s0, s1, res, &o, fbo, rect),
                        }
                        self.last_out = Some(key);
                        drew = true;
                        self.stats.drawn += 1;
                    }
                    let kind = if res.is_some() && self.smooth.x > 0.5 { Kind::Smooth } else { kind };
                    if playing {
                        self.stats.outputs += 1;
                        match kind {
                            Kind::Made => self.stats.made += 1,
                            Kind::Held => self.stats.held += 1,
                            Kind::Smooth => self.stats.smooth += 1,
                        }
                        self.outs.push_back((now, kind));
                    }
                }
            }
            if timed {
                gl.end_query(glow::TIME_ELAPSED);
            }
            let c_end = std::time::Instant::now();
            if self.debug && (c_end - c0).as_secs_f64() > 0.0012 {
                eprintln!(
                    "live cpu {:.2} ms: plan {:.2} work {:.2} (planned {:.2}) picture {:.2}",
                    (c_end - c0).as_secs_f64() * 1e3,
                    (c_work - c0).as_secs_f64() * 1e3,
                    (c_pic - c_work).as_secs_f64() * 1e3,
                    self.last_spent,
                    (c_end - c_pic).as_secs_f64() * 1e3
                );
            }
            if timed {
                self.queries.push_back((q0, self.push_query.take(), std::mem::take(&mut self.burst), self.out_query.take()));
            } else {
                self.spare.extend([Some(q0), self.push_query.take(), self.out_query.take()].into_iter().flatten());
            }
            self.read_queries(gl, now);
            if playing && self.paused_since.is_none() && self.s.mode > 0 {
                self.guard(now, period);
            }
            self.update_stats(now, period);
            Engine::release_units(gl);
            self.last_work_ms = render_start.elapsed().as_secs_f64() * 1000.0;
            drew
        }
    }

    /// Run pair steps within this refresh's allowance: enough that every
    /// pair is ready one refresh before it is needed, at least a minimum
    /// slice so work starts early, at most a cap unless a pair is late.
    unsafe fn work(&mut self, gl: &glow::Context, t: f64, period: f64, now: f64) {
        unsafe {
            if self.jobs.is_empty() {
                return;
            }
            if !self.calibrated {
                // first pair after a (re)start: run it whole, timing every
                // step once (one short stall), to plan the slices
                if let Some(j) = self.jobs.iter().position(|j| !j.done) {
                    self.calibrate(gl, j);
                    // a planned, one-off burst: its refresh and the next
                    // ones are not counted as the engine's lateness
                    self.quiet_until = now + 0.3;
                }
                return;
            }
            let mut allow = MIN_SLICE_MS;
            let mut late = false;
            let mut cum = 0.0;
            let scale = self.cost_scale;
            for j in self.jobs.iter().filter(|j| !j.done) {
                let rem: f64 = self.costs[j.next..].iter().sum::<f64>() * scale;
                cum += rem;
                let need_at = self.frames.iter().find(|f| f.seq == j.a).map(|f| f.t).unwrap_or(t);
                let left = ((need_at - t) / period).floor() - 1.0;
                if left < 1.0 {
                    late = true;
                    allow = allow.max(cum);
                } else {
                    allow = allow.max(cum / left);
                }
            }
            if late {
                self.stats.rushed += 1;
            }
            let cap = if late { self.slice_caps.1 } else { self.slice_caps.0 };
            let allow = allow.min(cap);
            if self.debug {
                let js: Vec<String> = self
                    .jobs
                    .iter()
                    .map(|j| {
                        let need = self.frames.iter().find(|f| f.seq == j.a).map(|f| (f.t - t) * 1000.0).unwrap_or(-999.0);
                        format!("{}-{}:{}/{}@{:+.0}ms{}", j.a, j.b, j.next, self.steps.len(), need, if j.done { "✓" } else { "" })
                    })
                    .collect();
                eprintln!("live t={:.3} allow={allow:.2} late={late} frames={} jobs [{}]", t, self.frames.len(), js.join(" "));
            }
            let mut spent = 0.0;
            let mut ji = 0;
            let wall = std::time::Instant::now();
            while ji < self.jobs.len() && spent < allow {
                if self.jobs[ji].done {
                    ji += 1;
                    continue;
                }
                let (a, b, res) = (self.jobs[ji].a, self.jobs[ji].b, self.jobs[ji].res);
                let sa = self.frames.iter().find(|f| f.seq == a).map(|f| f.slot);
                let sb = self.frames.iter().find(|f| f.seq == b).map(|f| f.slot);
                let (Some(sa), Some(sb)) = (sa, sb) else {
                    ji += 1;
                    continue;
                };
                if !self.jobs[ji].started {
                    self.e.begin_pair(gl, sa, sb, res);
                    self.jobs[ji].started = true;
                } else {
                    // another pair may have run since: point the engine back
                    self.e.select_pair(sa, sb, res);
                }
                while self.jobs[ji].next < self.steps.len() && spent < allow {
                    let k = self.jobs[ji].next;
                    self.e.run(gl, self.steps[k]);
                    spent += self.costs[k] * self.cost_scale;
                    self.jobs[ji].next += 1;
                }
                if self.jobs[ji].next >= self.steps.len() {
                    self.jobs[ji].done = true;
                    gl.memory_barrier(glow::BUFFER_UPDATE_BARRIER_BIT);
                    self.jobs[ji].fence = gl.fence_sync(glow::SYNC_GPU_COMMANDS_COMPLETE, 0).ok();
                    ji += 1;
                }
            }
            // learn the real cost: wall time of the slice against its plan
            let real = wall.elapsed().as_secs_f64() * 1000.0;
            if spent > 0.05 {
                let r = (real / (spent / self.cost_scale)).clamp(0.5, 20.0);
                self.cost_scale = (0.85 * self.cost_scale + 0.15 * r).clamp(0.5, 20.0);
            }
            self.slices.push_back((now, real));
            self.last_spent = spent;

        }
    }

    unsafe fn calibrate(&mut self, gl: &glow::Context, ji: usize) {
        unsafe {
            let (a, b, res) = (self.jobs[ji].a, self.jobs[ji].b, self.jobs[ji].res);
            let sa = self.frames.iter().find(|f| f.seq == a).map(|f| f.slot);
            let sb = self.frames.iter().find(|f| f.seq == b).map(|f| f.slot);
            let (Some(sa), Some(sb)) = (sa, sb) else { return };
            // a first run, unmeasured: the driver compiles each program at
            // its first dispatch, which is not the step's cost
            self.e.begin_pair(gl, sa, sb, res);
            for st in self.steps.clone() {
                self.e.run(gl, st);
            }
            gl.finish();
            self.measure_steps(gl, sa, sb, res);
            self.burst = true;
            if self.level == 0 {
                self.step_costs = self.steps.iter().copied().zip(self.costs.iter().copied()).collect();
            }
            let j = &mut self.jobs[ji];
            j.started = true;
            j.next = self.steps.len();
            j.done = true;
            j.fence = gl.fence_sync(glow::SYNC_GPU_COMMANDS_COMPLETE, 0).ok();
        }
    }

    /// Time every step of one pair (GPU timestamps and the CPU's submit
    /// time) into `costs`; the programs must have run once before.
    unsafe fn measure_steps(&mut self, gl: &glow::Context, sa: usize, sb: usize, res: usize) {
        unsafe {
            self.e.begin_pair(gl, sa, sb, res);
            if self.clock != Clock::Stamps {
                for (k, st) in self.steps.clone().into_iter().enumerate() {
                    let q = (self.clock == Clock::Elapsed).then(|| gl.create_query().ok()).flatten();
                    if q.is_none() {
                        gl.finish();
                    }
                    let c = std::time::Instant::now();
                    if let Some(q) = q {
                        gl.begin_query(glow::TIME_ELAPSED, q);
                    }
                    self.e.run(gl, st);
                    let mut ns: u64 = 0;
                    let cpu = if let Some(q) = q {
                        gl.end_query(glow::TIME_ELAPSED);
                        let cpu = c.elapsed().as_secs_f64() * 1000.0;
                        gl.get_query_parameter_u64_with_offset(q, glow::QUERY_RESULT, &mut ns as *mut u64 as usize);
                        gl.delete_query(q);
                        cpu
                    } else {
                        gl.finish();
                        c.elapsed().as_secs_f64() * 1000.0
                    };
                    self.costs[k] = step_cost(if believable(ns) { ns as f64 / 1e6 } else { 0.0 }, cpu);
                }
                self.calibrated = true;
                return;
            }
            let mut qs = Vec::with_capacity(self.steps.len() + 1);
            for _ in 0..=self.steps.len() {
                qs.push(gl.create_query().unwrap());
            }
            gl.query_counter(qs[0], glow::TIMESTAMP);
            let mut cpu = Vec::with_capacity(self.steps.len());
            for (k, st) in self.steps.clone().into_iter().enumerate() {
                let c = std::time::Instant::now();
                self.e.run(gl, st);
                gl.query_counter(qs[k + 1], glow::TIMESTAMP);
                cpu.push(c.elapsed().as_secs_f64() * 1000.0);
            }
            let mut stamps = Vec::with_capacity(qs.len());
            for q in &qs {
                let mut v: u64 = 0;
                gl.get_query_parameter_u64_with_offset(*q, glow::QUERY_RESULT, &mut v as *mut u64 as usize);
                stamps.push(v);
            }
            for q in qs {
                gl.delete_query(q);
            }
            for k in 0..self.steps.len() {
                let gpu = stamps[k + 1].saturating_sub(stamps[k]) as f64 / 1e6;
                self.costs[k] = step_cost(gpu, cpu[k]);
            }
            self.calibrated = true;
        }
    }

    /// Total planned GPU ms of one pair (for reports).
    pub fn pair_ms(&self) -> f64 {
        self.costs.iter().sum::<f64>() / 1.15
    }

    /// GPU time of earlier refreshes whose results are in (never waits).
    unsafe fn read_queries(&mut self, gl: &glow::Context, now: f64) {
        unsafe {
            let es = self.clock == Clock::Elapsed;
            let disjoint = es && !self.queries.is_empty() && gl.get_parameter_i32(GPU_DISJOINT) != 0;
            while let Some(&(q, qp, burst, qo)) = self.queries.front() {
                let ready = |x: glow::Query| gl.get_query_parameter_u32(x, glow::QUERY_RESULT_AVAILABLE) != 0;
                if self.queries.len() < 8 && !(ready(q) && qp.is_none_or(ready) && qo.is_none_or(ready)) {
                    break;
                }
                self.queries.pop_front();
                let mut ns: u64 = 0;
                let mut parts = [0u64; 3];
                for (i, x) in [Some(q), qo, qp].into_iter().enumerate() {
                    let Some(x) = x else { continue };
                    let mut v: u64 = 0;
                    gl.get_query_parameter_u64_with_offset(x, glow::QUERY_RESULT, &mut v as *mut u64 as usize);
                    ns += v;
                    parts[i] = v;
                    self.spare.push(x);
                }
                if es && (disjoint || !believable(ns)) {
                    continue;
                }
                let ms = ns as f64 / 1e6;
                if ms > 1.5 && self.debug {
                    eprintln!(
                        "live gpu {ms:.2} ms: work {:.2} + picture {:.2} + frame push {:.2}",
                        parts[0] as f64 / 1e6,
                        parts[1] as f64 / 1e6,
                        parts[2] as f64 / 1e6
                    );
                }
                // a calibration burst is planned, once per start or level:
                // not a sign the steady work is over budget
                if !burst {
                    self.gpu.push_back((now, ms));
                    if now - self.segment_start > 1.0 && ms > self.stats.gpu_ms_worst {
                        self.stats.gpu_ms_worst = ms;
                    }
                }
            }
        }
    }

    fn event(&mut self, now: f64, e: Ev) {
        self.events.push_back((now, e));
        self.last_event_at = now;
    }

    fn guard(&mut self, now: f64, period: f64) {
        while self.events.front().is_some_and(|e| now - e.0 > 2.0) {
            self.events.pop_front();
        }
        // (a card that draws a handful of pictures a second has no thirty
        // times to go by: then only when it is far over)
        let over = self.stats.gpu_ms_p95 > self.budget_ms && self.gpu.len() >= 30
            || self.stats.gpu_ms_p95 > 2.0 * self.budget_ms && self.gpu.len() >= 4;
        self.over_budget_since = if over { self.over_budget_since.or(Some(now)) } else { None };
        if now < self.cooldown_until || now - self.segment_start < 1.0 {
            // what happened during the step's own crossfade does not count
            self.events.clear();
            return;
        }
        // back up one step after 10 clean seconds with room on the card
        // (the crossfade glides it back); a trip soon after keeps it down
        if self.level > 0
            && !self.stay_down
            && now - self.last_trip_at.max(self.last_event_at) > self.up_after
            && self.over_budget_since.is_none()
            && self.stats.gpu_ms_p95 < 0.6 * self.budget_ms
        {
            // (it held for a minute since the last time up: a new count)
            if now - self.last_recover_at > 60.0 && self.last_trip_at - self.last_recover_at > 60.0 {
                self.up_after = UP_AFTER_S;
            }
            self.level = up(self.level, self.s.mode);
            self.stats.recoveries += 1;
            self.last_recover_at = now;
            self.cooldown_until = now + 2.0;
            if self.level == 0 {
                self.stats.reason.clear();
            }
            self.apply_params();
            return;
        }
        if self.level >= 3 {
            return;
        }
        let count = |k: Ev| self.events.iter().filter(|e| e.1 == k).count();
        // Off wholly (judder) only for a card that is itself too slow for
        // the blend, for two whole seconds. Late and dropped frames come
        // from the processor, the disk or another program as well, and the
        // blend costs next to nothing (review, 22 Dec: two dropped frames
        // switched it off on a fast card doing nothing).
        let off = down(self.level, self.s.mode) >= 3;
        if off && !self.s.may_stop {
            return;
        }
        let why = if off {
            self.over_budget_since.is_some_and(|s| now - s >= 2.0).then(|| format!("over budget {:.2} ms", self.stats.gpu_ms_p95))
        } else if count(Ev::Late) >= 3 {
            Some("frames late".to_string())
        } else if count(Ev::Dropped) >= 2 {
            Some("frames dropped".to_string())
        } else if count(Ev::FlowLate) >= 3 {
            Some("flow late".to_string())
        } else if self.over_budget_since.is_some_and(|s| now - s >= 2.0) {
            // two whole seconds over: a burst is not a trend
            Some(format!("over budget {:.2} ms", self.stats.gpu_ms_p95))
        } else if self.outs.len() >= 10
            && now - self.outs.front().map(|o| o.0).unwrap_or(now) > 1.5
            && self.stats.out_fps < 0.9 * (1.0 / (period * self.s.every.max(1) as f64))
            && count(Ev::Late) >= 1
        {
            Some(format!("{:.1} fps out", self.stats.out_fps))
        } else {
            None
        };
        if let Some(w) = why {
            if now - self.last_recover_at < 10.0 {
                // (off wholly: tried again, later each time)
                self.stay_down = !off;
                self.up_after = (self.up_after * 2.0).min(600.0);
            }
            self.level = down(self.level, self.s.mode);
            self.stats.fallbacks += 1;
            self.stats.reason = w;
            self.last_trip_at = now;
            self.cooldown_until = now + 2.0;
            self.over_budget_since = None;
            self.events.clear();
            self.apply_params();
        }
    }

    fn update_stats(&mut self, now: f64, period: f64) {
        while self.outs.front().is_some_and(|o| now - o.0 > 1.0) {
            self.outs.pop_front();
        }
        while self.gpu.front().is_some_and(|g| now - g.0 > 1.0) {
            self.gpu.pop_front();
        }
        while self.arrivals.front().is_some_and(|a| now - *a > 1.0) {
            self.arrivals.pop_front();
        }
        let n = self.outs.len() as f64;
        let span = self.outs.front().map(|o| (now - o.0).max(period)).unwrap_or(1.0);
        self.stats.out_fps = if n >= 2.0 { (n - 1.0) / span } else { 0.0 };
        self.stats.expected_fps = 1.0 / (period * self.s.every.max(1) as f64);
        self.stats.src_fps = self.arrivals.len() as f64;
        let share = |k: Kind| if n > 0.0 { self.outs.iter().filter(|o| o.1 == k).count() as f64 / n } else { 0.0 };
        self.stats.share_made = share(Kind::Made);
        self.stats.share_held = share(Kind::Held);
        self.stats.share_smooth = share(Kind::Smooth);
        while self.slices.front().is_some_and(|x| now - x.0 > 1.0) {
            self.slices.pop_front();
        }
        let mut sl: Vec<f64> = self.slices.iter().map(|x| x.1).collect();
        sl.sort_by(|a, b| a.partial_cmp(b).unwrap());
        self.stats.slice_p95 = sl.get(((sl.len() as f64) * 0.95) as usize).or(sl.last()).copied().unwrap_or(0.0);
        self.stats.slice_max = sl.last().copied().unwrap_or(0.0);
        let mut g: Vec<f64> = self.gpu.iter().map(|x| x.1).collect();
        g.sort_by(|a, b| a.partial_cmp(b).unwrap());
        self.stats.gpu_ms = if g.is_empty() { 0.0 } else { g.iter().sum::<f64>() / g.len() as f64 };
        self.stats.gpu_ms_p95 = g.get(((g.len() as f64) * 0.95) as usize).or(g.last()).copied().unwrap_or(0.0);
        self.stats.gpu_ms_max = g.last().copied().unwrap_or(0.0);
        self.stats.level = self.level;
        self.stats.ring_len = self.frames.len();
        let t = self.last_t_out;
        self.stats.newest_ms = self.frames.back().map(|f| (f.t - t) * 1000.0).unwrap_or(0.0);
        self.stats.oldest_ms = self.frames.front().map(|f| (f.t - t) * 1000.0).unwrap_or(0.0);
        self.stats.pending_stats = self.frames.iter().filter(|f| f.fence.is_some()).count();
        self.stats.shift_s = self.shift;
        self.stats.paused = self.paused_since.is_some();
        self.stats.t_s = t;
    }

    /// The media time of the real frame the picture shows or settles on
    /// (paused), when known.
    pub fn shown_pts(&self) -> Option<f64> {
        self.shown_pts
    }

    /// Where to put mpv, paused, so its frame is the one shown (round 6
    /// review 7). Labels come from mpv's time notifications, which race
    /// the renders: in a run they can sit a frame late or early. mpv,
    /// paused, is on the newest frame it gave (`mpv_pos`, exact), so the
    /// newest labelled frame's error is measured there (one `frame` per
    /// unlabelled frame after it) and taken off the shown frame's label.
    /// An error over a frame and a half means something else: the label.
    pub fn still_target(&self, mpv_pos: f64, frame: f64) -> Option<(f64, f64)> {
        let shown = self.shown_pts?;
        let i = self.frames.iter().position(|f| f.seq == self.shown_seq)?;
        let (j, label) = self.frames.iter().enumerate().rev().find_map(|(j, f)| f.pts.map(|p| (j, p)))?;
        if j < i || frame <= 0.0 {
            return Some((shown, 0.0));
        }
        let after = (self.frames.len() - 1 - j) as f64;
        let err = label + after * frame - mpv_pos;
        if err.abs() > 1.5 * frame {
            return Some((shown, err));
        }
        // whole frames only (the labels are frame times)
        let fix = (err / frame).round() * frame;
        Some((shown - fix, err))
    }

    /// Step the guard back up to the engine (the viewer chose it again).
    pub fn rearm(&mut self) {
        self.level = 0;
        self.stay_down = false;
        self.up_after = UP_AFTER_S;
        self.stats.reason.clear();
        self.events.clear();
        self.apply_params();
    }

    pub unsafe fn destroy(mut self, gl: &glow::Context) {
        unsafe {
            self.drop_all(gl);
            for (a, b, _, c) in self.queries.drain(..) {
                gl.delete_query(a);
                for x in [b, c].into_iter().flatten() {
                    gl.delete_query(x);
                }
            }
            for q in self.spare.drain(..).chain(self.push_query.take()) {
                gl.delete_query(q);
            }
            if let Some(w) = self.warming.take() {
                w.destroy(gl);
            }
            self.drop_trial(gl);
            self.e.destroy(gl);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_guards_steps() {
        assert_eq!([0, 1, 2, 3].map(|l| down(l, 2)), [1, 2, 3, 3]);
        assert_eq!([0, 1, 2, 3].map(|l| up(l, 2)), [0, 0, 1, 2]);
        // (Smooth motion chosen by itself, also after the engine had stepped)
        assert_eq!([0, 1, 2, 3].map(|l| down(l, 1)), [3; 4]);
        assert_eq!(up(3, 1), 0);
    }

    /// Any step holds: small ones add up to a long one, and a refresh after
    /// minutes of a still picture settles it at once.
    #[test]
    fn a_spring_holds_after_a_long_still() {
        let omega = 2.0 * std::f64::consts::PI * 2.5;
        let (mut small, mut long) = (Spring::default(), Spring::default());
        for _ in 0..33 {
            small.step(0.4, omega, 0.2 / 33.0);
        }
        long.step(0.4, omega, 0.2);
        assert!((small.x - long.x).abs() < 1e-9 && (small.v - long.v).abs() < 1e-9);
        assert!(small.x > 0.2 && small.x < 0.4);
        for dt in [0.5, 8.5, 600.0] {
            let mut s = Spring { x: 0.3, v: 1.0 };
            s.step(-0.4, omega, dt);
            assert!(s.x.abs() < 1.0);
            s.step(-0.4, omega, 0.5);
            assert!(s.settled(-0.4), "after {dt}: {} {}", s.x, s.v);
        }
    }
}
