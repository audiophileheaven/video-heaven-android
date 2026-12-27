// SPDX-License-Identifier: GPL-3.0-or-later
//! How many frames go into each isochronous packet.
//!
//! Without feedback (adaptive and synchronous DACs) the packets carry the
//! nominal rate exactly over time: an integer remainder spreads the
//! fraction (44.1 kHz at 1 ms = 44, 44, ..., 45). With an asynchronous DAC
//! the DAC's feedback endpoint reports its real clock; packets follow it,
//! so the DAC never runs dry or overflows. Design after Flick's
//! `iso_packet_scheduler.rs` and `decode_feedback_report` (MIT).

use super::quirks::FeedbackFormat;
use super::transport::Speed;

pub struct Scheduler {
    rate: u32,
    interval_us: u32,
    frame_bytes: usize,
    max_frames: u32,
    remainder: u64,
    feedback: Option<f64>,
    fb_remainder: f64,
}

impl Scheduler {
    pub fn new(rate: u32, interval_us: u32, frame_bytes: usize, max_packet: u32) -> Scheduler {
        Scheduler {
            rate,
            interval_us: interval_us.max(1),
            frame_bytes: frame_bytes.max(1),
            max_frames: (max_packet as usize / frame_bytes.max(1)) as u32,
            remainder: 0,
            feedback: None,
            fb_remainder: 0.0,
        }
    }

    pub fn nominal(&self) -> f64 {
        self.rate as f64 * self.interval_us as f64 / 1e6
    }

    /// The feedback-driven frames per packet in use, if any.
    pub fn feedback(&self) -> Option<f64> {
        self.feedback
    }

    /// Take a decoded feedback value (frames per data packet). Values more
    /// than 1% from nominal are refused (a real crystal is within a few
    /// hundred ppm; anything further is a misread report).
    pub fn take_feedback(&mut self, frames_per_packet: f64) -> bool {
        let nominal = self.nominal();
        if !frames_per_packet.is_finite() || (frames_per_packet / nominal - 1.0).abs() > 0.01 {
            return false;
        }
        self.feedback = Some(match self.feedback {
            Some(prev) => prev * 0.875 + frames_per_packet * 0.125,
            None => frames_per_packet,
        });
        true
    }

    fn next_frames(&mut self) -> u32 {
        let frames = match self.feedback {
            Some(f) => {
                self.fb_remainder += f;
                let n = self.fb_remainder.floor();
                self.fb_remainder -= n;
                n as u32
            }
            None => {
                let total = self.remainder + self.rate as u64 * self.interval_us as u64;
                self.remainder = total % 1_000_000;
                (total / 1_000_000) as u32
            }
        };
        frames.min(self.max_frames)
    }

    /// Fill `lens` with packet byte lengths; returns the frames they hold.
    /// Real-time safe.
    pub fn fill(&mut self, lens: &mut [u32]) -> usize {
        let mut frames = 0usize;
        for l in lens.iter_mut() {
            let f = self.next_frames();
            frames += f as usize;
            *l = f * self.frame_bytes as u32;
        }
        frames
    }
}

/// Reads feedback reports into frames per data packet.
pub struct FeedbackDecoder {
    format: FeedbackFormat,
    base_us: f64,
    data_interval_us: f64,
    nominal_per_base: f64,
    /// Power-of-two correction found on the first report (auto format).
    shift: Option<i32>,
}

impl FeedbackDecoder {
    pub fn new(format: FeedbackFormat, speed: Speed, data_interval_us: u32, rate: u32) -> FeedbackDecoder {
        let base_us = speed.base_interval_us() as f64;
        FeedbackDecoder {
            format,
            base_us,
            data_interval_us: data_interval_us as f64,
            nominal_per_base: rate as f64 * base_us / 1e6,
            shift: None,
        }
    }

    /// The DAC's clock in Hz, from a value in samples per base interval.
    pub fn rate_hz(&self, frames_per_packet: f64) -> f64 {
        frames_per_packet * 1e6 / self.data_interval_us
    }

    /// Decode one report. Returns frames per data packet.
    pub fn decode(&mut self, b: &[u8]) -> Option<f64> {
        let raw = match b.len() {
            3 => u32::from_le_bytes([b[0], b[1], b[2], 0]),
            4.. => u32::from_le_bytes([b[0], b[1], b[2], b[3]]),
            _ => return None,
        };
        if raw == 0 {
            return None;
        }
        let q = match self.format {
            FeedbackFormat::Q16_16 => 65536.0,
            FeedbackFormat::Q10_14 => 16384.0,
            FeedbackFormat::Auto if b.len() >= 4 => 65536.0,
            FeedbackFormat::Auto => 16384.0,
        };
        let v = raw as f64 / q;
        let per_base = match (self.format, self.shift) {
            (FeedbackFormat::Auto, Some(s)) => v * 2f64.powi(s),
            (FeedbackFormat::Auto, None) => {
                // Some devices send 10.14 in four bytes, or report per frame
                // on a high-speed link: find the power of two that lands
                // near the nominal rate, once, and keep it.
                let s = (-4..=4).find(|&s| ((v * 2f64.powi(s)) / self.nominal_per_base - 1.0).abs() < 0.125)?;
                self.shift = Some(s);
                v * 2f64.powi(s)
            }
            _ => v,
        };
        Some(per_base * self.data_interval_us / self.base_us)
    }

    pub fn shift(&self) -> Option<i32> {
        self.shift
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn nominal_spreads_the_fraction() {
        let mut s = Scheduler::new(44100, 1000, 4, 196);
        let mut lens = [0u32; 10];
        let frames = s.fill(&mut lens);
        assert_eq!(frames, 441);
        assert!(lens.iter().all(|&l| l == 44 * 4 || l == 45 * 4));
        // One second at 125 µs: exactly 44100 frames.
        let mut s = Scheduler::new(44100, 125, 8, 400);
        let mut lens = [0u32; 8000];
        assert_eq!(s.fill(&mut lens), 44100);
    }

    #[test]
    fn feedback_follows_the_dac_clock() {
        let mut s = Scheduler::new(44100, 125, 8, 400);
        // The DAC runs 100 ppm fast.
        assert!(s.take_feedback(5.5125 * 1.0001));
        let mut lens = [0u32; 8000];
        let f = s.fill(&mut lens);
        assert!((f as i64 - 44104).abs() <= 1, "{f}");
        assert!(!s.take_feedback(6.0), "8% off is a misread report");
    }

    #[test]
    fn feedback_formats() {
        // High speed, 16.16 samples per microframe: 44.1 kHz = 5.5125.
        let mut d = FeedbackDecoder::new(FeedbackFormat::Auto, Speed::High, 125, 44100);
        let raw = (5.5125f64 * 65536.0).round() as u32;
        let f = d.decode(&raw.to_le_bytes()).unwrap();
        assert!((f - 5.5125).abs() < 1e-4);
        assert!((d.rate_hz(f) - 44100.0).abs() < 1.0);
        // Full speed, 10.14 in three bytes, 1 ms packets: 48 frames.
        let mut d = FeedbackDecoder::new(FeedbackFormat::Auto, Speed::Full, 1000, 48000);
        let raw = (48.0f64 * 16384.0) as u32;
        assert!((d.decode(&raw.to_le_bytes()[..3]).unwrap() - 48.0).abs() < 1e-3);
        // Full speed but 16.16 in four bytes (common firmware habit).
        let mut d = FeedbackDecoder::new(FeedbackFormat::Auto, Speed::Full, 1000, 44100);
        let raw = (44.1f64 * 65536.0) as u32;
        assert!((d.decode(&raw.to_le_bytes()).unwrap() - 44.1).abs() < 1e-3);
        // 10.14 sent in four bytes: found by the power-of-two search.
        let mut d = FeedbackDecoder::new(FeedbackFormat::Auto, Speed::Full, 1000, 44100);
        let raw = (44.1f64 * 16384.0) as u32;
        assert!((d.decode(&raw.to_le_bytes()).unwrap() - 44.1).abs() < 1e-3);
        assert_eq!(d.shift(), Some(2));
        // High speed with 8 microframes per data packet (1 ms service).
        let mut d = FeedbackDecoder::new(FeedbackFormat::Q16_16, Speed::High, 1000, 96000);
        let raw = (12.0f64 * 65536.0) as u32;
        assert!((d.decode(&raw.to_le_bytes()).unwrap() - 96.0).abs() < 1e-3);
    }
}
