// SPDX-License-Identifier: GPL-3.0-or-later
//! What has to be done, in mpv's words: FFmpeg's bwdif, fieldmatch and
//! decimate, on the processor (about a millisecond of one thread for a frame
//! of 1080 lines; the same picture on every graphics card). The decoder stays
//! as it is: mpv's `format` fetches its frames into memory, so a change while
//! the film plays is hardly seen (another `hwdec` would be a new decoder and
//! a seek).

use crate::{First, Kind};

/// A rate as it is meant: 29.97 is 30000/1001, however it was written down.
fn exact(fps: f64) -> f64 {
    let n = [fps.round(), (fps * 1.001).round() / 1.001];
    n.into_iter().find(|n| (n - fps).abs() < 0.002).unwrap_or(fps)
}

/// mpv's `vf` for it; whole: "". `fps`: the file's frames a second. `format`:
/// its pictures' format in memory ("": not known, and then frames of a graphics
/// card cannot be fetched). `plays`: put in while the film plays on, not for
/// reading it from some place.
pub fn mpv(kind: Kind, fps: f64, format: &str, plays: bool) -> String {
    let fps = exact(fps);
    let order = |f: First| if f == First::Top { "tff" } else { "bff" };
    let graph = match kind {
        Kind::Whole => return String::new(),
        Kind::Television(f) => format!("bwdif=mode=send_field:parity={}:deint=all", order(f)),
        Kind::Film { first, beat } => {
            // (what no neighbour's field mends, a picture laid over the film
            // or a cut in the middle of a frame, is taken apart by itself)
            let o = order(first);
            let put = format!("fieldmatch=order={o},bwdif=mode=send_frame:parity={o}:deint=interlaced");
            if !beat || fps <= 0.0 {
                put
            } else {
                // The frame in five that is there twice goes. `decimate` only
                // counts, so first every frame is put on its place in time
                // (one that is missing is the one before it again): else the
                // picture would run ahead of the sound for good. A picture
                // must also have the same time from wherever the film is read
                // (a paused one is found again by its time), so the frames are
                // taken in fives counted from the film's beginning, and the
                // four that stay get their places in that five. (Which one
                // goes is told by the frame before it: in the first five after
                // a seek that is not known, so those are not shown. A film
                // that plays on would stand still for them.)
                // (The first one's place is the nearest, every other's the one
                // after the frame before, as long as its time is near enough:
                // a picture that begins half a frame beside the sound, as after
                // an odd number of fields, would else fall on both sides by
                // turns, its times being whole milliseconds, and stutter. The
                // nearest: not cut in the middle, for the same reason.)
                let out = fps * 0.8;
                let from = if plays { "" } else { ",select='gte(n,4)+lt(t,0.5)'" };
                format!(
                    "setpts='st(0,if(gt(N,0)*lt(abs(T*{fps:.9}-1.07-ld(0)),0.75),ld(0)+1,round(T*{fps:.9}-0.07)));ld(0)/({fps:.9}*TB)',\
                     fps={fps:.9},select='if(eq(ld(0),1),1,if(eq(mod(round(t*{fps:.9}),5),0),st(0,1),0))',{put},decimate,\
                     setpts='if(eq(N,0),st(0,4*floor((T*{out:.9}+0.3)/4)),0);(ld(0)+N)/({out:.9}*TB)'{from}"
                )
            }
        }
    };
    let format = match kind {
        _ if format.is_empty() => String::new(),
        // (fieldmatch knows 8 bits only, and no packed ones)
        Kind::Film { .. } => format!("yuv{}p", colours(format)),
        _ => format.into(),
    };
    if format.is_empty() { format!("@ahcomb:lavfi=[{graph}]") } else { format!("@ahcombin:format=fmt={format},@ahcomb:lavfi=[{graph}]") }
}

/// How many colour samples a format has: never fewer than that, above all not
/// in height, where they belong to one field or the other.
fn colours(format: &str) -> &'static str {
    let is = |all: &[&str]| all.iter().any(|x| format.contains(x));
    if is(&["444", "440", "rgb", "bgr", "gbr", "p41", "nv24", "nv42", "vuy", "ayuv", "xv3"]) {
        "444"
    } else if is(&["422", "411", "uyvy", "yuyv", "p21", "nv16", "nv61", "nv20", "y21"]) {
        "422"
    } else {
        "420"
    }
}

impl Kind {
    /// Pictures shown for each frame of the file.
    pub fn pictures(self) -> f64 {
        match self {
            Kind::Television(_) => 2.0,
            Kind::Film { beat: true, .. } => 0.8,
            _ => 1.0,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn in_mpvs_words() {
        assert_eq!(mpv(Kind::Whole, 25.0, "yuv420p", false), "");
        assert_eq!(mpv(Kind::Television(First::Bottom), 25.0, "", false), "@ahcomb:lavfi=[bwdif=mode=send_field:parity=bff:deint=all]");
        let film = |beat, format, plays| mpv(Kind::Film { first: First::Top, beat }, 30000.0 / 1001.0, format, plays);
        assert_eq!(film(false, "yuv420p10le", false), "@ahcombin:format=fmt=yuv420p,@ahcomb:lavfi=[fieldmatch=order=tff,bwdif=mode=send_frame:parity=tff:deint=interlaced]");
        for (from, to) in [("yuv422p", "yuv422p"), ("uyvy422", "yuv422p"), ("yuv420p", "yuv420p"), ("nv12", "yuv420p"), ("yuv444p10", "yuv444p"), ("yuv411p", "yuv422p"), ("p010le", "yuv420p"), ("p210le", "yuv422p"), ("gbrp", "yuv444p"), ("yuyv422", "yuv422p"), ("yuv410p", "yuv420p"), ("gray", "yuv420p")] {
            assert!(film(false, from, false).contains(&format!("fmt={to},")), "{from}");
        }
        assert!(film(true, "", false).contains("decimate") && film(true, "", false).contains("gte(n,4)") && !film(true, "", true).contains("gte(n,4)"));
    }

    #[test]
    fn a_rate_as_it_is_meant() {
        let film = |fps| mpv(Kind::Film { first: First::Top, beat: true }, fps, "", false);
        assert_eq!(film(29.97), film(30000.0 / 1001.0));
        assert_eq!(film(29.97003), film(30000.0 / 1001.0));
        assert_eq!((exact(30.0), exact(29.5), exact(0.0)), (30.0, 29.5, 0.0));
    }

    #[test]
    fn the_rate_shown() {
        assert_eq!(Kind::Television(First::Top).pictures() * 25.0, 50.0);
        assert!((Kind::Film { first: First::Top, beat: true }.pictures() * 30000.0 / 1001.0 - 24000.0 / 1001.0).abs() < 1e-9);
    }
}
