// SPDX-License-Identifier: GPL-3.0-or-later
//! Our own USB Audio Class driver: classes 1, 2 and 3.
//!
//! Built from the design of Flick's MIT driver (github.com/moss-apps/Flick, `rust/src/uac2`): the order of steps, clock
//! verification, feedback decoding, packet scheduling; written anew. The transport is our own: Linux usbdevfs ioctls on the
//! file descriptor Android's `UsbDeviceConnection` opens. No libusb (LGPL, which would have to be linked statically here) and
//! nothing from usbdac (GPL): only its public project page was read, for its features and its licence, never its code.
//!
//! Layers: `model` (descriptors) → `control` (class requests) → `dac` (attach, choose an alt setting, set and confirm the
//! clock) → `stream` (the isochronous pump, our real-time thread) over `transport`.

pub mod control;
pub mod dac;
pub mod model;
pub mod quirks;
pub mod sched;
#[cfg(any(test, feature = "sim"))]
pub mod sim;
pub mod stream;
pub mod transport;
#[cfg(any(target_os = "linux", target_os = "android"))]
pub mod usbfs;

/// The interfaces this driver needs of a device, by its raw descriptors (`UsbDeviceConnection.getRawDescriptors`) and its active
/// configuration: audio control, the playback of the function it would take, and a recording that tells an asynchronous DAC's
/// clock. An app claims these and no others (a headset's chat, a dock's second output stay with the phone). Empty: nothing here
/// for this driver.
pub fn driver_interfaces(descriptors: &[u8], configuration: Option<u8>) -> Vec<u8> {
    let m = model::DacModel::parse(descriptors, configuration);
    if m.alts.is_empty() { Vec::new() } else { m.interfaces() }
}

pub use dac::{Guard, Levels, Target, UsbDac, UsbDacInfo, UsbVolume};
