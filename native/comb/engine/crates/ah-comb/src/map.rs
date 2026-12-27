// SPDX-License-Identifier: GPL-3.0-or-later
//! What a whole video is, from short looks at it: first where it begins to
//! play, then evenly over its length, then closer and closer wherever one
//! kind turns into another.

use crate::{First, Kind};

/// How far apart the even looks are, and how many there are at least and at
/// most.
const APART: f64 = 30.0;
const LEAST: usize = 5;
const MOST: usize = 60;
/// A change of kind is known this closely (a look itself takes half a
/// second).
const CLOSE: f64 = 0.6;
/// All looks together.
const ALL: usize = 160;
/// A stretch shorter than this between two of one kind is not worth two
/// changes.
const SHORT: f64 = 3.0;

#[derive(Clone, Copy, Debug)]
pub struct Spot {
    pub from: f64,
    pub to: f64,
    /// None: nothing moved, or it could not be told
    pub kind: Option<Kind>,
}

#[derive(Clone, Copy, Debug, PartialEq)]
pub enum Next {
    /// at the nearest picture that can be read by itself
    Near(f64),
    /// from this very moment on
    At(f64),
}

#[derive(Clone, Debug, Default)]
pub struct Map {
    long: f64,
    start: f64,
    /// in the order of the video
    spots: Vec<Spot>,
    asked: Vec<f64>,
    /// the file says that its pictures are woven, and which field is first
    marked: Option<First>,
}

fn weight(k: Kind) -> u8 {
    match k {
        Kind::Whole => 0,
        Kind::Film { .. } => 1,
        Kind::Television(_) => 2,
    }
}

impl Map {
    pub fn new(long: f64, start: f64) -> Map {
        Map { long: long.max(0.0), start: start.clamp(0.0, long.max(0.0)), ..Default::default() }
    }

    pub fn mark(&mut self, first: First) {
        self.marked.get_or_insert(first);
    }

    pub fn marked(&self) -> Option<First> {
        self.marked
    }

    pub fn spots(&self) -> &[Spot] {
        &self.spots
    }

    pub fn add(&mut self, s: Spot) {
        let i = self.spots.partition_point(|o| o.from < s.from);
        self.spots.insert(i, s);
    }

    /// Where to look next (None: it is known well enough). Each place is
    /// asked for once.
    pub fn next(&mut self) -> Option<Next> {
        let n = self.pick()?;
        let (Next::Near(t) | Next::At(t)) = n;
        self.asked.push(t);
        Some(n)
    }

    fn pick(&self) -> Option<Next> {
        let new = |t: f64| self.asked.iter().all(|a| (a - t).abs() > 0.05);
        if self.asked.len() >= ALL {
            return None;
        }
        // where it begins to play, and soon after while that said nothing
        let known = self.spots.iter().any(|s| s.kind.is_some());
        for (i, d) in [0.0, 2.0, 5.0, 12.0].into_iter().enumerate() {
            let t = self.start + d;
            if (i == 0 || !known && t < self.long - 1.0) && new(t) {
                return Some(Next::At(t));
            }
        }
        // evenly, coarse to fine: the middle, the quarters, ...
        let n = ((self.long / APART).ceil() as usize).clamp(LEAST, MOST);
        if self.long > 2.0 {
            let mut order: Vec<usize> = (0..n).collect();
            let bits = usize::BITS - n.leading_zeros();
            order.sort_by_key(|i| i.reverse_bits() >> (usize::BITS - bits));
            for i in order {
                // (a little off the even place: what comes back every second or
                // half second would be met at the same point each time)
                let t = self.long * (i as f64 + 0.5) / n as f64 + (i as f64 * 0.618).fract() * 0.9_f64.min(self.long / (4 * n) as f64);
                if new(t) {
                    return Some(Next::Near(t));
                }
            }
        }
        // between two kinds: the middle of the widest gap (not in one that
        // changes all the time)
        if self.runs().len() > self.restless() {
            return None;
        }
        let told: Vec<usize> = (0..self.spots.len()).filter(|i| self.spots[*i].kind.is_some()).collect();
        for w in told.windows(2) {
            let (a, b) = (w[0], w[1]);
            if self.spots[a].kind.map(weight) == self.spots[b].kind.map(weight) {
                continue;
            }
            let gaps = (a..b).map(|i| (self.spots[i].to, self.spots[i + 1].from));
            if let Some((f, t)) = gaps.filter(|(f, t)| t - f > CLOSE && new((f + t) / 2.0)).max_by(|x, y| (x.1 - x.0).total_cmp(&(y.1 - y.0))) {
                return Some(Next::At((f + t) / 2.0));
            }
        }
        // a stretch among others that rests on a few looks: is it so all along?
        let runs = self.runs();
        if runs.len() > 1 {
            for i in (0..runs.len()).filter(|i| runs[*i].3 < 7) {
                let (a, b) = (if i == 0 { 0.0 } else { runs[i - 1].1 }, runs.get(i + 1).map_or(self.long, |r| r.0));
                for part in [0.37, 0.71, 0.19, 0.53, 0.87, 0.28, 0.62] {
                    let t = a + part * (b - a);
                    if b - a > 6.0 && self.spots.iter().all(|s| t < s.from - 0.6 || t > s.to + 0.1) && new(t) {
                        return Some(Next::Near(t));
                    }
                }
            }
        }
        None
    }

    /// So many stretches are too many for a video that was put together of a
    /// few kinds.
    fn restless(&self) -> usize {
        6 + (self.long / 120.0) as usize
    }

    /// Neighbours of one kind together: (from, until, kind, looks, of them with
    /// a beat).
    fn runs(&self) -> Vec<(f64, f64, u8, usize, usize)> {
        let mut runs: Vec<(f64, f64, u8, usize, usize)> = Vec::new();
        for (s, k) in self.spots.iter().filter_map(|s| s.kind.map(|k| (s, k))) {
            let with = matches!(k, Kind::Film { beat: true, .. }) as usize;
            match runs.last_mut() {
                Some(r) if r.2 == weight(k) => (r.1, r.3, r.4) = (s.to, r.3 + 1, r.4 + with),
                _ => runs.push((s.from, s.to, weight(k), 1, with)),
            }
        }
        runs
    }

    /// From when on the video is what (the first from the beginning on).
    pub fn parts(&self) -> Vec<(f64, Kind)> {
        let told: Vec<(Spot, Kind)> = self.spots.iter().filter_map(|s| s.kind.map(|k| (*s, k))).collect();
        if told.is_empty() {
            return vec![(0.0, self.marked.map_or(Kind::Whole, Kind::Television))];
        }
        // one video has one order of its fields
        let firsts = |f: First| told.iter().filter(|(_, k)| matches!(k, Kind::Television(x) | Kind::Film { first: x, .. } if *x == f)).count();
        let first = if firsts(First::Top) >= firsts(First::Bottom) { First::Top } else { First::Bottom };
        let mut runs = self.runs();
        // film without a beat beside whole frames, and nothing else: all of it
        // as film. Whole frames stay what they are, and the lines cannot come
        // through at a place where nobody looked
        let looks = |f: &dyn Fn(Kind) -> bool| told.iter().filter(|(_, k)| f(*k)).count();
        let apart = looks(&|k| matches!(k, Kind::Film { beat: false, .. }));
        if apart > 1 && apart * 4 >= told.len() && apart + looks(&|k| k == Kind::Whole) == told.len() {
            return vec![(0.0, Kind::Film { first, beat: false })];
        }
        let join = |runs: &mut Vec<(f64, f64, u8, usize, usize)>, short: f64| {
            // the shortest first; it goes to what is around it
            loop {
                let inner = (1..runs.len().saturating_sub(1)).filter(|i| runs[i - 1].2 == runs[i + 1].2);
                let Some(i) = inner.min_by(|a, b| (runs[*a].1 - runs[*a].0).total_cmp(&(runs[*b].1 - runs[*b].0))) else { break };
                // (how long it can be at most)
                if runs[i + 1].0 - runs[i - 1].1 >= short {
                    break;
                }
                let b = runs.remove(i + 1);
                runs.remove(i);
                let a = &mut runs[i - 1];
                (a.1, a.3, a.4) = (b.1, a.3 + b.3, a.4 + b.4);
            }
        };
        let restless = runs.len() > self.restless();
        join(&mut runs, SHORT);
        // it changes all the time: what takes the lines out of every kind of
        // it, all along
        if restless {
            let of = |k: u8| runs.iter().filter(|r| r.2 == k).map(|r| r.3).sum::<usize>() as f64 / told.len() as f64;
            if of(2) >= 0.1 {
                return vec![(0.0, Kind::Television(first))];
            }
            join(&mut runs, 30.0);
        }
        let mut parts: Vec<(f64, Kind)> = Vec::new();
        for (i, r) in runs.iter().enumerate() {
            let kind = match r.2 {
                0 => Kind::Whole,
                1 => Kind::Film { first, beat: r.4 * 2 >= r.3 },
                _ => Kind::Television(first),
            };
            // (the gap between two goes to the one that leaves no lines)
            let from = if i == 0 { 0.0 } else if r.2 > runs[i - 1].2 { runs[i - 1].1 } else { r.0 };
            parts.push((from, kind));
        }
        parts
    }
}

/// The kind at a time.
pub fn at(parts: &[(f64, Kind)], t: f64) -> Kind {
    parts.iter().rev().find(|p| p.0 <= t).or(parts.first()).map_or(Kind::Whole, |p| p.1)
}

#[cfg(test)]
mod tests {
    use super::*;

    const TV: Kind = Kind::Television(First::Top);
    const FILM: Kind = Kind::Film { first: First::Top, beat: true };

    /// Looks as the player does, at a video that is known.
    fn read(long: f64, start: f64, is: impl Fn(f64) -> Option<Kind>) -> (Map, usize) {
        let mut m = Map::new(long, start);
        let mut n = 0;
        while let Some(w) = m.next() {
            let (Next::Near(t) | Next::At(t)) = w;
            // (a look across a change says nothing)
            let (a, b) = (is(t), is(t + 0.45));
            m.add(Spot { from: t, to: t + 0.45, kind: if a == b { a } else { None } });
            n += 1;
            assert!(n <= ALL);
        }
        (m, n)
    }

    #[test]
    fn an_ordinary_film_costs_a_few_looks() {
        for (long, looks) in [(240.0, 9), (7200.0, 61), (10.0, 6), (0.0, 1)] {
            let (m, n) = read(long, 0.0, |_| Some(Kind::Whole));
            assert_eq!((m.parts(), n), (vec![(0.0, Kind::Whole)], looks), "{long}");
        }
        // nothing moves in it at all
        assert_eq!(read(240.0, 0.0, |_| None).0.parts(), [(0.0, Kind::Whole)]);
    }

    #[test]
    fn a_change_is_found_closely() {
        let (m, n) = read(300.0, 100.0, |t| Some(if t < 77.3 { FILM } else if t < 201.9 { TV } else { Kind::Whole }));
        let p = m.parts();
        assert_eq!(p.iter().map(|p| p.1).collect::<Vec<_>>(), [FILM, TV, Kind::Whole]);
        // television holds the doubtful half second on both sides
        assert!((76.2..=77.3).contains(&p[1].0) && (201.9..=203.0).contains(&p[2].0), "{p:?}");
        assert!(n < 50, "{n}");
        assert_eq!((at(&p, 0.0), at(&p, 100.0), at(&p, 299.0)), (FILM, TV, Kind::Whole));
    }

    #[test]
    fn a_moment_is_no_change() {
        let (m, _) = read(100.0, 0.0, |t| Some(if (50.0..52.0).contains(&t) { Kind::Whole } else { TV }));
        assert_eq!(m.parts(), [(0.0, TV)]);
    }

    #[test]
    fn one_that_changes_all_the_time_is_television() {
        let (m, _) = read(400.0, 0.0, |t| Some([FILM, TV, Kind::Whole][(t / 9.0) as usize % 3]));
        assert_eq!(m.parts(), [(0.0, TV)]);
    }

    #[test]
    fn twenty_four_in_twenty_five() {
        // half of each second whole, half with its fields one apart: a look
        // of half a second sees seven whole ones first, or some of both, or
        // enough that mends
        for long in [95.0, 180.0, 247.0, 1300.0, 3000.0, 5400.0] {
            let apart = Kind::Film { first: First::Top, beat: false };
            let mut m = Map::new(long, 0.0);
            while let Some(Next::Near(t) | Next::At(t)) = m.next() {
                let kind = if t.fract() < 0.2 { Some(Kind::Whole) } else { (t.fract() > 0.55).then_some(apart) };
                m.add(Spot { from: t, to: t + 0.3, kind });
            }
            assert_eq!(m.parts(), [(0.0, apart)], "{long}");
        }
    }

    #[test]
    fn the_mark_counts_while_the_picture_says_nothing() {
        let mut m = Map::new(100.0, 0.0);
        assert_eq!(m.parts(), [(0.0, Kind::Whole)]);
        m.mark(First::Bottom);
        assert_eq!(m.parts(), [(0.0, Kind::Television(First::Bottom))]);
        m.add(Spot { from: 1.0, to: 1.5, kind: Some(Kind::Whole) });
        assert_eq!(m.parts(), [(0.0, Kind::Whole)]);
    }
}
