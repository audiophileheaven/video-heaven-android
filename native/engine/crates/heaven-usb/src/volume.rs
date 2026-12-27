// SPDX-License-Identifier: GPL-3.0-or-later
//! Our software volume: a 64-bit float gain that glides on a critically damped spring at audio rate, TPDF dither to the DAC's
//! word length, and an exact bypass at 100 % (0 dB), the only bit-perfect setting. The renderer (`rt`) does the sums; here is
//! where the level is set, and the gentle start.
//!
//! Android's volume keys only reach Android's mixer: while this driver holds a DAC, the app routes them here, or to the DAC's
//! own volume (`uac::UsbDac::set_volume_db`), which leaves the samples bit-perfect at every level where it works at all.

use std::any::Any;
use std::sync::OnceLock;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};

/// The quietest software level (below it the dither is all that is left).
pub const SOFT_MIN_DB: f64 = -100.0;

/// Spring stiffness of the software gain (rad/s): settles in about 0.1 s.
pub const GLIDE_OMEGA: f64 = 60.0;

/// The software volume's target, shared with the real-time renderer.
pub struct SoftVolume {
    /// Target in dB as f64 bits; 0.0 dB (bits 0) = 100 %, bypassed.
    db: AtomicU64,
    /// For an app with other outputs: ours drives the level there. (On this driver it always does.)
    pub enabled: AtomicBool,
    /// A gentle start: from this level (dB as f64 bits) up to the one that is set, over [`RISE_SECS`] of sound that was heard.
    rise_from: AtomicU64,
    /// Of that sound so far, in millionths of a second; at `RISE_SECS` or more there is no rise. (Starts out as over.)
    heard_us: AtomicU64,
    /// Room for what an app keeps beside it. Nothing in here looks at it.
    pub app: OnceLock<Box<dyn Any + Send + Sync>>,
}

/// A gentle start takes this long, counted in sound and not in time: a song that begins in silence does not use it up.
pub const RISE_SECS: f64 = 3.0;
const RISE_US: u64 = (RISE_SECS * 1e6) as u64;
/// Sound, for a gentle start: above -50 dB of full scale.
pub const HEARD: i32 = 6_790_000;

impl Default for SoftVolume {
    fn default() -> SoftVolume {
        SoftVolume { db: AtomicU64::new(0), enabled: AtomicBool::new(false), rise_from: AtomicU64::new(0), heard_us: AtomicU64::new(RISE_US), app: OnceLock::new() }
    }
}

impl SoftVolume {
    /// What is heard next begins at `from` dB and comes up to its level gently.
    pub fn rise(&self, from: f64) {
        let from = if from.is_finite() { from.clamp(SOFT_MIN_DB, 0.0) } else { SOFT_MIN_DB };
        self.rise_from.store(from.to_bits(), Ordering::Release);
        self.heard_us.store(0, Ordering::Release);
    }

    /// No gentle start any more: a hand has set the level.
    pub fn risen(&self) {
        self.heard_us.store(RISE_US, Ordering::Release);
    }

    /// Where a gentle start begins, while one is on its way.
    pub fn rising(&self) -> Option<f64> {
        (self.heard_us.load(Ordering::Acquire) < RISE_US).then(|| f64::from_bits(self.rise_from.load(Ordering::Acquire)))
    }

    /// The renderer: so much sound was heard.
    #[inline]
    pub fn heard(&self, secs: f64) {
        self.heard_us.fetch_add((secs * 1e6) as u64, Ordering::AcqRel);
    }

    /// `goal`, or how far a gentle start has come towards it: even to the ear, from rest to rest, never above it.
    #[inline]
    pub fn on_the_way(&self, goal: f64) -> f64 {
        let us = self.heard_us.load(Ordering::Acquire);
        if us >= RISE_US {
            return goal;
        }
        let from = f64::from_bits(self.rise_from.load(Ordering::Acquire));
        if from >= goal {
            return goal;
        }
        let x = us as f64 / RISE_US as f64;
        from + (goal - from) * x * x * (3.0 - 2.0 * x)
    }

    pub fn set_db(&self, db: f64) {
        let v = if db.is_finite() { db.clamp(SOFT_MIN_DB, 0.0) } else { SOFT_MIN_DB };
        // -0.0 would not compare as exactly 0 bits: normalise.
        let v = if v == 0.0 { 0.0 } else { v };
        self.db.store(v.to_bits(), Ordering::Release);
    }
    pub fn db(&self) -> f64 {
        f64::from_bits(self.db.load(Ordering::Acquire))
    }
}
