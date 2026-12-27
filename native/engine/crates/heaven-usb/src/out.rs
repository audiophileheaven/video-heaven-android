// SPDX-License-Identifier: GPL-3.0-or-later
//! One song or film through our USB driver: open it for a format, start, pause, close; and what the DAC gets, in plain words.
//! The driver builds every isochronous packet itself, so the DAC receives the samples unchanged; its clock is confirmed by
//! reading it back.

use std::sync::Arc;

use crate::dsd::DsdOut;
use crate::events::{EventLog, Stage};
use crate::pcm::{OutFormat, ROOM_DB, SampleKind, StreamFormat, khz};
use crate::rt::Renderer;
use crate::uac::UsbDac;
use crate::uac::dac::{Choice, Running};
use crate::uac::stream::UsbStats;

/// Stands for our driver where an app numbers its devices (not an Android device id).
pub const USB_DRIVER_DEVICE: i32 = -2;

/// How strongly "the samples reach the DAC as they are in the file" is known.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Unchanged {
    /// The DAC's clock was read back and runs at the file's rate, and no sample is touched. The only one that may be called
    /// bit-perfect.
    Proven,
    /// Sent unchanged, as far as we and the DAC can tell.
    Unproven,
    /// Changed on the way: dithered to fewer bits, or converted.
    No,
}

/// What the open DAC gets of one song.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Said {
    pub verdict: String,
    /// Our side hands it every bit of the source unchanged.
    pub source_bits_kept: bool,
    pub unchanged: Unchanged,
    /// One plain line for `unchanged`.
    pub note: String,
}

/// What the DAC runs at.
#[derive(Debug, Clone)]
pub struct Opened {
    pub rate: u32,
    /// The words the renderer writes.
    pub format: OutFormat,
    pub channels: u32,
    /// The bits the DAC takes of them, and the bytes each sample has on the wire.
    pub bits: u32,
    pub subslot: u8,
    pub interval_us: u32,
    pub source_bits_kept: bool,
    pub said: Said,
}

impl Opened {
    /// "24 bit in 4 bytes".
    pub fn slots(&self) -> String {
        format!("{} bit in {} bytes", self.bits, self.subslot)
    }
}

pub struct UsbOut {
    dac: Arc<UsbDac>,
    running: Option<Running>,
    /// Between open and start the renderer waits here.
    choice: Option<(Choice, Renderer)>,
    /// The setting it runs at.
    on: Option<On>,
    /// And what that was chosen for.
    opened: Option<(Choice, StreamFormat)>,
    /// Why the last setting was left (`step_down`): said at the next open.
    left: Option<String>,
}

/// The setting the open DAC runs at, for its words: of the song it was opened for, and of any other that joins it.
struct On {
    rate: u32,
    bits: u32,
    subslot: u8,
    channels: u8,
    /// This DAC has no setting with more bits.
    widest: bool,
    clock_note: String,
}

impl On {
    /// The samples are dithered to the DAC's words: a float source below 32 bits, or fewer bits than the file has (only when
    /// no setting carries it whole).
    fn dithers(&self, src: &StreamFormat) -> bool {
        if src.kind == SampleKind::Float { self.bits < 32 } else { self.bits < src.bits }
    }

    fn says_of(&self, src: &StreamFormat) -> Said {
        let float = src.kind == SampleKind::Float;
        let (requant, cut) = (self.dithers(src), !float && self.dithers(src));
        let mono = match (src.channels, self.channels) {
            (1, 2) => "mono on both channels, ".to_string(),
            (a, b) if a < b as u32 => format!("{} of the dac's {b} channels, silence on the others, ", if a == 1 { "mono on the first two".into() } else { format!("on the first {a}") }),
            _ => String::new(),
        };
        let clock_note = &self.clock_note;
        // (a word longer than the file's: its samples are whole in it)
        let zeros = if self.bits > src.bits { format!(", zeros below the file's {}", src.bits) } else { String::new() };
        // The DAC does not take the file as it is: the app made this of it, in these words.
        let made = src.converted.map(|from| {
            let mut how = Vec::new();
            if from.rate != self.rate {
                how.push(format!("{} khz made {} khz by our own converter, {} db lower (room for peaks between the samples)", khz(from.rate), khz(self.rate), ROOM_DB));
            }
            if from.channels > src.channels {
                how.push(format!("{} channels folded into {}", from.channels, src.channels));
            }
            how.join("; ")
        });
        let confirmed = self.clock_note.contains("confirmed") || self.clock_note.contains("fixed-rate");
        let verdict = if src.raw_dsd() {
            let how = if src.dsd == DsdOut::Dop {
                format!("as dop ({mono}{} bit in {}-byte slots at {} Hz)", self.bits, self.subslot, self.rate)
            } else {
                format!("as native dsd ({mono}raw data, 32-bit words at {} Hz)", self.rate)
            };
            if confirmed {
                format!("bit-perfect: our usb driver sends the file's dsd bits unchanged, {how}; {clock_note}")
            } else {
                format!("our usb driver sends the file's dsd bits unchanged, {how}, but {clock_note}: not verified bit-perfect")
            }
        } else if let Some(how) = &made {
            format!(
                "not bit-perfect: this dac does not take the file as it is ({how}); our usb driver sends that {mono}({} bit in {}-byte slots{}); {clock_note}",
                self.bits,
                self.subslot,
                if requant { ", dithered once" } else { "" }
            )
        } else if float {
            // A float source (a lossy decoder's output, or a float file) has no integer
            // samples to keep: they go as closely as the DAC takes them (32 bits: as carried;
            // fewer: dithered once). Values past full scale (a lossy decoder's overs) are
            // held at full scale in the 32-bit carrier.
            format!(
                "float source: our usb driver sends the decoded samples {}({} bit in {}-byte slots{}; values past full scale held at full scale); {clock_note}",
                mono,
                self.bits,
                self.subslot,
                if requant { ", dithered once" } else { "" }
            )
        } else if cut {
            format!(
                "not bit-perfect: our usb driver dithers the file's {}-bit samples to the dac's {} bit ({mono}{}-byte slots), {}; {clock_note}",
                src.bits,
                self.bits,
                self.subslot,
                if self.widest { "the most it takes" } else { "the most that works on it now" }
            )
        } else if confirmed {
            format!(
                "bit-perfect: our usb driver sends the file's samples unchanged ({mono}{} bit in {}-byte slots{zeros}); {clock_note}",
                self.bits, self.subslot
            )
        } else {
            format!(
                "our usb driver sends the file's samples unchanged ({mono}{} bit in {}-byte slots{zeros}), but {clock_note}: not verified bit-perfect",
                self.bits, self.subslot
            )
        };
        // (the same cases: proven only where the verdict says bit-perfect)
        let unchanged = if made.is_some() || (requant && !src.raw_dsd()) {
            Unchanged::No
        } else if confirmed && (src.raw_dsd() || !float) {
            Unchanged::Proven
        } else {
            Unchanged::Unproven
        };
        let note = made.map_or(self.clock_note.clone(), |how| format!("this dac does not take the file as it is: {how}"));
        Said { verdict, source_bits_kept: !requant, unchanged, note }
    }
}

impl UsbOut {
    pub fn new(dac: Arc<UsbDac>) -> UsbOut {
        UsbOut { dac, running: None, choice: None, on: None, opened: None, left: None }
    }

    pub fn dac(&self) -> &Arc<UsbDac> {
        &self.dac
    }

    pub fn stats(&self) -> Option<&UsbStats> {
        self.running.as_ref().map(|r| &*r.stats)
    }

    /// Chooses the DAC's setting for `source`, sets its clock and reads it back. On failure the renderer comes back with the reason.
    pub fn open(&mut self, source: &StreamFormat, mut renderer: Renderer, events: &EventLog) -> Result<Opened, (String, Renderer)> {
        if let Some(r) = self.close() {
            renderer = r;
        }
        if self.dac.is_gone() {
            return Err(("the usb dac is no longer attached".into(), renderer));
        }
        let mut c = match self.dac.choose(source) {
            Ok(c) => c,
            Err(e) => return Err((e, renderer)),
        };
        if let Some(why) = self.left.take() {
            events.notice(Stage::Usb, format!("another setting of this dac from now on: {} bit in {} bytes ({why})", c.alt.bits, c.alt.subslot));
        }
        let mut again = true;
        let clock_note = loop {
            let e = match self.dac.configure_for(&mut c, events) {
                Ok(n) => break n,
                Err(e) => e,
            };
            if self.dac.is_gone() {
                return Err((e, renderer));
            }
            let same = |n: &Choice| (n.alt.interface, n.alt.alt) == (c.alt.interface, c.alt.alt);
            let next = match self.dac.choose(source) {
                // It refused the rate, and another setting has it. Or none has: converted (`fit`).
                Ok(n) if !same(&n) => n,
                Err(_) => return Err((e, renderer)),
                // Once more: a DAC may stall for a moment. (Not where the bus has no room, ENOSPC: that stays so.)
                Ok(n) if std::mem::take(&mut again) && !e.contains("os error 28") => {
                    std::thread::sleep(std::time::Duration::from_millis(100));
                    c = n;
                    continue;
                }
                Ok(_) => match self.dac.avoid(&c, source, false) {
                    Some(n) => n,
                    None => return Err((e, renderer)),
                },
            };
            events.notice(Stage::Usb, format!("{} bit in {} bytes would not open ({e}): {} bit in {} bytes instead", c.alt.bits, c.alt.subslot, next.alt.bits, next.alt.subslot));
            (c, again) = (next, true);
        };
        renderer.set_format(source.channels as usize, c.format);
        renderer.set_out_channels(c.alt.channels as usize);
        // Dither (software volume, a float source) lands on the DAC's last real bit.
        renderer.set_valid_bits(c.alt.bits as u32);
        let on = On { rate: c.rate, bits: c.alt.bits as u32, subslot: c.alt.subslot, channels: c.alt.channels, widest: self.dac.is_widest(&c.alt), clock_note };
        let requant = on.dithers(source);
        renderer.set_requantize(requant);
        // Raw DSD: its words go untouched, DSD silence between them, DoP's marker written last.
        renderer.set_raw(source.dsd);
        let said = on.says_of(source);
        let n = Opened { rate: c.rate, format: c.format, channels: c.alt.channels as u32, bits: c.alt.bits as u32, subslot: c.alt.subslot, interval_us: c.interval_us, source_bits_kept: !requant, said };
        self.on = Some(on);
        self.opened = Some((c.clone(), *source));
        self.choice = Some((c, renderer));
        let hz = n.rate;
        events.info(Stage::Output, format!("usb driver ready: usb driver exclusive · {hz} Hz {} · {} ch · device {USB_DRIVER_DEVICE} → hardware {hz} Hz {} on {}", n.format.name(), n.channels, n.slots(), self.dac.name));
        Ok(n)
    }

    /// The sound begins.
    pub fn start(&mut self) -> Result<(), String> {
        if self.running.is_some() {
            return Ok(());
        }
        let Some((c, r)) = self.choice.take() else {
            return Err("usb driver started before it was opened".into());
        };
        // Some DACs set their own volume back with every new stream: seen here, before the first sample
        let guard = self.dac.guard();
        if let Some(k) = &guard {
            k.before_sound();
        }
        match self.dac.spawn(&c, r) {
            Ok(running) => {
                self.running = Some(running);
                if let Some(k) = &guard {
                    k.sounds();
                }
                Ok(())
            }
            Err((e, r)) => {
                self.choice = Some((c, r));
                Err(e)
            }
        }
    }

    /// To be called when the renderer was told to fade out and hold.
    pub fn pause(&mut self) -> Result<(), String> {
        // Keep streaming: the renderer holds silence, the dac stays locked.
        if let Some(k) = self.dac.guard() {
            k.unsettled();
        }
        Ok(())
    }

    pub fn resume(&mut self) -> Result<(), String> {
        // (opened while paused, after a loss, it was never started: this is its start; else only its volume is on guard again)
        if let Some(k) = self.dac.guard().filter(|_| self.running.is_some()) {
            k.sounds();
        }
        self.start()
    }

    /// Stops and hands the renderer (and the ring) back.
    pub fn close(&mut self) -> Option<Renderer> {
        if let Some(run) = self.running.take() {
            if let Some(k) = self.dac.guard() {
                k.unsettled();
            }
            return run.stop();
        }
        self.choice.take().map(|(c, r)| {
            self.dac.idle(c.alt.interface);
            r
        })
    }

    /// This setting opens and is lost at once, again and again: the next one from the next open on, if another carries the song.
    pub fn step_down(&mut self, why: &str) -> bool {
        let other = self.opened.as_ref().is_some_and(|(c, src)| !self.dac.is_gone() && self.dac.avoid(c, src, true).is_some());
        if other {
            self.left = Some(why.into());
        }
        other
    }

    /// What the open DAC gets of a song in this format, when it was opened for another.
    pub fn says_of(&self, src: &StreamFormat) -> Option<Said> {
        self.on.as_ref().map(|on| on.says_of(src))
    }
}
