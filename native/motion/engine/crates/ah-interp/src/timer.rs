// SPDX-License-Identifier: GPL-3.0-or-later
//! GPU time between marks, from GL_TIMESTAMP counters (not TIME_ELAPSED: mpv
//! runs its own TIME_ELAPSED queries inside its render call, and GL forbids
//! nesting them, so the player's compositor uses timestamps too).

use glow::HasContext;

pub struct GpuTimer {
    pool: Vec<glow::Query>,
    marks: Vec<(&'static str, usize)>,
}

impl GpuTimer {
    pub fn new() -> Self {
        Self { pool: Vec::new(), marks: Vec::new() }
    }

    /// Record a timestamp. The time since the previous mark is reported
    /// under this mark's label.
    pub unsafe fn mark(&mut self, gl: &glow::Context, label: &'static str) {
        let i = self.marks.len();
        if i == self.pool.len() {
            self.pool.push(unsafe { gl.create_query().unwrap() });
        }
        unsafe { gl.query_counter(self.pool[i], glow::TIMESTAMP) };
        self.marks.push((label, i));
    }

    /// Wait for the results (blocks), return (label, ns) per segment, and
    /// reset for the next round.
    pub unsafe fn collect(&mut self, gl: &glow::Context) -> Vec<(&'static str, f64)> {
        let mut stamps = Vec::with_capacity(self.marks.len());
        for &(_, i) in &self.marks {
            let mut v: u64 = 0;
            unsafe {
                gl.get_query_parameter_u64_with_offset(self.pool[i], glow::QUERY_RESULT, &mut v as *mut u64 as usize)
            };
            stamps.push(v);
        }
        let out = self
            .marks
            .iter()
            .enumerate()
            .skip(1)
            .map(|(k, &(label, _))| (label, stamps[k].saturating_sub(stamps[k - 1]) as f64))
            .collect();
        self.marks.clear();
        out
    }
}

impl Default for GpuTimer {
    fn default() -> Self {
        Self::new()
    }
}
