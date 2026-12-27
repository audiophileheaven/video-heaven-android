// SPDX-License-Identifier: GPL-3.0-or-later
//! DSD's own bits on their way to a DAC: as PCM made from them, as DSD over PCM (DoP), or as they are.

/// DSD's idle pattern: as many 1 bits as 0 bits (silence).
pub const SILENCE: u8 = 0x69;

/// How a DSD stream goes out: made into PCM, or as its own bits for a DAC that takes DSD through this driver. Raw bits must reach the DAC untouched: no gain, effect, dither, fade or resampling.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum DsdOut {
    /// Converted to PCM: every DAC.
    #[default]
    Pcm,
    /// DSD over PCM (DoP 1.1): per frame, two DSD bytes per channel in a 24-bit word (the older byte above the newer,
    /// MSB first) at the 1-bit rate / 16 (DSD64: 176.4 kHz). The word's top byte, the marker (0x05 and 0xFA by
    /// turns), is 0 here: the output writes it at the wire, frame by frame, so trims, seeks, joins and silence never
    /// break its alternation ([dop_marker]).
    Dop,
    /// Native DSD (a UAC2 raw-data alt setting): four DSD bytes per channel in a 32-bit word at the 1-bit rate / 32
    /// (DSD64: 88.2 kHz), oldest first on the wire (ALSA's DSD_U32_BE, as Linux sends it to XMOS-style DACs): the
    /// word as a little-endian i32 is `b0 | b1 << 8 | b2 << 16 | b3 << 24`.
    Native,
}

impl DsdOut {
    /// Valid bits in each word.
    pub fn bits(self) -> u32 {
        match self {
            DsdOut::Pcm | DsdOut::Dop => 24,
            DsdOut::Native => 32,
        }
    }

    /// A frame of DSD silence (0x69 in every DSD byte) as the ring carries it, for pauses and gaps: DSD never
    /// stops on zeros (a DoP DAC would drop out of DSD with a click; zeros in native DSD are full-scale noise).
    pub fn silence(self) -> i32 {
        let b = SILENCE as u32;
        match self {
            DsdOut::Pcm => 0,
            DsdOut::Dop => ((b << 16) | (b << 8)) as i32,
            DsdOut::Native => (b | b << 8 | b << 16 | b << 24) as i32,
        }
    }
}

/// DoP's marker for the n-th frame sent: 0x05 and 0xFA by turns (DoP 1.1).
pub fn dop_marker(n: u64) -> u8 {
    if n.is_multiple_of(2) { 0x05 } else { 0xFA }
}
