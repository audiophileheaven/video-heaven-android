// SPDX-License-Identifier: GPL-3.0-or-later
//! What the driver needs to know about a USB DAC, read from its raw
//! descriptors: the audio control interface (clock graph, terminals,
//! feature units) and every playback alt setting of the active
//! configuration (format, slot size, endpoints, feedback endpoint).
//!
//! A device may hold several audio functions (a gaming headset's "game" and "chat", a dock's headphone and line out),
//! each with a control interface and entity numbers of its own: they are read apart, and the one that plays best is
//! taken. Class 3 is read by its own layout, its basic profiles (no descriptors of their own, 48 kHz) too.
//!
//! This model keeps only the playback path of one configuration, in the
//! shape the driver acts on. Malformed input never panics.

const DT_DEVICE: u8 = 0x01;
const DT_CONFIG: u8 = 0x02;
const DT_INTERFACE: u8 = 0x04;
const DT_ENDPOINT: u8 = 0x05;
const DT_ASSOCIATION: u8 = 0x0b;
const DT_SS_COMPANION: u8 = 0x30;
const CS_INTERFACE: u8 = 0x24;
const CS_ENDPOINT: u8 = 0x25;
const CLASS_AUDIO: u8 = 0x01;
const SUB_CONTROL: u8 = 0x01;
const SUB_STREAMING: u8 = 0x02;

/// Isochronous synchronisation type of a data endpoint.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SyncType {
    None,
    /// The DAC runs its own clock and tells us its rate (feedback endpoint).
    Async,
    /// The DAC follows the rate of the packets we send.
    Adaptive,
    /// Locked to the USB frame clock.
    Sync,
}

impl SyncType {
    pub fn name(self) -> &'static str {
        match self {
            SyncType::None => "no sync",
            SyncType::Async => "asynchronous",
            SyncType::Adaptive => "adaptive",
            SyncType::Sync => "synchronous",
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ClockEntity {
    /// UAC2 clock source: `controls` bit pattern (frequency read/write, validity).
    Source { id: u8, attributes: u8, controls: u8 },
    /// Picks one of several clocks; GET_CUR says which (1-based pin). `settable`: it takes another one.
    Selector { id: u8, inputs: Vec<u8>, settable: bool },
    /// Derives a clock from another one.
    Multiplier { id: u8, source: u8 },
}

impl ClockEntity {
    pub fn id(&self) -> u8 {
        match self {
            ClockEntity::Source { id, .. } | ClockEntity::Selector { id, .. } | ClockEntity::Multiplier { id, .. } => *id,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Terminal {
    pub id: u8,
    pub kind: u16,
    /// Output terminals: the unit or terminal feeding it.
    pub source: u8,
    /// UAC2: the clock entity this terminal runs on.
    pub clock: Option<u8>,
}

/// Any unit between terminals (feature, mixer, selector, effect...).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Unit {
    pub id: u8,
    pub subtype: u8,
    pub sources: Vec<u8>,
    /// Feature units: master-channel volume and mute present.
    pub master_volume: bool,
    pub master_mute: bool,
    /// Feature units: per-channel volume present (channels 1..).
    pub channel_volume: Vec<bool>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct FeedbackEndpoint {
    pub address: u8,
    pub max_packet: u16,
    pub interval: u8,
}

/// One playback alt setting.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AltOut {
    pub interface: u8,
    pub alt: u8,
    pub terminal_link: u8,
    pub channels: u8,
    /// Bytes per sample slot on the wire.
    pub subslot: u8,
    /// Valid bits in the slot (MSB-aligned).
    pub bits: u8,
    pub pcm: bool,
    pub float: bool,
    /// UAC2 raw data: native DSD on most DACs.
    pub raw: bool,
    /// UAC1: the rates the alt setting lists (Hz).
    pub rates: Vec<u32>,
    /// UAC1: a continuous range instead of a list.
    pub rate_range: Option<(u32, u32)>,
    /// UAC1: the endpoint accepts SET_CUR sampling frequency.
    pub rate_control: bool,
    pub endpoint: u8,
    pub sync: SyncType,
    /// Bytes per service interval, high-bandwidth multiplier applied.
    pub max_packet: u32,
    pub interval: u8,
    pub feedback: Option<FeedbackEndpoint>,
    /// UAC1 bSynchAddress, if the data endpoint names one.
    pub synch_address: Option<u8>,
    /// UAC3: the channel cluster's id; the device says how many channels that is (`DacModel::resolve_clusters`).
    pub cluster: Option<u16>,
}

/// One recording alternate setting. Its packets carry the DAC's real clock, which paces playback on a DAC that sends no
/// feedback of its own ("implicit feedback").
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AltIn {
    pub interface: u8,
    pub alt: u8,
    /// The output terminal (towards the computer) it records from.
    pub terminal_link: u8,
    pub endpoint: u8,
    /// The endpoint says that it is meant as implicit feedback.
    pub implicit: bool,
    /// Bytes of one of its frames (class 3: 0 until its cluster is asked, `resolve_clusters`).
    pub frame_bytes: u32,
    pub subslot: u8,
    pub cluster: Option<u16>,
    pub max_packet: u32,
    pub interval: u8,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DacModel {
    pub vendor_id: u16,
    pub product_id: u16,
    pub usb_version: u16,
    /// The audio class: 1, 2 or 3.
    pub uac: u8,
    /// UAC3: one of its basic profiles (no descriptors of its own, 48 kHz only).
    pub basic: bool,
    pub config_value: u8,
    pub ac_interface: Option<u8>,
    pub clocks: Vec<ClockEntity>,
    pub input_terminals: Vec<Terminal>,
    pub output_terminals: Vec<Terminal>,
    pub units: Vec<Unit>,
    pub alts: Vec<AltOut>,
    pub captures: Vec<AltIn>,
    /// Other audio functions of the same device that also play (their control interfaces): left to Android.
    pub others: Vec<u8>,
    pub warnings: Vec<String>,
}

fn u16le(b: &[u8], i: usize) -> Option<u16> {
    Some(u16::from_le_bytes([*b.get(i)?, *b.get(i + 1)?]))
}
fn u24le(b: &[u8], i: usize) -> Option<u32> {
    Some(u32::from_le_bytes([*b.get(i)?, *b.get(i + 1)?, *b.get(i + 2)?, 0]))
}
fn u32le(b: &[u8], i: usize) -> Option<u32> {
    Some(u32::from_le_bytes([*b.get(i)?, *b.get(i + 1)?, *b.get(i + 2)?, *b.get(i + 3)?]))
}

/// The interface a class-specific descriptor belongs to.
#[derive(Clone, Copy, Default)]
struct At {
    class: u8,
    sub: u8,
    proto: u8,
    /// UAC3 basic profile (the association's function subclass), 0 = none.
    profile: u8,
}

/// An isochronous IN endpoint of the setting being read.
#[derive(Clone, Copy)]
struct InEp {
    address: u8,
    max_packet: u32,
    interval: u8,
    usage: u8,
}

impl DacModel {
    fn empty() -> DacModel {
        DacModel {
            vendor_id: 0,
            product_id: 0,
            usb_version: 0,
            uac: 0,
            basic: false,
            config_value: 0,
            ac_interface: None,
            clocks: Vec::new(),
            input_terminals: Vec::new(),
            output_terminals: Vec::new(),
            units: Vec::new(),
            alts: Vec::new(),
            captures: Vec::new(),
            others: Vec::new(),
            warnings: Vec::new(),
        }
    }

    /// Parse the configuration whose bConfigurationValue is `config_value`
    /// (`None` = the first configuration).
    pub fn parse(raw: &[u8], config_value: Option<u8>) -> DacModel {
        // The functions finished so far; `m` is the one being read.
        let mut done: Vec<DacModel> = Vec::new();
        let mut m = DacModel::empty();
        let mut in_config = false;
        let mut done_config = false;
        let mut at = At::default();
        let mut cur: Option<AltOut> = None;
        let mut cur_in: Option<InEp> = None;
        // The last endpoint read was the setting's own data endpoint (a superspeed companion follows it).
        let mut data_ep = false;
        let mut i = 0usize;
        while i < raw.len() {
            let len = raw[i] as usize;
            if len < 2 {
                m.warnings.push(format!("descriptor of length {len} at byte {i}: stopped"));
                break;
            }
            let Some(d) = raw.get(i..i + len) else {
                m.warnings.push(format!("descriptor at byte {i} runs past the end"));
                break;
            };
            match d[1] {
                DT_DEVICE if len >= 18 => {
                    m.usb_version = u16le(d, 2).unwrap_or(0);
                    m.vendor_id = u16le(d, 8).unwrap_or(0);
                    m.product_id = u16le(d, 10).unwrap_or(0);
                }
                DT_CONFIG if len >= 9 => {
                    if in_config {
                        done_config = true;
                    }
                    if done_config {
                        break;
                    }
                    let wanted = config_value.is_none_or(|v| v == d[5]);
                    in_config = wanted;
                    if wanted {
                        m.config_value = d[5];
                    } else {
                        // Skip this whole configuration.
                        let total = u16le(d, 2).unwrap_or(0) as usize;
                        i += total.max(len);
                        continue;
                    }
                }
                _ if !in_config => {}
                DT_ASSOCIATION if len >= 8 => {
                    // (the setting before it belongs to the function before it)
                    push_alt(&mut m, cur.take(), cur_in.take(), at);
                    data_ep = false;
                    at.profile = if d[4] == CLASS_AUDIO && d[6] == 0x30 && (0x20..=0x26).contains(&d[5]) { d[5] } else { 0 };
                }
                DT_INTERFACE if len >= 9 => {
                    push_alt(&mut m, cur.take(), cur_in.take(), at);
                    (at.class, at.sub, at.proto) = (d[5], d[6], d[7]);
                    data_ep = false;
                    if at.class == CLASS_AUDIO {
                        if at.sub == SUB_CONTROL {
                            // Another control interface is another function, with entity numbers of its own.
                            if m.ac_interface.is_some_and(|a| a != d[2]) {
                                let fresh = DacModel { vendor_id: m.vendor_id, product_id: m.product_id, usb_version: m.usb_version, config_value: m.config_value, ..DacModel::empty() };
                                done.push(std::mem::replace(&mut m, fresh));
                            }
                            m.ac_interface = Some(d[2]);
                        }
                        m.uac = m.uac.max(match at.proto {
                            0x20 => 2,
                            0x30 => 3,
                            _ => 1,
                        });
                        m.basic |= at.proto == 0x30 && at.profile != 0;
                        if at.sub == SUB_STREAMING && d[3] != 0 {
                            cur = Some(AltOut {
                                interface: d[2],
                                alt: d[3],
                                terminal_link: 0,
                                channels: 0,
                                subslot: 0,
                                bits: 0,
                                pcm: false,
                                float: false,
                                raw: false,
                                rates: Vec::new(),
                                rate_range: None,
                                rate_control: false,
                                endpoint: 0,
                                sync: SyncType::None,
                                max_packet: 0,
                                interval: 1,
                                feedback: None,
                                synch_address: None,
                                cluster: None,
                            });
                        }
                    }
                }
                CS_INTERFACE if at.class == CLASS_AUDIO && len >= 3 => {
                    if at.sub == SUB_CONTROL {
                        control_descriptor(&mut m, d, at.proto);
                    } else if at.sub == SUB_STREAMING
                        && let Some(a) = cur.as_mut()
                    {
                        streaming_descriptor(a, d, at.proto);
                    }
                }
                DT_ENDPOINT if len >= 7 => {
                    data_ep = false;
                    if let Some(a) = cur.as_mut() {
                        let addr = d[2];
                        let attr = d[3];
                        let raw_mp = u16le(d, 4).unwrap_or(0);
                        let mp = (raw_mp & 0x7ff) as u32 * (1 + ((raw_mp >> 11) & 0x3) as u32);
                        let usage = (attr >> 4) & 0x3;
                        // Any isochronous IN endpoint in a playback alt is its
                        // feedback endpoint (UAC2 marks it usage 1; UAC1 names
                        // it through bSynchAddress); usage 2 is implicit feedback:
                        // the DAC's own recording, in a setting of its own.
                        if attr & 0x3 == 1 && addr & 0x80 != 0 {
                            if usage != 1 {
                                cur_in = Some(InEp { address: addr, max_packet: mp, interval: d[6].max(1), usage });
                            }
                            if usage != 2 {
                                a.feedback = Some(FeedbackEndpoint { address: addr, max_packet: mp as u16, interval: d[6] });
                            }
                        } else if attr & 0x3 == 1 && usage != 1 && addr & 0x80 == 0 && a.endpoint == 0 {
                            a.endpoint = addr;
                            a.max_packet = mp;
                            a.interval = d[6].max(1);
                            a.sync = match (attr >> 2) & 0x3 {
                                1 => SyncType::Async,
                                2 => SyncType::Adaptive,
                                3 => SyncType::Sync,
                                _ => SyncType::None,
                            };
                            if len >= 9 && d[8] != 0 {
                                a.synch_address = Some(d[8]);
                            }
                            data_ep = true;
                        }
                    }
                }
                // USB 3: the bytes an interval really carries (the endpoint itself says 1024 at most).
                DT_SS_COMPANION if len >= 6 && data_ep => {
                    if let Some(a) = cur.as_mut()
                        && let Some(n) = u16le(d, 4)
                        && n > 0
                    {
                        a.max_packet = n as u32;
                    }
                }
                CS_ENDPOINT if len >= 4 => {
                    if let Some(a) = cur.as_mut()
                        && d[2] == 0x01
                        && at.proto < 0x20
                    {
                        // UAC1 AS isochronous endpoint: bit 0 = sampling frequency control.
                        a.rate_control = d[3] & 0x01 != 0;
                    }
                }
                _ => {}
            }
            i += len;
        }
        push_alt(&mut m, cur.take(), cur_in.take(), at);
        done.push(m);
        // The function that plays best: two channels before one, then the most bits, then the most room (the higher
        // rates). The first of equals.
        let score = |f: &DacModel| f.alts.iter().filter(|a| a.pcm || a.float).map(|a| (a.channels.max(2 * a.cluster.is_some() as u8).min(2), a.bits, a.max_packet)).max();
        let best = (0..done.len()).rev().max_by_key(|&k| score(&done[k])).unwrap_or(0);
        let mut m = done.remove(best);
        m.others = done.iter().filter(|f| !f.alts.is_empty()).filter_map(|f| f.ac_interface).collect();
        m.warnings.extend(done.into_iter().flat_map(|f| f.warnings));
        // UAC1 names its feedback endpoint through bSynchAddress; a UAC2
        // alt carries it as a second endpoint. Either way it is in `feedback`.
        if m.uac == 0 {
            m.warnings.push("no usb audio class interface in this configuration".into());
        }
        m
    }

    /// UAC3: how many channels each cluster has, asked of the device; a setting whose cluster it does not tell is left out.
    pub fn resolve_clusters(&mut self, ask: impl Fn(u16) -> Option<u8>) {
        for a in self.alts.iter_mut().filter(|a| a.channels == 0) {
            a.channels = a.cluster.and_then(&ask).unwrap_or(0);
        }
        self.alts.retain(|a| a.channels > 0);
        // (a recording that paces the DAC is counted in frames too)
        for c in self.captures.iter_mut().filter(|c| c.frame_bytes == 0) {
            c.frame_bytes = c.cluster.and_then(&ask).unwrap_or(0) as u32 * c.subslot as u32;
        }
    }

    /// The recording that can pace this setting, for an asynchronous DAC with no feedback endpoint: the one its
    /// descriptors name as implicit feedback, else one that runs on the same clock.
    pub fn paced_by(&self, a: &AltOut) -> Option<&AltIn> {
        let mine = self.terminal_for(a).and_then(|t| t.clock);
        let clock_of = |c: &AltIn| self.output_terminals.iter().find(|t| t.id == c.terminal_link).and_then(|t| t.clock);
        self.captures
            .iter()
            .filter(|c| c.frame_bytes > 0 || c.cluster.is_some())
            .filter(|c| c.implicit || (mine.is_some() && clock_of(c) == mine))
            .min_by_key(|c| (!c.implicit, c.alt != a.alt, c.max_packet))
    }

    /// Every interface our driver needs: control, playback, and a recording that paces it.
    pub fn interfaces(&self) -> Vec<u8> {
        let mut v: Vec<u8> = self.ac_interface.into_iter().collect();
        let paced = self.alts.iter().filter(|a| a.sync == SyncType::Async && a.feedback.is_none()).filter_map(|a| self.paced_by(a));
        for i in self.alts.iter().map(|a| a.interface).chain(paced.map(|c| c.interface)) {
            if !v.contains(&i) {
                v.push(i);
            }
        }
        v
    }

    pub fn clock(&self, id: u8) -> Option<&ClockEntity> {
        self.clocks.iter().find(|c| c.id() == id)
    }

    /// The streaming input terminal an alt setting feeds.
    pub fn terminal_for(&self, alt: &AltOut) -> Option<&Terminal> {
        self.input_terminals.iter().find(|t| t.id == alt.terminal_link)
    }

    /// Feature units on the way from `terminal` to an output terminal,
    /// nearest first.
    pub fn feature_units_after(&self, terminal: u8) -> Vec<&Unit> {
        // Walk each output terminal back towards `terminal`; keep feature
        // units on a path that reaches it.
        let mut found: Vec<&Unit> = Vec::new();
        for ot in &self.output_terminals {
            let mut path: Vec<&Unit> = Vec::new();
            if self.reaches(ot.source, terminal, &mut path, &mut Vec::new()) {
                for u in path.into_iter().rev() {
                    if u.subtype == 0x06 && !found.iter().any(|f| f.id == u.id) {
                        found.push(u);
                    }
                }
            }
        }
        found
    }

    fn reaches<'a>(&'a self, id: u8, target: u8, path: &mut Vec<&'a Unit>, seen: &mut Vec<u8>) -> bool {
        if id == target {
            return true;
        }
        // (a descriptor that lies may lead in circles: each unit is looked at once)
        if seen.contains(&id) {
            return false;
        }
        seen.push(id);
        let Some(u) = self.units.iter().find(|u| u.id == id) else {
            return false;
        };
        path.push(u);
        for &s in &u.sources {
            if self.reaches(s, target, path, seen) {
                return true;
            }
        }
        path.pop();
        false
    }
}

/// A setting read to its end: playback, or a recording.
fn push_alt(m: &mut DacModel, a: Option<AltOut>, rec: Option<InEp>, at: At) {
    let Some(mut a) = a else { return };
    if a.endpoint == 0 {
        if let Some(r) = rec {
            m.captures.push(AltIn {
                interface: a.interface,
                alt: a.alt,
                terminal_link: a.terminal_link,
                endpoint: r.address,
                implicit: r.usage == 2,
                frame_bytes: a.subslot as u32 * a.channels as u32,
                subslot: a.subslot,
                cluster: a.cluster,
                max_packet: r.max_packet,
                interval: r.interval,
            });
        }
        return;
    }
    // A basic profile of class 3 has no format descriptor: the packet size says which of its four formats this is
    // (1 ms at 48 kHz, one frame more on an asynchronous endpoint).
    if at.proto == 0x30 && at.profile != 0 && a.subslot == 0 {
        (a.channels, a.subslot) = match a.max_packet {
            96 | 98 => (1, 2),
            144 | 147 => (1, 3),
            192 | 196 => (2, 2),
            288 | 294 => (2, 3),
            _ => (0, 0),
        };
        a.bits = a.subslot * 8;
        a.pcm = true;
        a.rates = vec![48_000];
    }
    if (a.channels > 0 || a.cluster.is_some()) && a.subslot > 0 {
        m.alts.push(a);
    }
}

fn control_descriptor(m: &mut DacModel, d: &[u8], proto: u8) {
    if proto == 0x30 {
        return control_descriptor3(m, d);
    }
    let uac2 = proto == 0x20;
    let id = d.get(3).copied().unwrap_or(0);
    match d[2] {
        0x02 => {
            // input terminal: UAC2 bCSourceID at 7; UAC1 has none
            let kind = u16le(d, 4).unwrap_or(0);
            let clock = if uac2 { d.get(7).copied() } else { None };
            m.input_terminals.push(Terminal { id, kind, source: 0, clock });
        }
        0x03 => {
            let kind = u16le(d, 4).unwrap_or(0);
            let source = d.get(7).copied().unwrap_or(0);
            let clock = if uac2 { d.get(8).copied() } else { None };
            m.output_terminals.push(Terminal { id, kind, source, clock });
        }
        0x06 => {
            let source = d.get(4).copied().unwrap_or(0);
            let mut u = Unit {
                id,
                subtype: 0x06,
                sources: vec![source],
                master_volume: false,
                master_mute: false,
                channel_volume: Vec::new(),
            };
            if uac2 {
                // bmaControls: 4 bytes per channel, master first, then iFeature.
                let mut k = 5;
                let mut ch = 0;
                while k + 4 < d.len() {
                    let c = u32le(d, k).unwrap_or(0);
                    let mute = c & 0x3 != 0;
                    let vol = (c >> 2) & 0x3 != 0;
                    if ch == 0 {
                        u.master_mute = mute;
                        u.master_volume = vol;
                    } else {
                        u.channel_volume.push(vol);
                    }
                    ch += 1;
                    k += 4;
                }
            } else {
                let size = d.get(5).copied().unwrap_or(0) as usize;
                if size > 0 {
                    let mut k = 6;
                    let mut ch = 0;
                    while k + size < d.len() {
                        let c = d[k];
                        if ch == 0 {
                            u.master_mute = c & 0x1 != 0;
                            u.master_volume = c & 0x2 != 0;
                        } else {
                            u.channel_volume.push(c & 0x2 != 0);
                        }
                        ch += 1;
                        k += size;
                    }
                }
            }
            m.units.push(u);
        }
        0x04 | 0x05 => {
            // mixer unit (bNrInPins at 4) / selector unit (bNrInPins at 4)
            let n = d.get(4).copied().unwrap_or(0) as usize;
            let sources = (0..n).filter_map(|k| d.get(5 + k).copied()).collect();
            m.units.push(Unit { id, subtype: d[2], sources, master_volume: false, master_mute: false, channel_volume: Vec::new() });
        }
        0x07..=0x09 => {
            // UAC1 processing/extension units, UAC2 effect/processing/extension:
            // followed through on the path walk by their first source.
            let src_at = if uac2 && d[2] == 0x07 { 6 } else { 7 };
            if let Some(&s) = d.get(src_at) {
                m.units.push(Unit { id, subtype: d[2], sources: vec![s], master_volume: false, master_mute: false, channel_volume: Vec::new() });
            }
        }
        0x0a if uac2 && d.len() >= 6 => {
            m.clocks.push(ClockEntity::Source { id, attributes: d[4], controls: d[5] });
        }
        0x0b if uac2 => {
            let n = d.get(4).copied().unwrap_or(0) as usize;
            let inputs = (0..n).filter_map(|k| d.get(5 + k).copied()).collect();
            let settable = d.get(5 + n).is_some_and(|c| c & 0x3 == 0x3);
            m.clocks.push(ClockEntity::Selector { id, inputs, settable });
        }
        0x0c if uac2 => {
            m.clocks.push(ClockEntity::Multiplier { id, source: d.get(4).copied().unwrap_or(0) });
        }
        _ => {}
    }
}

/// Class 3 numbers its descriptors anew, with 32-bit controls and no strings in the middle.
fn control_descriptor3(m: &mut DacModel, d: &[u8]) {
    let id = d.get(3).copied().unwrap_or(0);
    let unit = |subtype: u8, sources: Vec<u8>| Unit { id, subtype, sources, master_volume: false, master_mute: false, channel_volume: Vec::new() };
    match d[2] {
        0x02 => m.input_terminals.push(Terminal { id, kind: u16le(d, 4).unwrap_or(0), source: 0, clock: d.get(7).copied() }),
        0x03 => m.output_terminals.push(Terminal { id, kind: u16le(d, 4).unwrap_or(0), source: d.get(7).copied().unwrap_or(0), clock: d.get(8).copied() }),
        0x05 | 0x06 => {
            let n = d.get(4).copied().unwrap_or(0) as usize;
            m.units.push(unit(d[2] - 1, (0..n).filter_map(|k| d.get(5 + k).copied()).collect()));
        }
        0x07 => {
            let mut u = unit(0x06, vec![d.get(4).copied().unwrap_or(0)]);
            // 4 bytes per channel, the master first; two bytes of a string's id behind them.
            for (ch, k) in (5..d.len().saturating_sub(5)).step_by(4).enumerate() {
                let c = u32le(d, k).unwrap_or(0);
                if ch == 0 {
                    (u.master_mute, u.master_volume) = (c & 0x3 != 0, (c >> 2) & 0x3 != 0);
                } else {
                    u.channel_volume.push((c >> 2) & 0x3 != 0);
                }
            }
            m.units.push(u);
        }
        // Effect (its source at 6), processing and extension units (their first source at 7): walked through.
        0x08..=0x0a => {
            if let Some(&s) = d.get(if d[2] == 0x08 { 6 } else { 7 }) {
                m.units.push(unit(d[2] - 1, vec![s]));
            }
        }
        0x0b if d.len() >= 6 => m.clocks.push(ClockEntity::Source { id, attributes: d[4], controls: d[5] }),
        0x0c => {
            let n = d.get(4).copied().unwrap_or(0) as usize;
            let inputs = (0..n).filter_map(|k| d.get(5 + k).copied()).collect();
            let settable = d.get(5 + n).is_some_and(|c| c & 0x3 == 0x3);
            m.clocks.push(ClockEntity::Selector { id, inputs, settable });
        }
        0x0d => m.clocks.push(ClockEntity::Multiplier { id, source: d.get(4).copied().unwrap_or(0) }),
        // A sample rate converter: its source behind its own clocks.
        0x0e => m.units.push(unit(0x0e, vec![d.get(4).copied().unwrap_or(0)])),
        _ => {}
    }
}

fn streaming_descriptor(a: &mut AltOut, d: &[u8], proto: u8) {
    if proto == 0x30 {
        // One descriptor says it all: link, cluster, formats, slot, bits.
        if d[2] == 0x01 && d.len() >= 20 {
            a.terminal_link = d[3];
            a.cluster = u16le(d, 8);
            let bm = u32le(d, 10).unwrap_or(0);
            (a.pcm, a.float) = (bm & 1 != 0, bm & (1 << 2) != 0);
            // Type I raw data is bit 6 here.
            a.raw = bm & (1 << 6) != 0;
            (a.subslot, a.bits) = (d[18], d[19]);
        }
        return;
    }
    let uac2 = proto == 0x20;
    match d[2] {
        0x01 => {
            a.terminal_link = d.get(3).copied().unwrap_or(0);
            if uac2 {
                let bm = u32le(d, 6).unwrap_or(0);
                a.pcm = bm & 1 != 0;
                a.float = bm & (1 << 2) != 0;
                a.raw = bm & (1 << 31) != 0;
                a.channels = d.get(10).copied().unwrap_or(0);
            } else {
                match u16le(d, 5).unwrap_or(0) {
                    0x0001 => a.pcm = true,
                    0x0003 => a.float = true,
                    _ => {}
                }
            }
        }
        0x02 => {
            if d.get(3).copied() != Some(1) {
                return; // only format type I carries PCM
            }
            if uac2 {
                a.subslot = d.get(4).copied().unwrap_or(0);
                a.bits = d.get(5).copied().unwrap_or(0);
            } else {
                a.channels = d.get(4).copied().unwrap_or(0);
                a.subslot = d.get(5).copied().unwrap_or(0);
                a.bits = d.get(6).copied().unwrap_or(0);
                let n = d.get(7).copied().unwrap_or(0) as usize;
                if n == 0 {
                    if let (Some(lo), Some(hi)) = (u24le(d, 8), u24le(d, 11)) {
                        a.rate_range = Some((lo, hi));
                    }
                } else {
                    a.rates = (0..n).map_while(|k| u24le(d, 8 + 3 * k)).collect();
                }
            }
        }
        _ => {}
    }
}
