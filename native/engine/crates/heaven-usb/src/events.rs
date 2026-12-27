// SPDX-License-Identifier: GPL-3.0-or-later
//! Console events: every stage says what it did, in plain words.
//!
//! Events are written from an app's ordinary threads only, never from the
//! real-time render thread (that one only bumps atomics in `rt::RtShared`;
//! the control thread turns those counters into events).

use std::collections::VecDeque;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Instant;

/// Which part of the signal path an event comes from. (The driver's own are `Usb`, `Negotiate` and `Output`; the rest are an app's.)
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Stage {
    Engine,
    Source,
    Decode,
    Joiner,
    Negotiate,
    Output,
    Verify,
    Recovery,
    Probe,
    Usb,
    /// What an app does to the songs before they come here.
    Mix,
}

impl Stage {
    pub fn name(self) -> &'static str {
        match self {
            Stage::Engine => "engine",
            Stage::Source => "source",
            Stage::Decode => "decode",
            Stage::Joiner => "joiner",
            Stage::Negotiate => "negotiate",
            Stage::Output => "output",
            Stage::Verify => "verify",
            Stage::Recovery => "recovery",
            Stage::Probe => "probe",
            Stage::Usb => "usb",
            Stage::Mix => "mix",
        }
    }
}

/// How much an event matters. `Notice` marks a change to the bits or a
/// path that is not bit-perfect: the console shows it, never hides it.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Level {
    Info,
    Notice,
    Warning,
    Error,
}

#[derive(Debug, Clone)]
pub struct EngineEvent {
    /// Increases by one per event, from 1.
    pub seq: u64,
    /// Milliseconds since the log was made.
    pub t_ms: u64,
    pub stage: Stage,
    pub level: Level,
    pub text: String,
}

impl EngineEvent {
    pub fn line(&self) -> String {
        let lvl = match self.level {
            Level::Info => "",
            Level::Notice => " (notice)",
            Level::Warning => " (warning)",
            Level::Error => " (error)",
        };
        format!(
            "{:>5} {:>8.3}s {:<9}{} {}",
            self.seq,
            self.t_ms as f64 / 1000.0,
            self.stage.name(),
            lvl,
            self.text
        )
    }
}

const CAPACITY: usize = 4096;

pub struct EventLog {
    start: Instant,
    next: AtomicU64,
    buf: Mutex<VecDeque<EngineEvent>>,
    echo: bool,
}

pub type Events = Arc<EventLog>;

impl Default for EventLog {
    fn default() -> Self {
        Self::new()
    }
}

impl EventLog {
    pub fn new() -> Self {
        EventLog {
            start: Instant::now(),
            next: AtomicU64::new(1),
            buf: Mutex::new(VecDeque::with_capacity(256)),
            echo: std::env::var_os("AH_ENGINE_ECHO").is_some(),
        }
    }

    pub fn shared() -> Events {
        Arc::new(Self::new())
    }

    pub fn emit(&self, stage: Stage, level: Level, text: impl Into<String>) {
        let ev = EngineEvent {
            seq: self.next.fetch_add(1, Ordering::Relaxed),
            t_ms: self.start.elapsed().as_millis() as u64,
            stage,
            level,
            text: text.into(),
        };
        if self.echo {
            eprintln!("{}", ev.line());
        }
        let mut buf = self.buf.lock().unwrap_or_else(|p| p.into_inner());
        if buf.len() == CAPACITY {
            buf.pop_front();
        }
        buf.push_back(ev);
    }

    pub fn info(&self, stage: Stage, text: impl Into<String>) {
        self.emit(stage, Level::Info, text)
    }
    pub fn notice(&self, stage: Stage, text: impl Into<String>) {
        self.emit(stage, Level::Notice, text)
    }
    pub fn warn(&self, stage: Stage, text: impl Into<String>) {
        self.emit(stage, Level::Warning, text)
    }
    pub fn error(&self, stage: Stage, text: impl Into<String>) {
        self.emit(stage, Level::Error, text)
    }

    /// Events with `seq > after`, oldest first.
    pub fn since(&self, after: u64) -> Vec<EngineEvent> {
        let buf = self.buf.lock().unwrap_or_else(|p| p.into_inner());
        buf.iter().filter(|e| e.seq > after).cloned().collect()
    }

    pub fn all(&self) -> Vec<EngineEvent> {
        self.since(0)
    }

    pub fn elapsed_ms(&self) -> u64 {
        self.start.elapsed().as_millis() as u64
    }
}
