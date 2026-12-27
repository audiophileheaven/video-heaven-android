// SPDX-License-Identifier: GPL-3.0-or-later
//! The real-time side: the render function never allocates,
//! locks, logs or blocks. It reads a wait-free single-producer ring
//! (`rtrb`), converts samples with `pcm::render`, and only bumps atomics.
//! The control thread turns those counters into console events.

use std::any::Any;
use std::sync::atomic::{AtomicBool, AtomicI32, AtomicU8, AtomicU32, AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, OnceLock};

use crate::pcm::{OutFormat, render};
use crate::volume::{GLIDE_OMEGA, SoftVolume};

/// What an app that has more than this driver hangs into the rendering: effects on the sound, and the level on its other outputs.
/// The renderer asks in the real-time thread, except for [`App::effect`]: no allocation, no lock, no waiting there.
pub trait App: Any + Send + Sync {
    /// What it does to the sound itself, for one renderer: asked once, when that is made.
    fn effect(&self) -> Option<Box<dyn Effect>> {
        None
    }
    /// The sound does not go to our USB driver: the level our gain glides to there, in dB (0: it stands aside).
    fn level_elsewhere(&self, _volume: &SoftVolume) -> f64 {
        0.0
    }
    /// Something else than our gain silences it now: a gentle start waits.
    fn silent(&self, _volume: &SoftVolume) -> bool {
        false
    }
}

/// Something done to the sound, frame by frame, before the fade and the volume. All of it in the real-time thread.
pub trait Effect: Send {
    fn set_rate(&mut self, rate: u32);
    fn set_channels(&mut self, channels: usize);
    /// A block begins: what was set meanwhile counts from here on.
    fn update(&mut self);
    /// Nothing is heard now: whatever still glides is there at once.
    fn snap(&mut self);
    /// It changes nothing now, and the samples go past it.
    fn idle(&self) -> bool;
    /// One frame (its first [`EFFECT_CHANNELS`]), on the scale of the 32-bit samples.
    fn process(&mut self, frame: &mut [f64]);
    /// These samples go out, everything done to them (for a meter); not for raw DSD.
    fn saw(&mut self, _samples: &[i32], _channels: usize) {}
    /// Always `block.run(self)`. (So the loop over the frames is built for this very effect and calls it directly, not through a
    /// pointer once a frame.)
    fn drive(&mut self, block: Block<'_>) -> usize;
}

/// The frames of one call, on their way through an [`Effect`].
pub struct Block<'a> {
    renderer: &'a mut Renderer,
    out: &'a mut [u8],
    frames: usize,
}

impl Block<'_> {
    pub fn run<E: Effect>(self, effect: &mut E) -> usize {
        self.renderer.through(effect, self.out, self.frames)
    }
}

/// For a renderer without one.
struct Nothing;

impl Effect for Nothing {
    fn set_rate(&mut self, _rate: u32) {}
    fn set_channels(&mut self, _channels: usize) {}
    fn update(&mut self) {}
    fn snap(&mut self) {}
    #[inline]
    fn idle(&self) -> bool {
        true
    }
    #[inline]
    fn process(&mut self, _frame: &mut [f64]) {}
    fn drive(&mut self, block: Block<'_>) -> usize {
        block.run(self)
    }
}

/// An [`Effect`] gets so many channels at most; the others go past it.
pub const EFFECT_CHANNELS: usize = 8;

/// Counters and flags shared between the render thread and the control
/// thread. Only atomics: no locks.
#[derive(Default)]
pub struct RtShared {
    /// Frames of real audio rendered (silence not counted). Survives reopens.
    pub audio_frames: AtomicU64,
    /// Frames the output holds that are not heard yet, as it says when it opens (our USB driver's queued
    /// transfers; 0 where it does not say): the moment heard is this far behind `audio_frames`.
    pub out_delay_frames: AtomicU64,
    /// Frames the device asked for at its last call: what it may take while a jump is being made.
    pub take_frames: AtomicU32,
    /// Frames of silence rendered (start, underruns, after the end).
    pub silence_frames: AtomicU64,
    /// Render calls that ran short of audio while the stream had not ended.
    pub underruns: AtomicU64,
    pub callbacks: AtomicU64,
    /// Set by the producer: no more samples will come in this run.
    pub eos: AtomicBool,
    /// Set by the renderer: `eos` was set and the ring is empty.
    pub drained: AtomicBool,
    /// Set by the output when it is lost: a code of its own; 0 = none.
    pub error: AtomicI32,
    /// Fade request from the control thread: `FADE_OUT` (then hold) or
    /// `FADE_IN` (from hold). The renderer takes it on its next call.
    pub fade_req: AtomicU8,
    /// The renderer is holding: it writes silence and leaves the ring
    /// untouched, so nothing is lost while paused or moving devices.
    pub held: AtomicBool,
    /// A slow fade's length (ms), set before `FADE_SLOW`.
    pub slow_fade_ms: AtomicU32,
    /// While a slow fade goes down: the frames left to silence; 0 otherwise.
    pub slow_fade_left: AtomicU64,
    /// A slow fade, down or back up, changes the samples now.
    pub slow_fading: AtomicBool,
    /// The control thread asked for a slow fade and has not yet seen it end.
    pub slow_fade_asked: AtomicBool,
    /// Our software volume (one for the whole app, kept across songs).
    pub volume: Arc<SoftVolume>,
    /// The output is our USB driver: our software volume always applies there.
    pub on_usb: AtomicBool,
    /// The word length the open output keeps of a sample, as it told the renderer (`set_valid_bits`): 24 for a DAC with 24 of 32 bits.
    pub word_bits: AtomicU32,
    /// What an app hangs in ([`App`]), if it has more than this driver.
    pub app: OnceLock<Box<dyn App>>,
    /// Where an app changed the samples before they came here: marks
    /// keyed to output frames, from the control thread.
    pub marks: MarkQueue,
    /// The renderer is dithering changed samples now (kept here so a
    /// new renderer after a reopen goes on in the same state).
    pub mixing: AtomicBool,
    /// Whose samples it renders now (`SongKind::code`): kept over a reopen, as `mixing` is.
    pub song: AtomicU8,
    /// A jump on the same stream: frames the renderer drops
    /// from the ring at its next call, before anything else (the old
    /// track's unplayed audio and the part of the jump's block already
    /// heard as the old track). Low 48 bits: frames; high bits: how many
    /// jumps added to it. Jumps stack: each adds its own count, and the
    /// renderer takes the sum at once (`swap`). (Written over instead,
    /// a second skip while paused, without a renderer call between, would
    /// play the skipped track and bring every later mark too early.)
    pub discard: AtomicU64,
    /// Jumps begun whose drop the renderer has not taken yet. While any is
    /// open, the marks from mark number `jump_from` (the newest jump's block)
    /// wait for the drop: they belong to the block, not to the old frames,
    /// and the drop takes away only the marks before them (or a
    /// raised track after a skip would go out undithered). A count, not a flag: the renderer never clears
    /// a newer jump's hold while taking an older jump's drop.
    pub jumps_open: AtomicU64,
    pub jump_from: AtomicUsize,
}

/// One jump's share of `RtShared::discard` (the frames are below it).
pub const DROP_JUMP: u64 = 1 << 48;
const DROP_FRAMES: u64 = DROP_JUMP - 1;

/// How many marks can wait for the renderer.
pub const MARK_SLOTS: usize = 256;

/// Whose samples follow a mark. Songs of two kinds may follow each other on one open output, which was set to dither or
/// not for the song it was opened for: the renderer decides anew for each other one.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum SongKind {
    /// What the output was opened for: as the backend set it (`Renderer::set_requantize`).
    #[default]
    AsOpened,
    /// Whole numbers of this many bits: dithered only where the device keeps fewer.
    Whole(u8),
    /// A lossy song's decoded samples or a float file's: dithered below 32 bits.
    Float,
}

/// What a mark says of the samples from its frame on.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub struct Touch {
    /// Changed before they came here: dithered once.
    pub mixed: bool,
    pub song: SongKind,
}

impl From<bool> for Touch {
    fn from(mixed: bool) -> Touch {
        Touch { mixed, song: SongKind::AsOpened }
    }
}

impl SongKind {
    fn code(self) -> u8 {
        match self {
            SongKind::AsOpened => 0,
            SongKind::Whole(b) => b.clamp(1, 32),
            SongKind::Float => 63,
        }
    }

    fn of_code(c: u8) -> SongKind {
        match c {
            0 => SongKind::AsOpened,
            63 => SongKind::Float,
            b => SongKind::Whole(b),
        }
    }
}

/// Frame-keyed marks from the control thread to the renderer: "from output
/// frame F on, the samples were changed" (dither them once to the
/// output word length) or "are untouched again" (pass them through). One
/// producer (the control thread), one consumer (the renderer); wait-free and
/// preallocated, so the real-time side never allocates or locks.
pub struct MarkQueue {
    slots: Box<[AtomicU64]>,
    /// Next mark to read (consumer).
    head: AtomicUsize,
    /// Next free slot (producer).
    tail: AtomicUsize,
}

/// Mark number `a` comes before `b` (they count up and wrap).
#[inline]
pub fn precedes(a: usize, b: usize) -> bool {
    (b.wrapping_sub(a) as isize) > 0
}

/// Tests only: run a closure at the point in the renderer's mark check where a jump used to slip in.
#[cfg(test)]
pub mod test_hook {
    use std::cell::RefCell;
    thread_local!(static HOOK: RefCell<Option<Box<dyn FnOnce()>>> = RefCell::new(None));
    pub fn set(f: impl FnOnce() + 'static) {
        HOOK.with(|h| *h.borrow_mut() = Some(Box::new(f)));
    }
    pub fn run() {
        if let Some(f) = HOOK.with(|h| h.borrow_mut().take()) {
            f();
        }
    }
}

impl Default for MarkQueue {
    fn default() -> Self {
        MarkQueue { slots: (0..MARK_SLOTS).map(|_| AtomicU64::new(0)).collect(), head: AtomicUsize::new(0), tail: AtomicUsize::new(0) }
    }
}

impl MarkQueue {
    /// Producer: false when full (push the samples after it later).
    pub fn push(&self, frame: u64, touch: impl Into<Touch>) -> bool {
        let t = touch.into();
        let word = frame << 7 | (t.song.code() as u64) << 1 | t.mixed as u64;
        let t = self.tail.load(Ordering::Relaxed);
        let h = self.head.load(Ordering::Acquire);
        if t.wrapping_sub(h) >= MARK_SLOTS {
            return false;
        }
        self.slots[t % MARK_SLOTS].store(word, Ordering::Relaxed);
        self.tail.store(t.wrapping_add(1), Ordering::Release);
        true
    }

    /// Consumer: the oldest mark (output frame, what the samples are from there on).
    #[inline]
    pub fn peek(&self) -> Option<(u64, Touch)> {
        let h = self.head.load(Ordering::Relaxed);
        if h == self.tail.load(Ordering::Acquire) {
            return None;
        }
        let v = self.slots[h % MARK_SLOTS].load(Ordering::Relaxed);
        Some((v >> 7, Touch { mixed: v & 1 == 1, song: SongKind::of_code((v >> 1 & 63) as u8) }))
    }

    /// Consumer: drop the oldest mark.
    #[inline]
    pub fn pop(&self) {
        let h = self.head.load(Ordering::Relaxed);
        self.head.store(h.wrapping_add(1), Ordering::Release);
    }

    pub fn len(&self) -> usize {
        self.tail.load(Ordering::Acquire).wrapping_sub(self.head.load(Ordering::Acquire))
    }

    /// Producer: the number the next mark pushed will have.
    pub fn next_index(&self) -> usize {
        self.tail.load(Ordering::Relaxed)
    }

    /// Consumer: the number of the oldest mark (the one `peek` gives).
    #[inline]
    pub fn front_index(&self) -> usize {
        self.head.load(Ordering::Relaxed)
    }

    pub fn is_empty(&self) -> bool {
        self.len() == 0
    }
}

pub const FADE_OUT: u8 = 1;
pub const FADE_IN: u8 = 2;
/// A slow fade out: over `RtShared::slow_fade_ms`, dithered, then hold as `FADE_OUT` does.
pub const FADE_SLOW: u8 = 3;
/// A slow fade called off while it goes down: back up from where it is, over [FADE_BACK_MS].
pub const FADE_BACK: u8 = 4;
pub const FADE_BACK_MS: u32 = 1500;
/// Fade lengths: short enough to feel instant, long enough not to click.
pub const FADE_OUT_MS: u32 = 12;
pub const FADE_IN_MS: u32 = 25;

/// Raised cosine: starts and ends with zero slope (no click either way).
#[inline]
fn fade_gain(p: f64) -> f64 {
    0.5 - 0.5 * (std::f64::consts::PI * p).cos()
}

impl RtShared {
    pub fn new() -> Arc<RtShared> {
        Arc::new(RtShared::default())
    }

    /// Shared state that follows this software volume.
    pub fn with_volume(volume: Arc<SoftVolume>) -> Arc<RtShared> {
        Arc::new(RtShared { volume, ..RtShared::default() })
    }

    /// The same, with what an app hangs in.
    pub fn with_app(volume: Arc<SoftVolume>, app: Box<dyn App>) -> Arc<RtShared> {
        Arc::new(RtShared { volume, app: OnceLock::from(app), ..RtShared::default() })
    }

    /// The level the renderer glides to now (0.0 = bypass).
    #[inline]
    pub fn volume_target_db(&self) -> f64 {
        self.volume.on_the_way(self.volume_goal_db())
    }

    /// Where that glide ends, a gentle start not counted.
    #[inline]
    fn volume_goal_db(&self) -> f64 {
        if self.on_usb.load(Ordering::Relaxed) {
            // (on our driver ours always applies: whoever hands a DAC back late must not switch it off for the next one)
            self.volume.db()
        } else {
            // (any other output is the app's, and so is the level there; only a gentle start is always ours)
            self.app.get().map_or(0.0, |a| a.level_elsewhere(&self.volume))
        }
    }

    /// Not muted, by our gain or by something else.
    fn audible(&self) -> bool {
        !self.app.get().is_some_and(|a| a.silent(&self.volume)) && self.volume_goal_db() > crate::volume::SOFT_MIN_DB
    }

    /// A jump begins: its block's marks, from mark number `from` (pushed next), wait for its drop.
    pub fn jump_begin(&self, from: usize) {
        self.jump_from.store(from, Ordering::Release);
        self.jumps_open.fetch_add(1, Ordering::AcqRel);
    }

    /// The jump's block is in the ring: the renderer drops `frames` at its next call, on top of
    /// any drop it has not taken yet (two skips while paused).
    pub fn jump_drop(&self, frames: u64) {
        self.discard.fetch_add(DROP_JUMP | frames.min(DROP_FRAMES), Ordering::AcqRel);
    }

    /// A jump's block waits for its drop.
    pub fn jumping(&self) -> bool {
        self.jumps_open.load(Ordering::Acquire) > 0
    }

    /// A drop waits for the renderer.
    pub fn drop_pending(&self) -> bool {
        self.discard.load(Ordering::Acquire) != 0
    }

    /// Start a new run (after an output reopen at a format change).
    pub fn new_run(&self) {
        self.eos.store(false, Ordering::SeqCst);
        self.drained.store(false, Ordering::SeqCst);
    }

    /// The ring and all it held are gone (no renderer lives now): nothing waits to be dropped or marked in the next one.
    pub fn new_ring(&self) {
        self.discard.store(0, Ordering::SeqCst);
        self.jumps_open.store(0, Ordering::SeqCst);
        while !self.marks.is_empty() {
            self.marks.pop();
        }
        self.mixing.store(false, Ordering::SeqCst);
        self.song.store(0, Ordering::SeqCst);
        self.new_run();
    }
}

/// The most channels a ring may have and still be widened (more never is: no DAC has more than its source needs then).
const MAX_WIDEN: usize = 32;

/// The consumer end of the ring plus what it needs to fill device buffers.
pub struct Renderer {
    consumer: rtrb::Consumer<i32>,
    pub shared: Arc<RtShared>,
    /// Channels in the ring (the source's).
    channels: usize,
    /// Channels the device takes: the ring's, or two for a mono source on a
    /// stereo DAC (the same sample on both, unchanged).
    out_channels: usize,
    /// Room to widen mono frames to the device's channels (preallocated).
    wide: Vec<i32>,
    /// The ring carries more bits than the device: a float source (a lossy
    /// decoder's output, carried at 32 bits) on a DAC with fewer valid
    /// bits. Every sample is then dithered once (TPDF) to the device's word
    /// length instead of being cut.
    requant: bool,
    song: SongKind,
    /// The song's samples need dithering to the device's words: `requant` for the song the output was opened for, else worked
    /// out from the song itself (`settle`).
    coarse: bool,
    /// Behind our floats the device keeps whole numbers of the valid bits (`set_whole_behind`).
    whole_behind: bool,
    /// Nothing has gone out since the output opened: the level starts where it is set. (It glided there from 100 % at every
    /// play: a short loud start for a quiet setting.)
    fresh: bool,
    fmt: OutFormat,
    /// Fade position 0..1 (gain = raised cosine of it) and direction.
    fade_p: f64,
    fade_dir: i8,
    step_in: f64,
    step_out: f64,
    /// The fade now is a slow one: it moves by `step_slow` and its samples are dithered.
    slow: bool,
    step_slow: f64,
    rate_hz: f64,
    /// Preallocated room for faded samples (the ring is read-only).
    scratch: Vec<i32>,
    vol: Gain,
    /// What the app does to the sound: before the volume, in 64-bit float.
    effect: Option<Box<dyn Effect>>,
    /// One frame in 64-bit float, for the effect (preallocated).
    frame: [f64; EFFECT_CHANNELS],
    /// The samples coming out of the ring were changed before they came
    /// here (at 32-bit precision): dither them once to
    /// the device's word length.
    processed: bool,
    /// Raw DSD words (DoP or native): nothing touches them (no fade, volume, effect or
    /// dither), every silence is DSD silence, and DoP's marker is written into each frame here, last.
    raw: crate::dsd::DsdOut,
    /// DoP frames sent (the marker alternates by it, silence included).
    dop_n: u64,
}

/// The software volume inside the renderer.
struct Gain {
    /// Where the gain is (dB), its speed (dB/s), the target, and the
    /// linear gain for the current level.
    db: f64,
    v: f64,
    target: f64,
    lin: f64,
    /// Seconds per frame.
    dt: f64,
    /// The DAC's real word length (dither lands on its last bit).
    valid_bits: u32,
    /// That last bit in left-justified i32 units.
    lsb: f64,
    /// xorshift state for the TPDF dither.
    rng: u64,
}

impl Gain {
    /// Exactly at 100 % and staying there.
    #[inline]
    fn bypass(&self) -> bool {
        self.target == 0.0 && self.db == 0.0 && self.v == 0.0
    }

    /// One frame of the critically damped glide (no overshoot, starts
    /// from rest, settles exactly on the target).
    #[inline]
    fn step(&mut self) {
        if self.db == self.target && self.v == 0.0 {
            return;
        }
        let w = GLIDE_OMEGA;
        let a = w * w * (self.target - self.db) - 2.0 * w * self.v;
        self.v += a * self.dt;
        self.db += self.v * self.dt;
        if (self.target - self.db).abs() < 1e-4 && self.v.abs() < 1e-2 {
            self.db = self.target;
            self.v = 0.0;
        }
        self.lin = if self.db == 0.0 { 1.0 } else { 10f64.powf(self.db / 20.0) };
    }

    /// Jump straight to the target (nothing is audible: held or silent).
    fn snap(&mut self) {
        self.db = self.target;
        self.v = 0.0;
        self.lin = if self.db == 0.0 { 1.0 } else { 10f64.powf(self.db / 20.0) };
    }

    /// Uniform in [-0.5, 0.5).
    #[inline]
    fn uniform(&mut self) -> f64 {
        let mut x = self.rng;
        x ^= x << 13;
        x ^= x >> 7;
        x ^= x << 17;
        self.rng = x;
        (x >> 11) as f64 * (1.0 / 9_007_199_254_740_992.0) - 0.5
    }

    /// Scale one sample; with the software volume on, add TPDF dither and
    /// land on the DAC's last bit (the conversion after this truncates
    /// exactly). Without it (a fade alone), plain rounding as before.
    #[inline]
    fn scale(&mut self, v: i32, g: f64, dither: bool) -> i32 {
        self.scale_f(v as f64 * g, dither)
    }

    /// The same for a sample already in 64-bit float (after the effect); the conversion saturates.
    #[inline]
    fn scale_f(&mut self, y: f64, dither: bool) -> i32 {
        if !dither {
            return y.round() as i32;
        }
        let lsb = self.lsb;
        let d = (self.uniform() + self.uniform()) * lsb;
        let q = ((y + d) / lsb).round() * lsb;
        let top = i32::MAX as f64 - (lsb - 1.0);
        q.clamp(i32::MIN as f64, top) as i32
    }
}

impl Renderer {
    pub fn new(consumer: rtrb::Consumer<i32>, shared: Arc<RtShared>, channels: usize, fmt: OutFormat) -> Renderer {
        let effect = shared.app.get().and_then(|a| a.effect());
        let mut r = Renderer {
            consumer,
            shared,
            channels: channels.max(1),
            out_channels: channels.max(1),
            wide: vec![0; 32 * 1024],
            requant: false,
            song: SongKind::AsOpened,
            coarse: false,
            whole_behind: false,
            fresh: true,
            fmt,
            fade_p: 1.0,
            fade_dir: 0,
            step_in: 0.0,
            step_out: 0.0,
            slow: false,
            step_slow: 0.0,
            rate_hz: 48_000.0,
            scratch: vec![0; 16 * 1024],
            vol: Gain {
                db: 0.0,
                v: 0.0,
                target: 0.0,
                lin: 1.0,
                dt: 1.0 / 48_000.0,
                valid_bits: 32,
                lsb: 1.0,
                rng: 0x9E37_79B9_7F4A_7C15,
            },
            effect,
            frame: [0.0; EFFECT_CHANNELS],
            raw: crate::dsd::DsdOut::Pcm,
            dop_n: 0,
            processed: false,
        };
        r.with_effect(|e| e.set_channels(channels.max(1)));
        r.processed = r.shared.mixing.load(Ordering::Relaxed);
        r.song = SongKind::of_code(r.shared.song.load(Ordering::Relaxed));
        r.set_rate(48_000);
        r.set_valid_bits(fmt.natural_bits());
        r
    }

    #[inline]
    fn with_effect(&mut self, f: impl FnOnce(&mut dyn Effect)) {
        if let Some(e) = self.effect.as_deref_mut() {
            f(e);
        }
    }

    /// The DAC's real word length (24 bit in 4-byte slots, say).
    pub fn set_valid_bits(&mut self, bits: u32) {
        self.vol.valid_bits = bits.clamp(8, 32);
        self.shared.word_bits.store(self.vol.valid_bits, Ordering::Relaxed);
        self.vol.lsb = 2f64.powi(32 - self.vol.valid_bits as i32);
        self.settle();
    }

    /// Whether the song heard now is dithered to the device's words.
    #[inline]
    fn settle(&mut self) {
        let float = self.fmt == OutFormat::F32;
        self.coarse = match self.song {
            SongKind::AsOpened => self.requant,
            SongKind::Whole(b) => b as u32 > if float { self.vol.valid_bits.min(24) } else { self.vol.valid_bits },
            SongKind::Float => (!float || self.whole_behind) && self.vol.valid_bits < 32,
        };
    }

    pub fn valid_bits(&self) -> u32 {
        self.vol.valid_bits
    }

    /// Where the software gain is now, in dB (tests, the console).
    pub fn gain_db(&self) -> f64 {
        self.vol.db
    }

    /// From here on the samples are these.
    #[inline]
    fn touched(&mut self, t: Touch) {
        self.processed = t.mixed;
        self.shared.mixing.store(t.mixed, Ordering::Relaxed);
        if self.song != t.song {
            self.song = t.song;
            self.shared.song.store(t.song.code(), Ordering::Relaxed);
            self.settle();
        }
    }

    /// The renderer is dithering changed samples now.
    pub fn processed(&self) -> bool {
        self.processed
    }

    /// Nothing to do to the samples but convert them (raw DSD: always).
    #[inline]
    fn plain(&self, effect: &impl Effect) -> bool {
        self.raw != crate::dsd::DsdOut::Pcm
            || (self.fade_dir == 0 && self.vol.bypass() && !self.processed && !self.coarse && effect.idle())
    }

    /// Carry raw DSD words (DoP or native) from now on, or PCM. Set by our USB driver's backend when it opens.
    pub fn set_raw(&mut self, raw: crate::dsd::DsdOut) {
        self.raw = raw;
        if raw != crate::dsd::DsdOut::Pcm {
            self.fade_dir = 0;
            self.fade_p = 1.0;
            self.slow = false;
            self.requant = false;
            self.settle();
        }
    }

    pub fn raw(&self) -> crate::dsd::DsdOut {
        self.raw
    }

    /// DSD silence in every slot of `out` (whole frames), in the device's format. Real-time safe.
    fn raw_silence(&self, out: &mut [u8]) {
        let b = self.fmt.bytes();
        let mut one = [0u8; 4];
        render(&[self.raw.silence()], &mut one[..b], self.fmt);
        for slot in out.chunks_exact_mut(b) {
            slot.copy_from_slice(&one[..b]);
        }
    }

    /// DoP: the marker byte (0x05, 0xFA by turns, frame by frame) into the top byte of every slot of `out`'s frames.
    fn stamp_dop(&mut self, out: &mut [u8]) {
        if self.raw != crate::dsd::DsdOut::Dop {
            return;
        }
        let b = self.fmt.bytes();
        let top = if cfg!(target_endian = "little") { b - 1 } else { 0 };
        for frame in out.chunks_exact_mut(self.frame_bytes()) {
            let m = crate::dsd::dop_marker(self.dop_n);
            for slot in frame.chunks_exact_mut(b) {
                slot[top] = m;
            }
            self.dop_n += 1;
        }
    }

    /// Dither every sample to the device's word length (a float source on a
    /// DAC with fewer than 32 valid bits); off for integer sources.
    pub fn set_requantize(&mut self, on: bool) {
        self.requant = on;
        self.settle();
    }

    /// The device takes floats and keeps fewer bits of them, as whole numbers of the valid length:
    /// a lossy song that joins it is dithered to those once, as one it was opened for is, instead of cut by the driver.
    /// Call after `set_format`, which takes it back.
    pub fn set_whole_behind(&mut self, on: bool) {
        self.whole_behind = on;
        self.settle();
    }

    pub fn requantizes(&self) -> bool {
        self.requant
    }

    /// Take up to `frames` frames, switching between the plain copy and
    /// the processed path exactly at the frames the marks say.
    fn take_marked(&mut self, out: &mut [u8], frames: usize) -> usize {
        // (out of its place for the length of the call: only a pointer moves)
        let Some(mut e) = self.effect.take() else { return self.through(&mut Nothing, out, frames) };
        let got = e.drive(Block { renderer: self, out, frames });
        self.effect = Some(e);
        got
    }

    #[inline]
    fn through<E: Effect>(&mut self, effect: &mut E, out: &mut [u8], frames: usize) -> usize {
        let fb = self.frame_bytes();
        let mut pos = self.shared.audio_frames.load(Ordering::Relaxed);
        let mut done = 0usize;
        let ch = self.channels.max(1);
        while done < frames {
            // What the ring holds, read BEFORE the marks: the control thread pushes a mark
            // before the samples it marks (`fill`, and a jump's block), so every frame in this
            // snapshot has its mark visible below. Read after, a mark could arrive between the
            // peek and the take and its frames go out on the old path (untouched frames
            // of a loud song dithered for a moment after a raised one).
            let avail = self.consumer.slots() / ch;
            #[cfg(test)]
            test_hook::run();
            let mut next = None;
            while let Some((f, touch)) = self.shared.marks.peek() {
                // A jump's marks wait for its drop (they mark the block, not the old frames). Read
                // after the peek: the control thread begins a jump before it pushes the jump's first
                // mark, so a mark seen here has its jump seen too. Read before it,
                // a jump landing in between would have its first mark applied to the old frames and popped,
                // and the drop would then take the block's later marks too.
                if self.shared.jumping() && !precedes(self.shared.marks.front_index(), self.shared.jump_from.load(Ordering::Acquire)) {
                    break;
                }
                if f > pos {
                    next = Some(f);
                    break;
                }
                self.touched(touch);
                self.shared.marks.pop();
            }
            let want = match next {
                Some(f) => ((f - pos) as usize).min(frames - done),
                None => frames - done,
            }
            .min(avail);
            if want == 0 {
                break;
            }
            let dst = &mut out[done * fb..];
            let got = if self.plain(effect) { self.take(effect, dst, want) } else { self.take_processed(effect, dst, want) };
            done += got;
            pos += got as u64;
            if got < want || self.shared.held.load(Ordering::Acquire) {
                break;
            }
        }
        done
    }

    /// Fade lengths follow the stream's rate.
    pub fn set_rate(&mut self, rate: u32) {
        let r = rate.max(1) as f64;
        self.vol.dt = 1.0 / r;
        self.with_effect(|e| e.set_rate(rate));
        self.step_in = 1000.0 / (r * FADE_IN_MS as f64);
        self.step_out = 1000.0 / (r * FADE_OUT_MS as f64);
        self.rate_hz = r;
    }

    /// Re-target the renderer after a reopen (same ring, new device format).
    /// The device's word length defaults to the format's; a DAC that
    /// carries fewer bits in its slots says so with `set_valid_bits`.
    pub fn set_format(&mut self, channels: usize, fmt: OutFormat) {
        self.channels = channels.max(1);
        self.out_channels = self.channels;
        let channels = self.channels;
        self.with_effect(|e| e.set_channels(channels));
        self.requant = false;
        self.whole_behind = false;
        self.fresh = true;
        // PCM unless the backend says otherwise after this (our USB driver, for raw DSD).
        self.raw = crate::dsd::DsdOut::Pcm;
        self.fmt = fmt;
        self.set_valid_bits(fmt.natural_bits());
    }

    /// A ring with fewer channels than the device: its samples go unchanged to the first ones (a mono ring's to the
    /// first two), and the others are silent (an audio interface with eight outputs only). Call after `set_format`.
    pub fn set_out_channels(&mut self, out: usize) {
        self.out_channels = if self.channels <= MAX_WIDEN { out.max(self.channels) } else { self.channels };
    }

    /// Channels the device receives.
    pub fn out_channels(&self) -> usize {
        self.out_channels
    }

    pub fn format(&self) -> OutFormat {
        self.fmt
    }
    pub fn channels(&self) -> usize {
        self.channels
    }
    pub fn frame_bytes(&self) -> usize {
        self.out_channels * self.fmt.bytes()
    }

    /// Write ring samples (whole ring frames) to the device, widened to its channels where it has more. Never allocates.
    #[inline]
    fn emit(fmt: OutFormat, ch: usize, out_ch: usize, wide: &mut [i32], src: &[i32], dst: &mut [u8]) {
        if out_ch == ch {
            render(src, dst, fmt);
            return;
        }
        let bps = fmt.bytes();
        let per = (wide.len() / out_ch).max(1);
        let mut at = 0usize;
        for part in src.chunks(per * ch) {
            let n = part.len() / ch;
            for (f, o) in part.chunks_exact(ch).zip(wide.chunks_exact_mut(out_ch)) {
                o[..ch].copy_from_slice(f);
                o[ch..].fill(0);
                if ch == 1 {
                    o[1] = f[0];
                }
            }
            let bytes = n * out_ch * bps;
            render(&wide[..n * out_ch], &mut dst[at..at + bytes], fmt);
            at += bytes;
        }
    }

    /// Whole frames waiting in the ring.
    pub fn available_frames(&self) -> usize {
        self.consumer.slots() / self.channels
    }

    /// Copy up to `max_frames` whole frames from the ring into `out`;
    /// returns frames written. Real-time safe.
    #[inline]
    fn take<E: Effect>(&mut self, effect: &mut E, out: &mut [u8], max_frames: usize) -> usize {
        let frames = (self.consumer.slots() / self.channels).min(max_frames);
        if frames == 0 {
            return 0;
        }
        let samples = frames * self.channels;
        let bps = self.fmt.bytes();
        if let Ok(chunk) = self.consumer.read_chunk(samples) {
            let (a, b) = chunk.as_slices();
            let (fmt, ch, oc) = (self.fmt, self.channels, self.out_channels);
            if oc == ch {
                let split = a.len() * bps;
                Self::emit(fmt, ch, oc, &mut self.wide, a, &mut out[..split]);
                Self::emit(fmt, ch, oc, &mut self.wide, b, &mut out[split..samples * bps]);
            } else {
                // The ring may turn over in the middle of a frame (its length is no multiple of every channel count).
                let fb = oc * bps;
                let (whole, tail) = a.split_at(a.len() - a.len() % ch);
                let mut at = whole.len() / ch * fb;
                Self::emit(fmt, ch, oc, &mut self.wide, whole, &mut out[..at]);
                let mut b = b;
                if !tail.is_empty() {
                    let mut one = [0i32; MAX_WIDEN];
                    let (head, rest) = b.split_at(ch - tail.len());
                    one[..tail.len()].copy_from_slice(tail);
                    one[tail.len()..ch].copy_from_slice(head);
                    Self::emit(fmt, ch, oc, &mut self.wide, &one[..ch], &mut out[at..at + fb]);
                    (at, b) = (at + fb, rest);
                }
                Self::emit(fmt, ch, oc, &mut self.wide, b, &mut out[at..frames * fb]);
            }
            // Raw DSD words are no samples to show.
            if self.raw == crate::dsd::DsdOut::Pcm {
                effect.saw(a, ch);
                effect.saw(b, ch);
            }
            chunk.commit_all();
            frames
        } else {
            0
        }
    }

    /// Fill a device buffer of `frames` frames. Missing audio becomes
    /// silence and is counted (underrun, or the end of the stream).
    /// Real-time safe: no allocation, no locks, no logging, no syscalls.
    #[inline]
    pub fn render(&mut self, out: &mut [u8], frames: usize) -> usize {
        let fb = self.frame_bytes();
        let out = &mut out[..frames * fb];
        self.shared.callbacks.fetch_add(1, Ordering::Relaxed);
        self.take_discard();
        let raw = self.raw != crate::dsd::DsdOut::Pcm;
        match self.shared.fade_req.swap(0, Ordering::AcqRel) {
            // Raw DSD: no fades (they would turn its words into noise): it stops and starts at once, into and out of
            // DSD silence.
            FADE_OUT | FADE_SLOW if raw => self.shared.held.store(true, Ordering::Release),
            FADE_IN if raw => self.shared.held.store(false, Ordering::Release),
            FADE_OUT if !self.shared.held.load(Ordering::Acquire) => {
                self.fade_dir = -1;
                self.slow = false;
            }
            FADE_IN if self.shared.held.load(Ordering::Acquire) => {
                self.fade_p = 0.0;
                self.fade_dir = 1;
                self.slow = false;
                self.shared.held.store(false, Ordering::Release);
            }
            // The slow fade: down from where the gain is, over its length.
            FADE_SLOW if !self.shared.held.load(Ordering::Acquire) => {
                let ms = self.shared.slow_fade_ms.load(Ordering::Acquire).max(1) as f64;
                self.step_slow = 1000.0 / (self.rate_hz * ms);
                self.slow = true;
                self.fade_dir = -1;
            }
            // Called off on the way down: back up from where it is.
            FADE_BACK if self.slow && self.fade_dir < 0 => {
                self.step_slow = 1000.0 / (self.rate_hz * FADE_BACK_MS as f64);
                self.fade_dir = 1;
            }
            _ => {}
        }
        let left = if self.slow && self.fade_dir < 0 { (self.fade_p / self.step_slow).ceil() as u64 } else { 0 };
        self.shared.slow_fade_left.store(left, Ordering::Relaxed);
        self.shared.slow_fading.store(self.slow, Ordering::Relaxed);
        self.vol.target = self.shared.volume_target_db();
        if std::mem::take(&mut self.fresh) {
            self.vol.snap();
        }
        self.with_effect(|e| e.update());
        if self.fade_dir == 0 && self.shared.held.load(Ordering::Acquire) {
            // Silent anyway: a level changed while paused applies at once.
            self.vol.snap();
            self.with_effect(|e| e.snap());
            if raw {
                self.raw_silence(out);
                self.stamp_dop(out);
            } else {
                out.fill(0);
            }
            self.shared.silence_frames.fetch_add(frames as u64, Ordering::Relaxed);
            return 0;
        }
        let got = self.take_marked(out, frames);
        self.shared.take_frames.store(frames.min(u32::MAX as usize) as u32, Ordering::Relaxed);
        if raw {
            if self.vol.target < 0.0 {
                // Its own bits pass our volume by, and that holds something back now (a DAC that turned itself up, a level set by hand): silence,
                // until the app opens the song again as PCM.
                self.raw_silence(out);
            } else if got < frames {
                self.raw_silence(&mut out[got * fb..]);
            }
            self.stamp_dop(out);
        }
        let s = &self.shared;
        s.audio_frames.fetch_add(got as u64, Ordering::Relaxed);
        if got < frames {
            if !raw {
                out[got * fb..].fill(0); // zero bytes are silence in every PCM OutFormat
            }
            s.silence_frames.fetch_add((frames - got) as u64, Ordering::Relaxed);
            if s.held.load(Ordering::Acquire) {
                // A fade-out ended inside this buffer: silence by request.
            } else if s.eos.load(Ordering::Acquire) {
                if self.consumer.is_empty() {
                    s.drained.store(true, Ordering::Release);
                }
            } else {
                s.underruns.fetch_add(1, Ordering::Relaxed);
            }
        }
        got
    }

    /// Like `take`, with the fade gain and the software volume applied
    /// frame by frame, and changed samples dithered to the device's
    /// word length. A finished fade-out sets `held` and consumes nothing
    /// more; once all are done the rest goes through the plain path.
    fn take_processed<E: Effect>(&mut self, effect: &mut E, out: &mut [u8], frames: usize) -> usize {
        let ch = self.channels;
        // A gentle start goes on with the sound that is heard, not with the clock: is there any in this block?
        // (muted, nothing is heard)
        let rising = self.shared.volume.rising().is_some() && self.shared.audible();
        let fb = self.frame_bytes();
        let mut done = 0usize;
        let mut held = false;
        while done < frames && !held && !self.plain(effect) {
            let want = (frames - done).min(self.scratch.len() / ch).min(self.consumer.slots() / ch);
            if want == 0 {
                break;
            }
            let Ok(chunk) = self.consumer.read_chunk(want * ch) else { break };
            let (a, b) = chunk.as_slices();
            if rising && a.iter().chain(b).any(|v| v.unsigned_abs() > crate::volume::HEARD as u32) {
                self.shared.volume.heard(want as f64 / self.rate_hz);
            }
            let mut k = 0usize;
            while k < want && !(self.fade_dir == 0 && self.vol.bypass() && !self.processed && !self.coarse && effect.idle()) {
                let fg = if self.fade_dir != 0 { fade_gain(self.fade_p) } else { 1.0 };
                let dither = self.processed || self.coarse || !self.vol.bypass() || !effect.idle() || self.slow;
                let g = fg * self.vol.lin;
                if effect.idle() {
                    for c in 0..ch {
                        let i = k * ch + c;
                        let v = if i < a.len() { a[i] } else { b[i - a.len()] };
                        self.scratch[i] = self.vol.scale(v, g, dither);
                    }
                } else {
                    // the effect first (64-bit float), then the fade and the volume, dithered once
                    let n = ch.min(EFFECT_CHANNELS);
                    for c in 0..ch {
                        let i = k * ch + c;
                        let v = if i < a.len() { a[i] } else { b[i - a.len()] };
                        if c < n {
                            self.frame[c] = v as f64;
                        } else {
                            self.scratch[i] = self.vol.scale(v, g, dither);
                        }
                    }
                    effect.process(&mut self.frame[..n]);
                    for c in 0..n {
                        self.scratch[k * ch + c] = self.vol.scale_f(self.frame[c] * g, dither);
                    }
                }
                k += 1;
                self.vol.step();
                if self.fade_dir > 0 {
                    self.fade_p += if self.slow { self.step_slow } else { self.step_in };
                    if self.fade_p >= 1.0 {
                        self.fade_p = 1.0;
                        self.fade_dir = 0;
                        self.slow = false;
                    }
                } else if self.fade_dir < 0 {
                    self.fade_p -= if self.slow { self.step_slow } else { self.step_out };
                    if self.fade_p <= 0.0 {
                        self.fade_p = 0.0;
                        self.fade_dir = 0;
                        if self.slow {
                            // Said at once: a paused output may never call again to clear it (seen on the emulator).
                            self.shared.slow_fade_left.store(0, Ordering::Relaxed);
                            self.shared.slow_fading.store(false, Ordering::Relaxed);
                        }
                        self.slow = false;
                        self.shared.held.store(true, Ordering::Release);
                        held = true;
                        break;
                    }
                }
            }
            chunk.commit(k * ch);
            effect.saw(&self.scratch[..k * ch], ch);
            let (fmt, oc) = (self.fmt, self.out_channels);
            Self::emit(fmt, ch, oc, &mut self.wide, &self.scratch[..k * ch], &mut out[done * fb..(done + k) * fb]);
            done += k;
        }
        if !held && self.plain(effect) && !self.shared.held.load(Ordering::Acquire) && done < frames {
            done += self.take(effect, &mut out[done * fb..], frames - done);
        }
        done
    }

    /// A jump asked the renderer to drop frames: drop them, and the
    /// marks of the old track with them (the new track's follow). Real-time
    /// safe: no allocation.
    #[inline]
    fn take_discard(&mut self) {
        // Every drop added so far, at once: a jump that adds its own meanwhile is not lost.
        let v = self.shared.discard.swap(0, Ordering::AcqRel);
        if v == 0 {
            return;
        }
        let (jumps, d) = (v / DROP_JUMP, v & DROP_FRAMES);
        let n = (d as usize * self.channels).min(self.consumer.slots());
        let n = n - n % self.channels;
        if n > 0
            && let Ok(c) = self.consumer.read_chunk(n)
        {
            c.commit_all();
        }
        // The old lists' marks go; the newest block's (from `jump_from`) stay for the frames to
        // come. `jump_from` is stored before a jump's drop is added, so it is at least as new as
        // the newest drop taken here.
        // Only marks before it go, by their order (never "until equal": a queue already past it would
        // lose every mark).
        let keep_from = self.shared.jump_from.load(Ordering::Acquire);
        while self.shared.marks.peek().is_some() && precedes(self.shared.marks.front_index(), keep_from) {
            self.shared.marks.pop();
        }
        self.touched(Touch::default());
        // Only the jumps whose drops were taken close: a jump begun meanwhile keeps its hold.
        let _ = self.shared.jumps_open.try_update(Ordering::AcqRel, Ordering::Acquire, |o| Some(o.saturating_sub(jumps)));
    }

    /// Render only what is in the ring, without inserting silence (for the
    /// capture backend, which may run faster than real time).
    pub fn render_available(&mut self, out: &mut [u8], max_frames: usize) -> usize {
        self.take_discard();
        let got = self.take_marked(out, max_frames);
        let fb = self.frame_bytes();
        self.stamp_dop(&mut out[..got * fb]);
        let s = &self.shared;
        s.audio_frames.fetch_add(got as u64, Ordering::Relaxed);
        if got == 0 && s.eos.load(Ordering::Acquire) && self.consumer.is_empty() {
            s.drained.store(true, Ordering::Release);
        }
        got
    }
}

/// Create the ring: producer for the thread that fills it, renderer for the device.
pub fn ring(capacity_samples: usize, shared: Arc<RtShared>, channels: usize, fmt: OutFormat) -> (rtrb::Producer<i32>, Renderer) {
    let (p, c) = rtrb::RingBuffer::new(capacity_samples);
    (p, Renderer::new(c, shared, channels, fmt))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn feed(p: &mut rtrb::Producer<i32>, n: usize, k: &mut i64) {
        for _ in 0..n {
            // A slow full-scale-ish ramp with odd low bits: any change shows.
            let v = ((*k * 7_919_123) % (1 << 31)) as i32 | 0x55;
            *k += 1;
            if p.push(v).is_err() {
                break;
            }
        }
    }

    fn out_i32(out: &[u8]) -> Vec<i32> {
        out.as_chunks::<4>().0.iter().map(|c| i32::from_ne_bytes(*c)).collect()
    }

    /// A play at a quiet setting starts quiet: the level does not glide down from 100 % (a loud 50 ms at every play).
    /// A lossy song that joins an output of floats: whole, unless the device keeps fewer bits behind them. The next output says it
    /// anew, or not.
    #[test]
    fn floats_are_dithered_only_where_fewer_bits_lie_behind_them() {
        let mut r = ring(64, RtShared::new(), 2, OutFormat::F32).1;
        r.touched(Touch { mixed: false, song: SongKind::Float });
        let coarse = |r: &mut Renderer, bits, behind| {
            r.set_format(2, OutFormat::F32);
            r.set_valid_bits(bits);
            if behind {
                r.set_whole_behind(true);
            }
            r.coarse
        };
        assert_eq!([(24, false), (24, true), (16, true), (32, true), (24, false)].map(|(b, w)| coarse(&mut r, b, w)), [false, true, true, false, false]);
    }

    #[test]
    fn a_play_starts_at_its_level() {
        let shared = RtShared::new();
        shared.on_usb.store(true, Ordering::Relaxed);
        shared.volume.set_db(-40.0);
        let (mut p, mut r) = ring(1 << 14, shared.clone(), 2, OutFormat::I32);
        let mut k = 1i64;
        feed(&mut p, 1 << 13, &mut k);
        let mut out = vec![0u8; 256 * 8];
        r.render(&mut out, 256);
        let loudest = out_i32(&out).into_iter().map(|v| v.unsigned_abs()).max().unwrap();
        assert!(loudest > 0 && loudest as f64 <= i32::MAX as f64 * 0.0101, "{loudest}");
        // a level moved while it sounds still glides
        shared.volume.set_db(0.0);
        r.render(&mut out, 256);
        assert!(out_i32(&out).into_iter().all(|v| (v.unsigned_abs() as f64) < i32::MAX as f64 * 0.5));
        // and an output opened again starts at its level too
        r.set_format(2, OutFormat::I32);
        shared.volume.set_db(-60.0);
        r.render(&mut out, 256);
        assert!(out_i32(&out).into_iter().all(|v| (v.unsigned_abs() as f64) <= i32::MAX as f64 * 0.00101));
    }

    /// At 100 % the software volume is an exact bypass; below it the gain
    /// glides without overshoot, every sample lands on the DAC's last bit
    /// with TPDF dither (error ±1 LSB, mean 0), and back at 100 % the
    /// samples are bit-identical again.
    #[test]
    fn software_volume_glides_dithers_and_bypasses() {
        let shared = RtShared::new();
        shared.on_usb.store(true, Ordering::Relaxed);
        shared.volume.enabled.store(true, Ordering::Relaxed);
        let (mut p, mut r) = ring(1 << 20, shared.clone(), 2, OutFormat::I32);
        r.set_rate(96_000);
        r.set_valid_bits(24);
        let mut k = 0i64;
        let mut out = vec![0u8; 960 * 2 * 4];

        // 1. Bypass: identical.
        let mut want = Vec::new();
        for _ in 0..1920 {
            let v = ((k * 7_919_123) % (1 << 31)) as i32 | 0x55;
            want.push(v);
            k += 1;
            p.push(v).unwrap();
        }
        r.render(&mut out, 960);
        assert_eq!(out_i32(&out), want[..1920]);

        // 2. Glide to -20 dB: monotonic, no overshoot, settles exactly.
        shared.volume.set_db(-20.0);
        let mut last = 0.0;
        let mut settled_at = None;
        for block in 0..100 {
            feed(&mut p, 1920, &mut k);
            r.render(&mut out, 960);
            let g = r.gain_db();
            assert!(g <= last + 1e-12 && g >= -20.0, "block {block}: {g} after {last}");
            last = g;
            if g == -20.0 && settled_at.is_none() {
                settled_at = Some(block);
            }
        }
        let settled = settled_at.expect("settles") as f64 * 10.0;
        assert!(settled <= 300.0, "settled after {settled} ms");

        // 3. Steady at -20 dB: on the 24-bit grid, error within ±1 LSB, mean ~0.
        let g = 10f64.powf(-1.0);
        let (mut sum, mut sq, mut n) = (0.0, 0.0, 0.0);
        for _ in 0..50 {
            let start = k;
            feed(&mut p, 1920, &mut k);
            r.render(&mut out, 960);
            for (i, v) in out_i32(&out).into_iter().enumerate() {
                assert_eq!(v & 0xff, 0, "not on the dac's last bit");
                let x = (((start + i as i64) * 7_919_123) % (1 << 31)) as i32 | 0x55;
                let e = (v as f64 - x as f64 * g) / 256.0;
                assert!(e.abs() <= 1.5, "error {e} lsb");
                sum += e;
                sq += e * e;
                n += 1.0;
            }
        }
        let (mean, rms) = (sum / n, (sq / n).sqrt());
        assert!(mean.abs() < 0.01, "mean error {mean} lsb");
        assert!((rms - 0.5).abs() < 0.05, "rms error {rms} lsb (tpdf + rounding: 0.5)");

        // 4. Back to 100 %: bit-identical once settled.
        shared.volume.set_db(0.0);
        for _ in 0..60 {
            feed(&mut p, 1920, &mut k);
            r.render(&mut out, 960);
        }
        assert_eq!(r.gain_db(), 0.0);
        let start = k;
        feed(&mut p, 1920, &mut k);
        r.render(&mut out, 960);
        let want: Vec<i32> = (0..1920).map(|i| (((start + i) * 7_919_123) % (1 << 31)) as i32 | 0x55).collect();
        assert_eq!(out_i32(&out), want);
    }

    /// The slow fade: the time left is said while it goes down, and zero in the very call it ends in
    /// (a paused output may never call again).
    #[test]
    fn a_slow_fade_says_its_end_in_the_call_it_ends_in() {
        let shared = RtShared::new();
        let (mut p, mut r) = ring(1 << 20, shared.clone(), 2, OutFormat::I32);
        r.set_rate(48_000);
        let mut k = 0i64;
        let mut out = vec![0u8; 480 * 2 * 4];
        feed(&mut p, 960, &mut k);
        r.render(&mut out, 480);
        shared.slow_fade_ms.store(100, Ordering::Release);
        shared.fade_req.store(FADE_SLOW, Ordering::Release);
        let mut calls = 0;
        let mut first_left = 0;
        while !shared.held.load(Ordering::Acquire) {
            feed(&mut p, 960, &mut k);
            r.render(&mut out, 480);
            calls += 1;
            if calls == 1 {
                first_left = shared.slow_fade_left.load(Ordering::Relaxed);
            }
            assert!(calls < 50, "the fade never ended");
        }
        assert_eq!(first_left, 4_800, "100 ms at 48 kHz, said at its start");
        assert!((10..=11).contains(&calls), "10 ms blocks: the fade's 100 ms ended in call {calls}");
        assert_eq!(shared.slow_fade_left.load(Ordering::Relaxed), 0, "said in the call it ended in");
        assert!(!shared.slow_fading.load(Ordering::Relaxed));
    }

    /// Marks: frames the control thread changed are dithered once to
    /// the device's word length, on any rung, exactly from the marked frame;
    /// unmarked frames before and after pass bit-identical.
    #[test]
    fn mix_marks_switch_the_dither_at_the_frame() {
        let shared = RtShared::new();
        let (mut p, mut r) = ring(1 << 16, shared.clone(), 2, OutFormat::I16);
        r.set_rate(48_000);
        // 3000 frames of 32-bit-precision samples.
        let src: Vec<i32> = (0..6000i64).map(|i| ((i * 7_919_123) % (1 << 30)) as i32 | 0x1234).collect();
        for &v in &src {
            p.push(v).unwrap();
        }
        assert!(shared.marks.push(1000, true));
        assert!(shared.marks.push(2000, false));
        let mut out = vec![0u8; 3000 * 2 * 2];
        // Odd buffer sizes so the marks fall inside buffers.
        let mut done = 0;
        for n in [700usize, 900, 1100, 300] {
            done += r.render(&mut out[done * 4..], n);
        }
        assert_eq!(done, 3000);
        let got: Vec<i32> = out.as_chunks::<2>().0.iter().map(|c| (i16::from_ne_bytes(*c) as i32) << 16).collect();
        let (mut same, mut dithered) = (0, 0);
        for (i, (&g, &x)) in got.iter().zip(&src).enumerate() {
            let frame = i / 2;
            let truncated = (x >> 16) << 16;
            if (1000..2000).contains(&frame) {
                // Rounded with TPDF dither: within 1.5 LSB, not just truncated.
                assert!(((g as f64 - x as f64) / 65536.0).abs() <= 1.5, "frame {frame}");
                if g != truncated {
                    dithered += 1;
                }
            } else {
                assert_eq!(g, truncated, "frame {frame} not plain");
                same += 1;
            }
        }
        assert_eq!(same, 4000);
        assert!(dithered > 500, "only {dithered} samples differ from plain truncation");
        assert!(!r.processed() && shared.marks.is_empty());
    }

    /// A jump on the same stream: the control thread pushes the block's marks,
    /// then the block, then asks for the drop. A render call before the drop applies none of the
    /// block's marks to the old frames; the drop takes the old list's marks only; the block is
    /// dithered from its first frame (its mark is at the timeline frame the listener was at).
    #[test]
    fn a_jumps_marks_survive_the_drop() {
        let shared = RtShared::new();
        let (mut p, mut r) = ring(1 << 16, shared.clone(), 2, OutFormat::I16);
        r.set_rate(48_000);
        // The old list: 2000 untouched frames, with a mark of its own ahead (an old crossfade).
        let old: Vec<i32> = (0..4000i64).map(|i| ((i * 7_919_123) % (1 << 30)) as i32 | 0x1234).collect();
        for &v in &old {
            p.push(v).unwrap();
        }
        assert!(shared.marks.push(1500, true));
        assert!(shared.marks.push(1800, false));
        let mut out = vec![0u8; 3000 * 2 * 2];
        assert_eq!(r.render(&mut out, 300), 300);
        // The jump at timeline frame 300: its marks first (the block is raised: dithered).
        shared.jump_begin(shared.marks.next_index());
        assert!(shared.marks.push(300, true));
        // A render call between the marks and the drop: the old frames stay plain.
        let n = r.render(&mut out, 100);
        let got: Vec<i32> = out[..n * 4].as_chunks::<2>().0.iter().map(|c| (i16::from_ne_bytes(*c) as i32) << 16).collect();
        let plain: Vec<i32> = old[600..800].iter().map(|x| (x >> 16) << 16).collect();
        assert_eq!(got, plain, "the old frames before the drop: untouched");
        // The block (half a step above 1000: dithered gives 1000 and 1001, truncated 1000 only).
        let block = vec![(1000 << 16) | 0x8000; 4000];
        for &v in &block {
            p.push(v).unwrap();
        }
        // `written - played0`, from wherever the renderer is: the 100 frames it played meanwhile
        // were the old list's at the block's first timeline frames, so 1900 of the block remain.
        shared.jump_drop(2000 - 300);
        let mut done = 0;
        for n in [333usize, 777, 790] {
            done += r.render(&mut out[done * 4..], n);
        }
        assert_eq!(done, 1900);
        let left: Vec<i32> = out[..done * 4].as_chunks::<2>().0.iter().step_by(2).map(|c| i16::from_ne_bytes(*c) as i32).collect();
        assert!(left.iter().all(|v| *v == 1000 || *v == 1001), "the block only");
        for (from, to) in [(0usize, 64usize), (64, 1000), (1000, 1900)] {
            let ups = left[from..to].iter().filter(|v| **v == 1001).count();
            assert!(ups * 5 > to - from && ups * 5 < 4 * (to - from), "frames {from}..{to}: {ups} of {} dithered up", to - from);
        }
        assert!(r.processed() && shared.marks.is_empty() && !shared.jumping());
    }

    /// A jump that lands while the renderer checks its marks (its `jump_begin` and
    /// first mark between the renderer's reading of the ring and its peek at the marks) must not
    /// have that mark applied to the old frames, nor its later marks taken by the drop. The test
    /// hook puts the jump exactly there.
    #[test]
    fn a_jump_landing_during_the_mark_check_keeps_its_marks() {
        let shared = RtShared::new();
        let (mut p, mut r) = ring(1 << 16, shared.clone(), 2, OutFormat::I16);
        r.set_rate(48_000);
        let old: Vec<i32> = (0..4000i64).map(|i| ((i * 7_919_123) % (1 << 30)) as i32 | 0x1234).collect();
        for &v in &old {
            p.push(v).unwrap();
        }
        let mut out = vec![0u8; 3000 * 2 * 2];
        assert_eq!(r.render(&mut out, 300), 300);
        // The jump at timeline frame 300: the block raised for 1000 frames, then untouched.
        let s2 = shared.clone();
        test_hook::set(move || {
            s2.jump_begin(s2.marks.next_index());
            assert!(s2.marks.push(300, true));
            assert!(s2.marks.push(1300, false));
        });
        let n = r.render(&mut out, 100);
        let got: Vec<i32> = out[..n * 4].as_chunks::<2>().0.iter().map(|c| (i16::from_ne_bytes(*c) as i32) << 16).collect();
        let plain: Vec<i32> = old[600..800].iter().map(|x| (x >> 16) << 16).collect();
        assert_eq!(got, plain, "the old frames: untouched (the jump's mark held)");
        assert_eq!(shared.marks.len(), 2, "both of the jump's marks kept");
        let block = vec![(1000 << 16) | 0x8000; 4000];
        for &v in &block {
            p.push(v).unwrap();
        }
        shared.jump_drop(2000 - 300);
        let mut done = 0;
        for n in [333usize, 777, 790] {
            done += r.render(&mut out[done * 4..], n);
        }
        assert_eq!(done, 1900);
        let left: Vec<i32> = out[..done * 4].as_chunks::<2>().0.iter().step_by(2).map(|c| i16::from_ne_bytes(*c) as i32).collect();
        // Timeline frames 400..1300 of the block are raised (dithered: 1000 and 1001), 1300.. untouched (1000 only).
        let ups = left[..900].iter().filter(|v| **v == 1001).count();
        assert!(ups * 5 > 900 && ups * 5 < 4 * 900, "raised part dithered: {ups} of 900 up");
        assert!(left[900..].iter().all(|v| *v == 1000), "the untouched part after its mark: plain");
        assert!(!r.processed() && shared.marks.is_empty() && !shared.jumping());
    }

    #[test]
    fn mark_numbers_are_ordered_across_the_wrap() {
        assert!(precedes(1, 2) && !precedes(2, 2) && !precedes(3, 2));
        assert!(precedes(usize::MAX, 0) && precedes(usize::MAX - 5, 3) && !precedes(3, usize::MAX - 5));
    }

    /// Off our usb driver the software volume never applies by itself.
    #[test]
    fn software_volume_only_on_our_driver() {
        let shared = RtShared::new();
        shared.volume.enabled.store(true, Ordering::Relaxed);
        shared.volume.set_db(-30.0);
        let (mut p, mut r) = ring(1 << 16, shared.clone(), 2, OutFormat::I32);
        let mut k = 0i64;
        let mut out = vec![0u8; 512 * 2 * 4];
        let start = k;
        feed(&mut p, 1024, &mut k);
        r.render(&mut out, 512);
        let want: Vec<i32> = (0..1024).map(|i| (((start + i) * 7_919_123) % (1 << 31)) as i32 | 0x55).collect();
        assert_eq!(out_i32(&out), want);
    }
}
