// SPDX-License-Identifier: GPL-3.0-or-later
//! The isochronous pump: the driver's real-time thread.
//!
//! It keeps a fixed number of transfers queued at the DAC. Each time one
//! completes it is refilled from the renderer (packet sizes from the
//! scheduler, which follows the DAC's feedback clock) and queued again.
//! Like any audio callback, it never allocates, locks or logs: it only
//! touches atomics. The control thread reads `UsbStats` and reports.

use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicI32, AtomicU32, AtomicU64, Ordering};
use std::thread::JoinHandle;

use super::sched::{FeedbackDecoder, Scheduler};
use super::transport::{ENODEV, ESHUTDOWN, IsoPipe};
use crate::rt::Renderer;

/// A debug meter of what the pump hands the DAC (off unless a test turns it
/// on): the peak and the power of the samples sent, and which low bits were
/// ever used (a 16-bit file in 32-bit slots must leave the 16 low bits at 0).
/// One writer (the pump), atomics only: no allocation, no lock.
#[derive(Default)]
pub struct Meter {
    pub on: AtomicBool,
    /// Largest |sample| sent, left-justified 32-bit units.
    pub peak: AtomicU64,
    /// Sum of (sample / 2^31)^2, as f64 bits.
    pub sumsq: AtomicU64,
    pub samples: AtomicU64,
    /// OR of every sample's 16 low bits, and of its 8 low bits.
    pub low16: AtomicU32,
    pub low8: AtomicU32,
}

impl Meter {
    pub fn reset(&self) {
        for a in [&self.peak, &self.sumsq, &self.samples] {
            a.store(0, Ordering::Relaxed);
        }
        self.low16.store(0, Ordering::Relaxed);
        self.low8.store(0, Ordering::Relaxed);
    }

    /// Read what was rendered into a transfer (the device's bytes).
    #[inline]
    pub fn scan(&self, bytes: &[u8], fmt: crate::pcm::OutFormat) {
        use crate::pcm::OutFormat;
        if !self.on.load(Ordering::Relaxed) {
            return;
        }
        let (mut pk, mut ss, mut n, mut l16, mut l8) = (0u64, 0f64, 0u64, 0u32, 0u32);
        let mut acc = |v: i32| {
            pk = pk.max((v as i64).unsigned_abs());
            let f = v as f64 * (1.0 / 2_147_483_648.0);
            ss += f * f;
            n += 1;
            l16 |= (v as u32) & 0xFFFF;
            l8 |= (v as u32) & 0xFF;
        };
        match fmt {
            OutFormat::I16 => bytes.chunks_exact(2).for_each(|c| acc((i16::from_ne_bytes([c[0], c[1]]) as i32) << 16)),
            OutFormat::I24Packed => bytes.chunks_exact(3).for_each(|c| acc(i32::from_le_bytes([0, c[0], c[1], c[2]]))),
            OutFormat::I32 => bytes.chunks_exact(4).for_each(|c| acc(i32::from_ne_bytes([c[0], c[1], c[2], c[3]]))),
            OutFormat::F32 => return,
        }
        if pk > self.peak.load(Ordering::Relaxed) {
            self.peak.store(pk, Ordering::Relaxed);
        }
        let old = f64::from_bits(self.sumsq.load(Ordering::Relaxed));
        self.sumsq.store((old + ss).to_bits(), Ordering::Relaxed);
        self.samples.fetch_add(n, Ordering::Relaxed);
        self.low16.fetch_or(l16, Ordering::Relaxed);
        self.low8.fetch_or(l8, Ordering::Relaxed);
    }
}

/// Most packets one transfer may hold (64 = 8 ms at 125 µs).
pub const MAX_PACKETS: usize = 64;

/// `RtShared::error` codes from the USB path.
pub const ERR_USB_GONE: i32 = -9001;
pub const ERR_USB_FAILED: i32 = -9002;

#[derive(Default)]
pub struct UsbStats {
    pub transfers: AtomicU64,
    pub packet_errors: AtomicU64,
    /// Times every queued transfer had completed before we refilled one:
    /// the DAC may have heard a gap.
    pub queue_dry: AtomicU64,
    pub wait_timeouts: AtomicU64,
    pub feedback_reports: AtomicU64,
    pub feedback_rejected: AtomicU64,
    /// The DAC's clock from its feedback, in millihertz (0 = none yet).
    pub feedback_mhz: AtomicU64,
    /// Last transfer status that was not 0 (negative errno).
    pub last_status: AtomicI32,
    /// Result of raising the thread's priority (0 = granted, else errno).
    pub priority: AtomicI32,
    pub running: AtomicBool,
    pub gone: AtomicBool,
}

pub struct FeedbackPlan {
    pub endpoint: u8,
    pub packet_bytes: usize,
    pub packets: usize,
    pub decoder: FeedbackDecoder,
    /// Implicit feedback: the packets are the DAC's own recording, and how many frames they hold is its clock.
    pub counts: Option<Counted>,
}

/// How to read the DAC's clock from its recording's packets.
#[derive(Debug, Clone, Copy)]
pub struct Counted {
    pub frame_bytes: u32,
    pub interval_us: u32,
    pub data_interval_us: u32,
}

pub struct StreamPlan {
    pub endpoint: u8,
    pub frame_bytes: usize,
    pub packets_per_transfer: usize,
    pub transfers: usize,
    pub scheduler: Scheduler,
    pub feedback: Option<FeedbackPlan>,
}

impl StreamPlan {
    /// Slot sizes for `Transport::iso_pipe`: data slots, then two feedback slots.
    pub fn slots(&self, max_packet: usize) -> Vec<(usize, usize)> {
        let mut v = vec![(self.packets_per_transfer * max_packet, self.packets_per_transfer); self.transfers];
        if let Some(f) = &self.feedback {
            v.push((f.packets * f.packet_bytes, f.packets));
            v.push((f.packets * f.packet_bytes, f.packets));
        }
        v
    }
}

pub struct Pump {
    thread: Option<JoinHandle<(Renderer, Box<dyn IsoPipe>)>>,
    stop: Arc<AtomicBool>,
}

impl Pump {
    pub fn start(mut pipe: Box<dyn IsoPipe>, mut plan: StreamPlan, mut renderer: Renderer, stats: Arc<UsbStats>, abort: Arc<AtomicBool>, meter: Arc<Meter>) -> Pump {
        let stop = Arc::new(AtomicBool::new(false));
        let stop2 = stop.clone();
        let thread = std::thread::Builder::new()
            .name("ah-usb-pump".into())
            .spawn(move || {
                run(&mut *pipe, &mut plan, &mut renderer, &stats, &stop2, &abort, &meter);
                pipe.cancel_all();
                stats.running.store(false, Ordering::SeqCst);
                (renderer, pipe)
            })
            .expect("spawn usb pump");
        Pump { thread: Some(thread), stop }
    }

    /// Stop the pump; returns the renderer once every transfer is back.
    pub fn stop(mut self) -> Option<Renderer> {
        self.stop.store(true, Ordering::SeqCst);
        self.thread.take().and_then(|t| t.join().ok()).map(|(r, _pipe)| r)
    }
}

impl Drop for Pump {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::SeqCst);
        if let Some(t) = self.thread.take() {
            let _ = t.join();
        }
    }
}

fn raise_priority() -> i32 {
    #[cfg(any(target_os = "linux", target_os = "android"))]
    {
        // Android's THREAD_PRIORITY_URGENT_AUDIO, which apps may use.
        // SAFETY: plain syscalls on the calling thread.
        unsafe {
            let tid = libc::gettid();
            if libc::setpriority(libc::PRIO_PROCESS, tid as _, -19) == 0 {
                0
            } else {
                std::io::Error::last_os_error().raw_os_error().unwrap_or(-1)
            }
        }
    }
    #[cfg(not(any(target_os = "linux", target_os = "android")))]
    {
        -1
    }
}

fn gone(status: i32) -> bool {
    status == -ENODEV || status == -ESHUTDOWN
}

/// The pump loop on the calling thread (`Pump` runs it on its own thread;
/// the allocation test runs it directly).
pub fn run(pipe: &mut dyn IsoPipe, plan: &mut StreamPlan, r: &mut Renderer, stats: &UsbStats, stop: &AtomicBool, abort: &AtomicBool, meter: &Meter) {
    stats.priority.store(raise_priority(), Ordering::Relaxed);
    stats.running.store(true, Ordering::SeqCst);
    let shared = r.shared.clone();
    let n_data = plan.transfers;
    let ppt = plan.packets_per_transfer.min(MAX_PACKETS);
    let mut lens = [0u32; MAX_PACKETS];
    let fail = |code: i32| {
        shared.error.store(code, Ordering::SeqCst);
    };

    // Queue every data transfer, then the feedback transfers.
    for slot in 0..n_data {
        let frames = plan.scheduler.fill(&mut lens[..ppt]);
        let buf = pipe.buffer(slot);
        r.render(&mut buf[..frames * plan.frame_bytes], frames);
        if let Err(e) = pipe.submit(slot, plan.endpoint, &lens[..ppt]) {
            stats.last_status.store(-e.raw_os_error().unwrap_or(5), Ordering::Relaxed);
            if gone(-e.raw_os_error().unwrap_or(0)) {
                stats.gone.store(true, Ordering::SeqCst);
                abort.store(true, Ordering::SeqCst);
                fail(ERR_USB_GONE);
            } else {
                fail(ERR_USB_FAILED);
            }
            return;
        }
    }
    let mut fb_lens = [0u32; MAX_PACKETS];
    if let Some(f) = &plan.feedback {
        let n = f.packets.min(MAX_PACKETS);
        for l in &mut fb_lens[..n] {
            *l = f.packet_bytes as u32;
        }
        for k in 0..2 {
            let _ = pipe.submit(n_data + k, f.endpoint, &fb_lens[..n]);
        }
    }

    let mut consecutive_errors = 0u32;
    let mut data_in_flight = n_data;
    while !stop.load(Ordering::Relaxed) {
        if abort.load(Ordering::Relaxed) {
            stats.gone.store(true, Ordering::SeqCst);
            fail(ERR_USB_GONE);
            return;
        }
        let done = match pipe.wait(100) {
            Ok(Some(d)) => d,
            Ok(None) => {
                stats.wait_timeouts.fetch_add(1, Ordering::Relaxed);
                if pipe.in_flight() == 0 {
                    fail(ERR_USB_FAILED);
                    return;
                }
                continue;
            }
            Err(e) => {
                let code = -e.raw_os_error().unwrap_or(5);
                stats.last_status.store(code, Ordering::Relaxed);
                stats.gone.store(true, Ordering::SeqCst);
                abort.store(true, Ordering::SeqCst);
                fail(ERR_USB_GONE);
                return;
            }
        };
        if gone(done.status) {
            stats.last_status.store(done.status, Ordering::Relaxed);
            stats.gone.store(true, Ordering::SeqCst);
            abort.store(true, Ordering::SeqCst);
            fail(ERR_USB_GONE);
            return;
        }
        if done.slot < n_data {
            stats.transfers.fetch_add(1, Ordering::Relaxed);
            if done.packet_errors > 0 {
                stats.packet_errors.fetch_add(done.packet_errors as u64, Ordering::Relaxed);
            }
            if done.status != 0 {
                stats.last_status.store(done.status, Ordering::Relaxed);
                consecutive_errors += 1;
                if consecutive_errors > 50 {
                    fail(ERR_USB_FAILED);
                    return;
                }
            } else {
                consecutive_errors = 0;
            }
            data_in_flight = data_in_flight.saturating_sub(1);
            if data_in_flight == 0 {
                stats.queue_dry.fetch_add(1, Ordering::Relaxed);
            }
            let frames = plan.scheduler.fill(&mut lens[..ppt]);
            let buf = pipe.buffer(done.slot);
            r.render(&mut buf[..frames * plan.frame_bytes], frames);
            meter.scan(&buf[..frames * plan.frame_bytes], r.format());
            if let Err(e) = pipe.submit(done.slot, plan.endpoint, &lens[..ppt]) {
                let code = -e.raw_os_error().unwrap_or(5);
                stats.last_status.store(code, Ordering::Relaxed);
                if gone(code) {
                    stats.gone.store(true, Ordering::SeqCst);
                    abort.store(true, Ordering::SeqCst);
                    fail(ERR_USB_GONE);
                } else {
                    fail(ERR_USB_FAILED);
                }
                return;
            }
            data_in_flight += 1;
        } else if let Some(f) = plan.feedback.as_mut() {
            // Newest feedback value in this transfer.
            let n = f.packets.min(MAX_PACKETS);
            let mut latest: Option<f64> = None;
            if let Some(c) = f.counts {
                // Frames the DAC recorded in these packets, per packet of ours (an empty or failed one tells nothing).
                let (mut frames, mut told) = (0u32, 0u32);
                for i in 0..n {
                    let got = pipe.packet_actual(done.slot, i);
                    if got > 0 {
                        frames += got / c.frame_bytes;
                        told += 1;
                    }
                }
                if told > 0 {
                    latest = Some(frames as f64 / told as f64 * c.data_interval_us as f64 / c.interval_us as f64);
                }
            }
            for i in 0..if f.counts.is_some() { 0 } else { n } {
                let got = pipe.packet_actual(done.slot, i) as usize;
                if got >= 3 {
                    let off = pipe.packet_offset(done.slot, i);
                    let mut b = [0u8; 4];
                    let k = got.min(4);
                    b[..k].copy_from_slice(&pipe.buffer(done.slot)[off..off + k]);
                    if let Some(v) = f.decoder.decode(&b[..k]) {
                        latest = Some(v);
                    }
                }
            }
            if let Some(v) = latest {
                if plan.scheduler.take_feedback(v) {
                    stats.feedback_reports.fetch_add(1, Ordering::Relaxed);
                    let hz = f.decoder.rate_hz(plan.scheduler.feedback().unwrap_or(v));
                    stats.feedback_mhz.store((hz * 1000.0) as u64, Ordering::Relaxed);
                } else {
                    stats.feedback_rejected.fetch_add(1, Ordering::Relaxed);
                }
            }
            let _ = pipe.submit(done.slot, f.endpoint, &fb_lens[..n]);
        }
    }
}
