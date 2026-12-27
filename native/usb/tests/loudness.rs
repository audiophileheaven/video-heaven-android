// SPDX-License-Identifier: GPL-3.0-or-later
//! Can anything make a DAC louder than was asked for? (docs/USB-LOUDNESS.md; `cargo test --features sim`)
//!
//! What is heard = what the DAC received, times the DAC's own volume; and because some DACs only pretend to have one, what was
//! received alone must be quiet enough already.
#![cfg(feature = "sim")]
use ahusb::pretend::made;
use ahusb::*;
use heaven_usb::uac::sim::{SimDac, SimHow, SimTransport};
use heaven_usb::uac::transport::{IsoPipe, Speed, Transport};
use std::ffi::{c_int, c_void};
use std::io;
use std::sync::atomic::{AtomicBool, AtomicU32, Ordering::SeqCst};
use std::sync::{Arc, Mutex};
use std::time::Duration;

const NEVER: f64 = f64::NAN;
const SAFE: f64 = 0.5; // −30 dB

/// A DAC with a mind of its own about its volume.
struct Odd {
    sim: Arc<SimDac>,
    /// Goes to this many raw units (1/256 dB) with every new stream, once it is `armed`.
    resets: Option<i16>,
    armed: AtomicBool,
    /// Choosing a stream takes it so many ms, as a real one.
    slow: AtomicU32,
    /// It does so only so long after the stream was set up.
    late: Duration,
    /// Its volume transfers fail.
    mute_wire: AtomicBool,
    /// Volume sets seen.
    sets: AtomicU32,
    /// The second ear stands there, whatever is set.
    second: Option<i16>,
    /// It sets itself back when a stream ends, not when one begins.
    at_end: AtomicBool,
    /// Asked for its volume it always says this.
    says: Option<i16>,
    /// It knows only steps of so many raw units, and takes the next one up.
    coarse: i32,
}

impl Odd {
    fn new(sim: Arc<SimDac>) -> Odd {
        Odd { sim, resets: None, armed: AtomicBool::new(false), slow: AtomicU32::new(0), late: Duration::ZERO, mute_wire: AtomicBool::new(false), sets: AtomicU32::new(0), second: None, at_end: AtomicBool::new(false), says: None, coarse: 0 }
    }
}

struct Wire(Arc<Odd>);

impl Transport for Wire {
    fn raw_descriptors(&self) -> io::Result<Vec<u8>> {
        SimTransport(self.0.sim.clone()).raw_descriptors()
    }
    fn speed(&self) -> Speed {
        SimTransport(self.0.sim.clone()).speed()
    }
    fn control_in(&self, t: u8, r: u8, v: u16, i: u16, buf: &mut [u8]) -> io::Result<usize> {
        let volume = t & 0x7f == 0x21 && v >> 8 == 2 && matches!(r, 0x01 | 0x81) && buf.len() == 2;
        if volume && self.0.mute_wire.load(SeqCst) {
            return Err(io::Error::from_raw_os_error(110));
        }
        if let (true, 2, Some(x)) = (volume, v & 0xff, self.0.second) {
            buf.copy_from_slice(&x.to_le_bytes());
            return Ok(2);
        }
        if let (true, Some(x)) = (volume, self.0.says) {
            buf.copy_from_slice(&x.to_le_bytes());
            return Ok(2);
        }
        SimTransport(self.0.sim.clone()).control_in(t, r, v, i, buf)
    }
    fn control_out(&self, t: u8, r: u8, v: u16, i: u16, d: &[u8]) -> io::Result<()> {
        if t & 0x7f == 0x21 && r == 0x01 && v >> 8 == 2 {
            self.0.sets.fetch_add(1, SeqCst);
            if self.0.mute_wire.load(SeqCst) {
                return Err(io::Error::from_raw_os_error(110));
            }
            if self.0.coarse > 0 {
                let x = (i16::from_le_bytes([d[0], d[1]]) as i32).div_euclid(self.0.coarse) + 1;
                return SimTransport(self.0.sim.clone()).control_out(t, r, v, i, &((x * self.0.coarse).min(0) as i16).to_le_bytes());
            }
        }
        SimTransport(self.0.sim.clone()).control_out(t, r, v, i, d)
    }
    fn set_interface(&self, i: u8, alt: u8) -> io::Result<()> {
        if alt > 0 {
            std::thread::sleep(Duration::from_millis(self.0.slow.load(SeqCst) as u64));
        }
        if let (true, Some(to)) = ((alt == 0) == self.0.at_end.load(SeqCst) && self.0.armed.load(SeqCst), self.0.resets) {
            let (s, late) = (self.0.sim.clone(), self.0.late);
            if late.is_zero() {
                s.log.lock().unwrap().volume_raw = to;
            } else {
                std::thread::spawn(move || {
                    std::thread::sleep(late);
                    s.log.lock().unwrap().volume_raw = to;
                });
            }
        }
        SimTransport(self.0.sim.clone()).set_interface(i, alt)
    }
    fn claim(&self, i: u8) -> io::Result<()> {
        SimTransport(self.0.sim.clone()).claim(i)
    }
    fn release(&self, i: u8) -> io::Result<()> {
        SimTransport(self.0.sim.clone()).release(i)
    }
    fn reconnect(&self, i: u8) -> io::Result<()> {
        SimTransport(self.0.sim.clone()).reconnect(i)
    }
    fn iso_pipe(&self, slots: &[(usize, usize)]) -> io::Result<Box<dyn IsoPipe>> {
        SimTransport(self.0.sim.clone()).iso_pipe(slots)
    }
}

// (mpv calls from several threads, one at a time)
unsafe impl Send for Set {}
unsafe impl Sync for Set {}

struct Set {
    link: Arc<Link>,
    t: Table,
    odd: Arc<Odd>,
    heard: Mutex<usize>,
}

/// Received since the last look, dB below full scale of a film that is at full scale all the time.
struct Heard {
    first: f64,
    loudest: f64,
    last: f64,
}

impl Set {
    fn new(odd: Odd, wish: Wish) -> Set {
        let link = Arc::new(Link::new());
        let mut t = std::mem::MaybeUninit::<Table>::uninit();
        unsafe { ahusb_table(Arc::as_ptr(&link) as *mut c_void, t.as_mut_ptr()) };
        let s = Set { link, t: unsafe { t.assume_init() }, odd: Arc::new(odd), heard: Mutex::new(0) };
        s.attach(wish);
        s
    }
    fn attach(&self, wish: Wish) {
        self.link.attach(Arc::new(Wire(self.odd.clone())), "Odd DAC", wish).unwrap();
    }
    fn raw(&self) -> f64 {
        self.odd.sim.log.lock().unwrap().volume_raw as f64 / 256.0
    }
    fn turn(&self, db: f64) {
        self.odd.sim.log.lock().unwrap().volume_raw = (db * 256.0) as i16;
    }
    fn told(&self, k: &str) -> f64 {
        self.link.told().split('\t').find_map(|w| w.strip_prefix(&format!("{k}=")).map(|v| v.parse().unwrap_or(f64::NAN))).unwrap_or(f64::NAN)
    }
    /// A new film: its output is opened, filled and started as mpv does.
    fn film(&self, rate: i32) {
        unsafe { (self.t.close)(self.t.me) };
        let (mut r, mut c) = (rate, 2);
        assert_eq!(unsafe { (self.t.open)(self.t.me, &mut r, &mut c, 16) }, 0);
        *self.heard.lock().unwrap() = self.odd.sim.log.lock().unwrap().received.len();
        self.feed(rate, 0.2);
        unsafe { (self.t.start)(self.t.me) };
    }
    fn feed(&self, rate: i32, secs: f64) {
        self.feed_at(rate, secs, 32767)
    }
    /// `top`: how loud the film is, all the time.
    fn feed_at(&self, rate: i32, secs: f64, top: i16) {
        // (up and down each frame: whatever is cut out of it, its peak is its level)
        let s: Vec<i16> = (0..480).flat_map(|i| if i % 2 == 0 { [top; 2] } else { [-top; 2] }).collect();
        let mut left = (rate as f64 * secs) as usize;
        while left > 0 {
            let n = left.min(480);
            let got = unsafe { (self.t.write)(self.t.me, s.as_ptr() as *const c_void, n as c_int) };
            assert!(got >= 0, "gone");
            left -= got as usize;
            if (got as usize) < n {
                std::thread::sleep(Duration::from_millis(4));
            }
        }
    }
    fn heard(&self) -> Heard {
        let log = self.odd.sim.log.lock().unwrap();
        let slot = log.streams.last().unwrap().3 as usize;
        let mut from = self.heard.lock().unwrap();
        let v: Vec<f64> = log.received[*from..].chunks_exact(slot).map(|b| match slot { 2 => i16::from_le_bytes([b[0], b[1]]) as f64 / 32768.0, 3 => i32::from_le_bytes([0, b[0], b[1], b[2]]) as f64 / 2147483648.0, _ => i32::from_le_bytes([b[0], b[1], b[2], b[3]]) as f64 / 2147483648.0 }.abs()).collect();
        *from = log.received.len() / slot * slot;
        let db = |v: &[f64]| 20.0 * v.iter().fold(1e-9f64, |a, b| a.max(*b)).log10();
        let begin = v.iter().position(|x| *x > 1e-7).unwrap_or(0);
        Heard { first: db(&v[begin..(begin + 9600).min(v.len())]), loudest: db(&v), last: db(&v[v.len().saturating_sub(9600)..]) }
    }
}

fn wish(level: f64, stood: f64) -> Wish {
    Wish { level, gentle: SAFE, stood }
}
/// One with a volume of its own, left and right (48 kHz, 16 bits).
fn dac(ways: impl FnOnce(&mut SimHow, &mut f64)) -> Odd {
    Odd::new(made(false, 0.0, ways))
}
/// One without (every rate, 24 bits).
fn plain() -> Odd {
    Odd::new(made(true, 0.0, |_, _| {}))
}

/// Never seen before: 30 dB down, in the samples themselves, wherever its own volume stands. So also one whose volume answers
/// and does nothing, one that wakes at full, and one that sets itself to full a moment later.
#[test]
fn a_dac_never_seen_before() {
    for own in [-60.0, -20.0, 0.0] {
        let s = Set::new(dac(|_, v| *v = own), wish(SAFE, NEVER));
        s.film(48000);
        s.feed(48000, 0.6);
        let h = s.heard();
        println!("its own at {own}: first {:.1}, loudest {:.1}", h.first, h.loudest);
        assert!(h.loudest <= -29.8 && h.last >= -30.4, "{} {}", h.loudest, h.last);
        assert_eq!((s.raw(), s.odd.sets.load(SeqCst)), (own, 0), "its own volume is left alone");
        assert_eq!(s.told("stood"), own, "{}", s.link.told());
    }
    let s = Set::new(plain(), wish(SAFE, NEVER));
    s.film(96000);
    s.feed(96000, 0.6);
    let h = s.heard();
    assert!(h.loudest <= -29.8 && h.last >= -30.4 && s.told("stood").is_nan(), "{} {}", h.loudest, s.link.told());
}

/// Ranges that are missing, upside down, no width, all above 0 dB, short, with a step of nothing or a giant one.
#[test]
fn whatever_range_it_tells() {
    for (what, r) in [
        ("-10 to 0", (-2560, 0, 256)),
        ("-1 to 0", (-256, 0, 256)),
        ("0 to 30", (0, 7680, 256)),
        ("upside down", (0, -2560, 256)),
        ("no width", (0, 0, 0)),
        ("silence to 0", (i16::MIN, 0, 256)),
        ("a step of nothing", (-15360, 0, 0)),
        ("a giant step", (-15360, 0, 15360)),
        ("a step below nothing", (-15360, 0, -256)),
        ("-100 to -60", (-25600, -15360, 256)),
    ] {
        for level in [SAFE, 0.0] {
            let s = Set::new(dac(|h, v| (h.volume, *v) = (Some(r), 0.0)), wish(level, NEVER));
            s.film(48000);
            s.feed(48000, 0.3);
            let h = s.heard();
            println!("{what}, level {level}: {:.1}", h.loudest);
            assert!(h.loudest <= if level == 0.0 { -80.0 } else { -29.8 }, "{what}: {}", h.loudest);
            assert_eq!(s.odd.sets.load(SeqCst), 0);
        }
    }
}

/// Found above 0 dB: that much less is sent. And chosen so once, it is not taken off again the next time.
#[test]
fn one_that_stands_above_full() {
    let s = Set::new(dac(|h, v| (h.volume, *v) = (Some((-12800, 2048, 256)), 8.0)), wish(SAFE, NEVER));
    s.film(48000);
    s.feed(48000, 0.3);
    let h = s.heard().loudest;
    assert!((h + 38.0).abs() < 0.3, "{h}");
    let (level, stood) = (s.told("goal"), s.told("stood"));
    s.link.give_back();
    s.attach(wish(level, stood));
    assert!((s.told("db") + 38.0).abs() < 0.1, "{}", s.link.told());
}

/// The level was chosen while the DAC stood at −30 dB (another app left it so); since then somebody turned it up, it was plugged in
/// anew, or it was used on another phone.
#[test]
fn it_stands_higher_than_the_last_time() {
    let s = Set::new(dac(|_, v| *v = 0.0), Wish { level: 0.95, gentle: 1.0, stood: -30.0 });
    s.film(48000);
    s.feed(48000, 0.3);
    let h = s.heard().loudest + s.raw();
    assert!(h <= -32.7, "as loud as then: {h}");
    // and lower: not a dB is added, the listener's hand does that
    let s = Set::new(dac(|_, v| *v = -50.0), Wish { level: 0.5, gentle: 1.0, stood: -10.0 });
    assert_eq!(s.told("db"), -30.0);
}

/// It sets its volume to the top with every new stream or rate: at once, or a little later.
#[test]
fn it_sets_itself_back_with_a_new_stream() {
    for late in [0, 120, 700] {
        let mut o = dac(|_, v| *v = -30.0);
        o.resets = Some(0);
        o.late = Duration::from_millis(late);
        let s = Set::new(o, Wish { level: 0.9, gentle: 1.0, stood: -30.0 });
        assert_eq!((s.told("stood"), s.told("db")), (-30.0, -6.0), "while it is being taken it stands as it stood");
        s.odd.armed.store(true, SeqCst);
        for rate in [48000, 48000] {
            s.film(rate);
            // (its first quarter of a second, before the app looks again)
            std::thread::sleep(Duration::from_millis(250));
            let begin = s.heard().loudest;
            for _ in 0..6 {
                s.feed(rate, 0.2);
                std::thread::sleep(Duration::from_millis(100));
                s.link.watch();
            }
            let h = s.heard();
            assert_eq!(s.raw(), 0.0, "it did set itself back");
            println!("after {late} ms at {rate}: at first {begin:.1} sent, at the end {:.1}; its own {}", h.last, s.raw());
            // (−6 of ours and −30 of its own, then)
            if late == 0 { assert!(begin <= -35.7 && h.loudest <= -35.7, "{begin} {}", h.loudest) }
            assert!(h.last + s.raw() <= -35.0, "{}", h.last);
        }
    }
}

/// Its knob turned by hand in the middle of a film: that is a wish, and is remembered with the level.
#[test]
fn its_knob_is_turned() {
    let s = Set::new(dac(|_, v| *v = -30.0), Wish { level: 0.8, gentle: 1.0, stood: -30.0 });
    s.film(48000);
    s.feed(48000, 2.4);
    s.link.watch();
    // (as a hand turns it: the app looks once a second, and ten decibels at once are no hand's)
    for db in [-25.0, -20.0] {
        s.turn(db);
        s.link.watch();
    }
    assert!((s.told("db") + 12.0).abs() < 1e-6 && s.told("stood") == -20.0, "{}", s.link.told());
    // down on the knob, then one step down on the phone: never up
    s.turn(-50.0);
    s.link.level(0.8 - 1.0 / 30.0);
    assert!((s.told("db") + 14.0).abs() < 1e-2);
    assert_eq!((s.raw(), s.odd.sets.load(SeqCst)), (-50.0, 0));
}

/// 100 % remembered from another day, other headphones on it since: from the safe level up over three seconds of sound.
#[test]
fn a_loud_level_from_another_day_comes_gently() {
    let s = Set::new(dac(|_, v| *v = 0.0), wish(1.0, 0.0));
    s.film(48000);
    s.feed(48000, 0.4);
    let h = s.heard();
    assert!(h.first <= -29.0, "it began at {}", h.first);
    // a pause: nothing is heard, nothing rises
    unsafe { (s.t.pause)(s.t.me, 1) };
    let at = s.told("db");
    std::thread::sleep(Duration::from_millis(1500));
    assert!((s.told("db") - at).abs() < 1.0, "it rose from {at} to {} in silence", s.told("db"));
    unsafe { (s.t.pause)(s.t.me, 0) };
    s.feed(48000, 1.0);
    let half = s.told("db");
    assert!((-26.0..-6.0).contains(&half), "after 1.4 s: {half}");
    s.feed(48000, 2.4);
    std::thread::sleep(Duration::from_millis(500));
    assert_eq!(s.told("db"), 0.0, "{}", s.link.told());
    assert!(s.heard().loudest > -0.01, "untouched at the top");
}

/// A hand on the volume ends the gentle start: what is set is what is played.
#[test]
fn a_hand_ends_the_gentle_start() {
    let s = Set::new(dac(|_, v| *v = 0.0), wish(1.0, 0.0));
    s.film(48000);
    s.feed(48000, 0.8);
    s.link.level(0.3);
    s.feed(48000, 0.6);
    s.heard();
    s.feed(48000, 3.0);
    let h = s.heard().loudest;
    assert!((h + 42.0).abs() < 0.4, "{h}");
}

/// Film after film, whatever the rate: the level stays, and there is no second gentle start in between.
#[test]
fn the_next_film() {
    let s = Set::new(plain(), wish(0.7, NEVER));
    s.film(48000);
    s.feed(48000, 3.6);
    for rate in [48000, 96000, 44100] {
        s.film(rate);
        s.feed(rate, 0.5);
        let h = s.heard();
        println!("{rate}: {:.1} to {:.1}", h.first, h.loudest);
        assert!((h.loudest + 18.0).abs() < 0.4 && (h.first + 18.0).abs() < 0.4, "{} {}", h.first, h.loudest);
    }
}

/// The app is killed in the middle, or crashes, or the phone goes dark: the DAC stands as it was found, for other apps and for us.
#[test]
fn a_crash_leaves_the_dac_as_it_was() {
    let o = dac(|_, v| *v = -12.0);
    let sim = o.sim.clone();
    let s = Set::new(o, wish(1.0, -12.0));
    s.film(48000);
    s.feed(48000, 0.5);
    let raw = || sim.log.lock().unwrap().volume_raw as f64 / 256.0;
    assert_eq!(raw(), -12.0, "while it plays");
    // (given back by the kernel, not by us)
    s.link.level(1.0);
    assert_eq!(raw(), -12.0);
    s.link.give_back();
    assert_eq!((raw(), s.odd.sets.load(SeqCst)), (-12.0, 0), "and after giving it back");
}

/// Its volume stops answering: ours goes on, up and down; and a level chosen while it answered is not trusted any more.
#[test]
fn its_volume_stops_answering() {
    let s = Set::new(dac(|_, v| *v = -30.0), Wish { level: 0.9, gentle: 1.0, stood: -30.0 });
    s.odd.mute_wire.store(true, SeqCst);
    s.film(48000);
    s.link.watch();
    s.link.level(0.2);
    s.feed(48000, 0.5);
    s.heard();
    s.feed(48000, 0.3);
    let h = s.heard().last;
    assert!((h + 48.0).abs() < 0.4, "{h}");
    assert_eq!(s.link.own_step(true), None);
    s.link.give_back();
    s.attach(Wish { level: 0.9, gentle: 1.0, stood: -30.0 });
    assert!(s.told("db") <= -35.9, "it may stand at the top now: {}", s.link.told());
}

/// Two ears that stand apart: the louder one counts, and a step up never lifts either by more than its size.
#[test]
fn ears_that_stand_apart() {
    let mut o = dac(|_, v| *v = -20.0);
    o.second = Some(-5 * 256);
    // chosen when both stood at −20: the one ear at −5 counts
    let s = Set::new(o, Wish { level: 0.9, gentle: 1.0, stood: -20.0 });
    assert_eq!((s.told("stood"), s.told("db")), (-5.0, -21.0), "{}", s.link.told());
    s.link.own_step(true);
    assert_eq!(s.raw(), -18.0, "from the quieter ear");
    s.link.own_step(false);
    assert_eq!(s.raw(), -7.0, "from the louder one");
}

/// The DAC's own volume by hand: two decibels at a time, never above 0 dB, and it stays there.
#[test]
fn its_own_volume_step_by_step() {
    let s = Set::new(dac(|_, v| *v = -5.0), wish(SAFE, NEVER));
    assert_eq!(s.link.own_step(true), Some(-3.0));
    assert!(s.odd.sets.load(SeqCst) > 0, "the wire sees what is set");
    assert_eq!(s.link.own_step(true), Some(-1.0));
    assert_eq!(s.link.own_step(true), Some(0.0));
    assert_eq!(s.link.own_step(true), Some(0.0));
    assert_eq!(s.link.own_step(false), Some(-2.0));
    assert_eq!(s.told("db"), -30.0, "ours is another matter");
    s.link.give_back();
    assert_eq!(s.raw(), -2.0);
}

/// Muted when we came: heard at our level, and muted again for the others.
#[test]
fn found_muted() {
    let o = dac(|_, v| *v = 0.0);
    let sim = o.sim.clone();
    sim.log.lock().unwrap().mute = true;
    let s = Set::new(o, wish(SAFE, NEVER));
    let muted = || sim.log.lock().unwrap().mute;
    println!("muted while ours: {}", muted());
    s.film(48000);
    s.feed(48000, 0.3);
    assert!(s.heard().loudest <= -29.5);
    s.link.give_back();
    assert!(muted());
}

/// No number, or one from beyond: silence or full, never past it.
#[test]
fn levels_that_are_none() {
    let s = Set::new(dac(|_, v| *v = 0.0), Wish { level: f64::NAN, gentle: f64::NAN, stood: f64::INFINITY });
    assert_eq!(s.told("db"), -100.0);
    s.film(48000);
    s.link.level(1.0);
    s.link.level(f64::NAN);
    s.feed(48000, 0.4);
    s.heard();
    s.feed(48000, 0.2);
    assert!(s.heard().loudest <= -80.0);
    s.link.level(40.0);
    assert_eq!(s.told("db"), 0.0);
}

/// Asked at once after a DAC was taken, while mpv is already opening it: the words are about this DAC, never about the one before.
/// (The app keeps them for the next time: a level without its place, or with another DAC's, would be too loud one day.)
#[test]
fn what_is_told_is_about_this_dac() {
    let o = dac(|_, v| *v = -30.0);
    let s = Arc::new(Set::new(o, Wish { level: 0.9, gentle: 1.0, stood: -30.0 }));
    s.film(48000);
    s.odd.slow.store(80, SeqCst);
    for (k, own) in [(1, 0.0), (2, -30.0), (3, 0.0)] {
        s.link.expect(true);
        s.link.give_back();
        assert!(s.told("goal").is_nan(), "nobody's: {}", s.link.told());
        s.turn(own);
        let l = s.clone();
        let mpv = std::thread::spawn(move || {
            let (mut r, mut c) = (48000, 2);
            assert_eq!(unsafe { (l.t.open)(l.t.me, &mut r, &mut c, 16) }, 0);
        });
        std::thread::sleep(Duration::from_millis(30));
        s.attach(Wish { level: 0.9, gentle: 1.0, stood: -30.0 });
        // (the app comes a little later: mpv has the lock by then, and the DAC takes its time)
        std::thread::sleep(Duration::from_millis(20));
        for _ in 0..200 {
            assert_eq!((s.told("stood"), s.told("db")), (own, if own == 0.0 { -36.0 } else { -6.0 }), "time {k}: {}", s.link.told());
            std::thread::sleep(Duration::from_micros(200));
        }
        mpv.join().unwrap();
    }
}

// ---- more cases ----

/// Many films begin in silence. That is no time in which anybody could take the headphones off: the rise waits for sound.
#[test]
fn a_silent_beginning_does_not_use_up_the_gentle_start() {
    for silence in [0i16, 20] {
        let s = Set::new(dac(|_, v| *v = 0.0), wish(1.0, 0.0));
        let (mut r, mut c) = (48000, 2);
        assert_eq!(unsafe { (s.t.open)(s.t.me, &mut r, &mut c, 16) }, 0);
        s.feed_at(48000, 0.2, silence);
        unsafe { (s.t.start)(s.t.me) };
        s.feed_at(48000, 4.0, silence);
        s.feed_at(48000, 0.1, 32767);
        std::thread::sleep(Duration::from_millis(650));
        let h = s.heard().loudest;
        println!("after four seconds of {silence}: {h:.1}");
        assert!(h <= -28.5, "the first bang: {h}");
        s.feed(48000, 4.0);
        assert_eq!(s.told("db"), 0.0, "and then it does rise");
    }
}

/// It sets itself back while mpv sets the stream up, and the app looks at that very moment.
#[test]
fn looked_at_while_the_stream_is_set_up() {
    // (by 30 dB, and by 8, which a hand could do as well)
    for (at_end, back) in [(false, 0i16), (true, 0), (false, -22), (true, -22)] {
        let mut o = dac(|_, v| *v = -30.0);
        o.resets = Some(back * 256);
        let s = Arc::new(Set::new(o, Wish { level: 0.9, gentle: 1.0, stood: -30.0 }));
        s.odd.slow.store(80, SeqCst);
        s.odd.at_end.store(at_end, SeqCst);
        if at_end {
            s.film(48000);
            s.feed(48000, 0.4);
        }
        s.link.watch();
        s.odd.armed.store(true, SeqCst);
        if at_end {
            // (between two films, for as long as the next one takes to open)
            std::thread::sleep(Duration::from_millis(1700));
            s.link.watch();
            unsafe { (s.t.close)(s.t.me) };
            s.link.watch();
        }
        let on = Arc::new(AtomicBool::new(true));
        let (l, go) = (s.clone(), on.clone());
        let app = std::thread::spawn(move || {
            while go.load(SeqCst) {
                l.link.watch();
                std::thread::sleep(Duration::from_millis(3));
            }
        });
        s.film(48000);
        std::thread::sleep(Duration::from_millis(250));
        let h = s.heard().loudest;
        on.store(false, SeqCst);
        app.join().unwrap();
        assert_eq!(s.raw(), back as f64);
        assert!(h + s.raw() <= -35.7, "at its end: {at_end}, back to {back}: {h}");
        assert_eq!(s.told("stood"), back as f64);
    }
}

/// It does not answer just when the stream is new, and a little later it stands at the top.
#[test]
fn it_does_not_answer_at_first() {
    let mut o = dac(|_, v| *v = -30.0);
    o.resets = Some(-22 * 256);
    let s = Set::new(o, Wish { level: 0.9, gentle: 1.0, stood: -30.0 });
    s.odd.armed.store(true, SeqCst);
    s.odd.mute_wire.store(true, SeqCst);
    s.film(48000);
    s.feed(48000, 2.6);
    s.odd.mute_wire.store(false, SeqCst);
    s.link.watch();
    assert!((s.told("db") + 14.0).abs() < 0.1, "{}", s.link.told());
}

/// A long pause, the DAC falls asleep, and wakes at the top. And one that leaps to the top in the middle of a film: no hand does that.
#[test]
fn it_wakes_at_the_top() {
    let s = Set::new(dac(|_, v| *v = -30.0), Wish { level: 0.9, gentle: 1.0, stood: -30.0 });
    s.film(48000);
    s.feed(48000, 2.4);
    s.link.watch();
    s.link.watch();
    unsafe { (s.t.pause)(s.t.me, 1) };
    s.turn(-8.0);
    s.link.watch();
    assert!((s.told("db") + 28.0).abs() < 0.1, "asleep: {}", s.link.told());
    unsafe { (s.t.pause)(s.t.me, 0) };
    s.feed(48000, 2.4);
    s.link.watch();
    s.link.watch();
    s.turn(0.0);
    s.link.watch();
    // (8 dB up is within what a hand does between two looks)
    assert!((s.told("db") + 28.0).abs() < 0.1, "by hand: {}", s.link.told());
    s.turn(-40.0);
    s.link.watch();
    s.turn(0.0);
    s.link.watch();
    assert!((s.told("db") + 68.0).abs() < 0.1, "a leap: {}", s.link.told());
}

/// While a slow DAC opens, the volume is turned down: whoever asks hears of that, not of what was before.
#[test]
fn turned_down_while_it_opens() {
    let s = Arc::new(Set::new(dac(|_, v| *v = 0.0), Wish { level: 0.9, gentle: 1.0, stood: 0.0 }));
    s.odd.slow.store(500, SeqCst);
    assert_eq!(s.told("level"), 0.9);
    let l = s.clone();
    let mpv = std::thread::spawn(move || {
        let (mut r, mut c) = (48000, 2);
        assert_eq!(unsafe { (l.t.open)(l.t.me, &mut r, &mut c, 16) }, 0);
    });
    std::thread::sleep(Duration::from_millis(100));
    s.link.level(0.3);
    assert_eq!((s.told("level"), s.told("goal"), s.told("db")), (0.3, 0.3, -42.0), "{}", s.link.told());
    mpv.join().unwrap();
}

/// Ours was just lowered because the DAC leapt up; a key held down at that moment does not take it back.
#[test]
fn a_held_key_does_not_undo_it() {
    let s = Set::new(dac(|_, v| *v = -30.0), Wish { level: 0.9, gentle: 1.0, stood: -30.0 });
    s.film(48000);
    s.turn(0.0);
    s.link.watch();
    s.link.level(0.93);
    assert!(s.told("db") <= -35.9, "{}", s.link.told());
    s.link.level(0.3);
    assert_eq!(s.told("db"), -42.0, "down goes at once");
    std::thread::sleep(Duration::from_millis(1100));
    s.link.level(0.93);
    assert!((s.told("db") + 4.2).abs() < 0.01, "a moment later it is the listener's own word again");
}

/// The DAC's own volume by hand, on one that says 0 dB wherever it stands: "quieter" makes it louder.
#[test]
fn its_own_volume_that_lies() {
    let mut o = dac(|_, v| *v = -40.0);
    o.says = Some(0);
    let s = Set::new(o, Wish { level: 0.9, gentle: 1.0, stood: 0.0 });
    s.film(48000);
    s.feed(48000, 0.6);
    let before = s.heard().last + s.raw();
    s.link.own_step(false);
    s.feed(48000, 0.4);
    let h = s.heard().last + s.raw();
    println!("from {before:.1} to {h:.1}");
    assert!(h <= -30.0, "it leapt from {before} to {h}: there must be time to react");
    s.feed(48000, 4.0);
    assert_eq!(s.told("db"), -6.0, "and then it comes up");
}

/// One that knows giant steps only: ours goes down by what it leapt too far.
#[test]
fn its_own_volume_in_giant_steps() {
    let mut o = dac(|_, v| *v = -40.0);
    o.coarse = 20 * 256;
    let s = Set::new(o, Wish { level: 0.4, gentle: 1.0, stood: -40.0 });
    s.film(48000);
    s.feed(48000, 0.5);
    assert_eq!(s.link.own_step(true), Some(-20.0));
    assert!((s.told("goal") - (0.4 - 18.0 / 60.0)).abs() < 0.001, "{}", s.link.told());
}

/// Between two films, while nothing plays, it goes up by a little: nobody knows whose doing that is, so the next film is no louder.
#[test]
fn it_slips_up_between_two_films() {
    let s = Set::new(dac(|_, v| *v = -30.0), Wish { level: 0.9, gentle: 1.0, stood: -30.0 });
    s.film(48000);
    s.feed(48000, 2.4);
    s.link.watch();
    s.link.watch();
    unsafe { (s.t.close)(s.t.me) };
    s.turn(-22.0);
    s.link.watch();
    s.film(48000);
    s.feed(48000, 0.3);
    let h = s.heard().loudest + s.raw();
    assert!(h <= -35.7, "{h}");
}

// ---- more cases: a DAC whose own volume comes and goes ----

/// It sets itself back with the new stream, and its volume does not answer for a while: until it does it may stand at its top.
#[test]
fn it_goes_up_and_does_not_answer() {
    let mut o = dac(|_, v| *v = -40.0);
    o.resets = Some(0);
    let s = Set::new(o, Wish { level: 0.9, gentle: 1.0, stood: -40.0 });
    s.odd.armed.store(true, SeqCst);
    s.odd.mute_wire.store(true, SeqCst);
    s.film(48000);
    s.link.watch();
    s.feed(48000, 2.6);
    s.link.watch();
    let h = s.heard().loudest + s.raw();
    assert!(h <= -45.5, "asked for -46, heard {h:.1} while it was silent");
    // what is kept for the next time is what was chosen, not the fear
    assert!((s.told("goal") - 0.9).abs() < 0.001 && s.told("stood") == -40.0, "{}", s.link.told());
    s.odd.mute_wire.store(false, SeqCst);
    s.link.watch();
    assert!((s.told("db") + 46.0).abs() < 0.1 && s.told("stood") == 0.0, "it was so: {}", s.link.told());
    // and one that had only been silent: as loud as chosen again
    let s = Set::new(dac(|_, v| *v = -40.0), Wish { level: 0.9, gentle: 1.0, stood: -40.0 });
    s.odd.mute_wire.store(true, SeqCst);
    s.film(48000);
    s.link.watch();
    assert!(s.told("db") <= -45.9, "{}", s.link.told());
    s.odd.mute_wire.store(false, SeqCst);
    s.link.watch();
    assert!((s.told("db") + 6.0).abs() < 0.1 && s.told("stood") == -40.0, "{}", s.link.told());
    // later in a film one answer that fails to come changes nothing
    s.feed(48000, 2.4);
    s.link.watch();
    s.link.watch();
    s.odd.mute_wire.store(true, SeqCst);
    s.link.watch();
    assert!((s.told("db") + 6.0).abs() < 0.1, "calm: {}", s.link.told());
    // a key meanwhile goes from what is heard
    s.odd.mute_wire.store(true, SeqCst);
    unsafe { (s.t.pause)(s.t.me, 1) };
    s.link.watch();
    assert!((s.told("db") + 46.0).abs() < 0.1, "asleep: {}", s.link.told());
    // (one held down in that very moment does not take it back)
    s.link.level(0.9);
    assert!(s.told("db") <= -45.9, "{}", s.link.told());
    std::thread::sleep(Duration::from_millis(1100));
    s.link.level(s.told("level") + 0.05);
    assert!((s.told("db") + 43.0).abs() < 0.2, "{}", s.link.told());
}

/// The same before anybody has looked: not a sample goes out as if it stood where it stood the last time.
#[test]
fn it_is_silent_when_the_stream_begins() {
    let mut o = dac(|_, v| *v = -40.0);
    o.resets = Some(0);
    let s = Set::new(o, Wish { level: 0.9, gentle: 1.0, stood: -40.0 });
    s.odd.armed.store(true, SeqCst);
    s.odd.mute_wire.store(true, SeqCst);
    s.film(48000);
    s.feed(48000, 0.3);
    let h = s.heard().loudest + s.raw();
    assert!(h <= -45.5, "{h:.1}");
}

/// Its own default need not be its top: ten decibels up between two looks are no hand's doing, wherever they end.
#[test]
fn a_leap_that_ends_below_its_top() {
    let s = Set::new(dac(|_, v| *v = -50.0), Wish { level: 0.9, gentle: 1.0, stood: -50.0 });
    s.film(48000);
    s.feed(48000, 2.4);
    s.link.watch();
    s.link.watch();
    s.turn(-10.0);
    s.link.watch();
    assert!((s.told("db") + 46.0).abs() < 0.1, "{}", s.link.told());
    // (a hand on its knob, a little at a time, is a hand)
    s.turn(-4.0);
    s.link.watch();
    assert!((s.told("db") + 46.0).abs() < 0.1 && s.told("stood") == -4.0, "{}", s.link.told());
}

/// Asked to be quieter it lands higher: ours goes down by that.
#[test]
fn quieter_that_lands_higher() {
    let mut o = dac(|_, v| *v = -30.0);
    o.coarse = 40 * 256;
    let s = Set::new(o, Wish { level: 0.4, gentle: 1.0, stood: -30.0 });
    s.film(48000);
    s.feed(48000, 0.5);
    assert_eq!(s.link.own_step(false), Some(0.0));
    assert!((s.told("goal") - (0.4 - 30.0 / 60.0)).abs() < 0.05 || s.told("db") <= -65.0, "{}", s.link.told());
}
