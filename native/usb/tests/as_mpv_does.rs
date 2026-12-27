// SPDX-License-Identifier: GPL-3.0-or-later
//! The table's functions called as mpv calls them, on the engine's simulated DACs. (`cargo test --features sim`)
#![cfg(feature = "sim")]
use ahusb::*;
use std::ffi::{c_int, c_void};
use std::sync::Arc;
use std::time::{Duration, Instant};

struct Mpv {
    t: Table,
    link: Arc<Link>,
}

// (mpv calls from several threads, one at a time)
unsafe impl Send for Mpv {}
unsafe impl Sync for Mpv {}

impl Mpv {
    fn new() -> Mpv {
        let link = Arc::new(Link::new());
        let mut t = std::mem::MaybeUninit::<Table>::uninit();
        unsafe { ahusb_table(Arc::as_ptr(&link) as *mut c_void, t.as_mut_ptr()) };
        Mpv { t: unsafe { t.assume_init() }, link }
    }
    fn open(&self, rate: i32, ch: i32, kind: c_int) -> Option<(i32, i32)> {
        let (mut r, mut c) = (rate, ch);
        (unsafe { (self.t.open)(self.t.me, &mut r, &mut c, kind) } == 0).then_some((r, c))
    }
    fn state(&self) -> (i32, i32, f64, bool) {
        let (mut f, mut q, mut d, mut p) = (0, 0, 0.0, 0);
        unsafe { (self.t.state)(self.t.me, &mut f, &mut q, &mut d, &mut p) };
        (f, q, d, p != 0)
    }
    /// All of it, as fast as there is room; false when the DAC is gone.
    fn play<T: Copy>(&self, s: &[T], ch: usize, start: bool) -> bool {
        let mut at = 0;
        let mut started = !start;
        while at < s.len() {
            let st = self.state();
            // (gone: no more room, and nothing plays)
            if started && !st.3 && st.0 == 0 {
                return false;
            }
            let free = st.0 as usize;
            let n = free.min((s.len() - at) / ch);
            if n > 0 {
                let got = unsafe { (self.t.write)(self.t.me, s[at..].as_ptr() as *const c_void, n as c_int) };
                if got < 0 {
                    return false;
                }
                at += got as usize * ch;
            }
            if !started {
                started = true;
                unsafe { (self.t.start)(self.t.me) };
            }
            std::thread::sleep(Duration::from_millis(3));
        }
        true
    }
    fn wait_end(&self) {
        let until = Instant::now() + Duration::from_secs(3);
        while self.state().3 && Instant::now() < until {
            std::thread::sleep(Duration::from_millis(2));
        }
        std::thread::sleep(Duration::from_millis(80));
    }
}

/// Never two frames alike nearby, never quiet for long.
fn sound(frames: usize, bits: u32, seed: u64) -> Vec<i32> {
    let mut x = seed | 1;
    (0..frames * 2)
        .map(|_| {
            x ^= x << 13;
            x ^= x >> 7;
            x ^= x << 17;
            ((x >> 33) as i32) << (32 - bits)
        })
        .collect()
}

/// Bytes as samples on the left, whatever the slot.
fn received(sim: &heaven_usb::uac::sim::SimDac) -> Vec<i32> {
    let log = sim.log.lock().unwrap();
    let slot = log.streams.last().unwrap().3 as usize;
    assert!(log.violations.is_empty(), "{:?}", log.violations);
    log.received.chunks_exact(slot).map(|b| match slot { 2 => (i16::from_le_bytes([b[0], b[1]]) as i32) << 16, 3 => i32::from_le_bytes([0, b[0], b[1], b[2]]), _ => i32::from_le_bytes([b[0], b[1], b[2], b[3]]) }).collect()
}

/// Where `want` (after `skip` frames: the start fades in) lies in what came; every sample of it must follow.
fn found(all: &[i32], want: &[i32], what: &str) -> usize {
    let key = &want[..64];
    let at = all.windows(64).position(|w| w == key).unwrap_or_else(|| panic!("{what}: not there"));
    let n = want.len().min(all.len() - at);
    let first = (0..n).find(|&i| all[at + i] != want[i]);
    assert_eq!(first, None, "{what}: differs at sample {first:?} of {}", want.len());
    assert_eq!(n, want.len(), "{what}: cut short");
    at / 2
}

const FADE: usize = 48 * 26 * 2;
/// The driver's transfers on this DAC: eight of 8 ms, seven of them before the newest.
const QUEUED_MS: u64 = 56;

#[test]
fn sixteen_and_twenty_four_bits_arrive_as_they_are() {
    for (kind, bits, rate) in [(16, 16, 48000), (32, 24, 48000), (32, 24, 96000), (16, 16, 44100)] {
        let m = Mpv::new();
        let sim = m.link.pretend(true, 0.0, 1.0).unwrap();
        assert_eq!(m.open(rate, 2, kind), Some((rate, 2)));
        let s = sound(rate as usize, bits, 11);
        if kind == 16 { assert!(m.play(&s.iter().map(|v| (v >> 16) as i16).collect::<Vec<_>>(), 2, true)) } else { assert!(m.play(&s, 2, true)) }
        m.wait_end();
        found(&received(&sim), &s[FADE * 2..], &format!("{bits} bits at {rate}"));
        println!("{}", m.link.told());
        assert!(m.link.told().contains("deeper=0"));
    }
}

#[test]
fn more_bits_than_the_dac_keeps_are_dithered_and_said() {
    // (16 bits are all it has)
    let m = Mpv::new();
    m.link.pretend(false, 0.0, 1.0).unwrap();
    m.open(48000, 2, 32).unwrap();
    m.play(&sound(24000, 24, 5), 2, true);
    assert!(m.link.told().contains("deeper=1"), "{}", m.link.told());
}

/// Since engine 0.6.7 a DAC is opened at its widest words: 31 bits of sound arrive as they are, and our volume has room below 16.
#[test]
fn the_widest_words_are_used() {
    let m = Mpv::new();
    let sim = m.link.pretend(true, 0.0, 1.0).unwrap();
    m.open(48000, 2, 32).unwrap();
    let s = sound(48000, 31, 5);
    m.play(&s, 2, true);
    m.wait_end();
    found(&received(&sim), &s[FADE * 2..], "31 bits");
    assert!(m.link.told().contains("bits=32") && m.link.told().contains("deeper=0"), "{}", m.link.told());
    // a 16-bit film 30 dB down: more than its 65,536 steps are left
    let m = Mpv::new();
    let sim = m.link.pretend(true, 0.0, 0.5).unwrap();
    m.open(48000, 2, 16).unwrap();
    m.play(&sound(24000, 16, 9).iter().map(|v| (v >> 16) as i16).collect::<Vec<_>>(), 2, true);
    m.wait_end();
    let below = received(&sim).iter().filter(|v| **v & 0xffff != 0).count();
    assert!(below > 20_000, "only {below} samples finer than 16 bits");
}

#[test]
fn a_small_dac_asks_for_what_it_can_take() {
    let m = Mpv::new();
    m.link.pretend(false, 0.0, 1.0).unwrap();
    assert_eq!(m.open(44100, 2, 16), Some((48000, 2)));
    assert_eq!(m.open(48000, 6, 0), Some((48000, 2)));
    assert_eq!(m.open(48000, 2, 0), Some((48000, 2)));
}

#[test]
fn a_pause_loses_nothing() {
    let m = Mpv::new();
    let sim = m.link.pretend(true, 0.0, 1.0).unwrap();
    m.open(48000, 2, 32).unwrap();
    let s = sound(48000 * 2, 24, 3);
    let mpv = &m;
    std::thread::scope(|sc| {
        sc.spawn(move || {
            let mpv = mpv;
            std::thread::sleep(Duration::from_millis(700));
            unsafe { (mpv.t.pause)(mpv.t.me, 1) };
            std::thread::sleep(Duration::from_millis(400));
            let a = mpv.state().1;
            std::thread::sleep(Duration::from_millis(100));
            assert_eq!(a, mpv.state().1, "the ring stands still while paused");
            unsafe { (mpv.t.pause)(mpv.t.me, 0) };
        });
        m.play(&s, 2, true);
    });
    m.wait_end();
    let all = received(&sim);
    // before the pause and after it, with the two fades in between
    let end = &s[s.len() - 48000..];
    found(&all, end, "after the pause");
    let a = found(&all, &s[FADE * 2..FADE * 2 + 40000], "before the pause");
    let b = found(&all, end, "after the pause");
    let silence = (b - a) as i64 - ((s.len() - 48000 - FADE * 2) / 2) as i64;
    println!("silence in the pause: {} ms", silence / 48);
    assert!((silence / 48 - 500).abs() < 40, "nothing lost, nothing twice: {} ms", silence / 48);
}

#[test]
fn a_seek_drops_the_old_at_once() {
    let m = Mpv::new();
    let sim = m.link.pretend(true, 0.0, 1.0).unwrap();
    m.open(48000, 2, 16).unwrap();
    let (a, b) = (sound(30000, 16, 7), sound(30000, 16, 9));
    let to16 = |v: &[i32]| v.iter().map(|v| (v >> 16) as i16).collect::<Vec<_>>();
    m.play(&to16(&a), 2, true);
    let t = Instant::now();
    unsafe { (m.t.reset)(m.t.me) };
    println!("emptied in {:?}", t.elapsed());
    assert!(t.elapsed() < Duration::from_millis(50));
    assert_eq!(m.state().1, 0);
    assert!(!m.state().3);
    m.play(&to16(&b), 2, true);
    m.wait_end();
    let all = received(&sim);
    found(&all, &b[FADE * 2..], "the new place");
    assert!(all.windows(64).all(|w| w != &a[a.len() - 64..]), "the old end must not be heard");
    assert_eq!(sim.log.lock().unwrap().streams.len(), 1, "one stream all along: no clicks of a relay");
}

/// What mpv shows the picture by: when is this sample heard?
#[test]
fn the_delay_is_true() {
    let m = Mpv::new();
    let sim = m.link.pretend(true, 80.0, 1.0).unwrap();
    m.open(48000, 2, 16).unwrap();
    let mut s = vec![0i16; 48000 * 2 * 2];
    let mark = 48000 * 2;
    s[mark..mark + 200].fill(20000);
    let mut at = 0;
    let mut said = None;
    let mut started = false;
    while at < s.len() {
        let (free, _, delay, _) = m.state();
        if said.is_none() && at >= mark {
            said = Some(Instant::now() + Duration::from_secs_f64(delay - (at - mark) as f64 / 96000.0));
        }
        let n = (free as usize).min((s.len() - at) / 2).min(480);
        if n > 0 {
            at += unsafe { (m.t.write)(m.t.me, s[at..].as_ptr() as *const c_void, n as c_int) } as usize * 2;
        }
        if !started && at > 9600 {
            started = true;
            unsafe { (m.t.start)(m.t.me) };
        }
        if let Some(w) = said {
            // (the simulated DAC writes down what it is handed: heard once all that was queued before it has played)
            let there = sim.log.lock().unwrap().received.chunks_exact(2).rev().take(9600).any(|b| i16::from_le_bytes([b[0], b[1]]) == 20000);
            if there {
                let heard = Instant::now() + Duration::from_millis(QUEUED_MS);
                let off = heard.saturating_duration_since(w).as_secs_f64() - w.saturating_duration_since(heard).as_secs_f64();
                println!("heard {:.1} ms after the time that was said", off * 1000.0);
                assert!(off.abs() < 0.020, "{off}");
                return;
            }
        }
        std::thread::sleep(Duration::from_millis(1));
    }
    panic!("never heard");
}

#[test]
fn the_plug_is_pulled() {
    let m = Mpv::new();
    let sim = m.link.pretend(true, 0.0, 1.0).unwrap();
    m.open(48000, 2, 16).unwrap();
    let s: Vec<i16> = sound(48000 * 2, 16, 2).iter().map(|v| (v >> 16) as i16).collect();
    let (s2, t) = (sim.clone(), Instant::now());
    let h = std::thread::spawn(move || {
        std::thread::sleep(Duration::from_millis(500));
        s2.unplug();
    });
    assert!(!m.play(&s, 2, true), "writing says no");
    println!("noticed after {:?}", t.elapsed() - Duration::from_millis(500));
    assert!(t.elapsed() < Duration::from_millis(900));
    assert!(!m.state().3);
    h.join().unwrap();
    unsafe { (m.t.close)(m.t.me) };
    assert_eq!(m.open(48000, 2, 16), None);
    assert!(m.link.told().contains("gone=1"));
    assert!(t.elapsed() < Duration::from_millis(1500), "nobody waits for a DAC that is not there");
}

#[test]
fn next_film_another_rate_and_given_back() {
    let m = Mpv::new();
    let sim = m.link.pretend(true, 0.0, 1.0).unwrap();
    for (rate, seed) in [(48000, 21), (44100, 41), (96000, 61)] {
        m.open(rate, 2, 32).unwrap();
        let s = sound(rate as usize / 2, 24, seed);
        m.play(&s, 2, true);
        m.wait_end();
        found(&received(&sim), &s[FADE * 2..], &format!("at {rate}"));
        unsafe { (m.t.close)(m.t.me) };
    }
    m.link.give_back();
    assert_eq!(m.open(48000, 2, 16), None);
    assert!(m.link.told().starts_with("dac=\t"));
}

#[test]
fn mpv_waits_for_a_dac_that_is_being_taken() {
    let m = Mpv::new();
    m.link.expect(true);
    let l = m.link.clone();
    let h = std::thread::spawn(move || {
        std::thread::sleep(Duration::from_millis(100));
        assert!(l.told().contains("waiting=1"), "{}", l.told());
        l.pretend(true, 0.0, 0.5).unwrap();
    });
    let t = Instant::now();
    assert_eq!(m.open(48000, 2, 16), Some((48000, 2)));
    println!("waited {:?}", t.elapsed());
    h.join().unwrap();
    // never taken: it goes on without it soon
    m.link.give_back();
    m.link.expect(true);
    let l = m.link.clone();
    std::thread::spawn(move || {
        std::thread::sleep(Duration::from_millis(100));
        l.expect(false);
    });
    let t = Instant::now();
    assert_eq!(m.open(48000, 2, 16), None);
    assert!(t.elapsed() < Duration::from_millis(400));
}

/// It lists 96 kHz and refuses it: the next best is played, and nothing waits.
#[test]
fn a_rate_that_is_listed_and_refused() {
    let m = Mpv::new();
    m.link.pretend_that(true, 0.0, 1.0, |h, _| h.reads_back = heaven_usb::uac::sim::ReadBack::Always(48000)).unwrap();
    let t = Instant::now();
    assert_eq!(m.open(96000, 2, 32), Some((48000, 2)));
    println!("another rate after {:?}", t.elapsed());
}

/// It opens for nothing at all: mpv waits until the app has given it back, and only then goes on to Android.
#[test]
fn a_dac_that_refuses_everything() {
    let m = Mpv::new();
    m.link.pretend_that(true, 0.0, 1.0, |h, _| h.reads_back = heaven_usb::uac::sim::ReadBack::Always(12345)).unwrap();
    let l = m.link.clone();
    let h = std::thread::spawn(move || {
        let until = Instant::now() + Duration::from_secs(5);
        while !l.told().split('\t').any(|w| w.starts_with("refused=") && w.len() > 8) {
            assert!(Instant::now() < until, "never said: {}", l.told());
            std::thread::sleep(Duration::from_millis(20));
        }
        println!("{}", l.told());
        l.give_back();
        std::thread::sleep(Duration::from_millis(200));
        let back = Instant::now();
        l.expect(false);
        back
    });
    assert_eq!(m.open(48000, 2, 16), None);
    let now = Instant::now();
    let back = h.join().unwrap();
    assert!(now >= back, "not before Android has it");
}

/// Play and pause pressed as fast as anyone can: it always sounds after the last play.
#[test]
fn pause_and_play_in_a_hurry() {
    let m = Mpv::new();
    let sim = m.link.pretend(true, 0.0, 1.0).unwrap();
    m.open(48000, 2, 16).unwrap();
    let s: Vec<i16> = sound(9600, 16, 4).iter().map(|v| (v >> 16) as i16).collect();
    m.play(&s[..9600], 2, true);
    for k in 0..60u64 {
        unsafe { (m.t.pause)(m.t.me, 1) };
        std::thread::sleep(Duration::from_micros(k * 400));
        unsafe { (m.t.pause)(m.t.me, 0) };
        std::thread::sleep(Duration::from_millis(k % 5));
        let n = m.state().0;
        if n > 480 {
            unsafe { (m.t.write)(m.t.me, s.as_ptr() as *const c_void, 480) };
        }
    }
    let before = m.state().1;
    std::thread::sleep(Duration::from_millis(120));
    assert!(m.state().1 < before || before == 0, "it stands still with {before} waiting");
    drop(sim);
}

/// The end of a film faded and heard, not cut.
#[test]
fn closing_fades() {
    let m = Mpv::new();
    let sim = m.link.pretend(true, 0.0, 1.0).unwrap();
    m.open(48000, 2, 16).unwrap();
    m.play(&vec![20000i16; 48000], 2, true);
    std::thread::sleep(Duration::from_millis(60));
    unsafe { (m.t.close)(m.t.me) };
    let all = received(&sim);
    let end = all.iter().rposition(|v| *v != 0).unwrap();
    assert!((all[end] >> 16).abs() < 300, "cut at {}", all[end] >> 16);
}
