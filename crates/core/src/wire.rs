// crates/core/src/wire.rs
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
//! Plaintext frame layout. One frame per encrypted record, so a frame is also the unit of
//! preemption: an urgent message never waits behind more than one of these.

use crate::stream::UnitKind;

/// Largest body in one frame. 16 KiB is 0.2 ms of airtime at 75 MB/s, which bounds how long an
/// urgent message can wait for a bulk frame that has already been handed to the socket.
pub const MAX_BODY: usize = 16 * 1024;
/// Largest header any frame uses.
pub const MAX_HEADER: usize = 32;

/// Scheduling class, most urgent first.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
#[repr(u8)]
pub enum Class {
    /// Taps, keys, call answer/decline.
    Interactive = 0,
    /// Clipboard, notifications, SMS, file negotiation.
    Normal = 1,
}

impl Class {
    pub const COUNT: usize = 2;
    pub const ALL: [Class; Self::COUNT] = [Class::Interactive, Class::Normal];

    fn from_u8(v: u8) -> Option<Self> {
        Self::ALL.into_iter().find(|c| *c as u8 == v)
    }
}

#[derive(Debug, PartialEq, Eq)]
pub enum Frame<'a> {
    /// Piece of a reliable message. `kind` belongs to the application.
    Msg { class: Class, seq: u64, kind: u8, last: bool, body: &'a [u8] },
    /// Every message of `class` up to and including `seq` was delivered.
    Ack { class: Class, seq: u64 },
    /// File bytes at `offset`.
    Bulk { id: u64, offset: u64, body: &'a [u8] },
    /// Piece of a live picture or sound. `offset` counts all live bytes of this connection.
    Live { stream: u32, kind: UnitKind, first: bool, last: bool, offset: u64, body: &'a [u8] },
    /// `received`: reached the peer's process (drives the delay window).
    /// `consumed`: reached the peer's disk (drives flow control).
    BulkAck { id: u64, received: u64, consumed: u64 },
}

#[derive(Debug, PartialEq, Eq)]
pub struct Malformed;

const MSG: u8 = 0;
const ACK: u8 = 1;
const BULK: u8 = 2;
const BULK_ACK: u8 = 3;
const LIVE: u8 = 4;

/// `id` under which live bytes are acknowledged.
pub const LIVE_ID: u64 = u64::MAX;

struct Cursor<'a>(&'a [u8]);

impl<'a> Cursor<'a> {
    fn u8(&mut self) -> Result<u8, Malformed> {
        let (first, rest) = self.0.split_first().ok_or(Malformed)?;
        self.0 = rest;
        Ok(*first)
    }

    fn u32(&mut self) -> Result<u32, Malformed> {
        let (head, rest) = self.0.split_first_chunk::<4>().ok_or(Malformed)?;
        self.0 = rest;
        Ok(u32::from_le_bytes(*head))
    }

    fn u64(&mut self) -> Result<u64, Malformed> {
        let (head, rest) = self.0.split_first_chunk::<8>().ok_or(Malformed)?;
        self.0 = rest;
        Ok(u64::from_le_bytes(*head))
    }

    fn class(&mut self) -> Result<Class, Malformed> {
        Class::from_u8(self.u8()?).ok_or(Malformed)
    }

    fn end(&self) -> Result<(), Malformed> {
        if self.0.is_empty() {
            Ok(())
        } else {
            Err(Malformed)
        }
    }
}

impl<'a> Frame<'a> {
    /// Appends the encoded frame to `out`.
    pub fn encode(&self, out: &mut Vec<u8>) {
        match *self {
            Frame::Msg { class, seq, kind, last, body } => {
                out.extend_from_slice(&[MSG, class as u8, kind, u8::from(last)]);
                out.extend_from_slice(&seq.to_le_bytes());
                out.extend_from_slice(body);
            }
            Frame::Ack { class, seq } => {
                out.extend_from_slice(&[ACK, class as u8]);
                out.extend_from_slice(&seq.to_le_bytes());
            }
            Frame::Bulk { id, offset, body } => {
                out.push(BULK);
                out.extend_from_slice(&id.to_le_bytes());
                out.extend_from_slice(&offset.to_le_bytes());
                out.extend_from_slice(body);
            }
            Frame::Live { stream, kind, first, last, offset, body } => {
                out.extend_from_slice(&[LIVE, kind as u8, u8::from(first) | u8::from(last) << 1]);
                out.extend_from_slice(&stream.to_le_bytes());
                out.extend_from_slice(&offset.to_le_bytes());
                out.extend_from_slice(body);
            }
            Frame::BulkAck { id, received, consumed } => {
                out.push(BULK_ACK);
                for v in [id, received, consumed] {
                    out.extend_from_slice(&v.to_le_bytes());
                }
            }
        }
    }

    pub fn decode(buf: &'a [u8]) -> Result<Self, Malformed> {
        let mut c = Cursor(buf);
        match c.u8()? {
            MSG => {
                let class = c.class()?;
                let kind = c.u8()?;
                let last = match c.u8()? {
                    0 => false,
                    1 => true,
                    _ => return Err(Malformed),
                };
                let seq = c.u64()?;
                (c.0.len() <= MAX_BODY)
                    .then_some(Frame::Msg { class, seq, kind, last, body: c.0 })
                    .ok_or(Malformed)
            }
            ACK => {
                let frame = Frame::Ack { class: c.class()?, seq: c.u64()? };
                c.end().map(|()| frame)
            }
            BULK => {
                let (id, offset) = (c.u64()?, c.u64()?);
                (!c.0.is_empty() && c.0.len() <= MAX_BODY)
                    .then_some(Frame::Bulk { id, offset, body: c.0 })
                    .ok_or(Malformed)
            }
            BULK_ACK => {
                let frame = Frame::BulkAck { id: c.u64()?, received: c.u64()?, consumed: c.u64()? };
                c.end().map(|()| frame)
            }
            LIVE => {
                let kind = UnitKind::from_u8(c.u8()?).ok_or(Malformed)?;
                let flags = c.u8()?;
                let (stream, offset) = (c.u32()?, c.u64()?);
                (flags < 4 && !c.0.is_empty() && c.0.len() <= MAX_BODY)
                    .then_some(Frame::Live {
                        stream,
                        kind,
                        first: flags & 1 != 0,
                        last: flags & 2 != 0,
                        offset,
                        body: c.0,
                    })
                    .ok_or(Malformed)
            }
            _ => Err(Malformed),
        }
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;

    fn round_trip(f: &Frame<'_>) {
        let mut buf = Vec::new();
        f.encode(&mut buf);
        assert!(buf.len() <= MAX_HEADER + MAX_BODY);
        assert_eq!(&Frame::decode(&buf).unwrap(), f);
    }

    #[test]
    fn every_frame_round_trips() {
        let body = vec![7u8; MAX_BODY];
        round_trip(&Frame::Msg { class: Class::Normal, seq: 9, kind: 3, last: true, body: &body });
        round_trip(&Frame::Msg {
            class: Class::Interactive,
            seq: 0,
            kind: 0,
            last: false,
            body: b"",
        });
        round_trip(&Frame::Ack { class: Class::Interactive, seq: u64::MAX });
        round_trip(&Frame::Bulk { id: 1, offset: 1 << 40, body: &body });
        round_trip(&Frame::BulkAck { id: 1, received: 5, consumed: 4 });
        let (first, last) = (true, false);
        round_trip(&Frame::Live {
            stream: 9,
            kind: UnitKind::Key,
            first,
            last,
            offset: 7,
            body: b"p",
        });
    }

    #[test]
    fn hostile_input_is_rejected_not_panicked_on() {
        assert_eq!(Frame::decode(&[]), Err(Malformed));
        assert_eq!(Frame::decode(&[200]), Err(Malformed));
        assert_eq!(Frame::decode(&[ACK, 9, 0, 0, 0, 0, 0, 0, 0, 0]), Err(Malformed));
        let mut long = Vec::new();
        Frame::Ack { class: Class::Normal, seq: 1 }.encode(&mut long);
        long.push(0);
        assert_eq!(Frame::decode(&long), Err(Malformed));
        // Every prefix and every single-byte corruption of a valid frame must return, not panic.
        let mut msg = Vec::new();
        Frame::Msg { class: Class::Normal, seq: 1, kind: 2, last: true, body: b"abc" }
            .encode(&mut msg);
        for cut in 0..msg.len() {
            let _ = Frame::decode(&msg[..cut]);
        }
        for i in 0..msg.len() {
            for v in 0..=255u8 {
                let mut m = msg.clone();
                m[i] = v;
                let _ = Frame::decode(&m);
            }
        }
    }
}
