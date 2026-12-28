// crates/core/src/stream.rs
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
//! Live video and sound. Unlike messages, a late picture is worthless, so nothing here is ever
//! sent twice, and when the link cannot keep up, old pictures are dropped instead of queued.

use std::collections::{BTreeMap, VecDeque};
use std::sync::Arc;

use crate::wire::MAX_BODY;

/// Largest single picture. A complete 4K picture is well below this.
pub const MAX_UNIT: usize = 8 * 1024 * 1024;
/// Pictures that may wait before the link counts as too slow. At 60 a second this is 50 ms.
const MAX_WAITING: usize = 3;
/// Sound comes in 10 to 20 ms pieces. A Mac's radio is away from the Wi-Fi for up to 130 ms at a time,
/// and the receiver takes out what it does not need, so wait for that rather than leave a hole.
const MAX_SOUND: usize = 20;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
#[repr(u8)]
pub enum UnitKind {
    /// A picture that builds on the one before it.
    Delta = 0,
    /// A picture that stands on its own.
    Key = 1,
    Sound = 2,
    /// Decoder settings. Never dropped.
    Setup = 3,
}

impl UnitKind {
    pub fn from_u8(v: u8) -> Option<Self> {
        [Self::Delta, Self::Key, Self::Sound, Self::Setup].into_iter().find(|k| *k as u8 == v)
    }
}

struct Unit {
    stream: u32,
    kind: UnitKind,
    data: Arc<[u8]>,
}

pub struct Piece {
    pub stream: u32,
    pub kind: UnitKind,
    pub first: bool,
    pub last: bool,
    pub from: usize,
    pub to: usize,
    pub data: Arc<[u8]>,
}

#[derive(Default)]
pub struct StreamsOut {
    queue: VecDeque<Unit>,
    /// Bytes of the front unit already sent.
    offset: usize,
    /// Streams whose decoder lost the thread: deltas are useless until the next key picture.
    broken: BTreeMap<u32, bool>,
}

impl StreamsOut {
    /// Returns true when the encoder must produce a key picture now.
    pub fn push(&mut self, stream: u32, kind: UnitKind, data: Arc<[u8]>) -> bool {
        if data.is_empty() || data.len() > MAX_UNIT {
            return false;
        }
        let broken = self.broken.entry(stream).or_default();
        match kind {
            UnitKind::Delta if *broken => return false,
            UnitKind::Key => {
                *broken = false;
                self.drop_waiting(stream, &[UnitKind::Delta, UnitKind::Key]);
            }
            UnitKind::Delta if self.waiting(stream, UnitKind::Sound, false) >= MAX_WAITING => {
                self.broken.insert(stream, true);
                self.drop_waiting(stream, &[UnitKind::Delta, UnitKind::Key]);
                return true;
            }
            UnitKind::Sound if self.waiting(stream, UnitKind::Sound, true) >= MAX_SOUND => {
                // The oldest only: dropping all of them at once would be heard as a lost word.
                let started = usize::from(self.offset > 0);
                let sound = |u: &Unit| u.stream == stream && u.kind == UnitKind::Sound;
                if let Some(i) = self.queue.iter().skip(started).position(sound) {
                    self.queue.remove(started + i);
                }
            }
            _ => {}
        }
        self.queue.push_back(Unit { stream, kind, data });
        false
    }

    /// Whole units of `stream` not started yet, of `kind` or of any other kind.
    fn waiting(&self, stream: u32, kind: UnitKind, same: bool) -> usize {
        self.unsent().filter(|u| u.stream == stream && (u.kind == kind) == same).count()
    }

    fn unsent(&self) -> impl Iterator<Item = &Unit> {
        self.queue.iter().skip(usize::from(self.offset > 0))
    }

    fn drop_waiting(&mut self, stream: u32, kinds: &[UnitKind]) {
        let mut started = self.offset > 0;
        // A half-sent unit must be finished, or the other side cannot tell where the next begins.
        self.queue.retain(|u| {
            std::mem::take(&mut started) || u.stream != stream || !kinds.contains(&u.kind)
        });
    }

    pub fn stop(&mut self, stream: u32) {
        self.broken.remove(&stream);
        let mut started = self.offset > 0;
        self.queue.retain(|u| std::mem::take(&mut started) || u.stream != stream);
    }

    /// After a reconnect nothing queued makes sense any more. Returns the streams to restart.
    pub fn reset(&mut self) -> Vec<u32> {
        self.queue.clear();
        self.offset = 0;
        self.broken.values_mut().for_each(|b| *b = true);
        self.broken.keys().copied().collect()
    }

    pub fn is_empty(&self) -> bool {
        self.queue.is_empty()
    }

    pub fn next_piece(&mut self) -> Option<Piece> {
        let u = self.queue.front()?;
        let (from, to) = (self.offset, (self.offset + MAX_BODY).min(u.data.len()));
        let (first, last) = (from == 0, to == u.data.len());
        let piece =
            Piece { stream: u.stream, kind: u.kind, first, last, from, to, data: u.data.clone() };
        if last {
            self.queue.pop_front();
            self.offset = 0;
        } else {
            self.offset = to;
        }
        Some(piece)
    }
}

/// Reassembles units. Pieces of one unit are never mixed with those of another.
#[derive(Default)]
pub struct StreamsIn {
    partial: Vec<u8>,
}

#[derive(Debug, PartialEq, Eq)]
pub struct Received {
    pub stream: u32,
    pub kind: UnitKind,
    pub data: Vec<u8>,
}

impl StreamsIn {
    pub fn reset(&mut self) {
        self.partial.clear();
    }

    /// `None`: the peer broke the rules above. `Some(None)`: more pieces are needed.
    pub fn add(
        &mut self,
        stream: u32,
        kind: UnitKind,
        first: bool,
        last: bool,
        body: &[u8],
    ) -> Option<Option<Received>> {
        if first != self.partial.is_empty() || self.partial.len() + body.len() > MAX_UNIT {
            return None;
        }
        self.partial.extend_from_slice(body);
        let done = || Received { stream, kind, data: std::mem::take(&mut self.partial) };
        Some(last.then(done))
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;

    fn unit(n: usize) -> Arc<[u8]> {
        vec![7; n].into()
    }

    fn drain(out: &mut StreamsOut) -> Vec<Received> {
        let mut inn = StreamsIn::default();
        std::iter::from_fn(|| out.next_piece())
            .filter_map(|p| {
                inn.add(p.stream, p.kind, p.first, p.last, &p.data[p.from..p.to]).unwrap()
            })
            .collect()
    }

    #[test]
    fn units_are_split_and_rebuilt() {
        let mut out = StreamsOut::default();
        assert!(!out.push(1, UnitKind::Key, unit(100_000)));
        assert!(!out.push(2, UnitKind::Sound, unit(5)));
        let got = drain(&mut out);
        assert_eq!((got.len(), got[0].data.len(), got[1].stream), (2, 100_000, 2));
    }

    #[test]
    fn a_slow_link_drops_pictures_then_recovers_with_a_key_picture() {
        let mut out = StreamsOut::default();
        out.push(1, UnitKind::Key, unit(50_000));
        assert!(out.next_piece().unwrap().first);
        let asked = (0..10).filter(|_| out.push(1, UnitKind::Delta, unit(10))).count();
        assert_eq!(asked, 1, "one request for a key picture, not one per lost picture");
        let rest: Vec<_> =
            std::iter::from_fn(|| out.next_piece()).map(|p| (p.from, p.last)).collect();
        assert_eq!(
            rest,
            [(16384, false), (32768, false), (49152, true)],
            "finish the started unit"
        );
        assert!(!out.push(1, UnitKind::Delta, unit(10)));
        out.push(1, UnitKind::Key, unit(20));
        out.push(1, UnitKind::Delta, unit(10));
        assert_eq!(drain(&mut out).len(), 2);
    }

    #[test]
    fn a_new_key_picture_replaces_what_is_still_waiting_but_not_settings_or_sound() {
        let mut out = StreamsOut::default();
        out.push(1, UnitKind::Setup, unit(1));
        out.push(1, UnitKind::Key, unit(2));
        out.push(1, UnitKind::Delta, unit(3));
        out.push(1, UnitKind::Sound, unit(4));
        out.push(1, UnitKind::Key, unit(5));
        let kinds: Vec<_> = drain(&mut out).iter().map(|r| (r.kind, r.data.len())).collect();
        assert_eq!(kinds, [(UnitKind::Setup, 1), (UnitKind::Sound, 4), (UnitKind::Key, 5)]);
    }

    #[test]
    fn a_slow_link_drops_the_oldest_sound_piece_by_piece() {
        let mut out = StreamsOut::default();
        for n in 1..=MAX_SOUND + 2 {
            out.push(6, UnitKind::Sound, unit(n));
        }
        let left: Vec<_> = drain(&mut out).iter().map(|u| u.data.len()).collect();
        assert_eq!(left, (3..=MAX_SOUND + 2).collect::<Vec<_>>());
    }

    #[test]
    fn after_a_reconnect_every_stream_starts_over() {
        let mut out = StreamsOut::default();
        out.push(3, UnitKind::Key, unit(50_000));
        out.next_piece().unwrap();
        assert_eq!(out.reset(), [3]);
        assert!(out.is_empty() && !out.push(3, UnitKind::Delta, unit(1)) && out.is_empty());
        out.push(3, UnitKind::Key, unit(1));
        assert_eq!(drain(&mut out).len(), 1);
    }

    #[test]
    fn broken_input_is_refused() {
        let mut inn = StreamsIn::default();
        assert!(inn.add(1, UnitKind::Key, false, true, b"x").is_none());
        inn.add(1, UnitKind::Key, true, false, b"x").unwrap();
        assert!(inn.add(1, UnitKind::Key, true, true, b"x").is_none());
    }
}
