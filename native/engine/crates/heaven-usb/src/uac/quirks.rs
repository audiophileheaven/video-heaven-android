// SPDX-License-Identifier: GPL-3.0-or-later
//! The quirk table (`data/usb-quirks.txt`, compiled in): per-device
//! adjustments, kept as data so a new DAC needs a line, not code.

/// How to read a feedback endpoint's value.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum FeedbackFormat {
    /// Pick from the report length and the nominal rate.
    Auto,
    /// 16.16 samples per (micro)frame (USB 2.0 high speed).
    Q16_16,
    /// 10.14 samples per frame (full speed).
    Q10_14,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Quirks {
    pub name: Option<String>,
    pub settle_ms: u64,
    pub alt_settle_ms: u64,
    pub prefer_subslot: Option<u8>,
    pub feedback: FeedbackFormat,
    pub no_clock_readback: bool,
    pub duplicate_config: bool,
    /// The DAC lists a feature-unit volume that does not change its output
    /// (an analogue control sets the level): never offer it.
    pub ignore_volume: bool,
    pub note: Option<String>,
}

impl Default for Quirks {
    fn default() -> Self {
        Quirks {
            name: None,
            settle_ms: 20,
            alt_settle_ms: 50,
            prefer_subslot: None,
            feedback: FeedbackFormat::Auto,
            no_clock_readback: false,
            duplicate_config: false,
            ignore_volume: false,
            note: None,
        }
    }
}

const TABLE: &str = include_str!("../../data/usb-quirks.txt");

/// Look a device up; unknown devices get the defaults.
pub fn lookup(vendor: u16, product: u16) -> Quirks {
    lookup_in(TABLE, vendor, product)
}

pub fn lookup_in(table: &str, vendor: u16, product: u16) -> Quirks {
    let mut q = Quirks::default();
    for line in table.lines() {
        let line = line.trim();
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        let mut it = line.split_whitespace();
        let Some(id) = it.next() else { continue };
        let Some((v, p)) = id.split_once(':') else { continue };
        let (Ok(v), Ok(p)) = (u16::from_str_radix(v, 16), u16::from_str_radix(p, 16)) else { continue };
        if (v, p) != (vendor, product) {
            continue;
        }
        q.name = it.next().map(|s| s.replace('-', " "));
        for kv in it {
            let (k, val) = kv.split_once('=').unwrap_or((kv, ""));
            match k {
                "settle-ms" => q.settle_ms = val.parse().unwrap_or(q.settle_ms),
                "alt-settle-ms" => q.alt_settle_ms = val.parse().unwrap_or(q.alt_settle_ms),
                "prefer-subslot" => q.prefer_subslot = val.parse().ok(),
                "feedback" => {
                    q.feedback = match val {
                        "16.16" => FeedbackFormat::Q16_16,
                        "10.14" => FeedbackFormat::Q10_14,
                        _ => FeedbackFormat::Auto,
                    }
                }
                "no-clock-readback" => q.no_clock_readback = true,
                "duplicate-config" => q.duplicate_config = true,
                "ignore-volume" => q.ignore_volume = true,
                "note" => q.note = Some(val.replace('-', " ")),
                _ => {}
            }
        }
        break;
    }
    q
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn seeded_devices() {
        let h2 = lookup(0x262a, 0x0001);
        assert_eq!(h2.name.as_deref(), Some("DETHONRAY Honey H2"));
        assert_eq!((h2.feedback, h2.settle_ms), (FeedbackFormat::Q16_16, 50));
        assert!(lookup(0x20b1, 0x30fd).duplicate_config);
        let unknown = lookup(0x1234, 0x5678);
        assert_eq!(unknown, Quirks::default());
    }
}
