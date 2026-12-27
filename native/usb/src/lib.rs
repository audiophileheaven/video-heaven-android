// SPDX-License-Identifier: GPL-3.0-or-later
//! mpv's sound into the engine's USB driver (docs/USB-SOUND.md).
//!
//! mpv's audio output (`ao_heaven.c`) calls the functions of [`Table`]; the app attaches and gives back the DAC. In between
//! lie the engine's ring and renderer, used exactly as its own player uses them: the pump's thread takes from the ring and never
//! waits for anybody.
//!
//! Threads: mpv calls the table's functions from one thread at a time (its audio lock). The app calls the rest from its own.
//! Everything meets in one lock, held for moments only; the pump never takes it.

use std::ffi::{CStr, CString, c_char, c_double, c_int, c_void};
use std::sync::atomic::Ordering::{Acquire, Relaxed, Release, SeqCst};
use std::sync::{Arc, Condvar, Mutex, MutexGuard};
use std::time::{Duration, Instant};

use heaven_usb::dsd::DsdOut;
use heaven_usb::events::EventLog;
use heaven_usb::out::UsbOut;
use heaven_usb::pcm::{OutFormat, SampleKind, StreamFormat};
use heaven_usb::rt::{FADE_IN, FADE_OUT, RtShared, SongKind, Touch, ring};
use heaven_usb::uac::{UsbDac, control};
use heaven_usb::uac::transport::Transport;
use heaven_usb::volume::{SOFT_MIN_DB, SoftVolume};

/// How much sound waits here for the DAC. A seek empties it, so it costs nothing in quickness; it carries over a busy phone (200 ms ran
/// dry on the emulator when the screen went dark: mpv lets go of the picture's decoder then, and stands still meanwhile).
const RING_MS: usize = 400;

// ---- loudness (docs/USB-LOUDNESS.md) ----
//
// One rule: OUR volume, made in the samples, carries the whole level, on every DAC. The DAC's own volume is never relied on: some
// answer to it correctly and do nothing, some set it back by themselves with a new rate, some forget one ear. It is looked at, never
// moved (but by the person's own hand, [`Link::own_step`]), and when it is found higher than it stood when the level was chosen, ours
// starts that much lower. So whatever a DAC does, the sound is at most as loud as our volume says.

/// The volume from its lowest to its highest place, in dB. Lower than that nobody hears a film.
const SPAN_DB: f64 = 60.0;
/// From the safe level up to one chosen another day, over this much sound: there is time to take the headphones off.
const RISE_S: f64 = 3.0;
/// Quieter than this is no sound that anybody would jump at, or be warned by (part of full scale: −50 dB).
const HEARD: i32 = 6_790_000;
/// So long after a film began to sound a DAC may still be setting its volume back by itself; later it is somebody's hand,
const YOUNG: Duration = Duration::from_secs(2);
/// unless it goes up by so much between two looks (a second), wherever it ends: then ours goes down by it.
const LEAP_DB: f64 = 10.0;
/// So long after ours was lowered for it, a key held down or a finger does not raise it again.
const GRACE: Duration = Duration::from_secs(1);
/// One step of the DAC's own volume.
const OWN_STEP_DB: f64 = 2.0;
/// So long mpv waits at our output for the app's word: a DAC that is just being taken, or one that refused and is on its way
/// back to Android. The app always ends it; this is for the day it does not.
const TAKING: Duration = Duration::from_secs(6);

/// What mpv hands over.
const INT16: c_int = 16;
const INT32: c_int = 32;
const FLOAT: c_int = 0;

/// The functions `ao_heaven.c` calls; the same struct stands in `native/patches/mpv-02-ao-heaven.patch`.
#[repr(C)]
pub struct Table {
    pub me: *mut c_void,
    /// 0 when the DAC plays this (rate and channels may come back changed: mpv converts); below 0: it does not.
    pub open: unsafe extern "C" fn(*mut c_void, *mut c_int, *mut c_int, c_int) -> c_int,
    /// Interleaved frames; returns how many went in, below 0 when the DAC is gone.
    pub write: unsafe extern "C" fn(*mut c_void, *const c_void, c_int) -> c_int,
    pub state: unsafe extern "C" fn(*mut c_void, *mut c_int, *mut c_int, *mut c_double, *mut c_int),
    pub start: unsafe extern "C" fn(*mut c_void),
    pub pause: unsafe extern "C" fn(*mut c_void, c_int),
    pub reset: unsafe extern "C" fn(*mut c_void),
    pub close: unsafe extern "C" fn(*mut c_void),
}

struct Playing {
    out: UsbOut,
    into: rtrb::Producer<i32>,
    shared: Arc<RtShared>,
    channels: usize,
    rate: u32,
    kind: c_int,
    /// Frames the ring holds when full.
    room: usize,
    started: bool,
    /// Frames ever written, by the renderer's own count.
    written: u64,
    /// The ring ran empty at this time: what the driver has queued is still to be heard.
    empty: Option<Instant>,
    /// Bits the DAC keeps of a sample.
    bits: u32,
    /// Some whole-number sample had more bits than the DAC keeps: dithered from there on, and said.
    deeper: bool,
    says: String,
    /// What was written and not heard yet: up to which frame, and is there any sound in it (for the gentle start).
    sounds: std::collections::VecDeque<(u64, bool)>,
    /// Frames heard when the gentle start was moved on last.
    risen: u64,
}

impl Playing {
    fn queued(&self) -> usize {
        self.room - self.into.slots() / self.channels
    }

    fn late(&self) -> f64 {
        self.shared.out_delay_frames.load(Relaxed) as f64 / self.rate as f64
    }
}

/// The level a person chose, and what is needed to find it again on another day without a fright.
#[derive(Clone, Copy, Debug)]
pub struct Wish {
    /// 0 to 1.
    pub level: f64,
    /// Never louder than this in the first moment; from there it rises to `level`.
    pub gentle: f64,
    /// Where the DAC's own volume stood when `level` was chosen, in dB; not a number: never seen, or it has none.
    pub stood: f64,
}

/// Where our volume goes, and how the DAC's own stands beside it. Held for moments only, never while the DAC is spoken to.
#[derive(Default)]
struct Loud {
    /// dB.
    goal: f64,
    /// How far it has come there (a gentle start is on its way).
    on: f64,
    /// Taken off for now: its own volume does not answer, so it may stand at its top.
    held: f64,
    /// The gentle start: from this many dB, and seconds of sound heard of it.
    rise: Option<(f64, f64)>,
    /// Where the DAC's own volume stood when our level was chosen: these two belong together.
    stood: Option<f64>,
    /// Where it was seen last.
    seen: Option<f64>,
    /// A film sounds since long enough at this time. None: a stream is being set up or closed, or it pauses; then a DAC may do anything.
    calm: Option<Instant>,
    /// It has answered since then.
    answered: bool,
    /// Ours was lowered for it.
    lowered: Option<Instant>,
    /// Its own volume was moved by hand since it was taken.
    tried: bool,
}

impl Loud {
    fn apply(&self, soft: &SoftVolume) {
        soft.set_db((self.on - self.held).max(SOFT_MIN_DB));
    }

    /// Long enough into a film for its own volume to be trusted: then a change is somebody's hand.
    fn calm(&self) -> bool {
        self.answered && self.calm.is_some_and(|t| Instant::now() >= t)
    }

    /// Its own volume does not answer while a DAC may do anything with it: until it does, it is taken to stand at its `top`. What was chosen,
    /// and where it stood then, stays as it was.
    fn fear(&mut self, soft: &SoftVolume, top: f64) {
        let held = louder(top, self.stood);
        if !self.calm() && held > self.held {
            self.held = held;
            self.lowered = Some(Instant::now());
            self.apply(soft);
        }
    }

    /// The DAC stands higher than it stood: ours goes down by as much. True when it did. (Lower: nothing; a hand will do that.)
    fn meet(&mut self, soft: &SoftVolume, now: f64) -> bool {
        self.seen = Some(now);
        self.held = 0.0;
        let more = louder(now, self.stood);
        if more <= 0.25 {
            self.stood = self.stood.or(self.seen);
            self.apply(soft);
            return false;
        }
        self.stood = Some(now);
        self.lowered = Some(Instant::now());
        self.goal = (self.goal - more).max(SOFT_MIN_DB);
        if let Some((from, _)) = &mut self.rise {
            *from = (*from - more).max(SOFT_MIN_DB);
        }
        self.on = (self.on - more).max(SOFT_MIN_DB);
        self.apply(soft);
        true
    }

    /// Anything may happen to the DAC's own volume from now on.
    fn unsettled(&mut self) {
        self.calm = None;
        self.answered = false;
    }
}

/// The driver's reason, in the words the app has always shown.
fn failed(why: String) -> String {
    format!("output failed: {why}")
}

/// By how many dB a DAC's own volume makes the same sound louder than when the level was chosen (never known: than at 0 dB).
fn louder(now: f64, stood: Option<f64>) -> f64 {
    let more = now - stood.unwrap_or(0.0);
    if more.is_finite() { more.max(0.0) } else { 0.0 }
}

/// A DAC, and the wire to it for what the driver does not ask.
#[derive(Clone)]
struct Door {
    dac: Arc<UsbDac>,
    wire: Arc<dyn Transport>,
}

impl Door {
    /// The channels of its own volume, as the driver found them.
    fn channels(&self) -> Option<(u8, Vec<u8>)> {
        let id = self.dac.volume_unit()?;
        let u = self.dac.model.units.iter().find(|u| u.id == id)?;
        Some((id, if u.master_volume { vec![0] } else { (1..=u.channel_volume.len() as u8).collect() }))
    }

    /// Every channel's volume now, asked anew: the quietest and the loudest, in dB. None: it has none, or does not answer (asked twice).
    fn stands(&self) -> Option<(f64, f64)> {
        let (id, ch) = self.channels()?;
        let ask = || {
            let v: Vec<_> = ch.iter().map_while(|&c| control::read_volume(&*self.wire, &self.dac.model, id, c, false).ok()).collect();
            (v.len() == ch.len()).then(|| v.iter().fold((f64::MAX, f64::MIN), |(a, b), x| (a.min(x.db), b.max(x.db))))
        };
        ask().or_else(ask)
    }

    /// As loud as its own volume can make it (0 dB, if it never said), if it has one.
    fn top(&self) -> Option<f64> {
        self.dac.volume_unit().map(|_| self.dac.volume().map_or(0.0, |v| v.max_db.max(0.0)))
    }
}

#[derive(Default)]
struct Inner {
    dac: Option<Door>,
    /// It was muted when we came: muted again when we go.
    was_muted: bool,
    /// The DAC is ours, and did not open for this film: why. The app gives it back.
    refused: String,
    play: Option<Playing>,
    /// The DAC went away, or the driver failed: until the next one is attached, opening says no.
    why: String,
    /// The app is taking a DAC now: mpv may open already and waits for it, so nothing of the film goes elsewhere.
    taking: bool,
    /// mpv waits (its old output is closed by then: the DAC may be taken from Android without a sound on the phone).
    waiting: bool,
    #[cfg(feature = "sim")]
    sim: Option<Arc<heaven_usb::uac::sim::SimDac>>,
}

pub struct Link {
    inner: Mutex<Inner>,
    there: Condvar,
    /// The same DAC for whoever turns the volume: that never waits for an output that is just being opened.
    turn: Mutex<Option<Door>>,
    soft: Arc<SoftVolume>,
    loud: Mutex<Loud>,
    log: EventLog,
    told: Mutex<u64>,
    /// What was said last of the DAC and of its stream (the level is always asked anew).
    last: Mutex<(String, String)>,
}

impl Link {
    pub fn new() -> Link {
        Link { inner: Mutex::default(), there: Condvar::new(), turn: Mutex::default(), soft: Arc::default(), loud: Mutex::default(), log: EventLog::new(), told: Mutex::new(0), last: Mutex::default() }
    }

    fn lock(&self) -> MutexGuard<'_, Inner> {
        self.inner.lock().unwrap_or_else(|p| p.into_inner())
    }

    fn loud(&self) -> MutexGuard<'_, Loud> {
        self.loud.lock().unwrap_or_else(|p| p.into_inner())
    }

    fn door(&self) -> Option<Door> {
        self.turn.lock().unwrap_or_else(|p| p.into_inner()).clone()
    }

    /// A DAC is about to be taken (true), or will not be (false).
    pub fn expect(&self, on: bool) {
        self.lock().taking = on;
        self.there.notify_all();
    }

    /// The level stands before a single sample can go out.
    pub fn attach(&self, t: Arc<dyn Transport>, name: &str, wish: Wish) -> Result<(), String> {
        self.let_go();
        let r = UsbDac::attach(t.clone(), name, false, &self.log);
        let mut i = self.lock();
        i.taking = false;
        self.there.notify_all();
        let dac = r.inspect_err(|e| i.why = e.clone())?;
        let door = Door { dac, wire: t };
        let stood = wish.stood.is_finite().then_some(wish.stood);
        // (it has one and does not answer, or had one the last time: then it may stand at the top)
        let now = door.stands().map(|v| v.1).or((door.dac.volume_unit().is_some() || stood.is_some()).then_some(0.0));
        let goal = (soft_place(wish.level) - now.map_or(0.0, |n| louder(n, stood))).max(SOFT_MIN_DB);
        let first = goal.min(soft_place(wish.gentle));
        self.soft.enabled.store(true, Release);
        self.soft.set_db(first);
        *self.loud() = Loud { goal, on: first, rise: (goal > first).then_some((first, 0.0)), stood: now, seen: now, ..Loud::default() };
        // (muted, nobody would ever hear a film; at our level it may sound)
        i.was_muted = door.dac.volume().and_then(|v| v.muted) == Some(true) && door.dac.set_mute(false).is_ok();
        i.why.clear();
        i.refused.clear();
        *self.turn.lock().unwrap_or_else(|p| p.into_inner()) = Some(door.clone());
        i.dac = Some(door);
        self.write_down(&i);
        Ok(())
    }

    /// Whoever asks next hears of this DAC, also while mpv already holds the lock to open it.
    fn write_down(&self, i: &Inner) {
        *self.last.lock().unwrap_or_else(|p| p.into_inner()) = self.words(i);
    }

    fn let_go(&self) {
        let mut i = self.lock();
        if let Some(p) = i.play.take() {
            finish(p);
        }
        i.refused.clear();
        *self.turn.lock().unwrap_or_else(|p| p.into_inner()) = None;
        let muted = std::mem::take(&mut i.was_muted);
        if let Some(d) = i.dac.take() {
            // (its own volume needs no putting back: it was not touched)
            if muted && !d.dac.is_gone() {
                let _ = d.dac.set_mute(true);
            }
            d.dac.detach(&self.log);
        }
        self.write_down(&i);
    }

    /// Fades, stops, lets go. Android may have the DAC again afterwards.
    pub fn give_back(&self) {
        self.let_go();
        // (`taking` stays as it is: the next film may already wait for the DAC to come again)
        self.lock().why = "given back to Android".into();
    }

    /// Waits while the app says so.
    fn wait<'a>(&'a self, mut i: MutexGuard<'a, Inner>) -> MutexGuard<'a, Inner> {
        i.waiting = true;
        i = self.there.wait_timeout_while(i, TAKING, |i| i.taking).unwrap_or_else(|p| p.into_inner()).0;
        i.waiting = false;
        i
    }

    fn open(&self, rate: u32, channels: u32, kind: c_int) -> Result<(u32, u32), String> {
        let mut i = self.lock();
        if i.taking {
            i = self.wait(i);
        }
        let door = i.dac.clone().filter(|d| !d.dac.is_gone()).ok_or_else(|| if i.why.is_empty() { "no DAC".to_string() } else { i.why.clone() })?;
        // (from the old stream's end on)
        self.loud().unsettled();
        if let Some(p) = i.play.take() {
            finish(p);
        }
        match self.play(door.dac.clone(), rate, channels, kind) {
            Ok(p) => {
                // Silence goes out already, not a sample of the film. A DAC may set its volume back when its stream is set up anew.
                match (door.stands(), door.top()) {
                    (Some((_, now)), _) => {
                        if self.loud().meet(&self.soft, now) {
                            self.log.notice(heaven_usb::events::Stage::Usb, format!("its own volume went up to {now:.1} dB with the new stream: ours is lower by as much"));
                        }
                    }
                    (None, Some(top)) => self.loud().fear(&self.soft, top),
                    _ => {}
                }
                let form = (p.rate, p.channels as u32);
                i.play = Some(p);
                i.refused.clear();
                Ok(form)
            }
            Err(e) => {
                // Android has no sound card of it while it is ours: mpv's next output would be the phone's speaker. So mpv waits
                // here until the app has given the DAC back (pulled out: the app pauses the film).
                self.log.warn(heaven_usb::events::Stage::Usb, format!("does not play here: {e}"));
                i.refused = e.clone();
                i.taking = true;
                drop(self.wait(i));
                Err(e)
            }
        }
    }

    fn play(&self, dac: Arc<UsbDac>, rate: u32, channels: u32, kind: c_int) -> Result<Playing, String> {
        dac.ask_again();
        // mpv's 32-bit whole numbers are mostly 24-bit files in larger words: asked for as 24 first, and watched (`write`)
        let bits = if kind == INT16 { 16 } else if kind == INT32 { 24 } else { 32 };
        let film = StreamFormat { rate, channels, bits, kind: if kind == FLOAT { SampleKind::Float } else { SampleKind::Int }, dsd: DsdOut::Pcm, converted: None };
        let mut last = String::new();
        // (a rate the DAC lists and then refuses goes off its list, so the next turn asks for another)
        for _ in 0..8 {
            let mut src = film;
            if let Err(e) = dac.choose(&src) {
                // (mpv makes the rate and the channels, better placed than we are: it knows the film's channel layout)
                let Some(t) = dac.fit(&src) else { return Err(if last.is_empty() { e } else { last }) };
                (src.rate, src.channels) = (t.rate, t.channels);
            }
            let ch = src.channels as usize;
            let room = src.rate as usize * RING_MS / 1000;
            let shared = RtShared::with_volume(self.soft.clone());
            shared.on_usb.store(true, Relaxed);
            // silent until mpv says start: the ring fills meanwhile
            shared.held.store(true, SeqCst);
            let (into, mut renderer) = ring(room * ch, shared.clone(), ch, OutFormat::I32);
            renderer.set_rate(src.rate);
            let mut out = UsbOut::new(dac.clone());
            let n = match out.open(&src, renderer, &self.log) {
                Ok(n) => n,
                Err((e, _)) if !dac.is_gone() => {
                    last = failed(e);
                    continue;
                }
                Err((e, _)) => return Err(failed(e)),
            };
            if let Err(e) = out.start() {
                out.close();
                return Err(failed(e));
            }
            return Ok(Playing {
                out,
                into,
                shared,
                channels: ch,
                rate: src.rate,
                kind,
                room,
                started: false,
                written: 0,
                empty: None,
                bits: n.bits,
                // (fewer bits than 24: the engine dithers from the first sample on)
                deeper: kind == INT32 && !n.source_bits_kept,
                says: n.said.verdict,
                sounds: Default::default(),
                risen: 0,
            });
        }
        Err(last)
    }

    /// # Safety
    /// `data` holds `frames` interleaved frames of the kind given to `open`.
    unsafe fn write(&self, data: *const c_void, frames: usize) -> c_int {
        let mut i = self.lock();
        let Some(p) = i.play.as_mut() else { return -1 };
        if p.shared.error.load(Acquire) != 0 {
            return -1;
        }
        let n = frames.min(p.into.slots() / p.channels);
        let samples = n * p.channels;
        if n == 0 {
            return 0;
        }
        // whole numbers deeper than the DAC: from here on the renderer dithers them (said before they are in the ring)
        if p.kind == INT32 && !p.deeper && p.bits < 32 {
            let s = unsafe { std::slice::from_raw_parts(data as *const i32, samples) };
            if s.iter().any(|v| v & ((1i64 << (32 - p.bits)) - 1) as i32 != 0) {
                p.deeper = true;
                p.shared.marks.push(p.written, Touch { mixed: false, song: SongKind::Whole(32) });
            }
        }
        let Ok(chunk) = p.into.write_chunk_uninit(samples) else { return 0 };
        let sound = match p.kind {
            INT16 => {
                let s = unsafe { std::slice::from_raw_parts(data as *const i16, samples) };
                let sound = s.iter().any(|v| (*v as i32).abs() > HEARD >> 16);
                chunk.fill_from_iter(s.iter().map(|v| (*v as i32) << 16));
                sound
            }
            INT32 => {
                let s = unsafe { std::slice::from_raw_parts(data as *const i32, samples) };
                chunk.fill_from_iter(s.iter().copied());
                s.iter().any(|v| v.unsigned_abs() > HEARD as u32)
            }
            _ => {
                let s = unsafe { std::slice::from_raw_parts(data as *const f32, samples) };
                // (past full scale it is held there, as the engine does)
                chunk.fill_from_iter(s.iter().map(|v| (*v as f64 * 2_147_483_648.0).round().clamp(-2_147_483_648.0, 2_147_483_647.0) as i32));
                s.iter().any(|v| v.abs() as f64 * 2_147_483_648.0 > HEARD as f64)
            }
        };
        p.written += n as u64;
        p.empty = None;
        match p.sounds.back_mut() {
            Some((to, was)) if *was == sound => *to = p.written,
            _ => p.sounds.push_back((p.written, sound)),
        }
        self.rise(p);
        n as c_int
    }

    /// The gentle start goes on with the sound that was heard, not with the clock, and not with a film's silent beginning.
    fn rise(&self, p: &mut Playing) {
        let heard = p.written.saturating_sub(p.queued() as u64);
        let mut more = 0;
        while let Some(&(to, sound)) = p.sounds.front() {
            let end = to.min(heard);
            if sound {
                more += end.saturating_sub(p.risen);
            }
            p.risen = p.risen.max(end);
            if to > heard {
                break;
            }
            p.sounds.pop_front();
        }
        if !p.started || more == 0 {
            return;
        }
        let mut l = self.loud();
        let goal = l.goal;
        let Some((from, secs)) = &mut l.rise else { return };
        *secs += more as f64 / p.rate as f64;
        let x = (*secs / RISE_S).min(1.0);
        let on = if x < 1.0 { *from + (goal - *from) * x * x * (3.0 - 2.0 * x) } else { goal };
        if x >= 1.0 {
            l.rise = None;
        }
        l.on = on;
        l.apply(&self.soft);
    }

    fn state(&self) -> (usize, usize, f64, bool) {
        let mut i = self.lock();
        let Some(p) = i.play.as_mut() else { return (0, 0, 0.0, false) };
        let queued = p.queued();
        let gone = p.shared.error.load(Acquire) != 0;
        let late = p.late();
        let mut left = late;
        if queued == 0 && p.started {
            let since = p.empty.get_or_insert_with(Instant::now).elapsed().as_secs_f64();
            left = (late - since).max(0.0);
        }
        let running = p.started && !gone && (queued > 0 || left > 0.0);
        (if gone { 0 } else { p.room - queued }, queued, queued as f64 / p.rate as f64 + if p.started { left } else { late }, running)
    }

    fn start(&self) {
        if let Some(p) = self.lock().play.as_mut() {
            p.started = true;
            p.shared.fade_req.store(FADE_IN, Release);
            self.sounds_from_now();
        }
    }

    fn sounds_from_now(&self) {
        let mut l = self.loud();
        l.unsettled();
        l.calm = Some(Instant::now() + YOUNG);
    }

    fn pause(&self, on: bool) {
        // (in a long pause a DAC may fall asleep, and wake at another volume)
        if on { self.loud().unsettled() } else { self.sounds_from_now() }
        if let Some(p) = self.lock().play.as_ref() {
            // (waited for: a fade asked for and called off within the same moment would end in silence that nobody lifts)
            if on { fade_out(p) } else { p.shared.fade_req.store(FADE_IN, Release) }
        }
    }

    /// Everything waiting is dropped behind a short fade; the DAC goes on hearing silence.
    fn reset(&self) {
        let mut i = self.lock();
        let Some(p) = i.play.as_mut() else { return };
        p.started = false;
        p.empty = None;
        fade_out(p);
        p.shared.jump_begin(p.shared.marks.next_index());
        p.shared.jump_drop(p.queued() as u64);
        let until = Instant::now() + Duration::from_millis(60);
        while p.shared.drop_pending() && Instant::now() < until && p.shared.error.load(Acquire) == 0 {
            std::thread::sleep(Duration::from_millis(1));
        }
        // (marks count what was rendered: a dropped frame never is)
        p.written = p.shared.audio_frames.load(Acquire);
        p.sounds.clear();
        p.risen = p.written;
        if p.deeper {
            p.shared.marks.push(p.written, Touch { mixed: false, song: SongKind::Whole(32) });
        }
    }

    fn close(&self) {
        self.loud().unsettled();
        let mut i = self.lock();
        if let Some(p) = i.play.take() {
            finish(p);
        }
    }

    /// One line for the app: `key=value` pairs, `says` last.
    ///
    /// Never waits: while an output opens or closes it says what it said last.
    pub fn told(&self) -> String {
        let mut last = self.last.lock().unwrap_or_else(|p| p.into_inner());
        match self.inner.try_lock() {
            Ok(i) => *last = self.words(&i),
            Err(std::sync::TryLockError::Poisoned(p)) => *last = self.words(&p.into_inner()),
            Err(std::sync::TryLockError::WouldBlock) => {}
        }
        if last.1.is_empty() {
            return last.0.clone();
        }
        // (the level never waits, and is never an old one: somebody may turn it while a slow DAC opens)
        let l = self.loud();
        let stood = l.stood.map_or(String::new(), |v| format!("{v:.2}"));
        format!("{}\tlevel={:.4}\tdb={:.2}\tgoal={:.4}\tstood={stood}{}", last.0, at(self.soft.db()), self.soft.db(), at(l.goal), last.1)
    }

    /// Of the DAC, and of its stream; the second is empty when there is no DAC.
    fn words(&self, i: &Inner) -> (String, String) {
        let Some(d) = &i.dac else { return (format!("dac=\twaiting={}\tsays={}", i.waiting as u8, i.why), String::new()) };
        let head = format!("dac={}\trefused={}\tgone={}", d.dac.name, i.refused.replace(['\t', '\n'], " "), d.dac.is_gone() as u8);
        let mut s = format!("\tplaying={}", i.play.is_some() as u8);
        if let Some(p) = &i.play {
            let st = p.out.stats();
            s += &format!(
                "\trate={}\tchannels={}\tbits={}\tkind={}\tdeeper={}\tqueued={}\tplayed={}\tunderruns={}\tdry={}\terrors={}\tfailed={}\tsays={}",
                p.rate,
                p.channels,
                p.bits,
                p.kind,
                p.deeper as u8,
                p.queued(),
                p.shared.audio_frames.load(Relaxed),
                p.shared.underruns.load(Relaxed),
                st.map_or(0, |s| s.queue_dry.load(Relaxed)),
                st.map_or(0, |s| s.packet_errors.load(Relaxed)),
                p.shared.error.load(Relaxed),
                p.says
            );
        }
        (head, s)
    }

    /// Our volume, 0 to 1, by a person's hand: a gentle start is over then. Never waits for the DAC.
    pub fn level(&self, to: f64) {
        let mut l = self.loud();
        let mut goal = soft_place(to);
        // (ours went down for the DAC this very moment: a key held down does not take that back)
        if l.lowered.is_some_and(|t| t.elapsed() < GRACE) {
            goal = goal.min(l.goal - l.held);
        }
        (l.goal, l.on, l.held) = (goal, goal, 0.0);
        l.rise = None;
        // chosen by ear, with the DAC as it stands now
        l.stood = l.seen.or(l.stood);
        l.apply(&self.soft);
    }

    /// Looks where the DAC's own volume stands. Now and then, and more often after a film has begun; speaks to the DAC.
    pub fn watch(&self) {
        let Some((d, top)) = self.door().and_then(|d| d.top().map(|t| (d, t))) else { return };
        let Some((_, now)) = d.stands() else { return self.loud().fear(&self.soft, top) };
        let mut l = self.loud();
        let calm = l.calm();
        // (wherever it ends: a DAC's own default need not be its top)
        let leap = l.seen.is_some_and(|s| now - s >= LEAP_DB);
        l.answered = l.calm.is_some();
        if calm && !leap {
            // (somebody turned its knob: that is how loud it is wanted)
            l.seen = Some(now);
            l.stood = l.seen;
            l.held = 0.0;
            l.apply(&self.soft);
        } else if l.meet(&self.soft, now) {
            self.log.notice(heaven_usb::events::Stage::Usb, format!("its own volume went up to {now:.1} dB by itself: ours is lower by as much"));
        }
    }

    /// One step of the DAC's own volume, by a person's hand: it stays there, for other apps too. Never above 0 dB. Where it stands then.
    ///
    /// What a DAC says of its volume need not be so. The first step after it was taken is made with ours turned down, which then comes up
    /// like a gentle start; and when it went further up than it was asked to, ours goes down by that.
    pub fn own_step(&self, up: bool) -> Option<f64> {
        let d = self.door()?;
        let (low, high) = d.stands()?;
        // (no ear by more than one step: the quieter one leads the way up, the louder one down)
        let to = if up { (low + OWN_STEP_DB).min(low.max(0.0)) } else { high - OWN_STEP_DB };
        let first = {
            let mut l = self.loud();
            let from = self.soft.db().min(-SPAN_DB / 2.0);
            let first = !std::mem::replace(&mut l.tried, true) && self.soft.db() > from;
            if first {
                l.rise = Some((from, 0.0));
                l.on = from;
                l.apply(&self.soft);
            }
            first
        };
        if first {
            // (the volume glides for a tenth of a second, and the driver's queue lies before the DAC)
            std::thread::sleep(Duration::from_millis(220));
        }
        if let Err(e) = d.dac.set_volume_db(to) {
            self.log.warn(heaven_usb::events::Stage::Usb, format!("its own volume: {e}"));
        }
        let now = d.stands()?.1;
        let mut l = self.loud();
        l.seen = Some(now);
        l.stood = Some(now);
        // (further up than it was asked to; or up at all, asked to go down)
        let most = if up { to + 1.5 } else { high };
        if now > most {
            l.stood = Some(if up { to } else { high });
            l.meet(&self.soft, now);
        }
        Some(now)
    }

    /// What the driver wrote into its log since the last time.
    pub fn log(&self) -> String {
        let mut from = self.told.lock().unwrap_or_else(|p| p.into_inner());
        let new = self.log.since(*from);
        if let Some(l) = new.last() {
            *from = l.seq;
        }
        new.iter().map(|e| e.text.replace('\n', " ")).collect::<Vec<_>>().join("\n")
    }
}

impl Default for Link {
    fn default() -> Self {
        Link::new()
    }
}

/// 0 to 1 as dB of our volume; the lowest place is silence, and so is what is no number.
fn soft_place(level: f64) -> f64 {
    let l = if level.is_finite() { level.clamp(0.0, 1.0) } else { 0.0 };
    // (what the screen calls 0 % is silent)
    if l < 0.005 { SOFT_MIN_DB } else { -SPAN_DB * (1.0 - l) }
}

fn at(db: f64) -> f64 {
    if db <= SOFT_MIN_DB { 0.0 } else { (1.0 + db / SPAN_DB).clamp(0.0, 1.0) }
}

/// Faded, heard to its end, closed.
fn finish(mut p: Playing) {
    let sounding = p.started && !p.shared.held.load(Acquire);
    fade_out(&p);
    if sounding && p.shared.error.load(Acquire) == 0 {
        // (the fade still lies in the driver's queue: closed now, the DAC would hear a cut in full sound)
        std::thread::sleep(Duration::from_secs_f64(p.late().min(0.12)));
    }
    p.out.close();
}

fn fade_out(p: &Playing) {
    if p.shared.held.load(Acquire) {
        return;
    }
    p.shared.fade_req.store(FADE_OUT, Release);
    let until = Instant::now() + Duration::from_millis(60);
    while !p.shared.held.load(Acquire) && Instant::now() < until && p.shared.error.load(Acquire) == 0 {
        // (an empty ring has nothing to fade, and then it never says so)
        if p.queued() == 0 {
            p.shared.held.store(true, Release);
            return;
        }
        std::thread::sleep(Duration::from_millis(1));
    }
    p.shared.held.store(true, Release);
}

// ---- for C ----

unsafe fn link<'a>(me: *mut c_void) -> &'a Link {
    unsafe { &*(me as *const Link) }
}

unsafe extern "C" fn t_open(me: *mut c_void, rate: *mut c_int, channels: *mut c_int, kind: c_int) -> c_int {
    let l = unsafe { link(me) };
    match l.open(unsafe { *rate } as u32, unsafe { *channels } as u32, kind) {
        Ok((r, c)) => {
            unsafe {
                *rate = r as c_int;
                *channels = c as c_int;
            }
            0
        }
        Err(_) => -1,
    }
}
unsafe extern "C" fn t_write(me: *mut c_void, data: *const c_void, frames: c_int) -> c_int {
    unsafe { link(me).write(data, frames.max(0) as usize) }
}
unsafe extern "C" fn t_state(me: *mut c_void, free: *mut c_int, queued: *mut c_int, delay: *mut c_double, playing: *mut c_int) {
    let (f, q, d, p) = unsafe { link(me) }.state();
    unsafe {
        *free = f as c_int;
        *queued = q as c_int;
        *delay = d;
        *playing = p as c_int;
    }
}
unsafe extern "C" fn t_start(me: *mut c_void) {
    unsafe { link(me) }.start()
}
unsafe extern "C" fn t_pause(me: *mut c_void, on: c_int) {
    unsafe { link(me) }.pause(on != 0)
}
unsafe extern "C" fn t_reset(me: *mut c_void) {
    unsafe { link(me) }.reset()
}
unsafe extern "C" fn t_close(me: *mut c_void) {
    unsafe { link(me) }.close()
}

/// The link lives as long as the app.
#[unsafe(no_mangle)]
pub extern "C" fn ahusb_new() -> *mut c_void {
    Box::into_raw(Box::new(Link::new())) as *mut c_void
}

/// # Safety
/// `me` is from [`ahusb_new`].
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ahusb_table(me: *mut c_void, out: *mut Table) {
    unsafe { *out = Table { me, open: t_open, write: t_write, state: t_state, start: t_start, pause: t_pause, reset: t_reset, close: t_close } }
}

fn say(r: Result<(), String>) -> *mut c_char {
    match r {
        Ok(()) => std::ptr::null_mut(),
        Err(e) => CString::new(e.replace('\0', " ")).unwrap_or_default().into_raw(),
    }
}

/// Android's file descriptor of a DAC whose interfaces the app has claimed; the level as in [`Wish`]. Null when it is ours now, else
/// why not ([`ahusb_free`]).
///
/// # Safety
/// `me` is from [`ahusb_new`]; `name` ends with a zero.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ahusb_attach(me: *mut c_void, fd: c_int, name: *const c_char, level: c_double, gentle: c_double, stood: c_double) -> *mut c_char {
    let name = unsafe { CStr::from_ptr(name) }.to_string_lossy();
    say(heaven_usb::uac::usbfs::UsbFs::from_raw_fd(fd).map_err(|e| e.to_string()).and_then(|t| unsafe { link(me) }.attach(Arc::new(Arc::new(t)), &name, Wish { level, gentle, stood })))
}

/// # Safety
/// `me` is from [`ahusb_new`].
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ahusb_expect(me: *mut c_void, on: c_int) {
    unsafe { link(me) }.expect(on != 0)
}

/// The interfaces the driver needs of a device, by its raw descriptors; how many, at most `max`.
///
/// # Safety
/// `raw` holds `len` bytes, `out` room for `max`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ahusb_interfaces(raw: *const u8, len: c_int, configuration: c_int, out: *mut u8, max: c_int) -> c_int {
    let ids = heaven_usb::uac::driver_interfaces(unsafe { std::slice::from_raw_parts(raw, len.max(0) as usize) }, Some(configuration as u8));
    let n = ids.len().min(max.max(0) as usize);
    unsafe { std::ptr::copy_nonoverlapping(ids.as_ptr(), out, n) };
    n as c_int
}

/// # Safety
/// `me` is from [`ahusb_new`].
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ahusb_give_back(me: *mut c_void) {
    unsafe { link(me) }.give_back()
}

/// # Safety
/// `me` is from [`ahusb_new`].
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ahusb_told(me: *mut c_void) -> *mut c_char {
    CString::new(unsafe { link(me) }.told().replace('\0', " ")).unwrap_or_default().into_raw()
}

/// # Safety
/// `me` is from [`ahusb_new`].
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ahusb_log(me: *mut c_void) -> *mut c_char {
    CString::new(unsafe { link(me) }.log().replace('\0', " ")).unwrap_or_default().into_raw()
}

/// # Safety
/// `me` is from [`ahusb_new`].
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ahusb_level(me: *mut c_void, to: c_double) {
    unsafe { link(me) }.level(to)
}

/// # Safety
/// `me` is from [`ahusb_new`].
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ahusb_watch(me: *mut c_void) {
    unsafe { link(me) }.watch()
}

/// Where the DAC's own volume stands after a step, in dB; not a number: it has none.
///
/// # Safety
/// `me` is from [`ahusb_new`].
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ahusb_own_step(me: *mut c_void, up: c_int) -> c_double {
    unsafe { link(me) }.own_step(up != 0).unwrap_or(f64::NAN)
}

/// # Safety
/// `s` came from one of the functions above.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ahusb_free(s: *mut c_char) {
    if !s.is_null() {
        drop(unsafe { CString::from_raw(s) });
    }
}

#[cfg(feature = "sim")]
pub mod pretend;

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn places() {
        assert_eq!((soft_place(1.0), soft_place(0.5), soft_place(0.0), soft_place(1e-5)), (0.0, -30.0, SOFT_MIN_DB, SOFT_MIN_DB));
        assert_eq!((soft_place(7.0), soft_place(-7.0), soft_place(f64::NAN), soft_place(f64::INFINITY)), (0.0, SOFT_MIN_DB, SOFT_MIN_DB, SOFT_MIN_DB));
        for l in [0.0, 0.1, 0.5, 0.99, 1.0] {
            assert!((at(soft_place(l)) - l).abs() < 1e-9);
        }
    }

    #[test]
    fn a_dac_that_stands_higher() {
        assert_eq!(louder(-10.0, Some(-30.0)), 20.0);
        assert_eq!(louder(-30.0, Some(-10.0)), 0.0);
        assert_eq!(louder(-30.0, None), 0.0);
        assert_eq!(louder(8.0, None), 8.0);
        assert_eq!(louder(8.0, Some(8.0)), 0.0);
        assert_eq!(louder(f64::NAN, Some(-10.0)), 0.0);
    }
}
