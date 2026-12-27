// SPDX-License-Identifier: GPL-3.0-or-later
//! Our own USB sound driver, and what stands right before it. GPL-3.0-or-later.
//!
//! The way of a sample: a lock-free ring → the renderer (`rt`: fades, our volume, dither, in real time, only atomics) → the
//! driver (`uac`: class 1, 2 and 3 DACs over Linux's usbdevfs) → the DAC. `out` opens, starts and stops that for one song or
//! film and says in plain words what the DAC gets. Every step tells the console (`events`).
//!
//! An app that has more than this (effects, other outputs) hangs it in with [`rt::App`]; nothing here knows what it is.

pub mod dsd;
pub mod events;
pub mod out;
pub mod pcm;
pub mod rt;
pub mod uac;
pub mod volume;
