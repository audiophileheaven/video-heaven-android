// SPDX-License-Identifier: GPL-3.0-or-later
//! The driver talks to a device only through these two traits, so the
//! same code runs on a real DAC (`usbfs`: Linux usbdevfs ioctls on the file
//! descriptor Android hands us) and on the simulated DAC in the tests.

use std::io;

/// USB link speed (decides the feedback time base and service intervals).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Speed {
    Unknown,
    Low,
    Full,
    High,
    Super,
}

impl Speed {
    pub fn name(self) -> &'static str {
        match self {
            Speed::Unknown => "unknown speed",
            Speed::Low => "low speed",
            Speed::Full => "full speed (usb 1.1)",
            Speed::High => "high speed (usb 2.0)",
            Speed::Super => "superspeed (usb 3)",
        }
    }
    /// Microseconds per bus interval: a 1 ms frame, or a 125 µs microframe.
    pub fn base_interval_us(self) -> u32 {
        match self {
            Speed::Low | Speed::Full => 1000,
            _ => 125,
        }
    }
}

/// The error numbers a transport answers with: Linux's own (usbdevfs speaks them), fixed here so the driver and the
/// simulated DAC read them the same on a system whose own numbers differ, or that has none.
pub const ENODEV: i32 = 19;
pub const EPIPE: i32 = 32;
pub const ESHUTDOWN: i32 = 108;
#[cfg(any(target_os = "linux", target_os = "android"))]
const _: () = assert!(ENODEV == libc::ENODEV && EPIPE == libc::EPIPE && ESHUTDOWN == libc::ESHUTDOWN);

/// One completed isochronous transfer.
#[derive(Debug, Clone, Copy)]
pub struct Done {
    pub slot: usize,
    /// 0, or a negative error number (`-ENODEV` = the device is gone).
    pub status: i32,
    pub packet_errors: u32,
}

pub trait Transport: Send + Sync {
    /// The device and configuration descriptors (what usbfs `read()` returns).
    fn raw_descriptors(&self) -> io::Result<Vec<u8>>;
    fn speed(&self) -> Speed;
    /// Control transfer, device to host; returns bytes read.
    fn control_in(&self, request_type: u8, request: u8, value: u16, index: u16, buf: &mut [u8]) -> io::Result<usize>;
    /// Control transfer, host to device.
    fn control_out(&self, request_type: u8, request: u8, value: u16, index: u16, data: &[u8]) -> io::Result<()>;
    fn set_interface(&self, interface: u8, alt: u8) -> io::Result<()>;
    /// Claim an interface, detaching the kernel's driver first.
    fn claim(&self, interface: u8) -> io::Result<()>;
    /// Release an interface we claimed.
    fn release(&self, interface: u8) -> io::Result<()>;
    /// Let the kernel's driver bind to an interface again.
    fn reconnect(&self, interface: u8) -> io::Result<()>;
    /// Isochronous transfer slots: `(bytes, packets)` per slot.
    fn iso_pipe(&self, slots: &[(usize, usize)]) -> io::Result<Box<dyn IsoPipe>>;
}

/// A fixed set of transfer slots, allocated once. The streaming thread
/// fills a slot's buffer, submits it, and waits for completions: none of
/// these calls allocate.
pub trait IsoPipe: Send {
    fn buffer(&mut self, slot: usize) -> &mut [u8];
    /// Queue slot `slot` on endpoint `ep` with these packet lengths.
    fn submit(&mut self, slot: usize, ep: u8, lens: &[u32]) -> io::Result<()>;
    /// Wait up to `timeout_ms` for a completed slot.
    fn wait(&mut self, timeout_ms: i32) -> io::Result<Option<Done>>;
    /// Actual length of packet `i` of a completed IN slot.
    fn packet_actual(&self, slot: usize, i: usize) -> u32;
    /// Offset of packet `i` in the slot buffer (packets sit back to back).
    fn packet_offset(&self, slot: usize, i: usize) -> usize;
    /// Cancel everything in flight and collect it back (bounded wait).
    fn cancel_all(&mut self);
    fn in_flight(&self) -> usize;
}
