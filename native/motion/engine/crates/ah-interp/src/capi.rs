// SPDX-License-Identifier: GPL-3.0-or-later
//! The C interface (include/ah_interp.h says how it is used): for the phone's
//! player, whose compositor is Kotlin with C in between. Every call keeps and
//! puts back the GL state it touches (keep.rs), and none lets a panic out.

use std::ffi::{CStr, c_char, c_int, c_uint, c_void};
use std::panic::{AssertUnwindSafe, catch_unwind};

use glow::HasContext;

use crate::keep::Keep;
use crate::live::{Live, LiveSettings, Place};
use crate::Params;

pub type Loader = unsafe extern "C" fn(*const c_char) -> *mut c_void;

#[repr(C)]
#[derive(Clone, Copy)]
pub struct Settings {
    mode: c_int,
    smoothness: c_int,
    cuts: c_int,
    hold_unsure: c_int,
    anime: c_int,
    every: c_int,
    load: f32,
}

pub struct Ahi {
    gl: glow::Context,
    live: Live,
    fps: f64,
    /// The share of a refresh the engine may take.
    load: f64,
    last: Option<f64>,
    /// A call panicked: nothing is touched any more.
    broken: bool,
}

/// Half a refresh for the engine; the rest is the player's.
const LOAD: f64 = 0.5;

/// Three frames ahead, as on the desktop (a pair needs its second frame, the
/// next one to tell a repeated drawing, and time to be made); for slow films no
/// less than the pair's second frame and most of another.
fn ahead(fps: f64) -> f64 {
    let fps = fps.clamp(5.0, 240.0);
    (3.0 / fps).clamp(0.05, 0.125).max(1.7 / fps)
}

fn ring(fps: f64) -> usize {
    ((ahead(fps) + 0.07) * fps.clamp(5.0, 240.0)).ceil() as usize + 4
}

/// `f` with the state kept, unless an earlier call broke; `or` when it panics.
fn with<T>(e: *mut Ahi, or: T, f: impl FnOnce(&mut Ahi) -> T) -> T {
    // Safety: the caller's pointer from ahi_new, on its one thread.
    let Some(a) = (unsafe { e.as_mut() }) else { return or };
    if a.broken {
        return or;
    }
    let r = catch_unwind(AssertUnwindSafe(|| {
        let k = unsafe { Keep::take(&a.gl) };
        let r = f(a);
        unsafe { k.put_back(&a.gl) };
        r
    }));
    r.unwrap_or_else(|_| {
        a.broken = true;
        or
    })
}

unsafe fn say(to: *mut c_char, len: usize, text: &str) -> usize {
    if !to.is_null() && len > 0 {
        let n = text.len().min(len - 1);
        unsafe {
            std::ptr::copy_nonoverlapping(text.as_ptr(), to as *mut u8, n);
            *to.add(n) = 0;
        }
    }
    text.len()
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn ahi_new(load: Option<Loader>, width: c_int, height: c_int, err: *mut c_char, err_len: usize) -> *mut Ahi {
    let r = catch_unwind(|| -> Result<Ahi, String> {
        let load = load.ok_or("no loader")?;
        if width < 16 || height < 16 {
            return Err(format!("no picture has {width} x {height}"));
        }
        unsafe {
            let get = load(c"glGetString".as_ptr());
            if get.is_null() {
                return Err("the loader finds no OpenGL ES".into());
            }
            let get: unsafe extern "C" fn(u32) -> *const c_char = std::mem::transmute(get);
            let version = get(glow::VERSION);
            if version.is_null() {
                return Err("no GL context is current on this thread".into());
            }
            let version = CStr::from_ptr(version).to_string_lossy().into_owned();
            let gl = glow::Context::from_loader_function_cstr(|s| load(s.as_ptr()) as *const c_void);
            let v = gl.version();
            if !v.is_embedded || (v.major, v.minor) < (3, 1) {
                return Err(format!("needs OpenGL ES 3.1: this is {version}"));
            }
            let k = Keep::take(&gl);
            let live = Live::with(&gl, width, height, ring(24.0), true, Params::phone, Params::light);
            // (all of it now: the caller starts this beside its picture)
            let live = live.and_then(|mut l| match if l.has_buffers() { Ok(()) } else { l.prepare_engine(&gl) } {
                Ok(()) => {
                    while !l.engine_ready() {
                        l.finish_trial(&gl);
                    }
                    Ok(l)
                }
                Err(e) => {
                    l.destroy(&gl);
                    Err(e)
                }
            });
            k.put_back(&gl);
            let mut live = live?;
            live.configure(LiveSettings::default());
            Ok(Ahi { gl, live, fps: 24.0, load: LOAD, last: None, broken: false })
        }
    });
    let why = match r {
        Ok(Ok(a)) => return Box::into_raw(Box::new(a)),
        Ok(Err(e)) => e,
        Err(_) => "the engine failed (a panic)".into(),
    };
    unsafe { say(err, err_len, &why) };
    std::ptr::null_mut()
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn ahi_free(e: *mut Ahi, lost: c_int) {
    if e.is_null() {
        return;
    }
    let a = unsafe { Box::from_raw(e) };
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if lost == 0 && !a.broken {
            let Ahi { gl, live, .. } = *a;
            unsafe {
                let k = Keep::take(&gl);
                live.destroy(&gl);
                k.put_back(&gl);
            }
        }
    }));
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn ahi_set(e: *mut Ahi, s: *const Settings) {
    let Some(&s) = (unsafe { s.as_ref() }) else { return };
    with(e, (), |a| {
        a.live.configure(LiveSettings {
            mode: s.mode.clamp(0, 2) as u8,
            smoothness: s.smoothness.clamp(0, 2) as u8,
            every: s.every.clamp(1, 2) as u32,
            cuts: s.cuts.clamp(0, 2) as u8,
            hold_unsure: s.hold_unsure != 0,
            anime: s.anime > 0,
            anime_move: s.anime == 1,
            may_stop: false,
        });
        a.load = if s.load > 0.0 { f64::from(s.load).clamp(0.05, 1.0) } else { LOAD };
        a.live.rearm();
    });
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn ahi_frame_rate(e: *mut Ahi, fps: f64) -> c_int {
    with(e, 0, |a| {
        if !(fps.is_finite() && fps > 0.0) {
            return 1;
        }
        a.fps = fps;
        a.live.set_frame_duration(1.0 / fps);
        // (twice the pairs, half the way between them)
        a.live.set_light(fps > 40.0);
        unsafe { a.live.set_ring(&a.gl, ring(fps)) }.is_ok() as c_int
    })
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn ahi_ahead(e: *const Ahi) -> f64 {
    unsafe { e.as_ref() }.map_or(0.125, |a| ahead(a.fps))
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn ahi_resize(e: *mut Ahi, width: c_int, height: c_int) -> c_int {
    with(e, 0, |a| {
        if width < 16 || height < 16 {
            return 0;
        }
        unsafe { a.live.resize(&a.gl, width, height) }.is_ok() as c_int
    })
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn ahi_frame_begin(e: *mut Ahi, now: f64, slot: *mut c_int) -> c_uint {
    with(e, 0, |a| {
        let s = unsafe { a.live.alloc_slot(&a.gl, now) };
        if let Some(to) = unsafe { slot.as_mut() } {
            *to = s as c_int;
        }
        a.live.slot_fbo(s).0.get()
    })
}

fn frame(e: *mut Ahi, slot: c_int, seen_at: Option<f64>, media_time: f64, now: f64) {
    with(e, (), |a| {
        if slot >= 0 && (slot as usize) < a.live.ring() {
            unsafe { a.live.push_frame(&a.gl, slot as usize, seen_at, Some(media_time), now) };
        }
    });
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn ahi_frame_end(e: *mut Ahi, slot: c_int, seen_at: f64, media_time: f64, now: f64) {
    frame(e, slot, Some(seen_at), media_time, now);
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn ahi_frame_still(e: *mut Ahi, slot: c_int, media_time: f64, now: f64) {
    frame(e, slot, None, media_time, now);
}

#[unsafe(no_mangle)]
#[allow(clippy::too_many_arguments)]
pub unsafe extern "C" fn ahi_draw(
    e: *mut Ahi,
    now: f64,
    seen_at: f64,
    period: f64,
    playing: c_int,
    fbo: c_uint,
    x: c_int,
    y: c_int,
    w: c_int,
    h: c_int,
    always: c_int,
) -> c_int {
    with(e, 0, |a| {
        if !a.live.has_frames() || w < 1 || h < 1 {
            a.last = None;
            return 0;
        }
        let period = if period > 0.0 { period } else { 1.0 / 60.0 };
        let missed = a.last.map_or(0, |l| ((now - l) / period).round().max(1.0) as u32 - 1).min(1000);
        a.last = Some(now);
        let ms = period * 1000.0 * a.load;
        a.live.budget_ms = ms.max(1.5);
        a.live.slice_caps = (0.6 * ms, 1.2 * ms);
        if always != 0 {
            a.live.invalidate_output();
        }
        let to = Place::Drawn(std::num::NonZeroU32::new(fbo).map(glow::NativeFramebuffer), [x, y, w, h]);
        let drew = unsafe { a.live.render_to(&a.gl, now, seen_at, period, missed, playing != 0, to) };
        if drew { 1 } else { 2 }
    })
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn ahi_pause(e: *mut Ahi, paused: c_int, now: f64) {
    with(e, (), |a| a.live.set_paused(paused != 0, now));
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn ahi_flush(e: *mut Ahi, now: f64, new_film: c_int) {
    with(e, (), |a| {
        unsafe { a.live.reset(&a.gl, now, new_film != 0) };
        a.last = None;
    });
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn ahi_shown(e: *const Ahi) -> f64 {
    unsafe { e.as_ref() }.and_then(|a| a.live.shown_pts()).unwrap_or(-1.0)
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn ahi_stats(e: *mut Ahi, buf: *mut c_char, len: usize) -> usize {
    let text = with(e, "{}".to_string(), |a| {
        let s = &a.live.stats;
        let (w, h) = a.live.size();
        let p = &a.live.e.p;
        format!(
            concat!(
                "{{\"size\":\"{}x{}\",\"flow\":\"{}x{}\",\"level\":{},\"reason\":\"{}\",\"out_fps\":{:.1},\"wanted_fps\":{:.1},\"src_fps\":{:.1},",
                "\"made\":{:.2},\"held\":{:.2},\"smooth\":{:.2},\"gpu_ms\":{:.2},\"gpu_ms_p95\":{:.2},\"pair_ms\":{:.2},\"budget_ms\":{:.2},",
                "\"late\":{},\"late_ours\":{},\"dropped\":{},\"flow_late\":{},\"cuts\":{},\"repeats\":{},\"frames\":{},\"ahead_ms\":{:.0},",
                "\"memory_mb\":{},\"refine\":{}}}"
            ),
            w,
            h,
            a.live.e.flw,
            a.live.e.flh,
            s.level,
            s.reason.replace('"', "'"),
            s.out_fps,
            s.expected_fps,
            s.src_fps,
            s.share_made,
            s.share_held,
            s.share_smooth,
            s.gpu_ms,
            s.gpu_ms_p95,
            a.live.pair_ms(),
            a.live.budget_ms,
            s.late,
            s.late_ours,
            s.dropped,
            s.flow_late,
            s.cuts,
            s.repeats,
            s.ring_len,
            s.newest_ms,
            (a.live.slot_bytes() * a.live.ring() as u64 + a.live.flow_bytes()) >> 20,
            p.refine as u8,
        )
    });
    unsafe { say(buf, len, &text) }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn ahi_measure(e: *mut Ahi, buf: *mut c_char, len: usize) -> usize {
    let text = with(e, String::new(), |a| unsafe { a.live.measure(&a.gl) });
    unsafe { say(buf, len, &text) }
}


#[cfg(test)]
mod tests {
    use super::*;

    /// The second frame of a pair is there while its first is still to come, and
    /// the ring holds what the caller sends ahead.
    #[test]
    fn far_enough_ahead() {
        for fps in [5.0, 10.0, 12.0, 15.0, 23.976, 25.0, 30.0, 50.0, 60.0, 120.0] {
            assert!(ahead(fps) >= 1.69 / fps, "{fps}");
            assert!(ring(fps) as f64 >= ahead(fps) * fps + 4.0, "{fps}: {}", ring(fps));
            assert!(ring(fps) <= 20, "{fps}: {}", ring(fps));
        }
    }
}
