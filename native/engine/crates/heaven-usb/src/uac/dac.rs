// SPDX-License-Identifier: GPL-3.0-or-later
//! A USB DAC handed to the driver: attach (read descriptors, ask the
//! clock for its real rates, read the volume), choose an alt setting for a
//! source, set and confirm the clock, run the pump, release on detach.
//!
//! Order of steps after Flick's driver (MIT): alt 0, SET_CUR on the clock,
//! settle, read the rate back, check the clock is valid, then the
//! streaming alt setting (UAC1: endpoint rate after the alt setting).

use std::any::Any;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use super::control::{self, ClockPath, VolumeState};
use super::model::{AltIn, AltOut, DacModel, SyncType};
use super::quirks::{self, Quirks};
use super::sched::{FeedbackDecoder, Scheduler};
use super::stream::{FeedbackPlan, MAX_PACKETS, Pump, StreamPlan, UsbStats};
use super::transport::{Speed, Transport};
use crate::events::{EventLog, Stage};
use crate::pcm::{Converted, OutFormat, SampleKind, StreamFormat};
use crate::rt::Renderer;

/// What the app shows about an attached DAC.
#[derive(Debug, Clone)]
pub struct UsbDacInfo {
    pub name: String,
    pub vendor_id: u16,
    pub product_id: u16,
    /// "uac1", "uac2" or "uac3".
    pub uac: String,
    pub speed: String,
    /// Rates the DAC's clock accepts (UAC2: asked with GET RANGE;
    /// UAC1: listed in the descriptors).
    pub rates: Vec<u32>,
    /// Where `rates` came from, in plain words.
    pub rates_source: String,
    /// One line per playback alt setting.
    pub alt_settings: Vec<String>,
    pub volume: Option<UsbVolume>,
    pub quirk_note: Option<String>,
    pub warnings: Vec<String>,
    /// The rate the DAC's clock was running at when our driver took it, before we set any
    /// (UAC2: read from its clock source; `None` for UAC1 or when it did not answer): the rate it
    /// was last set to, by the phone's own USB audio, or by us on an earlier takeover if Android
    /// played nothing through it since. One DAC read 384000 Hz behind Android's 48 kHz
    /// mixer. A past reading, never the rate of the moment.
    pub found_rate: Option<u32>,
    /// How it takes a stereo DSD64 file's own bits through our driver: DoP (a PCM setting of 24 bits or
    /// more at 176.4 kHz), native DSD (raw data, 32-bit words at 88.2 kHz). Empty: DSD plays as PCM on it.
    pub dsd: Vec<crate::dsd::DsdOut>,
}

#[derive(Debug, Clone, Copy)]
pub struct UsbVolume {
    pub db: f64,
    pub min_db: f64,
    pub max_db: f64,
    pub step_db: f64,
    pub muted: Option<bool>,
}

impl From<VolumeState> for UsbVolume {
    fn from(v: VolumeState) -> Self {
        UsbVolume { db: v.db, min_db: v.min_db, max_db: v.max_db, step_db: v.step_db, muted: v.muted }
    }
}

/// Every channel of a DAC's own volume, as it told it just now ([`UsbDac::look`]).
#[derive(Debug, Clone, PartialEq)]
pub struct Levels {
    /// In dB, one for each channel that has one.
    pub each: Vec<f64>,
    pub min_db: f64,
    pub max_db: f64,
    pub step_db: f64,
    pub muted: Option<bool>,
}

/// Who looks after the level on a DAC while its own volume carries it, if an app has somebody for that. Called on ordinary threads.
pub trait Guard: Any + Send + Sync {
    /// The first sample of a stream is about to go out: some DACs set their own volume back with every new one.
    fn before_sound(&self);
    /// It has gone out.
    fn sounds(&self);
    /// The stream pauses or ends.
    fn unsettled(&self);
    /// The DAC is given back, and is silent by now: its own volume may go back to where it stood.
    fn let_go(&self, dac: &UsbDac);
}

/// What a file must be converted to for a DAC that does not take it as it is ([`UsbDac::fit`]); the app does that.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Target {
    pub rate: u32,
    pub channels: u32,
}

impl Target {
    /// `f` as it goes out after the conversion.
    pub fn apply(&self, f: &StreamFormat) -> StreamFormat {
        StreamFormat {
            rate: self.rate,
            channels: self.channels,
            bits: 32,
            kind: SampleKind::Float,
            converted: Some(Converted { rate: f.rate, channels: f.channels, bits: f.bits, float: f.kind == SampleKind::Float }),
            ..*f
        }
    }
}

/// The chosen way to carry one source format.
#[derive(Debug, Clone)]
pub struct Choice {
    pub alt: AltOut,
    pub format: OutFormat,
    pub rate: u32,
    /// Class 2 and 3: the clock it runs on.
    pub clock: Option<ClockPath>,
    pub interval_us: u32,
    /// The recording whose packets pace it: an asynchronous DAC without a feedback endpoint.
    pub paced_by: Option<AltIn>,
}

pub struct UsbDac {
    t: Arc<dyn Transport>,
    pub model: DacModel,
    pub quirks: Quirks,
    pub speed: Speed,
    pub name: String,
    /// Class 2 and 3: the clocks each playback terminal's clock entity can lead to.
    clocks: Vec<(u8, Vec<ClockPath>)>,
    rates: Vec<u32>,
    /// Rates it lists and did not take when they were set: not asked for again.
    refused: Mutex<Vec<Refusal>>,
    rates_source: String,
    claimed: Vec<u8>,
    engine_claims: bool,
    /// The clock's rate when we took the DAC (before any rate of ours).
    found_rate: Option<u32>,
    /// Feature unit, whether it has a master mute, and the channels that
    /// carry volume (0 = master; otherwise every channel gets the same value).
    volume_unit: Option<(u8, bool, Vec<u8>)>,
    volume: Mutex<Option<VolumeState>>,
    /// Who looks after the level on it, set before the first sample. `None`: whoever drives it does that itself.
    guard: Mutex<Option<Arc<dyn Guard>>>,
    busy: AtomicBool,
    /// Set on detach or unplug: the pump stops at its next wake-up.
    pub gone: Arc<AtomicBool>,
    /// Debug only (a test's switch, off by default): integer files on the
    /// setting with the fewest bits that hold them instead of the most.
    pub debug_fewest: AtomicBool,
    /// Settings that would not open, or were lost at once again and again (`avoid`).
    trouble: Mutex<Vec<Trouble>>,
    /// Debug only: what the pump sends, measured (off by default).
    pub meter: Arc<super::stream::Meter>,
    /// `detach` ran (it runs once, whoever calls it first).
    detached: AtomicBool,
    warnings: Vec<String>,
}

fn sleep_ms(ms: u64) {
    if ms > 0 {
        std::thread::sleep(Duration::from_millis(ms));
    }
}

/// How long a DAC that still tells its old rate is given before it is believed.
const SLOW_CLOCK_MS: u64 = 300;

/// A setting (interface, alternate) that would not open, or whose stream was lost at once again and again.
struct Trouble {
    setting: (u8, u8),
    /// In how many plays.
    times: u32,
    /// In this one: another is taken if it carries the song.
    now: bool,
    /// In this one: another is taken even if it cuts the song, rather than no music.
    dead: bool,
}

/// A rate the DAC lists and did not take when asked.
struct Refusal {
    rate: u32,
    /// The setting that refused it, where each has a rate of its own (class 1). None: the DAC's clock did.
    setting: Option<(u8, u8)>,
    /// What it said it ran at instead.
    told: Option<u32>,
    /// In how many plays.
    times: u32,
    /// In this one: not asked for again.
    now: bool,
}

impl UsbDac {
    /// Take a device for our driver. `engine_claims` = we detach the
    /// kernel's driver ourselves (Linux, tests); on Android the app claims
    /// the interfaces through `UsbDeviceConnection.claimInterface(…, true)`.
    pub fn attach(t: Arc<dyn Transport>, name: &str, engine_claims: bool, ev: &EventLog) -> Result<Arc<UsbDac>, String> {
        let raw = t.raw_descriptors().map_err(|e| format!("cannot read the descriptors: {e}"))?;
        let mut cfg = [0u8; 1];
        let active = match t.control_in(0x80, 0x08, 0, 0, &mut cfg) {
            Ok(1) if cfg[0] != 0 => Some(cfg[0]),
            _ => None,
        };
        let mut model = DacModel::parse(&raw, active);
        if model.alts.iter().any(|a| a.cluster.is_some()) {
            let ac = model.ac_interface.unwrap_or(0);
            model.resolve_clusters(|id| control::cluster_channels(&*t, ac, id));
        }
        if model.uac == 0 || model.alts.is_empty() {
            return Err("this device has no usb audio playback interface".into());
        }
        if !model.alts.iter().any(|a| a.pcm && (2..=4).contains(&a.subslot)) {
            return Err("none of this device's playback settings takes plain samples (pcm) of 16 to 32 bits: the phone's own usb audio plays it".into());
        }
        let quirks = quirks::lookup(model.vendor_id, model.product_id);
        let speed = t.speed();
        let mut warnings = model.warnings.clone();
        let display = quirks.name.clone().unwrap_or_else(|| name.to_string());
        ev.info(
            Stage::Usb,
            format!(
                "attaching {display} ({:04x}:{:04x}): uac{}, {}, configuration {}",
                model.vendor_id,
                model.product_id,
                model.uac,
                speed.name(),
                model.config_value
            ),
        );
        if let Some(n) = &quirks.note {
            ev.info(Stage::Usb, format!("quirk table: {n}"));
        }

        if !model.others.is_empty() {
            ev.info(Stage::Usb, format!("it holds {} more audio function(s) that play; this one takes the most (the others stay with the phone)", model.others.len()));
        }

        // Interfaces we drive: audio control, every playback interface, and a recording that paces one.
        let ifaces: Vec<u8> = model.interfaces();
        let mut claimed = Vec::new();
        if engine_claims {
            for &i in &ifaces {
                match t.claim(i) {
                    Ok(()) => claimed.push(i),
                    Err(e) => {
                        for &c in &claimed {
                            let _ = t.release(c);
                        }
                        return Err(format!("cannot claim interface {i}: {e}"));
                    }
                }
            }
            ev.info(Stage::Usb, format!("claimed interfaces {ifaces:?} (the kernel's driver let go)"));
        }

        // The real rate list.
        let mut clocks: Vec<(u8, Vec<ClockPath>)> = Vec::new();
        let mut rates: Vec<u32> = Vec::new();
        let rates_source: String;
        let mut found_rate = None;
        if model.uac >= 2 && !model.basic {
            let ac = model.ac_interface.unwrap_or(0);
            for a in &model.alts {
                if let Some(c) = model.terminal_for(a).and_then(|t| t.clock)
                    && !clocks.iter().any(|(id, _)| *id == c)
                {
                    clocks.push((c, control::clock_paths(&*t, &model, c)));
                }
            }
            // Before we set anything: the rate the phone's own USB audio left the clock at.
            if let Some(p) = clocks.first().and_then(|(_, p)| p.first()) {
                match p.now {
                    Some(r) => {
                        found_rate = Some(r);
                        ev.info(Stage::Usb, format!("clock {} was running at {r} Hz when our driver took the dac (the rate it was last set to, by Android or by us)", p.source));
                    }
                    None => ev.info(Stage::Usb, format!("clock {} did not tell its rate before we set one", p.source)),
                }
            }
            // A clock that takes any rate asked but does not say which: each is tried and read back, once, now.
            for (_, paths) in clocks.iter_mut() {
                for p in paths.iter_mut().filter(|p| p.settable && p.ranges.is_empty() && p.selected) {
                    warnings.push(format!("clock {} did not answer get range: its rates are tried one by one", p.source));
                    p.ranges = control::try_rates(&*t, ac, p.source, quirks.settle_ms);
                    if let Some(r) = p.now {
                        let _ = control::set_clock_rate(&*t, ac, p.source, r);
                    }
                }
            }
            let paths: Vec<&ClockPath> = clocks.iter().flat_map(|(_, p)| p).collect();
            for p in &paths {
                for r in control::rates_in(&p.ranges) {
                    if !rates.contains(&r) {
                        rates.push(r);
                    }
                }
            }
            rates.sort_unstable();
            rates_source = match paths.as_slice() {
                [] => {
                    warnings.push("no clock source found for the playback terminal".into());
                    "no clock source found".into()
                }
                [p] if !p.settable => format!("clock {} runs at one rate and cannot be set", p.source),
                [p] => format!("asked clock {} (get range: {} subranges)", p.source, p.ranges.len()),
                many => format!("asked {} clocks: {}", many.len(), many.iter().map(|p| p.source.to_string()).collect::<Vec<_>>().join(", ")),
            };
        } else {
            for a in &model.alts {
                for &r in &a.rates {
                    if !rates.contains(&r) {
                        rates.push(r);
                    }
                }
                if let Some((lo, hi)) = a.rate_range {
                    for r in control::STANDARD_RATES {
                        if r >= lo && r <= hi && !rates.contains(&r) {
                            rates.push(r);
                        }
                    }
                }
            }
            rates.sort_unstable();
            rates_source = "listed in the descriptors (uac1)".into();
        }
        ev.info(
            Stage::Usb,
            format!(
                "the dac accepts {} ({rates_source})",
                if rates.is_empty() { "no rate we could read".into() } else { rates.iter().map(|r| r.to_string()).collect::<Vec<_>>().join(", ") + " Hz" }
            ),
        );

        // Hardware volume: the first feature unit with a master volume on the path.
        let mut volume_unit = None;
        let mut volume = None;
        if let Some(a) = model.alts.first() {
            for u in model.feature_units_after(a.terminal_link) {
                let channels: Vec<u8> = if u.master_volume {
                    vec![0]
                } else if !u.channel_volume.is_empty() && u.channel_volume.iter().all(|&v| v) {
                    (1..=u.channel_volume.len() as u8).collect()
                } else {
                    continue;
                };
                match control::read_volume(&*t, &model, u.id, channels[0], u.master_mute) {
                    // (no range at all, or upside down: it is listed and does nothing)
                    Ok(v) if v.max_db - v.min_db < 1.0 => warnings.push(format!("feature unit {} lists a volume from {:.1} to {:.1} dB: no volume control", u.id, v.min_db, v.max_db)),
                    Ok(v) => {
                        ev.info(
                            Stage::Usb,
                            format!(
                                "hardware volume (feature unit {}, {}): {:.1} dB, range {:.1} to {:.1} dB in {:.2} dB steps{}; left as it is",
                                u.id,
                                if channels == [0] { "master".to_string() } else { format!("{} channels together", channels.len()) },
                                v.db,
                                v.min_db,
                                v.max_db,
                                v.step_db,
                                if v.muted == Some(true) { ", muted" } else { "" }
                            ),
                        );
                        volume = Some(v);
                        volume_unit = Some((u.id, u.master_mute, channels));
                    }
                    Err(e) => warnings.push(format!("feature unit {} did not answer: {e}", u.id)),
                }
                break;
            }
        }
        if quirks.ignore_volume
            && let Some((unit, _, _)) = volume_unit.take()
        {
            volume = None;
            ev.notice(
                Stage::Usb,
                format!(
                    "feature unit {unit} answers as a hardware volume but does not change this dac's output (quirk table: its own analogue control sets the level): our software volume instead"
                ),
            );
        } else if volume_unit.is_none() {
            ev.info(Stage::Usb, "no hardware volume control on the playback path (the dac's own knob or none)");
        }
        for w in &warnings {
            ev.warn(Stage::Usb, w.clone());
        }
        Ok(Arc::new(UsbDac {
            t,
            model,
            quirks,
            speed,
            name: display,
            clocks,
            rates,
            refused: Mutex::default(),
            rates_source,
            claimed,
            engine_claims,
            found_rate,
            volume_unit,
            volume: Mutex::new(volume),
            guard: Mutex::new(None),
            busy: AtomicBool::new(false),
            gone: Arc::new(AtomicBool::new(false)),
            debug_fewest: AtomicBool::new(false),
            trouble: Mutex::default(),
            meter: Arc::default(),
            detached: AtomicBool::new(false),
            warnings,
        }))
    }

    pub fn info(&self) -> UsbDacInfo {
        let alt_settings = self
            .model
            .alts
            .iter()
            .map(|a| {
                let kind = if a.raw && !a.pcm {
                    "raw data (native dsd)".to_string()
                } else if a.float {
                    "float".to_string()
                } else {
                    format!("{} bit in {} bytes", a.bits, a.subslot)
                };
                format!(
                    "if {} alt {}: {} ch, {kind}, {}{} · {} bytes per {} µs",
                    a.interface,
                    a.alt,
                    a.channels,
                    a.sync.name(),
                    if a.feedback.is_some() { " with feedback" } else { "" },
                    a.max_packet,
                    self.interval_us(a)
                )
            })
            .collect();
        UsbDacInfo {
            name: self.name.clone(),
            vendor_id: self.model.vendor_id,
            product_id: self.model.product_id,
            uac: format!("uac{}", self.model.uac),
            speed: self.speed.name().into(),
            rates: self.rates.clone(),
            rates_source: self.rates_source.clone(),
            alt_settings,
            volume: self.volume.lock().ok().and_then(|v| *v).map(Into::into),
            quirk_note: self.quirks.note.clone(),
            warnings: self.warnings.clone(),
            found_rate: self.found_rate,
            dsd: [crate::dsd::DsdOut::Dop, crate::dsd::DsdOut::Native]
                .into_iter()
                .filter(|m| self.fits_raw(*m, 2, 2_822_400).is_ok())
                .collect(),
        }
    }

    pub fn interval_us(&self, a: &AltOut) -> u32 {
        let exp = a.interval.clamp(1, 16) as u32 - 1;
        match self.speed {
            Speed::Low | Speed::Full => {
                if self.model.uac == 1 {
                    1000
                } else {
                    1000 << exp.min(4)
                }
            }
            _ => 125 << exp.min(6),
        }
    }

    /// The clock this setting runs on at `rate`: the one in use if it takes it, else one the DAC can switch to.
    fn clock_for(&self, a: &AltOut, rate: u32) -> Option<&ClockPath> {
        let id = self.model.terminal_for(a).and_then(|t| t.clock)?;
        let paths = &self.clocks.iter().find(|(c, _)| *c == id)?.1;
        let fits = |p: &&ClockPath| p.takes(rate);
        // One from outside with nothing plugged in would play silence: only when there is no other.
        paths.iter().filter(fits).find(|p| p.valid || p.internal).or_else(|| paths.iter().find(fits))
    }

    fn rate_ok(&self, a: &AltOut, rate: u32) -> bool {
        if self.refuses(a, rate) {
            return false;
        }
        if !self.clocks.is_empty() {
            self.clock_for(a, rate).is_some()
        } else {
            a.rates.contains(&rate) || a.rate_range.is_some_and(|(lo, hi)| rate >= lo && rate <= hi)
        }
    }

    /// Choose the alt setting that carries `src` unchanged, or say why none does.
    ///
    /// The most valid bits the DAC has, for a lossy song (dithered once when that is under 32) and for one of whole
    /// numbers, which is whole in them; a DAC with fewer bits than the file gets its most, the renderer dithering once to them
    /// (said: not bit-perfect). A mono source on a DAC with only stereo settings plays the same samples on both channels.
    ///
    /// Raw DSD: native DSD only on a raw-data alt setting with 4-byte slots; DoP only on a PCM alt
    /// setting of 24 bits or more (fewer would cut its words).
    pub fn choose(&self, src: &StreamFormat) -> Result<Choice, String> {
        self.choose_of(src, |_| true)
    }

    /// `choose` among the settings that `only` lets through.
    fn choose_of(&self, src: &StreamFormat, only: impl Fn(&AltOut) -> bool) -> Result<Choice, String> {
        let float = src.kind != SampleKind::Int;
        let mut why: Vec<String> = Vec::new();
        let mut best: Option<(u32, Choice)> = None;
        for a in &self.model.alts {
            let tag = format!("alt {}", a.alt);
            if !only(a) {
                continue;
            }
            if src.dsd == crate::dsd::DsdOut::Native {
                if !a.raw {
                    why.push(format!("{tag}: not raw data (native dsd)"));
                    continue;
                }
                if a.subslot != 4 {
                    why.push(format!("{tag}: raw data in {}-byte slots", a.subslot));
                    continue;
                }
            } else if !a.pcm {
                why.push(format!("{tag}: not pcm"));
                continue;
            }
            if src.dsd == crate::dsd::DsdOut::Dop && a.bits < 24 {
                why.push(format!("{tag}: {} bit (dop needs 24)", a.bits));
                continue;
            }
            // A mono file on both of a stereo setting's channels; a mono or stereo file on a setting with more channels, the
            // rest of them silent (an audio interface with eight outputs only). Raw DSD only on two.
            let spare_ch = (a.channels as u32).saturating_sub(src.channels);
            let widened = spare_ch > 0;
            if (a.channels as u32) < src.channels || (widened && src.channels > 2) || (widened && src.raw_dsd() && !(src.channels == 1 && a.channels == 2)) {
                why.push(format!("{tag}: {} ch", a.channels));
                continue;
            }
            let format = match a.subslot {
                2 => OutFormat::I16,
                3 => OutFormat::I24Packed,
                4 => OutFormat::I32,
                n => {
                    why.push(format!("{tag}: {n}-byte slots"));
                    continue;
                }
            };
            if a.bits as usize > a.subslot as usize * 8 {
                why.push(format!("{tag}: {} bit", a.bits));
                continue;
            }
            if !self.rate_ok(a, src.rate) {
                why.push(format!("{tag}: no {} Hz", src.rate));
                continue;
            }
            let interval_us = self.interval_us(a);
            let frame_bytes = a.subslot as u32 * a.channels as u32;
            // Async DACs need room for one extra frame when their clock runs fast.
            let spare = if a.sync == SyncType::Async { 1 } else { 0 };
            let need = ((src.rate as u64 * interval_us as u64).div_ceil(1_000_000) as u32 + spare) * frame_bytes;
            if need > a.max_packet {
                why.push(format!("{tag}: packets too small for {} Hz", src.rate));
                continue;
            }
            // The most bits first, for a lossy song and for one of whole numbers too: 16 bits in a word of 24 or
            // 32 are whole, with zeros below them, and any song of this rate can follow in the open stream. The source's own
            // channel count comes before more bits; the quirk table may prefer a slot size.
            let bits = a.bits as u32;
            let fewest = self.debug_fewest.load(Ordering::Relaxed);
            let mut score = if float || (!fewest && bits >= src.bits) {
                (32 - bits.min(32)) * 10
            } else if bits >= src.bits {
                (bits - src.bits) * 10
            } else {
                // Fewer bits than the file: only when nothing carries it whole, the most first.
                10_000 + (src.bits - bits) * 10
            };
            if widened {
                score += 200 + 2 * spare_ch;
            }
            if self.quirks.prefer_subslot.is_some_and(|p| a.subslot != p) {
                score += 5;
            }
            // One that gave trouble comes after every other that carries the song, and before any that cuts it, unless it is
            // given up for this play.
            if self.troubled(a) {
                score += if self.dead(a) { 20_000 } else { 5_000 };
            }
            let clock = self.clock_for(a, src.rate).cloned();
            let paced_by = if a.sync == SyncType::Async && a.feedback.is_none() { self.model.paced_by(a).cloned() } else { None };
            let c = Choice { alt: a.clone(), format, rate: src.rate, clock, interval_us, paced_by };
            if best.as_ref().is_none_or(|(s, _)| score < *s) {
                best = Some((score, c));
            }
        }
        best.map(|(_, c)| c).ok_or_else(|| {
            let rates = if self.rates.is_empty() { String::new() } else { format!(" (the dac accepts {})", self.rates.iter().map(|r| r.to_string()).collect::<Vec<_>>().join(", ")) };
            format!("no alt setting takes {}: {}{rates}", src.describe(), why.join("; "))
        })
    }

    /// What `src` must be made into to play here; `None`: it plays as it is (or nothing helps, and `choose` says why).
    /// The rate: a multiple of the file's own first (44.1 to 88.2 kHz), then the nearest above it, else the highest there is.
    pub fn fit(&self, src: &StreamFormat) -> Option<Target> {
        self.fit_with(src, |_, _| true)
    }

    /// The same, of the rates that the app's converter can make of the file's: `possible(from, to)`.
    pub fn fit_with(&self, src: &StreamFormat, possible: impl Fn(u32, u32) -> bool) -> Option<Target> {
        if src.raw_dsd() || self.choose(src).is_ok() {
            return None;
        }
        let has = |n: u32| self.model.alts.iter().any(|a| a.pcm && a.channels as u32 == n);
        let most = self.model.alts.iter().filter(|a| a.pcm).map(|a| a.channels as u32).max()?;
        // (more than two only where the DAC has exactly as many: on others they would come from the wrong speakers)
        let channels = if src.channels <= 2 { src.channels.min(most) } else if has(src.channels) { src.channels } else { most.min(2) };
        let mut rates: Vec<u32> = self.rates.iter().copied().filter(|r| *r >= 8_000).collect();
        // (the file's own rate too: it may be only the channels)
        rates.push(src.rate);
        let ran_at = self.ran_at(src.rate);
        rates.sort_by_key(|&r| {
            let (own, above) = (r == src.rate, r > src.rate);
            // (one that took another rate than it was asked for: that one first)
            (!own, Some(r) != ran_at, !(above && r.is_multiple_of(src.rate)), !above, if above { r } else { u32::MAX - r })
        });
        rates.dedup();
        rates
            .into_iter()
            .map(|rate| Target { rate, channels })
            .find(|t| (t.rate == src.rate || possible(src.rate, t.rate)) && self.choose(&t.apply(src)).is_ok())
    }

    /// Whether this DAC can take a DSD file's own bits (`want`: what the listener allows), and how: native DSD on a
    /// raw-data alt setting; DoP on a PCM alt setting of 24 bits at the 1-bit rate / 16. A DAC that lists native DSD
    /// takes DoP too when native does not fit (DoP only where the DAC lists native DSD or the
    /// listener turned it on). `Err`: why not, in plain words (the track then plays as PCM).
    pub fn raw_dsd_path(&self, want: crate::dsd::DsdOut, channels: u32, dsd_rate: u32) -> Result<crate::dsd::DsdOut, String> {
        use crate::dsd::DsdOut;
        let fits = |m: DsdOut| self.fits_raw(m, channels, dsd_rate);
        let lists_raw = self.model.alts.iter().any(|a| a.raw);
        match want {
            DsdOut::Pcm => Ok(DsdOut::Pcm),
            DsdOut::Dop => fits(DsdOut::Dop).map(|_| DsdOut::Dop).map_err(|e| format!("dop does not fit {}: {e}", self.name)),
            DsdOut::Native => match fits(DsdOut::Native) {
                Ok(()) => Ok(DsdOut::Native),
                Err(native) if lists_raw => fits(DsdOut::Dop)
                    .map(|_| DsdOut::Dop)
                    .map_err(|dop| format!("neither native dsd ({native}) nor dop ({dop}) fits {}", self.name)),
                Err(native) => Err(format!("{} lists no native dsd ({native})", self.name)),
            },
        }
    }

    /// Whether a DSD file of `channels` at `dsd_rate` fits this DAC as `m` (DoP or native), exactly that way.
    fn fits_raw(&self, m: crate::dsd::DsdOut, channels: u32, dsd_rate: u32) -> Result<(), String> {
        let per = if m == crate::dsd::DsdOut::Dop { 16 } else { 32 };
        if !dsd_rate.is_multiple_of(per) {
            return Err(format!("{} is not a dsd rate", dsd_rate));
        }
        let f = StreamFormat { rate: dsd_rate / per, channels, bits: m.bits(), kind: SampleKind::Int, dsd: m, converted: None };
        self.choose(&f).map(|_| ())
    }

    /// Set the clock and the alt setting (negotiate, then verify). Returns
    /// how the clock was confirmed. The DAC stays ours until `spawn`'s
    /// stream stops or `idle` is called.
    pub fn configure_for(&self, c: &mut Choice, ev: &EventLog) -> Result<String, String> {
        if self.gone.load(Ordering::SeqCst) {
            return Err("the dac is no longer attached".into());
        }
        if self.busy.swap(true, Ordering::SeqCst) {
            return Err("the dac is already streaming".into());
        }
        match self.configure(c, ev) {
            Ok(note) => Ok(note),
            Err(e) => {
                // Pulled out while it was being set up: that is the reason, whatever step it was at.
                let mut b = [0u8; 1];
                if self.t.control_in(0x80, 0x08, 0, 0, &mut b).is_err_and(|e| matches!(e.raw_os_error(), Some(super::transport::ENODEV | super::transport::ESHUTDOWN))) {
                    self.gone.store(true, Ordering::SeqCst);
                }
                self.idle(c.alt.interface);
                if self.is_gone() { Err("the dac is no longer attached".into()) } else { Err(e) }
            }
        }
    }

    /// This setting failed: the next one of the same socket and channels that carries `src` whole, if there is another. (A hub
    /// with no room for 32-bit packets, a setting the DAC lists and cannot run.) Only a preference, and as the refused rates
    /// it is forgotten at the next play, until it has happened in two: a DAC that stalled for a moment is not kept off its
    /// 24 bits for good. `any`: where none carries it whole, one that cuts it, rather than no music: once this setting has
    /// failed again in the same play.
    pub fn avoid(&self, c: &Choice, src: &StreamFormat, any: bool) -> Option<Choice> {
        if src.raw_dsd() {
            return None;
        }
        let key = (c.alt.interface, c.alt.alt);
        let any = any || self.troubled(&c.alt);
        if let Ok(mut t) = self.trouble.lock() {
            match t.iter_mut().find(|x| x.setting == key) {
                Some(x) if x.now => {}
                Some(x) => *x = Trouble { setting: key, times: x.times + 1, now: true, dead: false },
                None => t.push(Trouble { setting: key, times: 1, now: true, dead: false }),
            }
        }
        let float = src.kind != SampleKind::Int;
        let like = |a: &AltOut| a.interface == c.alt.interface && a.channels == c.alt.channels && !self.troubled(a);
        let whole = self.choose_of(src, |a| like(a) && (float || a.bits as u32 >= src.bits)).ok();
        if whole.is_some() {
            return whole;
        }
        let cut = self.choose_of(src, like).ok().filter(|_| any);
        if let Ok(mut t) = self.trouble.lock() {
            match &cut {
                Some(_) => t.iter_mut().filter(|x| x.setting == key).for_each(|x| x.dead = true),
                // Every one of them has failed: the others have their turn again.
                None => t.iter_mut().filter(|x| x.setting != key).for_each(|x| (x.now, x.dead) = (false, false)),
            }
        }
        cut
    }

    fn troubled(&self, a: &AltOut) -> bool {
        self.trouble.lock().is_ok_and(|t| t.iter().any(|x| x.now && x.setting == (a.interface, a.alt)))
    }

    fn dead(&self, a: &AltOut) -> bool {
        self.trouble.lock().is_ok_and(|t| t.iter().any(|x| x.dead && x.setting == (a.interface, a.alt)))
    }

    /// No other setting for as many channels has more bits.
    pub fn is_widest(&self, a: &AltOut) -> bool {
        !self.model.alts.iter().any(|b| b.pcm && b.channels == a.channels && b.bits > a.bits && b.bits as usize <= b.subslot as usize * 8)
    }

    /// Start the pump on a configured alt setting.
    #[allow(clippy::result_large_err)] // the renderer comes back on failure, never boxed
    pub fn spawn(self: &Arc<Self>, c: &Choice, renderer: Renderer) -> Result<Running, (String, Renderer)> {
        let stats = Arc::new(UsbStats::default());
        let plan = self.stream_plan(c, renderer.frame_bytes());
        // Heard this far behind what the renderer fills: a transfer is refilled as it completes, behind the others.
        let queued_us = (plan.transfers.saturating_sub(1) * plan.packets_per_transfer) as u64 * c.interval_us as u64;
        renderer.shared.out_delay_frames.store(queued_us * c.rate as u64 / 1_000_000, Ordering::Relaxed);
        match self.t.iso_pipe(&plan.slots(c.alt.max_packet as usize)) {
            Ok(pipe) => {
                let pump = Pump::start(pipe, plan, renderer, stats.clone(), self.gone.clone(), self.meter.clone());
                Ok(Running { dac: self.clone(), pump: Some(pump), stats, interface: c.alt.interface })
            }
            Err(e) if matches!(e.raw_os_error(), Some(super::transport::ENODEV | super::transport::ESHUTDOWN)) => {
                self.gone.store(true, Ordering::SeqCst);
                Err((format!("{} went away as this song opened: press play to hear it on the phone", self.name), renderer))
            }
            Err(e) => Err((format!("cannot set up transfers: {e}"), renderer)),
        }
    }

    /// Back to the zero-bandwidth alt setting; the DAC is free again.
    pub fn idle(&self, interface: u8) {
        if !self.gone.load(Ordering::SeqCst) {
            let _ = self.t.set_interface(interface, 0);
            // Its recording too, where that paced it.
            for i in self.model.interfaces() {
                if Some(i) != self.model.ac_interface && i != interface && self.model.captures.iter().any(|c| c.interface == i) {
                    let _ = self.t.set_interface(i, 0);
                }
            }
        }
        self.busy.store(false, Ordering::SeqCst);
    }

    fn stream_plan(&self, c: &Choice, frame_bytes: usize) -> StreamPlan {
        let ppt = ((8000 / c.interval_us.max(1)) as usize).clamp(1, MAX_PACKETS);
        let scheduler = Scheduler::new(c.rate, c.interval_us, frame_bytes, c.alt.max_packet);
        let feedback = if let Some(p) = &c.paced_by {
            // Its recording: 8 ms a transfer, whatever the packets hold is thrown away, their sizes are its clock.
            let us = match self.speed {
                Speed::Low | Speed::Full => 1000u32,
                _ => 125u32 << (p.interval.clamp(1, 16) as u32 - 1).min(6),
            };
            Some(FeedbackPlan {
                endpoint: p.endpoint,
                packet_bytes: p.max_packet as usize,
                packets: ((8000 / us.max(1)) as usize).clamp(1, MAX_PACKETS),
                decoder: FeedbackDecoder::new(self.quirks.feedback, self.speed, c.interval_us, c.rate),
                counts: Some(super::stream::Counted { frame_bytes: p.frame_bytes.max(1), interval_us: us, data_interval_us: c.interval_us }),
            })
        } else if c.alt.sync == SyncType::Async {
            c.alt.feedback.map(|f| {
                let fb_interval = match self.speed {
                    Speed::Low | Speed::Full => 1000u32,
                    _ => 125u32 << (f.interval.clamp(1, 16) as u32 - 1).min(6),
                };
                FeedbackPlan {
                    endpoint: f.address,
                    packet_bytes: (f.max_packet as usize).clamp(3, 4),
                    packets: ((8000 / fb_interval.max(1)) as usize).clamp(1, 8),
                    decoder: FeedbackDecoder::new(self.quirks.feedback, self.speed, c.interval_us, c.rate),
                    counts: None,
                }
            })
        } else {
            None
        };
        StreamPlan { endpoint: c.alt.endpoint, frame_bytes, packets_per_transfer: ppt, transfers: 8, scheduler, feedback }
    }

    /// Returns a plain-words note on how the clock was confirmed.
    fn configure(&self, c: &mut Choice, ev: &EventLog) -> Result<String, String> {
        let t = &*self.t;
        let a = &c.alt.clone();
        t.set_interface(a.interface, 0).map_err(|e| format!("cannot reset interface {} to idle: {e}", a.interface))?;
        sleep_ms(self.quirks.alt_settle_ms);
        let mut note = String::new();
        if !self.clocks.is_empty() {
            note = self.set_clock(c, ev)?;
        }
        // The recording that paces it first: its packets tell the DAC's clock from the first one we send.
        // (some DACs stall the first time, while their clock settles)
        let select = |interface: u8, alt: u8| {
            let mut taken = t.set_interface(interface, alt);
            for _ in 0..3 {
                if taken.is_ok() || self.gone.load(Ordering::SeqCst) {
                    break;
                }
                sleep_ms(50);
                taken = t.set_interface(interface, alt);
            }
            taken
        };
        if let Some(p) = &c.paced_by
            && let Err(e) = select(p.interface, p.alt)
        {
            // The music matters more: without it the phone's clock paces the DAC, as it does one that tells nothing.
            ev.notice(Stage::Usb, format!("the recording that tells this dac's clock (interface {} alt {}) cannot be used ({e}): the phone's clock paces it", p.interface, p.alt));
            c.paced_by = None;
        }
        select(a.interface, a.alt).map_err(|e| format!("cannot select alt setting {}: {e}", a.alt))?;
        sleep_ms(self.quirks.alt_settle_ms);
        if self.model.uac == 1 {
            if a.rate_control {
                note = self.set_endpoint(a, c.rate)?;
            } else {
                note = format!("fixed-rate dac: {} Hz is its only rate on this alt setting", c.rate);
            }
            ev.info(Stage::Usb, note.clone());
        } else if self.model.basic {
            note = "fixed-rate dac: 48000 Hz is the only rate of its class 3 profile".into();
            ev.info(Stage::Usb, note.clone());
        }
        ev.info(
            Stage::Usb,
            format!(
                "streaming on interface {} alt {}: {} bit in {} bytes, {} ch, {} Hz, {} µs packets, {}{}",
                a.interface,
                a.alt,
                a.bits,
                a.subslot,
                a.channels,
                c.rate,
                c.interval_us,
                a.sync.name(),
                match (&c.paced_by, a.sync) {
                    (_, SyncType::Async) if a.feedback.is_some() => ", following the dac's feedback clock".to_string(),
                    (Some(p), _) => format!(", following the dac's clock in its own recording (interface {} alt {})", p.interface, p.alt),
                    (None, SyncType::Async) => ": it tells nothing of its clock, so the phone's paces it".to_string(),
                    _ => String::new(),
                }
            ),
        );
        Ok(note)
    }

    /// It did not take `rate`, and says it runs at `told`: not asked again in this play, and once it has happened in two
    /// plays not while this DAC is attached; files of such a rate are converted instead (`fit`).
    fn learn(&self, rate: u32, setting: Option<(u8, u8)>, told: Option<u32>) {
        let Ok(mut r) = self.refused.lock() else { return };
        match r.iter_mut().find(|x| x.rate == rate && x.setting == setting) {
            Some(x) => *x = Refusal { rate, setting, told: told.or(x.told), times: x.times + 1, now: true },
            None => r.push(Refusal { rate, setting, told, times: 1, now: true }),
        }
    }

    /// A new play: a rate the DAC did not take once is asked for again (its clock may have been slow, or held by another
    /// app's recording).
    pub fn ask_again(&self) {
        if let Ok(mut r) = self.refused.lock() {
            r.iter_mut().filter(|x| x.times < 2).for_each(|x| x.now = false);
        }
        if let Ok(mut t) = self.trouble.lock() {
            t.iter_mut().for_each(|x| (x.now, x.dead) = (x.times >= 2, false));
        }
    }

    /// The rate is not asked for now: it was refused, or two others were and the DAC stayed at the same one both times.
    fn refuses(&self, a: &AltOut, rate: u32) -> bool {
        let Ok(r) = self.refused.lock() else { return false };
        let mut now = r.iter().filter(|x| x.now && x.setting.is_none_or(|s| s == (a.interface, a.alt)));
        now.clone().any(|x| x.rate == rate) || now.clone().any(|x| x.told.is_some_and(|t| t != rate && now.any(|y| y.rate != x.rate && y.told == Some(t))))
    }

    /// What it ran at instead, when it was asked for `rate` in this play.
    fn ran_at(&self, rate: u32) -> Option<u32> {
        self.refused.lock().ok()?.iter().find(|x| x.now && x.rate == rate).and_then(|x| x.told)
    }

    /// Class 1: the endpoint's rate, set and read back. One that stalls the request, or answers with its old rate, is asked
    /// again after a moment; what it says it runs at decides. Returns how it was confirmed.
    fn set_endpoint(&self, a: &AltOut, rate: u32) -> Result<String, String> {
        let t = &*self.t;
        let (mut told, mut why) = (None, String::new());
        for attempt in 0..3 {
            if self.gone.load(Ordering::SeqCst) {
                return Err("the dac is no longer attached".into());
            }
            sleep_ms(if attempt == 2 { SLOW_CLOCK_MS } else { 0 });
            let set = control::set_endpoint_rate(t, a.endpoint, rate);
            match (control::endpoint_rate(t, a.endpoint), set) {
                (Ok(r), _) if r == rate => return Ok(format!("endpoint rate confirmed at {r} Hz by the dac")),
                (Ok(r), _) => {
                    told = Some(r);
                    why = format!("the dac reports {r} Hz after asking for {rate}");
                }
                (Err(_), Ok(())) => return Ok(format!("endpoint rate set to {rate} Hz (not read back)")),
                (Err(_), Err(e)) => why = format!("endpoint rate {rate}: {e}"),
            }
        }
        // It lists this rate alone: there is no other it could run at.
        if told.is_none() && a.rates == [rate] && a.rate_range.is_none() {
            return Ok(format!("{rate} Hz is this dac's only rate (it takes no request for it)"));
        }
        self.learn(rate, Some((a.interface, a.alt)), told);
        Err(why)
    }

    /// Switch to the clock (a selector's input), set its rate, and have it confirmed by reading it back. Returns how.
    fn set_clock(&self, c: &Choice, ev: &EventLog) -> Result<String, String> {
        let t = &*self.t;
        let ac = self.model.ac_interface.unwrap_or(0);
        let Some(p) = &c.clock else { return Err("no clock source to set".into()) };
        let clock = p.source;
        for &(sel, pin) in &p.pins {
            if control::selector_pin(t, ac, sel) != pin {
                control::set_selector_pin(t, ac, sel, pin).map_err(|e| format!("the clock selector did not switch to input {pin}: {e}"))?;
                sleep_ms(self.quirks.settle_ms);
                ev.info(Stage::Usb, format!("clock selector {sel}: switched to input {pin} (clock {clock}), which takes {} Hz", c.rate));
            }
        }
        if !p.settable {
            // Read-only: right if it runs at the file's rate, and only then chosen.
            return match control::clock_rate(t, ac, clock) {
                Ok(r) if r == c.rate => {
                    ev.info(Stage::Usb, format!("clock {clock} runs at {r} Hz and cannot be set: the file's rate"));
                    Ok(format!("clock {clock} confirmed at {r} Hz by the dac"))
                }
                Ok(r) => Err(format!("clock {clock} runs at {r} Hz and cannot be set")),
                Err(e) => Err(format!("clock {clock} cannot be set and does not tell its rate: {e}")),
            };
        }
        let before = control::clock_rate(t, ac, clock).ok();
        let mut last_err = String::new();
        let mut told = None;
        for attempt in 1..=4 {
            // (once more, with time, for one that still tells another rate)
            if attempt == 4 && told.is_none() {
                break;
            }
            if self.gone.load(Ordering::SeqCst) {
                return Err("the dac is no longer attached".into());
            }
            // (a DAC may stall when asked for the rate it runs at: the reading decides)
            let set = control::set_clock_rate(t, ac, clock, c.rate);
            sleep_ms(if attempt == 4 { SLOW_CLOCK_MS } else { self.quirks.settle_ms });
            if self.quirks.no_clock_readback {
                if let Err(e) = set {
                    last_err = format!("set: {e}");
                    continue;
                }
                let note = format!("clock {clock} set to {} Hz (this dac does not read it back)", c.rate);
                ev.notice(Stage::Usb, note.clone());
                return Ok(note);
            }
            match control::clock_rate(t, ac, clock) {
                Ok(r) if r == c.rate => {
                    // Some take a moment to lock. Its own clock is taken after a second even if it never says it is
                    // steady (some never do); one from outside with nothing on it would be silence.
                    let mut steady = p.valid || p.internal;
                    for _ in 0..40 {
                        steady = control::clock_valid(t, ac, clock).unwrap_or(true);
                        if steady || self.gone.load(Ordering::SeqCst) {
                            break;
                        }
                        sleep_ms(25);
                    }
                    if !steady && !p.internal {
                        last_err = "it is a clock from outside, and nothing drives it".into();
                        break;
                    }
                    ev.info(
                        Stage::Usb,
                        format!(
                            "clock {clock}: {} → {r} Hz, read back from the dac{}{}",
                            before.map(|b| format!("{b} Hz")).unwrap_or_else(|| "?".into()),
                            if attempt > 1 { format!(" (attempt {attempt})") } else { String::new() },
                            if steady { "" } else { " (it never said that it is steady)" }
                        ),
                    );
                    return Ok(format!("clock {clock} confirmed at {r} Hz by the dac"));
                }
                Ok(r) => {
                    told = Some(r);
                    last_err = format!("the dac reports {r} Hz");
                }
                Err(e) => match set {
                    // It took the rate and does not tell it: played, and never called verified.
                    Ok(()) if attempt == 3 => {
                        let note = format!("clock {clock} set to {} Hz (it did not read back: {e})", c.rate);
                        ev.notice(Stage::Usb, note.clone());
                        return Ok(note);
                    }
                    Ok(()) => last_err = format!("read back: {e}"),
                    Err(s) => last_err = format!("set: {s}; read back: {e}"),
                },
            }
        }
        self.learn(c.rate, None, told);
        Err(format!("clock {clock} did not take {} Hz: {last_err}", c.rate))
    }

    /// The feature unit that carries the hardware volume, if any.
    pub fn volume_unit(&self) -> Option<u8> {
        self.volume_unit.as_ref().map(|v| v.0)
    }

    pub fn volume(&self) -> Option<UsbVolume> {
        self.volume.lock().ok().and_then(|v| *v).map(Into::into)
    }

    /// Every channel of its own volume, asked anew (the range as it was told at the start). `None`: it has none, or does not answer.
    pub fn look(&self) -> Option<Levels> {
        let (unit, _, channels) = self.volume_unit.as_ref()?;
        let known = self.volume.lock().ok().and_then(|v| *v)?;
        let each: Vec<f64> = channels.iter().map_while(|&ch| control::read_level(&*self.t, &self.model, *unit, ch).ok()).collect();
        if each.len() != channels.len() {
            return None;
        }
        if let Ok(mut g) = self.volume.lock()
            && let Some(v) = g.as_mut()
        {
            v.db = each.iter().copied().fold(f64::MIN, f64::max);
        }
        Some(Levels { each, min_db: known.min_db, max_db: known.max_db, step_db: known.step_db, muted: known.muted })
    }

    /// Each channel of its own volume to a level of its own, in `look`'s order.
    pub fn set_each(&self, each: &[f64]) -> Result<(), String> {
        let (unit, _, channels) = self.volume_unit.as_ref().ok_or("this dac has no hardware volume control")?;
        for (&ch, &v) in channels.iter().zip(each) {
            control::set_volume(&*self.t, &self.model, *unit, ch, v).map_err(|e| e.to_string())?;
        }
        Ok(())
    }

    pub fn guard(&self) -> Option<Arc<dyn Guard>> {
        self.guard.lock().ok().and_then(|k| k.clone())
    }

    pub fn set_guard(&self, k: Arc<dyn Guard>) {
        if let Ok(mut g) = self.guard.lock() {
            *g = Some(k);
        }
    }

    pub fn set_volume_db(&self, value_db: f64) -> Result<UsbVolume, String> {
        let (unit, mute, channels) = self.volume_unit.clone().ok_or("this dac has no hardware volume control")?;
        let cur = self.volume().ok_or("the volume could not be read")?;
        let v = value_db.clamp(cur.min_db, cur.max_db);
        for &ch in &channels {
            control::set_volume(&*self.t, &self.model, unit, ch, v).map_err(|e| e.to_string())?;
        }
        let now = control::read_volume(&*self.t, &self.model, unit, channels[0], mute).map_err(|e| e.to_string())?;
        if let Ok(mut g) = self.volume.lock() {
            *g = Some(now);
        }
        Ok(now.into())
    }

    pub fn set_mute(&self, mute: bool) -> Result<UsbVolume, String> {
        let (unit, has_mute, channels) = self.volume_unit.clone().ok_or("this dac has no hardware volume control")?;
        if !has_mute {
            return Err("this dac has no mute control".into());
        }
        control::set_mute(&*self.t, &self.model, unit, mute).map_err(|e| e.to_string())?;
        let now = control::read_volume(&*self.t, &self.model, unit, channels[0], true).map_err(|e| e.to_string())?;
        if let Ok(mut g) = self.volume.lock() {
            *g = Some(now);
        }
        Ok(now.into())
    }

    /// Stop using the device: the pump stops, and if we claimed the
    /// interfaces ourselves the kernel's driver gets them back.
    pub fn detach(&self, ev: &EventLog) {
        if self.detached.swap(true, Ordering::SeqCst) {
            return;
        }
        let unplugged = self.gone.swap(true, Ordering::SeqCst);
        // Wait briefly for a running pump to notice.
        for _ in 0..50 {
            if !self.busy.load(Ordering::SeqCst) {
                break;
            }
            sleep_ms(10);
        }
        // (silent now: its own volume may go back to where it stood before us)
        if let Some(k) = self.guard.lock().ok().and_then(|mut k| k.take()).filter(|_| !unplugged) {
            k.let_go(self);
        }
        for a in &self.model.alts {
            let _ = self.t.set_interface(a.interface, 0);
        }
        if self.engine_claims {
            // Release everything first, then let the kernel's driver bind:
            // its audio-control probe claims the streaming interfaces itself.
            for &i in self.claimed.iter().rev() {
                let _ = self.t.release(i);
            }
            for &i in &self.claimed {
                let _ = self.t.reconnect(i);
            }
            ev.info(Stage::Usb, format!("released {}: the phone's own usb audio takes it back", self.name));
        } else if unplugged {
            ev.info(Stage::Usb, format!("{} detached from our driver (it stopped answering: unplugged)", self.name));
        } else {
            ev.info(Stage::Usb, format!("{} detached from our driver; the app gives its interfaces back to android", self.name));
        }
    }

    pub fn is_gone(&self) -> bool {
        self.gone.load(Ordering::SeqCst)
    }
}

/// A running stream. Dropping or `stop` returns the DAC to idle.
pub struct Running {
    dac: Arc<UsbDac>,
    pump: Option<Pump>,
    pub stats: Arc<UsbStats>,
    interface: u8,
}

impl Running {
    pub fn stop(mut self) -> Option<Renderer> {
        let r = self.pump.take().and_then(|p| p.stop());
        self.idle();
        r
    }

    fn idle(&mut self) {
        self.dac.idle(self.interface);
    }

    pub fn dac(&self) -> &Arc<UsbDac> {
        &self.dac
    }
}

impl Drop for Running {
    fn drop(&mut self) {
        if let Some(p) = self.pump.take() {
            let _ = p.stop();
            self.idle();
        }
    }
}
