// SPDX-License-Identifier: GPL-3.0-or-later
//! A simulated USB DAC behind the `Transport` traits, for tests: it answers
//! the class requests a real UAC1/UAC2 DAC answers (clock ranges, rate,
//! validity, volume), keeps time on its own clock (optionally drifting
//! from nominal, reported through its feedback endpoint), records every
//! byte it receives, and can be unplugged in the middle of a stream.

use std::collections::VecDeque;
use std::io;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use super::control::RateRange;
use super::model::{ClockEntity, DacModel};
use super::transport::{Done, ENODEV, EPIPE, IsoPipe, Speed, Transport};

pub struct SimConfig {
    pub descriptors: Vec<u8>,
    pub speed: Speed,
    /// UAC2 clock ranges (ignored for UAC1).
    pub ranges: Vec<RateRange>,
    /// The DAC's clock error in parts per million (feedback reports it).
    pub ppm: f64,
    /// Run the DAC's clock this many times faster than real time.
    pub time_scale: f64,
    /// Keep every received byte (off for the allocation test).
    pub record: bool,
    /// The DAC refuses rates outside its ranges by keeping the old rate.
    pub volume_db: f64,
    /// How it differs from a well-behaved DAC.
    pub how: SimHow,
}

/// One clock source with rates of its own.
#[derive(Debug, Clone)]
pub struct SimClock {
    pub id: u8,
    pub ranges: Vec<RateRange>,
    pub now: u32,
    /// The rate can be set (a read-only clock stalls a set).
    pub settable: bool,
    /// Locked to something (a S/PDIF input with nothing plugged in is not).
    pub valid: bool,
}

/// What a DAC answers when it is asked for its rate.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum ReadBack {
    #[default]
    True,
    Stalls,
    Always(u32),
}

/// What a DAC's feedback endpoint reports.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum SimFeedback {
    #[default]
    Right,
    /// Zero for good (never a rate).
    Zero,
    /// Nonsense, far from any rate.
    Wild,
    /// 10.14 in four bytes (some full-speed DACs).
    Q10In4,
}

/// The ways real devices differ. The default is a DAC that does all it says.
#[derive(Debug, Clone, Default)]
pub struct SimHow {
    /// Clock sources with rates of their own; empty: every one shares `SimConfig::ranges`.
    pub clocks: Vec<SimClock>,
    /// The clock selector takes a new input.
    pub selector_settable: bool,
    /// GET RANGE on a clock stalls.
    pub range_stalls: bool,
    /// Setting a rate stalls, also the one it runs at.
    pub set_stalls: bool,
    pub reads_back: ReadBack,
    /// After a change of rate the clock says it is not valid for this long.
    pub locks_after_ms: u64,
    pub feedback: SimFeedback,
    /// The volume control's range, raw (1/256 dB): min, max, step. None: a usual one.
    pub volume: Option<(i16, i16, i16)>,
    /// This many selections of a streaming alternate setting stall before one is taken.
    pub alt_stalls: u32,
    /// The answer to "get high capability descriptor" (class 3: the channel cluster), by its id.
    pub clusters: Vec<(u16, u8)>,
    /// After a change of rate it still tells the old one for this long.
    pub slow_ms: u64,
    /// Its recording cannot be selected (a stall every time).
    pub dead_capture: bool,
    /// These settings of its playback cannot be selected (no room on the bus).
    pub refuses: Vec<u8>,
    /// These can, and every transfer on them fails.
    pub breaks: Vec<u8>,
}

#[derive(Default)]
pub struct SimLog {
    pub received: Vec<u8>,
    /// Where in `received` each stream begins: a setting was selected, or the rate changed. (offset, rate, channels, slot)
    pub streams: Vec<(usize, u32, u8, u8)>,
    fresh: bool,
    pub rate: u32,
    pub alt: Vec<(u8, u8)>,
    pub set_rates: Vec<u32>,
    pub volume_raw: i16,
    pub mute: bool,
    /// Clocks of `SimHow::clocks`: the rate each runs at; and the selector's input (1-based).
    pub clock_rates: Vec<(u8, u32)>,
    pub pin: u8,
    pub changed: Option<Instant>,
    /// The rate before the last change (`SimHow::slow_ms`).
    was: u32,
    pub alt_stalls: u32,
    /// What no real device would take: packets too big, half frames, sound on a setting that is not selected.
    pub violations: Vec<String>,
    /// Frames ahead of (or behind) the DAC's own clock, least and most, once the first 100 ms went in.
    pub level: f64,
    pub level_min: f64,
    pub level_max: f64,
    pub level_frames: u64,
}

pub struct SimDac {
    cfg: SimConfig,
    model: DacModel,
    pub log: Mutex<SimLog>,
    gone: AtomicBool,
    pub gaps: AtomicU64,
    /// Of these, the ones a DAC at its real speed would have heard too: the computer was late by more than all the
    /// transfers the driver keeps queued (run fast, 1 ms of a busy computer is already a gap).
    pub real_gaps: AtomicU64,
    /// The longest the driver's thread came after its queue was empty, and what the queue holds at the DAC's real speed (microseconds of
    /// this computer's clock): which of the two a gap was, a driver's fault or a computer that had no time, is seen from these.
    pub latest_us: AtomicU64,
    pub queue_us: AtomicU64,
    /// This many transfers of sound fail from now on (an error on the wire), then they work again.
    pub fail_transfers: AtomicU64,
    pub bytes_received: AtomicU64,
    pub packets_received: AtomicU64,
}

impl SimDac {
    pub fn new(cfg: SimConfig) -> Arc<SimDac> {
        let mut model = DacModel::parse(&cfg.descriptors, None);
        model.resolve_clusters(|id| cfg.how.clusters.iter().find(|c| c.0 == id).map(|c| c.1));
        let rate = cfg.ranges.first().map(|r| r.min).unwrap_or(48000);
        let vol = (cfg.volume_db * 256.0) as i16;
        Arc::new(SimDac {
            // Room for the whole recording at once (untouched memory costs nothing): growing it copied 24 MB in the middle
            // of a song, 7 ms in which the DAC ran dry.
            log: Mutex::new(SimLog { rate, volume_raw: vol, received: Vec::with_capacity(if cfg.record { 512 << 20 } else { 0 }), clock_rates: cfg.how.clocks.iter().map(|c| (c.id, c.now)).collect(),
                pin: 1,
                alt_stalls: cfg.how.alt_stalls,
                // (room at once: written to from the pump's own thread, which never allocates)
                streams: Vec::with_capacity(256),
                ..Default::default()
            }),
            cfg,
            model,
            gone: AtomicBool::new(false),
            gaps: AtomicU64::new(0),
            real_gaps: AtomicU64::new(0),
            latest_us: AtomicU64::new(0),
            queue_us: AtomicU64::new(0),
            fail_transfers: AtomicU64::new(0),
            bytes_received: AtomicU64::new(0),
            packets_received: AtomicU64::new(0),
        })
    }

    pub fn unplug(&self) {
        self.gone.store(true, Ordering::SeqCst);
    }

    fn check(&self) -> io::Result<()> {
        if self.gone.load(Ordering::SeqCst) { Err(io::Error::from_raw_os_error(ENODEV)) } else { Ok(()) }
    }

    fn is_clock(&self, id: u8) -> bool {
        matches!(self.model.clock(id), Some(ClockEntity::Source { .. }))
    }

    fn own_clock(&self, id: u8) -> Option<&SimClock> {
        self.cfg.how.clocks.iter().find(|c| c.id == id)
    }

    /// The rate the DAC converts at now: its terminal's clock, through the selector.
    pub fn runs_at(&self) -> u32 {
        self.rate_of(&self.log.lock().unwrap())
    }

    fn rate_of(&self, log: &SimLog) -> u32 {
        if self.cfg.how.clocks.is_empty() {
            return log.rate;
        }
        let mut id = self.model.alts.first().and_then(|a| self.model.terminal_for(a)).and_then(|t| t.clock).unwrap_or(0);
        for _ in 0..8 {
            match self.model.clock(id) {
                Some(ClockEntity::Selector { inputs, .. }) => id = inputs.get(log.pin.max(1) as usize - 1).copied().unwrap_or(0),
                Some(ClockEntity::Multiplier { source, .. }) => id = *source,
                _ => break,
            }
        }
        log.clock_rates.iter().find(|c| c.0 == id).map_or(0, |c| c.1)
    }

    /// The playback setting selected last: its channels, how it keeps time, and whether it tells its clock (a feedback
    /// endpoint, or a recording that paces it).
    pub fn selected(&self) -> Option<(u8, super::model::SyncType, bool)> {
        let log = self.log.lock().unwrap();
        let (i, alt) = *log.alt.iter().rev().find(|(i, a)| *a != 0 && self.model.alts.iter().any(|x| x.interface == *i && x.alt == *a))?;
        let a = self.model.alts.iter().find(|x| x.interface == i && x.alt == alt)?;
        Some((a.channels, a.sync, a.feedback.is_some() || self.model.paced_by(a).is_some()))
    }

    /// The streaming alternate setting selected now that owns this endpoint: bytes per packet, bytes per frame, and the
    /// service interval in microseconds.
    fn endpoint(&self, log: &SimLog, ep: u8) -> Option<(u32, u32, f64)> {
        let now = |i: u8| log.alt.iter().rev().find(|(n, _)| *n == i).map_or(0, |a| a.1);
        let us = |interval: u8| match self.cfg.speed {
            Speed::Low | Speed::Full => 1000.0,
            _ => 125.0 * f64::from(1u32 << (interval.clamp(1, 16) as u32 - 1).min(6)),
        };
        if ep & 0x80 == 0 {
            let a = self.model.alts.iter().find(|a| a.endpoint == ep && now(a.interface) == a.alt)?;
            return Some((a.max_packet, a.subslot as u32 * a.channels as u32, us(a.interval)));
        }
        if let Some(c) = self.model.captures.iter().find(|c| c.endpoint == ep && now(c.interface) == c.alt) {
            return Some((c.max_packet, c.frame_bytes, us(c.interval)));
        }
        let f = self.model.alts.iter().filter(|a| now(a.interface) == a.alt).find_map(|a| a.feedback.filter(|f| f.address == ep))?;
        Some((f.max_packet as u32, 0, us(f.interval)))
    }
}

pub struct SimTransport(pub Arc<SimDac>);

impl Transport for SimTransport {
    fn raw_descriptors(&self) -> io::Result<Vec<u8>> {
        Ok(self.0.cfg.descriptors.clone())
    }

    fn speed(&self) -> Speed {
        self.0.cfg.speed
    }

    fn control_in(&self, rt: u8, req: u8, value: u16, index: u16, buf: &mut [u8]) -> io::Result<usize> {
        self.0.check()?;
        let d = &self.0;
        let log = d.log.lock().unwrap();
        let put = |buf: &mut [u8], src: &[u8]| {
            let n = src.len().min(buf.len());
            buf[..n].copy_from_slice(&src[..n]);
            n
        };
        let sel = value >> 8;
        let entity = (index >> 8) as u8;
        let how = &d.cfg.how;
        let stall = || Err(io::Error::from_raw_os_error(EPIPE));
        let told = |log: &SimLog| if log.changed.is_some_and(|t| t.elapsed() < Duration::from_millis(how.slow_ms)) { log.was } else { log.rate };
        match (rt | 0x80, req) {
            (0x80, 0x08) => Ok(put(buf, &[d.model.config_value.max(1)])),
            // Class 3: a channel cluster, by its id.
            (0xa1, 0x06) if how.clusters.iter().any(|c| c.0 == value) => {
                let ch = how.clusters.iter().find(|c| c.0 == value).unwrap().1;
                let v = [16, 0, 0x26, 1, value as u8, (value >> 8) as u8, ch, 0, 0, 0, 0, 0, 0, 0, 0, 0];
                Ok(put(buf, &v))
            }
            (0xa1, 0x02) if d.is_clock(entity) && sel == 1 && how.range_stalls => stall(),
            (0xa1, 0x02) if d.own_clock(entity).is_some() && sel == 1 => {
                let c = d.own_clock(entity).unwrap();
                let mut v = (c.ranges.len() as u16).to_le_bytes().to_vec();
                for r in &c.ranges {
                    v.extend_from_slice(&r.min.to_le_bytes());
                    v.extend_from_slice(&r.max.to_le_bytes());
                    v.extend_from_slice(&r.res.to_le_bytes());
                }
                Ok(put(buf, &v))
            }
            (0xa1, 0x01) if matches!(d.model.clock(entity), Some(ClockEntity::Selector { .. })) && sel == 1 => Ok(put(buf, &[log.pin.max(1)])),
            (0xa1, 0x01) if d.is_clock(entity) && sel == 1 && how.reads_back != ReadBack::True => match how.reads_back {
                ReadBack::Always(r) => Ok(put(buf, &r.to_le_bytes())),
                _ => stall(),
            },
            (0xa1, 0x01) if d.own_clock(entity).is_some() && sel == 1 => {
                let r = log.clock_rates.iter().find(|c| c.0 == entity).map_or(0, |c| c.1);
                Ok(put(buf, &r.to_le_bytes()))
            }
            (0xa1, 0x01) if d.is_clock(entity) && sel == 2 => {
                let locked = log.changed.is_none_or(|t| t.elapsed() >= Duration::from_millis(how.locks_after_ms));
                Ok(put(buf, &[(locked && d.own_clock(entity).is_none_or(|c| c.valid)) as u8]))
            }
            (0xa2, 0x81) if how.reads_back != ReadBack::True => match how.reads_back {
                ReadBack::Always(r) => Ok(put(buf, &r.to_le_bytes()[..3])),
                _ => stall(),
            },
            (0xa1, 0x02) if sel == 2 && how.volume.is_some() => {
                let (lo, hi, step) = how.volume.unwrap();
                let mut v = 1u16.to_le_bytes().to_vec();
                for x in [lo, hi, step] {
                    v.extend_from_slice(&x.to_le_bytes());
                }
                Ok(put(buf, &v))
            }
            (0xa1, 0x82..=0x84) if sel == 2 && how.volume.is_some() => {
                let (lo, hi, step) = how.volume.unwrap();
                Ok(put(buf, &[lo, hi, step][req as usize - 0x82].to_le_bytes()))
            }
            (0xa1, 0x02) if d.is_clock(entity) && sel == 1 => {
                let mut v = (d.cfg.ranges.len() as u16).to_le_bytes().to_vec();
                for r in &d.cfg.ranges {
                    v.extend_from_slice(&r.min.to_le_bytes());
                    v.extend_from_slice(&r.max.to_le_bytes());
                    v.extend_from_slice(&r.res.to_le_bytes());
                }
                Ok(put(buf, &v))
            }
            (0xa1, 0x01) if d.is_clock(entity) && sel == 1 => Ok(put(buf, &told(&log).to_le_bytes())),
            (0xa1, 0x02) if sel == 2 => {
                let mut v = 1u16.to_le_bytes().to_vec();
                v.extend_from_slice(&(-127i16 * 256).to_le_bytes());
                v.extend_from_slice(&0i16.to_le_bytes());
                v.extend_from_slice(&128i16.to_le_bytes());
                Ok(put(buf, &v))
            }
            (0xa1, 0x01) if sel == 2 => Ok(put(buf, &log.volume_raw.to_le_bytes())),
            (0xa1, 0x01) if sel == 1 => Ok(put(buf, &[log.mute as u8])),
            (0xa1, 0x81) if sel == 2 => Ok(put(buf, &log.volume_raw.to_le_bytes())),
            (0xa1, 0x82) if sel == 2 => Ok(put(buf, &(-60i16 * 256).to_le_bytes())),
            (0xa1, 0x83) if sel == 2 => Ok(put(buf, &0i16.to_le_bytes())),
            (0xa1, 0x84) if sel == 2 => Ok(put(buf, &256i16.to_le_bytes())),
            (0xa1, 0x81) if sel == 1 => Ok(put(buf, &[log.mute as u8])),
            (0xa2, 0x81) => Ok(put(buf, &told(&log).to_le_bytes()[..3])),
            _ => Err(io::Error::from_raw_os_error(EPIPE)), // a stall, like a real device
        }
    }

    fn control_out(&self, rt: u8, req: u8, value: u16, index: u16, data: &[u8]) -> io::Result<()> {
        self.0.check()?;
        let d = &self.0;
        let mut log = d.log.lock().unwrap();
        let sel = value >> 8;
        let entity = (index >> 8) as u8;
        let how = &d.cfg.how;
        let stall = || Err(io::Error::from_raw_os_error(EPIPE));
        match (rt & 0x7f, req) {
            (0x21, 0x01) if d.is_clock(entity) && sel == 1 && how.set_stalls => stall(),
            (0x21, 0x01) if d.own_clock(entity).is_some() && sel == 1 && data.len() >= 4 => {
                let c = d.own_clock(entity).unwrap();
                if !c.settable {
                    return stall();
                }
                let r = u32::from_le_bytes([data[0], data[1], data[2], data[3]]);
                log.set_rates.push(r);
                if c.ranges.iter().any(|g| g.contains(r))
                    && let Some(x) = log.clock_rates.iter_mut().find(|x| x.0 == entity)
                    && x.1 != r
                {
                    x.1 = r;
                    log.changed = Some(Instant::now());
                }
                Ok(())
            }
            (0x21, 0x01) if matches!(d.model.clock(entity), Some(ClockEntity::Selector { .. })) && sel == 1 => {
                if !how.selector_settable || data.is_empty() {
                    return stall();
                }
                log.pin = data[0];
                log.changed = Some(Instant::now());
                Ok(())
            }
            (0x21, 0x01) if d.is_clock(entity) && sel == 1 && data.len() >= 4 => {
                let r = u32::from_le_bytes([data[0], data[1], data[2], data[3]]);
                log.set_rates.push(r);
                if d.cfg.ranges.iter().any(|g| g.contains(r)) {
                    if log.rate != r {
                        log.changed = Some(Instant::now());
                        log.was = log.rate;
                    }
                    log.rate = r;
                }
                Ok(())
            }
            (0x21, 0x01) if sel == 2 && data.len() >= 2 => {
                log.volume_raw = i16::from_le_bytes([data[0], data[1]]);
                Ok(())
            }
            (0x21, 0x01) if sel == 1 && !data.is_empty() => {
                log.mute = data[0] != 0;
                Ok(())
            }
            (0x22, 0x01) if how.set_stalls => stall(),
            (0x22, 0x01) if data.len() >= 3 => {
                let r = u32::from_le_bytes([data[0], data[1], data[2], 0]);
                if log.rate != r {
                    log.changed = Some(Instant::now());
                    log.was = log.rate;
                }
                log.rate = r;
                Ok(())
            }
            _ => Err(io::Error::from_raw_os_error(EPIPE)),
        }
    }

    fn set_interface(&self, interface: u8, alt: u8) -> io::Result<()> {
        self.0.check()?;
        let mut log = self.0.log.lock().unwrap();
        if alt != 0 && self.0.cfg.how.dead_capture && self.0.model.captures.iter().any(|c| c.interface == interface) {
            return Err(io::Error::from_raw_os_error(EPIPE));
        }
        if alt != 0 && log.alt_stalls > 0 {
            log.alt_stalls -= 1;
            return Err(io::Error::from_raw_os_error(EPIPE));
        }
        // (ENOSPC, as Linux answers)
        if self.0.cfg.how.refuses.contains(&alt) {
            return Err(io::Error::from_raw_os_error(28));
        }
        log.alt.push((interface, alt));
        log.fresh = true;
        Ok(())
    }

    fn claim(&self, _interface: u8) -> io::Result<()> {
        self.0.check()
    }

    fn release(&self, _interface: u8) -> io::Result<()> {
        Ok(())
    }

    fn reconnect(&self, _interface: u8) -> io::Result<()> {
        Ok(())
    }

    fn iso_pipe(&self, slots: &[(usize, usize)]) -> io::Result<Box<dyn IsoPipe>> {
        self.0.check()?;
        Ok(Box::new(SimPipe {
            dac: self.0.clone(),
            slots: slots.iter().map(|&(b, p)| SimSlot { buf: vec![0; b], lens: vec![0; p], n: 0, actual: vec![0; p] }).collect(),
            queue: VecDeque::with_capacity(64),
            next_free: [None; 256],
            owed: 0.0,
        }))
    }
}

struct SimSlot {
    buf: Vec<u8>,
    lens: Vec<u32>,
    n: usize,
    actual: Vec<u32>,
}

struct SimPipe {
    dac: Arc<SimDac>,
    slots: Vec<SimSlot>,
    /// (completion time, slot) in submission order per endpoint.
    queue: VecDeque<(Instant, usize)>,
    next_free: [Option<Instant>; 256],
    /// Frames of the DAC's clock not sent in its own recording's packets yet (implicit feedback).
    owed: f64,
}

impl IsoPipe for SimPipe {
    fn buffer(&mut self, slot: usize) -> &mut [u8] {
        &mut self.slots[slot].buf
    }

    fn submit(&mut self, slot: usize, ep: u8, lens: &[u32]) -> io::Result<()> {
        self.dac.check()?;
        let now = Instant::now();
        let cfg = &self.dac.cfg;
        // Each packet is one service interval of the DAC's (scaled) clock;
        // a drifting DAC clock stretches or shrinks time a little.
        let (max_packet, frame_bytes, interval_us) = {
            let mut log = self.dac.log.lock().unwrap();
            match self.dac.endpoint(&log, ep) {
                Some(e) => e,
                None => {
                    let said = format!("endpoint {ep:#04x} used while no selected setting has it ({:?})", log.alt.last());
                    log.violations.push(said);
                    return Err(io::Error::from_raw_os_error(EPIPE));
                }
            }
        };
        let per_packet = interval_us / cfg.time_scale / (1.0 + cfg.ppm * 1e-6);
        let dur = Duration::from_nanos((per_packet * 1000.0 * lens.len() as f64) as u64);
        let start = match self.next_free[ep as usize] {
            Some(t) if t >= now => t,
            Some(t) => {
                if ep & 0x80 == 0 {
                    self.dac.gaps.fetch_add(1, Ordering::Relaxed);
                    // Two of the slots are the feedback's. The delay: what the queue covered at this speed, and what it did not.
                    let queued = dur * self.slots.len().saturating_sub(2) as u32;
                    self.dac.latest_us.fetch_max((now - t).as_micros() as u64, Ordering::Relaxed);
                    self.dac.queue_us.store((queued.as_micros() as f64 * cfg.time_scale) as u64, Ordering::Relaxed);
                    if (now - t) + queued >= queued.mul_f64(cfg.time_scale) {
                        self.dac.real_gaps.fetch_add(1, Ordering::Relaxed);
                    }
                }
                now
            }
            None => now,
        };
        let end = start + dur;
        self.next_free[ep as usize] = Some(end);
        let s = &mut self.slots[slot];
        s.n = lens.len();
        s.lens[..lens.len()].copy_from_slice(lens);
        if ep & 0x80 == 0 {
            let total: usize = lens.iter().map(|&l| l as usize).sum();
            {
                let mut log = self.dac.log.lock().unwrap();
                if let Some(l) = lens.iter().find(|l| **l > max_packet || **l % frame_bytes.max(1) != 0) {
                    log.violations.push(format!("a packet of {l} bytes ({max_packet} at most, {frame_bytes} a frame)"));
                }
                if log.fresh && total > 0 {
                    log.fresh = false;
                    let now = self.dac.rate_of(&log);
                    let on = log.alt.iter().rev().find(|(i, a)| *a != 0 && self.dac.model.alts.iter().any(|x| x.interface == *i && x.alt == *a)).copied();
                    let a = on.and_then(|(i, a)| self.dac.model.alts.iter().find(|x| x.interface == i && x.alt == a)).map_or((0, 0), |a| (a.channels, a.subslot));
                    let at = log.received.len();
                    log.streams.push((at, now, a.0, a.1));
                }
                if cfg.record {
                    log.received.extend_from_slice(&s.buf[..total]);
                }
                // What its buffer holds against its own clock: this packet's frames in, its interval's out.
                let each = self.dac.rate_of(&log) as f64 * (1.0 + cfg.ppm * 1e-6) * interval_us / 1e6;
                for l in lens {
                    let frames = l / frame_bytes.max(1);
                    log.level += frames as f64 - each;
                    log.level_frames += frames as u64;
                    if log.level_frames > 4_800 {
                        log.level_min = log.level_min.min(log.level);
                        log.level_max = log.level_max.max(log.level);
                    } else {
                        (log.level_min, log.level_max) = (log.level, log.level);
                    }
                }
            }
            self.dac.packets_received.fetch_add(lens.len() as u64, Ordering::Relaxed);
            self.dac.bytes_received.fetch_add(total as u64, Ordering::Relaxed);
        } else if frame_bytes > 0 {
            // The DAC's own recording: silence, as many frames a packet as its real clock gives (implicit feedback).
            let rate = self.dac.runs_at() as f64 * (1.0 + cfg.ppm * 1e-6);
            for i in 0..lens.len() {
                self.owed += rate * interval_us / 1e6;
                let n = self.owed.floor();
                self.owed -= n;
                s.actual[i] = (n as u32 * frame_bytes).min(lens[i]);
            }
            s.buf.fill(0);
        } else {
            // Feedback: samples per (micro)frame of the DAC's real clock, 16.16 (10.14 in three bytes at full speed).
            let rate = self.dac.runs_at() as f64 * (1.0 + cfg.ppm * 1e-6);
            let base = match cfg.speed {
                Speed::Low | Speed::Full => 1000.0,
                _ => 125.0,
            };
            let per = rate * base / 1e6;
            let q = if lens.first().is_some_and(|l| *l == 3) || cfg.how.feedback == SimFeedback::Q10In4 { 16384.0 } else { 65536.0 };
            let v = match cfg.how.feedback {
                SimFeedback::Zero => 0,
                SimFeedback::Wild => 0x7fff_1234,
                _ => (per * q).round() as u32,
            };
            let pb = lens.first().copied().unwrap_or(4) as usize;
            for i in 0..lens.len() {
                let o = i * pb;
                let bytes = v.to_le_bytes();
                let k = pb.min(4);
                s.buf[o..o + k].copy_from_slice(&bytes[..k]);
                s.actual[i] = k as u32;
            }
        }
        // Keep the queue ordered by completion time (OUT and IN interleave).
        let pos = self.queue.iter().position(|&(t, _)| t > end).unwrap_or(self.queue.len());
        self.queue.insert(pos, (end, slot));
        Ok(())
    }

    fn wait(&mut self, timeout_ms: i32) -> io::Result<Option<Done>> {
        let Some(&(t, slot)) = self.queue.front() else {
            std::thread::sleep(Duration::from_millis(timeout_ms.max(0) as u64));
            return Ok(None);
        };
        if self.dac.gone.load(Ordering::SeqCst) {
            self.queue.pop_front();
            return Ok(Some(Done { slot, status: -ENODEV, packet_errors: 0 }));
        }
        let now = Instant::now();
        if t > now {
            let wait = t - now;
            if wait > Duration::from_millis(timeout_ms.max(0) as u64) {
                std::thread::sleep(Duration::from_millis(timeout_ms.max(0) as u64));
                return Ok(None);
            }
            std::thread::sleep(wait);
        }
        self.queue.pop_front();
        // EPROTO, on the sound's transfers (the last two slots are the feedback's).
        let failed = slot + 2 < self.slots.len() && self.dac.fail_transfers.try_update(Ordering::Relaxed, Ordering::Relaxed, |n| n.checked_sub(1)).is_ok();
        let how = &self.dac.cfg.how;
        let failed = failed || (!how.breaks.is_empty() && self.dac.log.lock().unwrap().alt.iter().rev().find(|(_, a)| *a != 0).is_some_and(|(_, a)| how.breaks.contains(a)));
        Ok(Some(Done { slot, status: if failed { -71 } else { 0 }, packet_errors: 0 }))
    }

    fn packet_actual(&self, slot: usize, i: usize) -> u32 {
        self.slots[slot].actual.get(i).copied().unwrap_or(0)
    }

    fn packet_offset(&self, slot: usize, i: usize) -> usize {
        self.slots[slot].lens[..i.min(self.slots[slot].n)].iter().map(|&l| l as usize).sum()
    }

    fn cancel_all(&mut self) {
        self.queue.clear();
    }

    fn in_flight(&self) -> usize {
        self.queue.len()
    }
}

/// The Luxsin X9's clock ranges as an XMOS UAC2 DAC reports them.
pub fn x9_ranges() -> Vec<RateRange> {
    [44100, 48000, 88200, 96000, 176400, 192000, 352800, 384000, 705600, 768000]
        .iter()
        .map(|&r| RateRange { min: r, max: r, res: 0 })
        .collect()
}
