// crates/headset/src/rfcomm.rs
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
//! The serial line hands-free commands run over. One line in one session, opened by either side.

const SABM: u8 = 0x2f;
const UA: u8 = 0x63;
const DM: u8 = 0x0f;
const DISC: u8 = 0x43;
const UIH: u8 = 0xef;
const POLL: u8 = 0x10;
const MTU: u16 = 500;
const CREDITS: u8 = 7;

fn fcs(d: &[u8]) -> u8 {
    0xff - d.iter().fold(0xff, |crc, b| {
        (0..8).fold(crc ^ b, |c: u8, _| if c & 1 == 0 { c >> 1 } else { (c >> 1) ^ 0xe0 })
    })
}

#[derive(Debug, PartialEq)]
pub enum Event {
    Open,
    Text(Vec<u8>),
    Closed,
}

pub struct Session {
    /// We opened the session. Decides the direction bits of every frame.
    first: bool,
    line: Option<u8>,
    mtu: usize,
    credit: usize,
    owed: u8,
    is_open: bool,
    waiting: Vec<u8>,
    pub out: Vec<Vec<u8>>,
}

impl Session {
    pub fn open(channel: u8) -> Self {
        let mut s = Self::accept();
        (s.first, s.line) = (true, Some(channel << 1));
        s.frame(0, SABM | POLL, true, &[]);
        s
    }

    pub fn accept() -> Self {
        Session {
            first: false,
            line: None,
            mtu: 127,
            credit: 0,
            owed: 0,
            is_open: false,
            waiting: Vec::new(),
            out: Vec::new(),
        }
    }

    fn frame(&mut self, line: u8, control: u8, is_command: bool, body: &[u8]) {
        let from_first = if control & !POLL == UIH { self.first } else { self.first == is_command };
        let mut f = vec![line << 2 | u8::from(from_first) << 1 | 1, control];
        let gives = control == UIH | POLL;
        let len = body.len() - usize::from(gives);
        if len < 128 {
            f.push((len as u8) << 1 | 1);
        } else {
            f.extend([(len << 1) as u8, (len >> 7) as u8]);
        }
        let sum = fcs(&f[..if control & !POLL == UIH { 2 } else { f.len() }]);
        f.extend(body);
        f.push(sum);
        self.out.push(f);
    }

    fn control(&mut self, kind: u8, is_command: bool, body: &[u8]) {
        let head = [kind << 2 | u8::from(is_command) << 1 | 1, (body.len() as u8) << 1 | 1];
        self.frame(0, UIH, true, &[&head, body].concat());
    }

    pub fn send(&mut self, text: &[u8]) {
        self.waiting.extend(text);
        self.flush();
    }

    fn flush(&mut self) {
        let Some(line) = self.line.filter(|_| self.is_open) else { return };
        while self.credit > 0 && !self.waiting.is_empty() {
            let n = self.waiting.len().min(self.mtu);
            let part: Vec<u8> = self.waiting.drain(..n).collect();
            self.credit -= 1;
            self.frame(line, UIH, true, &part);
        }
    }

    pub fn close(&mut self) {
        if let Some(line) = self.line {
            self.frame(line, DISC | POLL, true, &[]);
        }
        self.frame(0, DISC | POLL, true, &[]);
    }

    pub fn take(&mut self, f: &[u8]) -> Option<Event> {
        let (line, control) = (f.first()? >> 2, *f.get(1)?);
        let (len, at) = match *f.get(2)? {
            n if n & 1 == 1 => (usize::from(n >> 1), 3),
            n => (usize::from(n >> 1) | usize::from(*f.get(3)?) << 7, 4),
        };
        let kind = control & !POLL;
        let gives = usize::from(control == UIH | POLL);
        let body = f.get(at..at + len + gives)?;
        if fcs(&f[..if kind == UIH { 2 } else { at }]) != *f.get(at + len + gives)? {
            return None;
        }
        match kind {
            SABM => {
                let is_ours = line == 0 || line >> 1 == crate::sdp::OURS;
                self.frame(line, if is_ours { UA } else { DM } | POLL, false, &[]);
                if line != 0 && is_ours {
                    self.line = Some(line);
                    return Some(self.opened());
                }
            }
            UA if !self.is_open && line == 0 => {
                let l = self.line?;
                self.control(0x20, true, &[l, 0xf0, 0, 0, MTU as u8, (MTU >> 8) as u8, 0, CREDITS]);
            }
            UA if !self.is_open && Some(line) == self.line => return Some(self.opened()),
            DM | DISC => {
                if kind == DISC {
                    self.frame(line, UA | POLL, false, &[]);
                }
                self.is_open = false;
                return Some(Event::Closed);
            }
            UIH if line == 0 => return self.on_control(body),
            UIH if Some(line) == self.line => {
                let (given, text) = body.split_at(gives);
                self.credit += given.first().map_or(0, |c| usize::from(*c));
                if !text.is_empty() {
                    self.owed += 1;
                    if self.owed > CREDITS / 2 {
                        let owed = std::mem::take(&mut self.owed);
                        self.frame(line, UIH | POLL, true, &[owed]);
                    }
                }
                self.flush();
                return (!text.is_empty()).then(|| Event::Text(text.to_vec()));
            }
            _ => {}
        }
        None
    }

    fn opened(&mut self) -> Event {
        self.is_open = true;
        let line = self.line.unwrap_or(0);
        self.control(0x38, true, &[line << 2 | 3, 0x8d]);
        self.flush();
        Event::Open
    }

    fn on_control(&mut self, body: &[u8]) -> Option<Event> {
        let (kind, is_command) = (body.first()? >> 2, body[0] & 2 != 0);
        let d = body.get(2..2 + usize::from(body.get(1)? >> 1))?.to_vec();
        match (kind, is_command) {
            (0x20, _) => {
                let mtu = u16::from_le_bytes([*d.get(4)?, *d.get(5)?]).min(MTU);
                (self.mtu, self.credit) = (usize::from(mtu.max(23)), usize::from(*d.get(7)? & 7));
                if is_command {
                    let m = mtu.to_le_bytes();
                    self.control(0x20, false, &[d[0], 0xe0, d[2], 0, m[0], m[1], 0, CREDITS]);
                } else {
                    self.frame(self.line?, SABM | POLL, true, &[]);
                }
            }
            // Signals, line settings, line state, test: whatever the phone says is fine.
            (0x38 | 0x24 | 0x14 | 0x08, true) => self.control(kind, false, &d),
            (0x04, _) | (_, false) => {}
            _ => self.control(0x04, false, &[body[0]]),
        }
        None
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn two_sides_open_a_line_and_talk() {
        let (mut a, mut b) = (Session::open(crate::sdp::OURS), Session::accept());
        let (mut at_a, mut at_b) = (Vec::new(), Vec::new());
        let long = vec![b'x'; 9000];
        a.send(b"AT\r");
        a.send(&long);
        b.send(b"OK");
        for _ in 0..60 {
            for f in std::mem::take(&mut a.out) {
                at_b.extend(b.take(&f));
            }
            for f in std::mem::take(&mut b.out) {
                at_a.extend(a.take(&f));
            }
        }
        assert_eq!(at_a, [Event::Open, Event::Text(b"OK".to_vec())]);
        let text: Vec<u8> = at_b
            .iter()
            .filter_map(|e| if let Event::Text(t) = e { Some(t.clone()) } else { None })
            .flatten()
            .collect();
        assert_eq!(text, [&b"AT\r"[..], &long].concat());
        a.close();
        assert!(a.out.iter().any(|f| b.take(f) == Some(Event::Closed)));
    }

    #[test]
    fn a_damaged_frame_is_dropped() {
        let mut b = Session::accept();
        for n in 0..6 {
            assert_eq!(b.take(&[3, SABM | POLL, 1, 0, 0, 0][..n]), None);
        }
        assert!(b.out.is_empty());
    }
}
