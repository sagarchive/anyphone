// crates/core/src/clip.rs
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
//! Clipboard rules, free of any operating-system call.
//!
//! Neither system says *who* changed the clipboard, so writing a received item looks exactly like
//! the user copying it. Without a rule for that, two devices bounce the same item forever.

use crate::state::MAX_MESSAGE;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
#[repr(u8)]
pub enum Format {
    Text = 0,
    Png = 1,
    Jpeg = 2,
}

impl Format {
    pub fn from_u8(v: u8) -> Option<Self> {
        [Self::Text, Self::Png, Self::Jpeg].into_iter().find(|f| *f as u8 == v)
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Clip {
    pub format: Format,
    pub data: Vec<u8>,
}

const HEADER: usize = 17;

/// Up to 0.5.0 copies were counted from zero after every start, now they carry the time. No time
/// is this small, so a smaller number is such a count.
const COUNTED: u64 = 1 << 40;

/// Later stamp wins; the device number settles two copies made at the same moment, so both sides
/// always end with the same content.
#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord, Default)]
struct Stamp {
    /// Milliseconds since 1970, but always later than any stamp seen: clocks differ a little.
    clock: u64,
    device: u64,
}

pub struct ClipSync {
    device: u64,
    latest: Stamp,
    content: Option<blake3::Hash>,
}

fn hash(clip: &Clip) -> blake3::Hash {
    let mut h = blake3::Hasher::new();
    h.update(&[clip.format as u8]).update(&clip.data);
    h.finalize()
}

impl ClipSync {
    pub fn new(device: u64) -> Self {
        Self { device, latest: Stamp::default(), content: None }
    }

    /// The local clipboard changed. Returns what to send, or `None` when there is nothing new.
    /// `concealed`: marked secret by the app that wrote it, such as a password manager.
    /// `now`: milliseconds since 1970. A device that just started then never seems to be behind.
    pub fn on_local(&mut self, clip: &Clip, concealed: bool, now: u64) -> Option<Vec<u8>> {
        let content = hash(clip);
        if concealed || clip.data.is_empty() || self.content == Some(content) {
            return None;
        }
        if clip.data.len() + HEADER > MAX_MESSAGE {
            return None;
        }
        self.latest = Stamp { clock: now.max(self.latest.clock + 1), device: self.device };
        self.content = Some(content);
        let mut out = Vec::with_capacity(HEADER + clip.data.len());
        out.push(clip.format as u8);
        out.extend_from_slice(&self.latest.clock.to_le_bytes());
        out.extend_from_slice(&self.latest.device.to_le_bytes());
        out.extend_from_slice(&clip.data);
        Some(out)
    }

    /// A clip arrived. Returns it if it should replace the local clipboard.
    pub fn on_remote(&mut self, message: &[u8]) -> Option<Clip> {
        let (header, data) = message.split_first_chunk::<HEADER>()?;
        let word = |i: usize| header[i..i + 8].try_into().map(u64::from_le_bytes).ok();
        let mut stamp = Stamp { clock: word(1)?, device: word(9)? };
        let clip = Clip { format: Format::from_u8(header[0])?, data: data.to_vec() };
        if clip.format == Format::Text && std::str::from_utf8(&clip.data).is_err() {
            return None;
        }
        // It started again and has not heard of our copies: what is copied there now is the newest.
        if stamp.clock < COUNTED {
            stamp.clock = self.latest.clock + 1;
        }
        // A clock near the end of its range would win every future comparison.
        if stamp <= self.latest || stamp.clock > u64::MAX / 2 {
            return None;
        }
        self.latest = stamp;
        let content = hash(&clip);
        (self.content.replace(content) != Some(content)).then_some(clip)
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;

    const NOW: u64 = 1_790_000_000_000;

    fn text(s: &str) -> Clip {
        Clip { format: Format::Text, data: s.as_bytes().to_vec() }
    }

    #[test]
    fn a_received_clip_is_not_echoed_back() {
        let (mut mac, mut phone) = (ClipSync::new(1), ClipSync::new(2));
        let m = mac.on_local(&text("hi"), false, NOW).unwrap();
        let got = phone.on_remote(&m).unwrap();
        assert_eq!(got, text("hi"));
        // Writing it to the phone's clipboard fires the phone's change event.
        assert_eq!(phone.on_local(&got, false, NOW), None);
    }

    #[test]
    fn simultaneous_copies_converge() {
        let (mut mac, mut phone) = (ClipSync::new(1), ClipSync::new(2));
        let from_mac = mac.on_local(&text("mac"), false, NOW).unwrap();
        let from_phone = phone.on_local(&text("phone"), false, NOW).unwrap();
        assert_eq!(mac.on_remote(&from_phone), Some(text("phone")));
        assert_eq!(phone.on_remote(&from_mac), None);
    }

    #[test]
    fn copying_the_same_text_again_later_still_works() {
        let (mut mac, mut phone) = (ClipSync::new(1), ClipSync::new(2));
        for s in ["a", "b", "a"] {
            let m = mac.on_local(&text(s), false, NOW).unwrap();
            assert_eq!(phone.on_remote(&m), Some(text(s)));
        }
    }

    #[test]
    fn secrets_and_junk_go_nowhere() {
        let mut c = ClipSync::new(1);
        assert_eq!(c.on_local(&text("hunter2"), true, NOW), None);
        assert_eq!(c.on_local(&text(""), false, NOW), None);
        assert_eq!(c.on_remote(b"short"), None);
        let mut poison = vec![0u8];
        poison.extend_from_slice(&u64::MAX.to_le_bytes());
        poison.extend_from_slice(&[0; 8]);
        assert_eq!(c.on_remote(&poison), None);
        let mut bad_text = vec![0u8, 9, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0];
        bad_text.push(0xff);
        assert_eq!(c.on_remote(&bad_text), None);
    }

    #[test]
    fn a_restarted_device_is_heard_at_once() {
        let (mut mac, mut phone) = (ClipSync::new(1), ClipSync::new(2));
        for i in 0..50 {
            let m = mac.on_local(&text(&i.to_string()), false, NOW + i).unwrap();
            phone.on_remote(&m).unwrap();
        }
        let mut phone = ClipSync::new(2);
        let m = phone.on_local(&text("after"), false, NOW + 60).unwrap();
        assert_eq!(mac.on_remote(&m), Some(text("after")));
        // The other way round, too.
        let mut mac = ClipSync::new(1);
        let m = mac.on_local(&text("again"), false, NOW + 61).unwrap();
        assert_eq!(phone.on_remote(&m), Some(text("again")));
    }

    #[test]
    fn a_phone_that_still_counts_is_heard() {
        let mut mac = ClipSync::new(1);
        mac.on_local(&text("mac"), false, NOW).unwrap();
        for (count, words) in [(1u64, "one"), (2, "two")] {
            let mut m = vec![0u8];
            m.extend_from_slice(&count.to_le_bytes());
            m.extend_from_slice(&2u64.to_le_bytes());
            m.extend_from_slice(words.as_bytes());
            assert_eq!(mac.on_remote(&m), Some(text(words)));
        }
    }
}
