// SPDX-License-Identifier: GPL-3.0-or-later
//! USB Audio Class requests on endpoint 0: clock rates (UAC2 clock source
//! RANGE/CUR/VALID, UAC1 endpoint sampling frequency) and feature-unit
//! volume and mute. Every call has the kernel's 1 s control timeout.

use std::io;

use super::model::{ClockEntity, DacModel};
use super::transport::Transport;

// bmRequestType: class request to an interface / endpoint.
const RT_CLASS_IF: u8 = 0x21;
const RT_CLASS_EP: u8 = 0x22;
// UAC2 requests.
const CUR: u8 = 0x01;
const RANGE: u8 = 0x02;
// UAC3: get high capability descriptor.
const HIGH_CAPABILITY: u8 = 0x06;
// UAC2 clock source control selectors.
const CS_SAM_FREQ: u16 = 0x01;
const CS_CLOCK_VALID: u16 = 0x02;
const CX_CLOCK_SELECTOR: u16 = 0x01;
// UAC1 requests.
const UAC1_SET_CUR: u8 = 0x01;
const UAC1_GET_CUR: u8 = 0x81;
const UAC1_GET_MIN: u8 = 0x82;
const UAC1_GET_MAX: u8 = 0x83;
const UAC1_GET_RES: u8 = 0x84;
const UAC1_SAMPLING_FREQ: u16 = 0x01;
// Feature unit control selectors (same numbers in UAC1 and UAC2).
const FU_MUTE: u16 = 0x01;
const FU_VOLUME: u16 = 0x02;

/// Rates a bit-perfect player may be asked for; tested against the
/// DAC's clock ranges to list what it really supports.
pub const STANDARD_RATES: [u32; 16] = [
    8000, 11025, 16000, 22050, 32000, 44100, 48000, 64000, 88200, 96000, 176400, 192000, 352800, 384000, 705600, 768000,
];

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct RateRange {
    pub min: u32,
    pub max: u32,
    pub res: u32,
}

impl RateRange {
    pub fn contains(&self, rate: u32) -> bool {
        if rate < self.min || rate > self.max {
            false
        } else if self.min == self.max {
            rate == self.min
        } else if self.res == 0 {
            true // continuous range
        } else {
            (rate - self.min).is_multiple_of(self.res)
        }
    }
}

/// A clock a terminal can run on (class 2 and 3): its source, and how to get there.
#[derive(Debug, Clone, PartialEq)]
pub struct ClockPath {
    pub source: u8,
    /// Selector inputs that lead to it: (selector, input, 1-based).
    pub pins: Vec<(u8, u8)>,
    /// The rates it takes; empty: it does not say.
    pub ranges: Vec<RateRange>,
    /// Its rate can be set (else it runs at `now`, whatever is asked).
    pub settable: bool,
    /// Its rate when it was looked at.
    pub now: Option<u32>,
    /// The selectors led here then.
    pub selected: bool,
    /// It runs steadily: false for an input (S/PDIF, word clock) with nothing plugged in.
    pub valid: bool,
    /// A clock of the DAC's own, not one from outside.
    pub internal: bool,
}

impl ClockPath {
    pub fn takes(&self, rate: u32) -> bool {
        self.ranges.is_empty() || self.ranges.iter().any(|g| g.contains(rate))
    }
}

/// Which input a clock selector uses now (1-based; 1 when it does not say).
pub fn selector_pin(t: &dyn Transport, ac: u8, sel: u8) -> u8 {
    let mut b = [0u8; 1];
    match t.control_in(RT_CLASS_IF, CUR, CX_CLOCK_SELECTOR << 8, (sel as u16) << 8 | ac as u16, &mut b) {
        Ok(1) if b[0] >= 1 => b[0],
        _ => 1,
    }
}

pub fn set_selector_pin(t: &dyn Transport, ac: u8, sel: u8, pin: u8) -> io::Result<()> {
    t.control_out(RT_CLASS_IF, CUR, CX_CLOCK_SELECTOR << 8, (sel as u16) << 8 | ac as u16, &[pin])
}

/// Every clock source that can drive a terminal whose clock entity is `start`, the one in use first. Selectors are asked
/// which input they use; the inputs of one that cannot be switched are left out. Reads only.
pub fn clock_paths(t: &dyn Transport, m: &DacModel, start: u8) -> Vec<ClockPath> {
    let mut out = Vec::new();
    if let Some(ac) = m.ac_interface {
        walk(t, m, ac, start, Vec::new(), true, &mut Vec::new(), &mut out);
    }
    out.sort_by_key(|p: &ClockPath| !p.selected);
    out
}

#[allow(clippy::too_many_arguments)]
fn walk(t: &dyn Transport, m: &DacModel, ac: u8, id: u8, pins: Vec<(u8, u8)>, selected: bool, seen: &mut Vec<u8>, out: &mut Vec<ClockPath>) {
    // (descriptors that lie may lead in circles: each entity is asked once)
    if seen.contains(&id) {
        return;
    }
    seen.push(id);
    match m.clock(id) {
        Some(ClockEntity::Source { id, attributes, controls }) => {
            if out.iter().any(|p| p.source == *id) {
                return;
            }
            let now = clock_rate(t, ac, *id).ok().filter(|r| *r > 0);
            let settable = controls & 0x3 == 0x3;
            let ranges = match (settable, now) {
                // It runs at one rate and takes no other, whatever else it lists.
                (false, Some(r)) => vec![RateRange { min: r, max: r, res: 0 }],
                _ => clock_ranges(t, ac, *id).unwrap_or_default(),
            };
            let internal = attributes & 0x3 != 0;
            // Whether it says it is valid, where it says so at all (controls, bits 2-3).
            let valid = controls & 0xc == 0 || clock_valid(t, ac, *id).unwrap_or(true);
            out.push(ClockPath { source: *id, pins, ranges, settable, now, selected, valid, internal });
        }
        // (a multiplier's factor is not asked for: 1/1 on every device that lets a computer set its rate)
        Some(ClockEntity::Multiplier { source, .. }) => walk(t, m, ac, *source, pins, selected, seen, out),
        Some(ClockEntity::Selector { inputs, id: sel, settable }) => {
            let pin = selector_pin(t, ac, *sel);
            for (k, &input) in inputs.iter().enumerate() {
                let this = k as u8 + 1;
                if this == pin || *settable {
                    let mut p = pins.clone();
                    p.push((*sel, this));
                    walk(t, m, ac, input, p, selected && this == pin, seen, out);
                }
            }
        }
        None => {}
    }
}

/// UAC2 GET RANGE on a clock source: every sampling-frequency subrange.
pub fn clock_ranges(t: &dyn Transport, ac: u8, clock: u8) -> io::Result<Vec<RateRange>> {
    let index = (clock as u16) << 8 | ac as u16;
    let mut head = [0u8; 2];
    let n = t.control_in(RT_CLASS_IF, RANGE, CS_SAM_FREQ << 8, index, &mut head)?;
    if n < 2 {
        return Err(io::Error::new(io::ErrorKind::InvalidData, "short range reply"));
    }
    let count = u16::from_le_bytes(head) as usize;
    if count == 0 || count > 256 {
        return Err(io::Error::new(io::ErrorKind::InvalidData, format!("{count} subranges")));
    }
    let mut buf = vec![0u8; 2 + 12 * count];
    let got = t.control_in(RT_CLASS_IF, RANGE, CS_SAM_FREQ << 8, index, &mut buf)?;
    let mut v = Vec::new();
    for k in 0..count {
        let o = 2 + 12 * k;
        if o + 12 > got {
            break;
        }
        let r = |i: usize| u32::from_le_bytes([buf[i], buf[i + 1], buf[i + 2], buf[i + 3]]);
        v.push(RateRange { min: r(o), max: r(o + 4), res: r(o + 8) });
    }
    if v.is_empty() {
        return Err(io::Error::new(io::ErrorKind::InvalidData, "empty range reply"));
    }
    Ok(v)
}

/// A clock that takes rates and does not say which: each standard rate of music set and read back. Those it kept.
pub fn try_rates(t: &dyn Transport, ac: u8, clock: u8, settle_ms: u64) -> Vec<RateRange> {
    let mut v = Vec::new();
    for r in STANDARD_RATES.into_iter().filter(|r| (44_100..=384_000).contains(r)) {
        if set_clock_rate(t, ac, clock, r).is_err() {
            continue;
        }
        std::thread::sleep(std::time::Duration::from_millis(settle_ms));
        if clock_rate(t, ac, clock).is_ok_and(|n| n == r) {
            v.push(RateRange { min: r, max: r, res: 0 });
        }
    }
    v
}

/// Class 3: how many channels a cluster has (its descriptor is asked of the device by its id).
pub fn cluster_channels(t: &dyn Transport, ac: u8, id: u16) -> Option<u8> {
    let mut b = [0u8; 64];
    let n = t.control_in(RT_CLASS_IF, HIGH_CAPABILITY, id, ac as u16, &mut b).ok()?;
    (n >= 7 && b[6] > 0).then_some(b[6])
}

/// The rates a set of ranges allows: standard rates in range, plus the
/// discrete values themselves.
pub fn rates_in(ranges: &[RateRange]) -> Vec<u32> {
    let mut v: Vec<u32> = STANDARD_RATES.iter().copied().filter(|&r| ranges.iter().any(|g| g.contains(r))).collect();
    for g in ranges {
        if g.min == g.max && !v.contains(&g.min) {
            v.push(g.min);
        }
    }
    v.sort_unstable();
    v
}

pub fn clock_rate(t: &dyn Transport, ac: u8, clock: u8) -> io::Result<u32> {
    let mut b = [0u8; 4];
    let n = t.control_in(RT_CLASS_IF, CUR, CS_SAM_FREQ << 8, (clock as u16) << 8 | ac as u16, &mut b)?;
    if n < 4 {
        return Err(io::Error::new(io::ErrorKind::InvalidData, "short rate reply"));
    }
    Ok(u32::from_le_bytes(b))
}

pub fn set_clock_rate(t: &dyn Transport, ac: u8, clock: u8, rate: u32) -> io::Result<()> {
    t.control_out(RT_CLASS_IF, CUR, CS_SAM_FREQ << 8, (clock as u16) << 8 | ac as u16, &rate.to_le_bytes())
}

pub fn clock_valid(t: &dyn Transport, ac: u8, clock: u8) -> io::Result<bool> {
    let mut b = [0u8; 1];
    t.control_in(RT_CLASS_IF, CUR, CS_CLOCK_VALID << 8, (clock as u16) << 8 | ac as u16, &mut b)?;
    Ok(b[0] != 0)
}

/// UAC1: set the sampling frequency on the data endpoint (3 bytes).
pub fn set_endpoint_rate(t: &dyn Transport, ep: u8, rate: u32) -> io::Result<()> {
    let b = rate.to_le_bytes();
    t.control_out(RT_CLASS_EP, UAC1_SET_CUR, UAC1_SAMPLING_FREQ << 8, ep as u16, &b[..3])
}

pub fn endpoint_rate(t: &dyn Transport, ep: u8) -> io::Result<u32> {
    let mut b = [0u8; 3];
    let n = t.control_in(RT_CLASS_EP, UAC1_GET_CUR, UAC1_SAMPLING_FREQ << 8, ep as u16, &mut b)?;
    if n < 3 {
        return Err(io::Error::new(io::ErrorKind::InvalidData, "short rate reply"));
    }
    Ok(u32::from_le_bytes([b[0], b[1], b[2], 0]))
}

/// A feature unit's master volume in dB, with its limits.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct VolumeState {
    pub unit: u8,
    pub db: f64,
    pub min_db: f64,
    pub max_db: f64,
    pub step_db: f64,
    pub muted: Option<bool>,
}

fn db(raw: i16) -> f64 {
    raw as f64 / 256.0
}

/// Read a feature unit's volume on `channel` (0 = master; UAC2
/// RANGE/CUR, UAC1 MIN/MAX/RES/CUR) and its master mute.
pub fn read_volume(t: &dyn Transport, m: &DacModel, unit: u8, channel: u8, has_mute: bool) -> io::Result<VolumeState> {
    let ac = m.ac_interface.ok_or_else(|| io::Error::other("no audio control interface"))? as u16;
    let index = (unit as u16) << 8 | ac;
    let value = FU_VOLUME << 8 | channel as u16;
    let mut cur = [0u8; 2];
    let (min, max, res);
    if m.uac >= 2 {
        let mut r = [0u8; 8];
        let n = t.control_in(RT_CLASS_IF, RANGE, value, index, &mut r)?;
        if n < 8 {
            return Err(io::Error::new(io::ErrorKind::InvalidData, "short volume range"));
        }
        min = i16::from_le_bytes([r[2], r[3]]);
        max = i16::from_le_bytes([r[4], r[5]]);
        res = i16::from_le_bytes([r[6], r[7]]);
        t.control_in(RT_CLASS_IF, CUR, value, index, &mut cur)?;
    } else {
        let mut b = [0u8; 2];
        t.control_in(RT_CLASS_IF, UAC1_GET_MIN, value, index, &mut b)?;
        min = i16::from_le_bytes(b);
        t.control_in(RT_CLASS_IF, UAC1_GET_MAX, value, index, &mut b)?;
        max = i16::from_le_bytes(b);
        res = match t.control_in(RT_CLASS_IF, UAC1_GET_RES, value, index, &mut b) {
            Ok(2) => i16::from_le_bytes(b),
            _ => 256,
        };
        t.control_in(RT_CLASS_IF, UAC1_GET_CUR, value, index, &mut cur)?;
    }
    let muted = if has_mute {
        let mut b = [0u8; 1];
        let req = if m.uac >= 2 { CUR } else { UAC1_GET_CUR };
        t.control_in(RT_CLASS_IF, req, FU_MUTE << 8, index, &mut b).ok().map(|_| b[0] != 0)
    } else {
        None
    };
    Ok(VolumeState { unit, db: db(i16::from_le_bytes(cur)), min_db: db(min), max_db: db(max), step_db: db(res.max(1)), muted })
}

/// Where a channel stands now, without its range (`read_volume` has that): one request.
pub fn read_level(t: &dyn Transport, m: &DacModel, unit: u8, channel: u8) -> io::Result<f64> {
    let ac = m.ac_interface.ok_or_else(|| io::Error::other("no audio control interface"))? as u16;
    let mut cur = [0u8; 2];
    let req = if m.uac >= 2 { CUR } else { UAC1_GET_CUR };
    if t.control_in(RT_CLASS_IF, req, FU_VOLUME << 8 | channel as u16, (unit as u16) << 8 | ac, &mut cur)? < 2 {
        return Err(io::Error::new(io::ErrorKind::InvalidData, "short volume"));
    }
    Ok(db(i16::from_le_bytes(cur)))
}

pub fn set_volume(t: &dyn Transport, m: &DacModel, unit: u8, channel: u8, value_db: f64) -> io::Result<()> {
    let ac = m.ac_interface.ok_or_else(|| io::Error::other("no audio control interface"))? as u16;
    let raw = (value_db * 256.0).round().clamp(i16::MIN as f64 + 1.0, i16::MAX as f64) as i16;
    let req = if m.uac >= 2 { CUR } else { UAC1_SET_CUR };
    t.control_out(RT_CLASS_IF, req, FU_VOLUME << 8 | channel as u16, (unit as u16) << 8 | ac, &raw.to_le_bytes())
}

pub fn set_mute(t: &dyn Transport, m: &DacModel, unit: u8, mute: bool) -> io::Result<()> {
    let ac = m.ac_interface.ok_or_else(|| io::Error::other("no audio control interface"))? as u16;
    let req = if m.uac >= 2 { CUR } else { UAC1_SET_CUR };
    t.control_out(RT_CLASS_IF, req, FU_MUTE << 8, (unit as u16) << 8 | ac, &[mute as u8])
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ranges() {
        let r = [RateRange { min: 44100, max: 44100, res: 0 }, RateRange { min: 48000, max: 384000, res: 48000 }];
        assert_eq!(rates_in(&r), vec![44100, 48000, 96000, 192000, 384000]);
        let cont = [RateRange { min: 8000, max: 192000, res: 0 }];
        assert!(rates_in(&cont).contains(&44100) && rates_in(&cont).contains(&192000));
        assert!(!rates_in(&cont).contains(&352800));
        let fam = [
            RateRange { min: 44100, max: 44100, res: 0 },
            RateRange { min: 88200, max: 88200, res: 0 },
            RateRange { min: 48000, max: 48000, res: 0 },
        ];
        assert_eq!(rates_in(&fam), vec![44100, 48000, 88200]);
    }
}
