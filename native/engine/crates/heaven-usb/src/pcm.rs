// SPDX-License-Identifier: GPL-3.0-or-later
//! Sample formats and the only two conversions the bit-perfect path makes.
//!
//! In here every sample is an `i32`, left-justified: a 16-bit
//! sample `s` is stored as `s << 16`, a 24-bit one as `s << 8`. That carries
//! 8 to 32-bit integer sources without touching a bit. `render` turns those
//! samples into the device's format; `unrender` is its exact inverse and is
//! what a test proves with that the bytes sent are the samples given.

/// Integer sources keep their bits; float sources (lossy decoders) are
/// carried at 32-bit integer precision (error below -190 dBFS).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SampleKind {
    Int,
    Float,
}

/// What a source delivers.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct StreamFormat {
    pub rate: u32,
    pub channels: u32,
    /// Valid bits per sample (16, 24, 32...). 32 for float sources.
    pub bits: u32,
    pub kind: SampleKind,
    /// A DSD file's own bits (DoP or native words for this driver), never to be touched; `Pcm` for every other
    /// stream (a DSD file converted to PCM too).
    pub dsd: crate::dsd::DsdOut,
    /// An app has converted it to fit the DAC (`UsbDac::fit`): what the file itself is. `None`: as the file is.
    pub converted: Option<Converted>,
}

/// What a converted stream was made from.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Converted {
    pub rate: u32,
    pub channels: u32,
    pub bits: u32,
    pub float: bool,
}

impl StreamFormat {
    pub fn describe(&self) -> String {
        let pcm = match self.kind {
            SampleKind::Int => format!("{} Hz · {} bit · {} ch", self.rate, self.bits, self.channels),
            SampleKind::Float => format!("{} Hz · float · {} ch", self.rate, self.channels),
        };
        let pcm = match self.converted {
            Some(c) => format!("{pcm}, converted from {} Hz · {} ch", c.rate, c.channels),
            None => pcm,
        };
        match self.dsd {
            crate::dsd::DsdOut::Pcm => pcm,
            crate::dsd::DsdOut::Dop => format!("dsd over pcm ({pcm})"),
            crate::dsd::DsdOut::Native => format!("native dsd ({} Hz words · {} ch)", self.rate, self.channels),
        }
    }

    /// Two streams can be joined without reopening the output when rate and
    /// channel count match (bits may differ: the output format decides), and both are PCM or both the same raw DSD
    /// (DoP64 and a 176.4 kHz PCM file have the same rate: never one stream); and both converted from the same, or neither
    /// (what the output says of itself must stay true).
    pub fn joinable(&self, other: &StreamFormat) -> bool {
        self.rate == other.rate && self.channels == other.channels && self.dsd == other.dsd && self.converted == other.converted
    }

    /// The format before the app's converter for this DAC; without one, this.
    pub fn of_file(&self) -> StreamFormat {
        match self.converted {
            Some(c) => StreamFormat { rate: c.rate, channels: c.channels, bits: c.bits, kind: if c.float { SampleKind::Float } else { SampleKind::Int }, converted: None, ..*self },
            None => *self,
        }
    }

    /// Raw DSD words (DoP or native): nothing may change them.
    pub fn raw_dsd(&self) -> bool {
        self.dsd != crate::dsd::DsdOut::Pcm
    }
}

/// Sample formats a device can take.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum OutFormat {
    I16,
    I24Packed,
    I32,
    F32,
}

impl OutFormat {
    /// The word length this container carries by itself (float: 24, its
    /// mantissa).
    pub fn natural_bits(self) -> u32 {
        match self {
            OutFormat::I16 => 16,
            OutFormat::I24Packed | OutFormat::F32 => 24,
            OutFormat::I32 => 32,
        }
    }

    pub const fn bytes(self) -> usize {
        match self {
            OutFormat::I16 => 2,
            OutFormat::I24Packed => 3,
            OutFormat::I32 | OutFormat::F32 => 4,
        }
    }

    pub fn name(self) -> &'static str {
        match self {
            OutFormat::I16 => "16-bit int",
            OutFormat::I24Packed => "24-bit int (packed)",
            OutFormat::I32 => "32-bit int",
            OutFormat::F32 => "32-bit float",
        }
    }

    /// True when every source sample survives `render` unchanged.
    pub fn carries_exactly(self, src: &StreamFormat) -> bool {
        match (self, src.kind) {
            (OutFormat::I16, SampleKind::Int) => src.bits <= 16,
            (OutFormat::I24Packed, SampleKind::Int) => src.bits <= 24,
            (OutFormat::I32, SampleKind::Int) => src.bits <= 32,
            // A float has a 24-bit significand: exact for integers up to 24 bits.
            (OutFormat::F32, SampleKind::Int) => src.bits <= 24,
            (OutFormat::F32, SampleKind::Float) => true,
            (OutFormat::I32, SampleKind::Float) => true,
            _ => false,
        }
    }

    /// The smallest format that carries `src` exactly.
    pub fn packed_for(src: &StreamFormat) -> OutFormat {
        match src.kind {
            SampleKind::Float => OutFormat::F32,
            SampleKind::Int if src.bits <= 16 => OutFormat::I16,
            SampleKind::Int if src.bits <= 24 => OutFormat::I24Packed,
            SampleKind::Int => OutFormat::I32,
        }
    }
}

/// The room an app's converter leaves for peaks between the samples, in dB.
pub const ROOM_DB: f64 = 1.0;

/// A rate as kHz for words: 44100 -> "44.1", 48000 -> "48", 176400 -> "176.4".
pub fn khz(rate: u32) -> String {
    if rate.is_multiple_of(1000) {
        format!("{}", rate / 1000)
    } else {
        let s = format!("{:.3}", rate as f64 / 1000.0);
        s.trim_end_matches('0').trim_end_matches('.').to_string()
    }
}

const F32_SCALE: f32 = 1.0 / 2_147_483_648.0;

/// Convert left-justified samples into device bytes (native endian).
/// `dst.len()` must equal `src.len() * fmt.bytes()`. Never allocates.
#[inline]
pub fn render(src: &[i32], dst: &mut [u8], fmt: OutFormat) {
    debug_assert_eq!(dst.len(), src.len() * fmt.bytes());
    match fmt {
        OutFormat::I16 => {
            for (s, d) in src.iter().zip(dst.as_chunks_mut::<2>().0) {
                d.copy_from_slice(&((*s >> 16) as i16).to_ne_bytes());
            }
        }
        OutFormat::I24Packed => {
            for (s, d) in src.iter().zip(dst.as_chunks_mut::<3>().0) {
                let v = (*s >> 8) as u32;
                if cfg!(target_endian = "little") {
                    d[0] = v as u8;
                    d[1] = (v >> 8) as u8;
                    d[2] = (v >> 16) as u8;
                } else {
                    d[2] = v as u8;
                    d[1] = (v >> 8) as u8;
                    d[0] = (v >> 16) as u8;
                }
            }
        }
        OutFormat::I32 => {
            for (s, d) in src.iter().zip(dst.as_chunks_mut::<4>().0) {
                d.copy_from_slice(&s.to_ne_bytes());
            }
        }
        OutFormat::F32 => {
            for (s, d) in src.iter().zip(dst.as_chunks_mut::<4>().0) {
                d.copy_from_slice(&((*s as f32) * F32_SCALE).to_ne_bytes());
            }
        }
    }
}

/// Exact inverse of `render` for every value `render` can produce.
pub fn unrender(src: &[u8], dst: &mut [i32], fmt: OutFormat) {
    debug_assert_eq!(src.len(), dst.len() * fmt.bytes());
    match fmt {
        OutFormat::I16 => {
            for (s, d) in src.as_chunks::<2>().0.iter().zip(dst.iter_mut()) {
                *d = (i16::from_ne_bytes(*s) as i32) << 16;
            }
        }
        OutFormat::I24Packed => {
            for (s, d) in src.as_chunks::<3>().0.iter().zip(dst.iter_mut()) {
                let (b0, b1, b2) = if cfg!(target_endian = "little") {
                    (s[0], s[1], s[2])
                } else {
                    (s[2], s[1], s[0])
                };
                *d = ((b0 as u32) << 8 | (b1 as u32) << 16 | (b2 as u32) << 24) as i32;
            }
        }
        OutFormat::I32 => {
            for (s, d) in src.as_chunks::<4>().0.iter().zip(dst.iter_mut()) {
                *d = i32::from_ne_bytes(*s);
            }
        }
        OutFormat::F32 => {
            for (s, d) in src.as_chunks::<4>().0.iter().zip(dst.iter_mut()) {
                let f = f32::from_ne_bytes(*s);
                *d = (f as f64 * 2_147_483_648.0) as i32;
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn roundtrip(vals: &[i32], fmt: OutFormat) {
        let mut bytes = vec![0u8; vals.len() * fmt.bytes()];
        render(vals, &mut bytes, fmt);
        let mut back = vec![0i32; vals.len()];
        unrender(&bytes, &mut back, fmt);
        assert_eq!(vals, &back[..], "{fmt:?}");
    }

    #[test]
    fn render_is_exact_for_carried_widths() {
        let s16: Vec<i32> = [i16::MIN, -1, 0, 1, i16::MAX, 12345, -23456]
            .iter()
            .map(|v| (*v as i32) << 16)
            .collect();
        let s24: Vec<i32> = [-(1 << 23), -1, 0, 1, (1 << 23) - 1, 4_000_000, -5_555_555]
            .iter()
            .map(|v| v << 8)
            .collect();
        let s32 = vec![i32::MIN, -1, 0, 1, i32::MAX, 123_456_789];
        for f in [OutFormat::I16, OutFormat::I24Packed, OutFormat::I32, OutFormat::F32] {
            roundtrip(&s16, f);
        }
        for f in [OutFormat::I24Packed, OutFormat::I32, OutFormat::F32] {
            roundtrip(&s24, f);
        }
        roundtrip(&s32, OutFormat::I32);
    }

}
