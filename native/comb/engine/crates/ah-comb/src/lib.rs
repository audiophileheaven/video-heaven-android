// SPDX-License-Identifier: GPL-3.0-or-later
//! Comb lines: a frame of an interlaced video holds two moments, one in its
//! even lines (the top field), one in its odd lines (the bottom field). This
//! says whether a video is such a one, by its pictures and not by its marks:
//! many are saved with the lines in and marked as whole, and as many are marked
//! as interlaced and are whole. The rule, its thresholds and the numbers behind
//! them: docs/COMB-LINES.md.

#[cfg(feature = "capi")]
pub mod capi;
pub mod filters;
pub mod map;

/// Brightness only, one byte a pixel.
#[derive(Clone, Copy)]
pub struct Plane<'a> {
    pub data: &'a [u8],
    pub width: usize,
    pub height: usize,
    pub stride: usize,
    /// so many columns of the video are one already (1: none)
    pub columns: usize,
}

/// A picture made narrow: some columns are one (noise goes down, a comb line
/// stays what it is), every line stays.
#[derive(Clone, Default)]
pub struct Narrow {
    pub width: usize,
    pub height: usize,
    data: Vec<i16>,
}

impl Narrow {
    pub fn of(p: Plane) -> Narrow {
        let k = if p.columns > 1 {
            1
        } else if p.width > 1024 {
            4
        } else {
            2
        };
        let width = p.width / k;
        let mut data = vec![0i16; width * p.height];
        for y in 0..p.height {
            let (from, to) = (&p.data[y * p.stride..y * p.stride + width * k], &mut data[y * width..(y + 1) * width]);
            // (in eighths of a step of brightness)
            for (t, f) in to.iter_mut().zip(from.chunks_exact(k)) {
                *t = f.iter().map(|v| *v as i16).sum::<i16>() * (8 / k as i16);
            }
        }
        Narrow { width, height: p.height, data }
    }

    fn line(&self, y: usize) -> &[i16] {
        &self.data[y * self.width..(y + 1) * self.width]
    }
}

/// Fainter than this it is noise (eighths of a step).
const FAINT: i16 = 40;

/// The comb lines of the picture whose even lines are `top`'s and whose odd
/// ones are `bottom`'s: how far each line lies outside its two neighbours,
/// where that is so for three lines running (a fine line of the picture
/// itself stands alone).
pub fn combs(top: &Narrow, bottom: &Narrow) -> f64 {
    let (w, h) = (top.width, top.height);
    if h < 16 || w == 0 {
        return 0.0;
    }
    let line = |y: usize| if y % 2 == 0 { top.line(y) } else { bottom.line(y) };
    let mut out = [vec![0i16; w], vec![0i16; w], vec![0i16; w]];
    let far = |y: usize, to: &mut [i16]| {
        let (a, b, c) = (line(y - 1), line(y), line(y + 1));
        for x in 0..w {
            let (lo, hi) = (a[x].min(c[x]), a[x].max(c[x]));
            to[x] = (lo - b[x]).max(b[x] - hi).max(0);
        }
    };
    far(1, &mut out[1]);
    far(2, &mut out[2]);
    let mut sum = 0i64;
    for y in 2..h - 2 {
        out.rotate_left(1);
        let [_, _, last] = &mut out;
        far(y + 1, last);
        let mut row = 0i32;
        for x in 0..w {
            let m = out[0][x].min(out[1][x]).min(out[2][x]);
            row += if m > FAINT { m as i32 } else { 0 };
        }
        sum += row as i64;
    }
    // (steps of brightness a pixel, in thousandths)
    sum as f64 * 125.0 / (w * (h - 4)) as f64
}

/// Two pictures running: the comb lines of the first as it is, and with one
/// of its fields changed for the next picture's.
#[derive(Clone, Copy, Debug, Default)]
pub struct Seen {
    pub own: f64,
    /// the next one's top field with this one's bottom field
    pub top_next: f64,
    /// this one's top field with the next one's bottom field
    pub bottom_next: f64,
}

pub fn see(this: &Narrow, next: &Narrow) -> Seen {
    Seen { own: combs(this, this), top_next: combs(next, this), bottom_next: combs(this, next) }
}

/// Which field of a frame is the earlier moment.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum First {
    Top,
    Bottom,
}

/// What the pictures of a stretch of video are.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Kind {
    /// Every frame is one moment: nothing to do.
    Whole,
    /// Every field is a moment of its own.
    Television(First),
    /// The fields of whole pictures, side by side in the wrong frames: put
    /// together again nothing is lost. `beat`: 24 pictures were spread over 30
    /// frames (3:2), so one frame in five is there twice.
    Film { first: First, beat: bool },
}

/// How many pictures a look takes at least (an ordinary film: eight), and at
/// most when little moves.
pub const LOOK_LEAST: usize = 13;
pub const LOOK_MOST: usize = 48;
/// So many pairs of pictures have to say something.
const SAY: usize = 7;
/// Less than this (thousandths of a step of brightness a pixel) and nothing
/// moves enough to tell.
const MOVES: f64 = 60.0;

/// What one pair of pictures says.
#[derive(Clone, Copy, Debug, PartialEq)]
enum Says {
    Nothing,
    /// whole, and the next one is another moment
    Whole,
    /// whole, and shares a field with the next one (or the one before)
    Shares(First),
    /// comb lines, gone with a neighbour's field
    Mends(First),
    /// comb lines whatever is put together, fewer with one order than the other
    Apart(First),
}

/// A short stretch of a video, looked at picture by picture.
#[derive(Default)]
pub struct Look {
    last: Option<Narrow>,
    seen: Vec<Seen>,
}

impl Look {
    pub fn add(&mut self, p: Plane) {
        let now = Narrow::of(p);
        if let Some(b) = self.last.as_ref().filter(|b| (b.width, b.height) == (now.width, now.height)) {
            self.seen.push(see(b, &now));
        }
        self.last = Some(now);
    }

    pub fn seen(&self) -> &[Seen] {
        &self.seen
    }

    /// Enough was seen, or it is no use going on. (Seven whole ones running
    /// are enough for an ordinary film: a beat has two in five that are not.)
    pub fn enough(&self) -> bool {
        let n = self.seen.len() + 1;
        let said: Vec<Says> = says(&self.seen).into_iter().filter(|s| *s != Says::Nothing).collect();
        n >= LOOK_MOST || said.len() >= SAY && (n >= LOOK_LEAST || said.iter().all(|s| *s == Says::Whole))
    }

    pub fn judge(&self) -> Option<Kind> {
        judge(&self.seen)
    }
}

fn says(seen: &[Seen]) -> Vec<Says> {
    let mut before: Option<Seen> = None;
    seen.iter()
        .map(|s| {
            let (small, big) = (s.top_next.min(s.bottom_next), s.top_next.max(s.bottom_next));
            // (its bottom field and the next one's top: the top comes first)
            let first = if s.top_next < s.bottom_next { First::Top } else { First::Bottom };
            // the best of a neighbour's fields, before or after
            let (mut best, mut with) = (small, first);
            if let Some(b) = before {
                let (e, f) = if b.top_next < b.bottom_next { (b.top_next, First::Top) } else { (b.bottom_next, First::Bottom) };
                if e < best {
                    (best, with) = (e, f);
                }
            }
            before = Some(*s);
            if s.own > MOVES && best < 0.3 * s.own {
                return Says::Mends(with);
            }
            if big < MOVES || big < 1.1 * s.own {
                return Says::Nothing;
            }
            if small > 0.9 * big {
                return if s.own < 0.35 * small { Says::Whole } else { Says::Nothing };
            }
            if s.own < 0.08 * big && small < 0.15 * big {
                return Says::Shares(first);
            }
            if small < 0.8 * big && s.own > 0.08 * big { Says::Apart(first) } else { Says::Nothing }
        })
        .collect()
}

/// None: it can't be told from these.
pub fn judge(seen: &[Seen]) -> Option<Kind> {
    let said = says(seen);
    let count = |f: &dyn Fn(&Says) -> bool| said.iter().filter(|s| f(s)).count() as f64;
    let all = count(&|s| *s != Says::Nothing);
    if all < SAY as f64 {
        return None;
    }
    let whole = count(&|s| *s == Says::Whole);
    let apart = count(&|s| matches!(s, Says::Apart(_)));
    let mends = count(&|s| matches!(s, Says::Mends(_)));
    let shares = count(&|s| matches!(s, Says::Shares(_)));
    let order = |f: &dyn Fn(&Says) -> Option<First>| {
        let top = said.iter().filter(|s| f(s) == Some(First::Top)).count();
        let bottom = said.iter().filter(|s| f(s) == Some(First::Bottom)).count();
        (top.max(bottom) as f64 >= 0.75 * (top + bottom) as f64).then_some(if top >= bottom { First::Top } else { First::Bottom })
    };
    if whole >= 0.85 * all && mends + apart < 2.0 {
        return Some(Kind::Whole);
    }
    if apart >= 0.6 * all {
        return order(&|s| if let Says::Apart(f) = s { Some(*f) } else { None }).map(Kind::Television);
    }
    if mends >= 2.0 && mends + shares >= 0.5 * all && apart <= 0.25 * all {
        let first = order(&|s| match s {
            Says::Mends(f) | Says::Shares(f) => Some(*f),
            _ => None,
        })?;
        return Some(Kind::Film { first, beat: beat(&said) });
    }
    None
}

/// Two frames in five have comb lines, always the same two.
fn beat(said: &[Says]) -> bool {
    let (mut right, mut wrong) = ([0usize; 5], [0usize; 5]);
    for (i, s) in said.iter().enumerate() {
        for k in 0..5 {
            // (the two with comb lines come at k and k + 1)
            let combed = (i + 5 - k) % 5 < 2;
            match s {
                Says::Mends(_) if combed => right[k] += 1,
                Says::Mends(_) => wrong[k] += 1,
                Says::Whole | Says::Shares(_) if combed => wrong[k] += 1,
                Says::Whole | Says::Shares(_) => right[k] += 1,
                _ => {}
            }
        }
    }
    (0..5).any(|k| right[k] >= 5 && wrong[k] * 5 <= right[k])
}

#[cfg(test)]
mod tests {
    use super::*;

    /// A bright bar that moves `by` columns a moment, on a soft ground.
    fn moment(t: usize, by: usize) -> Vec<u8> {
        let (w, h) = (256, 96);
        (0..w * h).map(|i| if (i % w + w - t * by % w) % w < 60 { 200 } else { 60 }).collect()
    }

    /// Frames of two fields: `of(n)` gives the moments of the even and the odd lines.
    fn look(n: usize, by: usize, of: impl Fn(usize) -> (usize, usize)) -> Look {
        let mut l = Look::default();
        for i in 0..n {
            let (a, b) = (moment(of(i).0, by), moment(of(i).1, by));
            let d: Vec<u8> = (0..a.len()).map(|p| if p / 256 % 2 == 0 { a[p] } else { b[p] }).collect();
            l.add(Plane { data: &d, width: 256, height: 96, stride: 256, columns: 1 });
        }
        l
    }

    #[test]
    fn each_kind_is_known() {
        assert_eq!(look(14, 6, |i| (i, i)).judge(), Some(Kind::Whole));
        assert_eq!(look(14, 6, |i| (2 * i, 2 * i + 1)).judge(), Some(Kind::Television(First::Top)));
        assert_eq!(look(14, 6, |i| (2 * i + 1, 2 * i)).judge(), Some(Kind::Television(First::Bottom)));
        // whole pictures, their fields one frame apart
        assert_eq!(look(14, 6, |i| (i, i + 1)).judge(), Some(Kind::Film { first: First::Top, beat: false }));
        // 3:2, a a / a b / b c / c c / d d, from every place in it
        for from in 0..5 {
            let of = |i: usize| {
                let (c, k) = ((i + from) / 5 * 4, (i + from) % 5);
                [(c, c), (c, c + 1), (c + 1, c + 2), (c + 2, c + 2), (c + 3, c + 3)][k]
            };
            assert_eq!(look(14, 6, of).judge(), Some(Kind::Film { first: First::Top, beat: true }), "{from}");
            assert_eq!(look(14, 6, |i| (of(i).1, of(i).0)).judge(), Some(Kind::Film { first: First::Bottom, beat: true }), "{from}");
        }
    }

    #[test]
    fn a_picture_that_stands_says_nothing() {
        let l = look(LOOK_MOST, 0, |i| (2 * i, 2 * i + 1));
        assert!(l.enough() && l.judge().is_none());
    }
}
