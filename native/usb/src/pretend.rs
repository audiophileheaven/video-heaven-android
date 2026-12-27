// SPDX-License-Identifier: GPL-3.0-or-later
//! The engine's simulated DACs behind the same door, for tests: what a DAC received can be read back byte by byte.

use super::*;
use heaven_usb::uac::control::RateRange;
use heaven_usb::uac::sim::{SimConfig, SimDac, SimHow, SimTransport};
use heaven_usb::uac::transport::Speed;

/// Descriptors of a real class 2 DAC (16, 24 and 32 bits, 44.1 to 768 kHz) and of QEMU's class 1 one (48 kHz, 16 bits).
static X9: &[u8] = include_bytes!("../../../.tools/dacs/luxsin-x9.bin");
static QEMU: &[u8] = include_bytes!("../../../.tools/dacs/qemu-usb-audio.bin");

impl Link {
    /// `ppm`: how wrong its clock is. `x9`: every usual rate; else 48 kHz and 16 bits only. `level`: at once, no gentle start.
    pub fn pretend(&self, x9: bool, ppm: f64, level: f64) -> Result<Arc<SimDac>, String> {
        self.pretend_that(x9, ppm, level, |_, _| {})
    }

    /// `ways`: how it differs from a DAC that does all it says, and the volume it is found at.
    pub fn pretend_that(&self, x9: bool, ppm: f64, level: f64, ways: impl FnOnce(&mut SimHow, &mut f64)) -> Result<Arc<SimDac>, String> {
        let sim = made(x9, ppm, ways);
        self.attach(Arc::new(SimTransport(sim.clone())), if x9 { "Pretend DAC" } else { "Pretend small DAC" }, Wish { level, gentle: 1.0, stood: f64::NAN })?;
        self.lock().sim = Some(sim.clone());
        Ok(sim)
    }
}

/// A simulated DAC, not attached yet.
pub fn made(x9: bool, ppm: f64, ways: impl FnOnce(&mut SimHow, &mut f64)) -> Arc<SimDac> {
        let (mut how, mut volume_db) = (SimHow::default(), -20.0);
        ways(&mut how, &mut volume_db);
        let rates: &[u32] = if x9 { &[44100, 48000, 88200, 96000, 176400, 192000] } else { &[48000] };
        SimDac::new(SimConfig {
            descriptors: if x9 { X9 } else { QEMU }.to_vec(),
            speed: if x9 { Speed::High } else { Speed::Full },
            ranges: rates.iter().map(|&r| RateRange { min: r, max: r, res: 0 }).collect(),
            ppm,
            time_scale: 1.0,
            record: true,
            volume_db,
            how,
        })
}

/// `x9`: 0 a small one, 1 a big one, 2 one that refuses whatever it is asked for. `own`: where its own volume stands, in dB.
///
/// # Safety
/// `me` is from [`ahusb_new`].
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ahusb_pretend(me: *mut c_void, x9: c_int, own: c_double, level: c_double, gentle: c_double, stood: c_double) -> *mut c_char {
    let l = unsafe { link(me) };
    let sim = made(x9 != 0, 0.0, |h, v| {
        *v = own;
        if x9 == 2 {
            h.reads_back = heaven_usb::uac::sim::ReadBack::Always(12345)
        }
    });
    let r = l.attach(Arc::new(SimTransport(sim.clone())), "Pretend DAC", Wish { level, gentle, stood });
    if r.is_ok() {
        l.lock().sim = Some(sim);
    }
    say(r)
}

/// Pulls the plug, or writes what was received into a file (`path` not null).
///
/// # Safety
/// `me` is from [`ahusb_new`]; `path` ends with a zero or is null.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ahusb_pretend_do(me: *mut c_void, path: *const c_char) -> c_int {
    let Some(s) = unsafe { link(me) }.lock().sim.clone() else { return -1 };
    if path.is_null() {
        s.unplug();
        return 0;
    }
    if unsafe { CStr::from_ptr(path) }.to_bytes() == b"fail" {
        // the wire goes bad and stays so
        s.fail_transfers.store(1 << 40, SeqCst);
        return 0;
    }
    let log = s.log.lock().unwrap();
    std::fs::write(unsafe { CStr::from_ptr(path) }.to_string_lossy().as_ref(), &log.received).map_or(-1, |_| log.received.len() as c_int)
}
