// SPDX-License-Identifier: GPL-3.0-or-later
//! The C interface (include/ah_comb.h says how it is used). No panic gets out
//! of it.

use std::ffi::{CStr, c_char, c_int};
use std::panic::{AssertUnwindSafe, catch_unwind};

use crate::map::{Map, Next, Spot};
use crate::{First, Kind, Look, Plane, filters};

pub struct Ahc {
    map: Map,
    look: Look,
    /// the times of the first and the last picture of this look
    times: Option<(f64, f64)>,
    asked: Option<f64>,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct Part {
    from: f64,
    kind: c_int,
    top_first: c_int,
    beat: c_int,
}

fn part(from: f64, k: Kind) -> Part {
    let top = |f: First| (f == First::Top) as c_int;
    match k {
        Kind::Whole => Part { from, kind: 0, top_first: 1, beat: 0 },
        Kind::Television(f) => Part { from, kind: 1, top_first: top(f), beat: 0 },
        Kind::Film { first, beat } => Part { from, kind: 2, top_first: top(first), beat: beat as c_int },
    }
}

fn kind(p: &Part) -> Kind {
    let first = if p.top_first != 0 { First::Top } else { First::Bottom };
    match p.kind {
        1 => Kind::Television(first),
        2 => Kind::Film { first, beat: p.beat != 0 },
        _ => Kind::Whole,
    }
}

fn safely<T>(otherwise: T, f: impl FnOnce() -> T) -> T {
    catch_unwind(AssertUnwindSafe(f)).unwrap_or(otherwise)
}

#[unsafe(no_mangle)]
pub extern "C" fn ahc_new(duration: f64, start: f64) -> *mut Ahc {
    let fine = |v: f64| if v.is_finite() { v.max(0.0) } else { 0.0 };
    safely(std::ptr::null_mut(), || {
        Box::into_raw(Box::new(Ahc { map: Map::new(fine(duration), fine(start)), look: Look::default(), times: None, asked: None }))
    })
}

/// # Safety
/// `c` is from `ahc_new`, or NULL, and not used again.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ahc_free(c: *mut Ahc) {
    if !c.is_null() {
        safely((), || drop(unsafe { Box::from_raw(c) }));
    }
}

/// # Safety
/// `c` is from `ahc_new`, or NULL; `at` and `exact` may be written to, or NULL.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ahc_next(c: *mut Ahc, at: *mut f64, exact: *mut c_int) -> c_int {
    let Some(c) = (unsafe { c.as_mut() }) else { return 0 };
    safely(0, || {
        // (a look that was never finished)
        c.finish();
        let Some(n) = c.map.next() else { return 0 };
        let (t, e) = match n {
            Next::At(t) => (t, 1),
            Next::Near(t) => (t, 0),
        };
        c.asked = Some(t);
        unsafe {
            if let Some(a) = at.as_mut() {
                *a = t;
            }
            if let Some(x) = exact.as_mut() {
                *x = e;
            }
        }
        1
    })
}

impl Ahc {
    fn finish(&mut self) {
        let look = std::mem::take(&mut self.look);
        let (Some(t), times) = (self.asked.take(), self.times.take()) else { return };
        let (from, to) = times.unwrap_or((t, t));
        self.map.add(Spot { from, to: to.max(from), kind: look.judge() });
    }
}

/// # Safety
/// `c` is from `ahc_new`, or NULL.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ahc_mark(c: *mut Ahc, top_first: c_int) {
    if let Some(c) = unsafe { c.as_mut() } {
        c.map.mark(if top_first != 0 { First::Top } else { First::Bottom });
    }
}

/// # Safety
/// `c` is from `ahc_new`, or NULL; `luma` holds `height` lines of `stride` bytes
/// (the last one `width`), or is NULL.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ahc_add(c: *mut Ahc, luma: *const u8, width: c_int, height: c_int, stride: c_int, seconds: f64) -> c_int {
    let Some(c) = (unsafe { c.as_mut() }) else { return -1 };
    if luma.is_null() || !(8..=16384).contains(&width) || !(16..=16384).contains(&height) || !(width..=65536).contains(&stride) || c.asked.is_none() || !seconds.is_finite() {
        return -1;
    }
    let (width, height, stride) = (width as usize, height as usize, stride as usize);
    safely(-1, || {
        let data = unsafe { std::slice::from_raw_parts(luma, stride * (height - 1) + width) };
        c.look.add(Plane { data, width, height, stride, columns: 1 });
        c.times = Some((c.times.map_or(seconds, |t| t.0), seconds));
        c.look.enough() as c_int
    })
}

/// # Safety
/// `c` is from `ahc_new`, or NULL.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ahc_done(c: *mut Ahc) {
    if let Some(c) = unsafe { c.as_mut() } {
        safely((), || c.finish());
    }
}

/// # Safety
/// `c` is from `ahc_new`, or NULL; `parts` has room for `most`, or is NULL.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ahc_parts(c: *const Ahc, parts: *mut Part, most: c_int) -> c_int {
    let Some(c) = (unsafe { c.as_ref() }) else { return 0 };
    safely(0, || {
        let all = c.map.parts();
        if !parts.is_null() {
            for (i, (t, k)) in all.iter().take(most.max(0) as usize).enumerate() {
                unsafe { parts.add(i).write(part(*t, *k)) };
            }
        }
        all.len() as c_int
    })
}

/// # Safety
/// `p` is a part, or NULL.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ahc_rate(p: *const Part) -> f64 {
    unsafe { p.as_ref() }.map_or(1.0, |p| kind(p).pictures())
}

/// # Safety
/// `p` is a part, or NULL; `format` a C string, or NULL; `text` has room for
/// `len` bytes.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ahc_vf(p: *const Part, fps: f64, format: *const c_char, plays: c_int, text: *mut c_char, len: usize) -> c_int {
    let Some(p) = (unsafe { p.as_ref() }) else { return -1 };
    if matches!(kind(p), Kind::Film { beat: true, .. }) && !(1.0..=1000.0).contains(&fps) {
        return -1;
    }
    safely(-1, || {
        let format = if format.is_null() { "".into() } else { unsafe { CStr::from_ptr(format) }.to_string_lossy() };
        let vf = filters::mpv(kind(p), fps, &format, plays != 0);
        if text.is_null() || vf.len() >= len {
            return -1;
        }
        unsafe {
            std::ptr::copy_nonoverlapping(vf.as_ptr(), text as *mut u8, vf.len());
            *text.add(vf.len()) = 0;
        }
        vf.len() as c_int
    })
}
