// crates/headset/src/host.rs
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
//! The whole headset, without any input or output of its own: packets of the radio go in, packets
//! and news come out. So the same code runs on a USB stick and on the emulator's radio in a test.

use std::collections::{HashMap, VecDeque};
use std::time::{Duration, Instant};

use crate::firmware;
use crate::msbc::{self, Decoder, Encoder};
use crate::rfcomm::{self, Session};
use crate::sdp;
use crate::sound::Rate;

pub const COMMAND: u8 = 1;
pub const DATA: u8 = 2;
pub const VOICE: u8 = 3;
pub const EVENT: u8 = 4;

pub type Address = [u8; 6];

/// The other side of a pairing. `address` is as the radio sends it, last byte first.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Bond {
    pub address: Address,
    pub key: [u8; 16],
}

/// How far the headset should go towards the phone.
#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord)]
pub enum Want {
    Nothing,
    /// The radio link only, which is the slow part. The phone does not take it for a headset yet.
    Near,
    /// Carry the voices of the call. Answers it first if `answer` was asked for.
    Voices,
}

#[derive(Debug, PartialEq)]
pub enum News {
    Radio(u8, Vec<u8>),
    /// The radio works. This is its address, for the phone to pair with.
    Ready(Address),
    /// Both screens must show this number.
    Compare(u32),
    Bonded(Bond),
    /// The phone does not know this Mac any more.
    Unknown,
    /// The voices are here; true for wide band.
    Voices(bool),
    Silent,
    /// The other person, 16 kHz.
    Sound(Vec<i16>),
    Problem(String),
}

#[derive(Default)]
struct Channel {
    theirs: u16,
    psm: u16,
    is_mine: bool,
    heard: bool,
    agreed: bool,
}

impl Channel {
    fn is_ready(&self) -> bool {
        self.heard && self.agreed
    }
}

struct Link {
    handle: u16,
    address: Address,
    is_safe: bool,
    partial: Vec<u8>,
    channels: HashMap<u16, Channel>,
    /// The phone's channel for hands-free, once found.
    port: Option<u8>,
    found: Vec<u8>,
    serial: Option<(u16, Session)>,
}

#[derive(Default)]
struct Talk {
    text: Vec<u8>,
    asks: VecDeque<String>,
    is_busy: bool,
    is_ready: bool,
    can_choose: bool,
    is_wide: bool,
}

struct Voice {
    handle: u16,
    is_wide: bool,
    decoder: Decoder,
    encoder: Encoder,
    heard: Vec<u8>,
    said: VecDeque<u8>,
    count: usize,
    up: Rate,
    down: Rate,
}

pub struct Host {
    pub news: Vec<News>,
    name: String,
    bond: Option<Bond>,
    want: Want,
    answer: bool,
    is_open: bool,
    commands: VecDeque<(u16, Vec<u8>)>,
    is_free: bool,
    is_ready: bool,
    /// Largest data packet the radio takes, and how many it still has room for.
    size: usize,
    room: usize,
    data: VecDeque<Vec<u8>>,
    link: Option<Link>,
    calling: Option<Instant>,
    retry: Option<Instant>,
    talk: Talk,
    voice: Option<Voice>,
    voice_asked: Option<Instant>,
    failures: u32,
}

const SDP: u16 = 1;
const SERIAL: u16 = 3;

fn le(d: &[u8], at: usize) -> Option<u16> {
    Some(u16::from_le_bytes(d.get(at..at + 2)?.try_into().ok()?))
}

fn address(d: &[u8], at: usize) -> Option<Address> {
    d.get(at..at + 6)?.try_into().ok()
}

impl Host {
    pub fn new(name: &str, bond: Option<Bond>) -> Self {
        let mut h = Host {
            news: Vec::new(),
            name: name.chars().take(60).collect(),
            bond,
            want: Want::Nothing,
            answer: false,
            is_open: false,
            commands: VecDeque::new(),
            is_free: true,
            is_ready: false,
            size: 27,
            room: 0,
            data: VecDeque::new(),
            link: None,
            calling: None,
            retry: None,
            talk: Talk::default(),
            voice: None,
            voice_asked: None,
            failures: 0,
        };
        h.command(0x0c03, &[]);
        h.command(0x1001, &[]);
        h
    }

    fn set_up(&mut self) {
        self.command(0x1005, &[]);
        self.command(0x0c56, &[1]);
        // Not every radio has the longer keys.
        self.command(0x0c7a, &[1]);
        self.command(0x0c01, &[0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0x3d]);
        let mut name = self.name.clone().into_bytes();
        name.resize(248, 0);
        self.command(0x0c13, &name);
        // Audio, hands-free: the phone draws a headset.
        self.command(0x0c24, &[0x08, 0x04, 0x24]);
        self.command(0x0c26, &[0x60, 0x00]);
        self.command(0x080f, &[0x05, 0x00]);
        self.command(0x0c18, &[0x00, 0x20]);
        self.command(0x1009, &[]);
    }

    fn command(&mut self, code: u16, body: &[u8]) {
        self.commands.push_back((code, body.to_vec()));
        self.next_command();
    }

    fn next_command(&mut self) {
        if !self.is_free {
            return;
        }
        let Some((code, body)) = self.commands.pop_front() else { return };
        self.is_free = false;
        let mut p = code.to_le_bytes().to_vec();
        p.push(body.len() as u8);
        p.extend(body);
        self.news.push(News::Radio(COMMAND, p));
    }

    /// While open the phone may reach this radio, by its address. It never shows up in anybody's list.
    pub fn open_for_pairing(&mut self, on: bool) {
        if self.is_open != on {
            self.is_open = on;
            self.command(0x0c1a, &[u8::from(on) * 2]);
        }
    }

    /// Whether the two numbers were the same.
    pub fn compared(&mut self, same: bool) {
        if let Some(l) = &self.link {
            let a = l.address;
            self.command(if same { 0x042c } else { 0x042d }, &a);
        }
    }

    pub fn forget(&mut self) {
        self.bond = None;
        self.want(Want::Nothing, false, Instant::now());
    }

    pub fn want(&mut self, want: Want, answer: bool, now: Instant) {
        (self.want, self.answer, self.failures) = (want, answer, 0);
        self.retry = None;
        self.drive(now);
    }

    /// Does the next thing on the way to what is wanted. Called after everything that happens.
    pub fn drive(&mut self, now: Instant) {
        if !self.is_ready || self.is_open {
            return;
        }
        if self.want < Want::Voices {
            if let Some(v) = &self.voice {
                let h = v.handle.to_le_bytes();
                if self.voice_asked.take().is_some() {
                    self.command(0x0406, &[h[0], h[1], 0x13]);
                }
            }
        }
        if self.want == Want::Nothing {
            if let Some(l) = &self.link {
                let h = l.handle.to_le_bytes();
                if self.calling.is_none() {
                    self.calling = Some(now);
                    self.command(0x0406, &[h[0], h[1], 0x13]);
                }
            }
            return;
        }
        let Some(bond) = self.bond else { return };
        let Some(l) = &mut self.link else {
            if self.calling.is_none() && self.retry.is_none_or(|t| now >= t) {
                self.calling = Some(now);
                let mut p = bond.address.to_vec();
                p.extend([0x18, 0xcc, 0x01, 0, 0, 0, 1]);
                self.command(0x0405, &p);
            }
            return;
        };
        if !l.is_safe || self.want < Want::Voices {
            return;
        }
        if l.serial.is_none() && !l.channels.values().any(|c| matches!(c.psm, SDP | SERIAL)) {
            let psm = if l.port.is_some() { SERIAL } else { SDP };
            self.open_channel(psm);
        } else if self.talk.is_ready && self.voice_asked.is_none() && self.voice.is_none() {
            self.voice_asked = Some(now);
            // Answering from the headset is what makes the phone send the voices to it.
            let ask = if self.answer {
                "ATA"
            } else if self.talk.can_choose {
                "AT+BCC"
            } else {
                ""
            };
            if ask.is_empty() {
                self.open_voice();
            } else {
                self.say(ask);
            }
        }
    }

    /// Call it now and then, for what does not answer.
    pub fn tick(&mut self, now: Instant) {
        // The phone answered the call but did not bring the voices: ask for them.
        let is_late = self.voice_asked.is_some_and(|t| now >= t + Duration::from_millis(1200));
        if is_late && self.voice.is_none() && self.want == Want::Voices && self.talk.is_ready {
            self.failures += 1;
            if self.failures == 4 {
                self.news.push(News::Problem("The phone did not hand over the voices.".into()));
            }
            (self.answer, self.voice_asked) = (false, None);
        }
        self.drive(now);
    }

    fn open_voice(&mut self) {
        let Some(l) = &self.link else { return };
        let mut p = l.handle.to_le_bytes().to_vec();
        p.extend(Self::voice_terms(self.talk.is_wide));
        self.command(0x0428, &p);
    }

    /// Speed both ways, delay, how sound is coded, what to do about losses, kinds of packets.
    fn voice_terms(is_wide: bool) -> [u8; 15] {
        let (delay, coding, effort, kinds) =
            if is_wide { (13u16, 0x0063u16, 2, 0x0388u16) } else { (12, 0x0060, 2, 0x038f) };
        let (d, c, k) = (delay.to_le_bytes(), coding.to_le_bytes(), kinds.to_le_bytes());
        [0x40, 0x1f, 0, 0, 0x40, 0x1f, 0, 0, d[0], d[1], c[0], c[1], effort, k[0], k[1]]
    }

    // ---- what arrives ----

    /// One packet of the radio.
    pub fn take(&mut self, kind: u8, d: &[u8], now: Instant) {
        // A packet too short for what it claims to be is dropped by whoever reads it.
        let _ = match kind {
            EVENT => self.on_event(d, now),
            DATA => self.on_data(d),
            VOICE => self.on_voice(d),
            _ => None,
        };
        self.drive(now);
    }

    fn on_event(&mut self, d: &[u8], now: Instant) -> Option<()> {
        let e = d.get(2..)?;
        match d[0] {
            0x0e => {
                let code = le(e, 1)?;
                self.is_free = true;
                self.on_done(code, e.get(3..)?);
                self.next_command();
            }
            0x0f => {
                self.is_free = true;
                if *e.first()? != 0 && le(e, 2)? == 0x0405 {
                    self.lost_link(e[0], now);
                }
                self.next_command();
            }
            0x03 => {
                let (status, handle, from) = (e[0], le(e, 1)?, address(e, 3)?);
                self.calling = None;
                if status != 0 {
                    self.lost_link(status, now);
                } else if self.link.is_none() {
                    self.link = Some(Link {
                        handle,
                        address: from,
                        is_safe: false,
                        partial: Vec::new(),
                        channels: HashMap::new(),
                        port: None,
                        found: Vec::new(),
                        serial: None,
                    });
                    // While pairing the phone leads.
                    if !self.is_open {
                        self.command(0x0411, &handle.to_le_bytes());
                    }
                }
            }
            0x04 => {
                let (from, kind) = (address(e, 0)?, *e.get(9)?);
                let mut p = from.to_vec();
                let is_ours = self.link.as_ref().is_some_and(|l| l.address == from && l.is_safe);
                if kind == 1 && self.is_open && self.link.is_none() {
                    p.push(1);
                    self.command(0x0409, &p);
                } else if kind != 1 && is_ours && self.want == Want::Voices {
                    let mut terms = Self::voice_terms(self.talk.is_wide);
                    if !self.talk.is_wide {
                        // The phone has already chosen among the ways for narrow band.
                        (terms[8], terms[9], terms[12]) = (0xff, 0xff, 0xff);
                    }
                    p.extend(terms);
                    self.command(0x0429, &p);
                } else {
                    p.push(0x0f);
                    self.command(if kind == 1 { 0x040a } else { 0x042a }, &p);
                }
            }
            0x05 => {
                let handle = le(e, 1)?;
                if self.voice.as_ref().is_some_and(|v| v.handle == handle) {
                    (self.voice, self.voice_asked) = (None, None);
                    // Somebody chose the phone, over there. Do not fight for it.
                    self.want = self.want.min(Want::Near);
                    self.news.push(News::Silent);
                } else if self.link.as_ref().is_some_and(|l| l.handle == handle) {
                    self.lost_link(0, now);
                }
            }
            0x06 => match (*e.first()?, le(e, 1)?.to_le_bytes()) {
                (0, h) => self.command(0x0413, &[h[0], h[1], 1]),
                // The phone was told to forget this Mac, or was set up anew.
                (5 | 6, _) => {
                    self.news.push(News::Unknown);
                    self.forget();
                }
                (_, h) => self.command(0x0406, &[h[0], h[1], 0x13]),
            },
            0x08 => {
                if let Some(l) = self.link.as_mut().filter(|_| e[0] == 0) {
                    l.is_safe = *e.get(3)? != 0;
                }
            }
            0x13 => {
                for i in 0..usize::from(*e.first()?) {
                    self.room += usize::from(le(e, 3 + 4 * i)?);
                }
                self.flush();
            }
            0x16 => self.command(0x040e, e.get(..6)?),
            0x17 => {
                let from = address(e, 0)?;
                match self.bond.filter(|b| b.address == from && !self.is_open) {
                    Some(b) => self.command(0x040b, &[&from[..], &b.key].concat()),
                    None => self.command(0x040c, &from),
                }
            }
            0x18 => {
                let bond = Bond { address: address(e, 0)?, key: e.get(6..22)?.try_into().ok()? };
                // 4 and 7 are keys nobody compared numbers for: somebody could stand in between.
                if self.is_open && matches!(e.get(22), Some(5 | 8)) {
                    self.bond = Some(bond);
                    self.news.push(News::Bonded(bond));
                }
            }
            0x31 => {
                let mut p = e.get(..6)?.to_vec();
                if self.is_open {
                    // Shows a number and can say yes; insists on comparing it; keeps the key.
                    p.extend([1, 0, 5]);
                    self.command(0x042b, &p);
                } else {
                    p.push(0x18);
                    self.command(0x0434, &p);
                }
            }
            0x33 => {
                self.news.push(News::Compare(u32::from_le_bytes(e.get(6..10)?.try_into().ok()?)))
            }
            0x36 if e[0] != 0 => {
                self.news.push(News::Problem("The phone and this Mac could not be paired.".into()))
            }
            0x2c => {
                if e[0] != 0 {
                    self.voice_asked = Some(now);
                    return None;
                }
                // What was agreed with the phone. Radios report the kind of link differently.
                let is_wide = self.talk.is_wide;
                self.failures = 0;
                self.voice_asked = Some(now);
                self.voice = Some(Voice {
                    handle: le(e, 1)?,
                    is_wide,
                    decoder: Decoder::default(),
                    encoder: Encoder::default(),
                    heard: Vec::new(),
                    said: VecDeque::new(),
                    count: 0,
                    up: Rate::new(1, 2),
                    down: Rate::new(if is_wide { 3 } else { 6 }, 1),
                });
                self.news.push(News::Voices(is_wide));
            }
            _ => {}
        }
        Some(())
    }

    fn on_done(&mut self, code: u16, r: &[u8]) {
        match code {
            // Realtek's RTL8761BU, inside most sticks sold today, starts with little more than a loader.
            0x1001
                if r.get(1..9)
                    .is_some_and(|v| v[1..3] == [0x0b, 0] && v[4..] == [0x5d, 0, 0x61, 0x87]) =>
            {
                self.command(0xfc6d, &[]);
            }
            0x1001 => self.set_up(),
            0xfc6d => {
                for part in firmware::parts(*r.get(1).unwrap_or(&0)) {
                    self.command(0xfc20, &part);
                }
                self.command(0x0c03, &[]);
                self.set_up();
            }
            0x1005 => {
                if let (Some(size), Some(room)) = (le(r, 1), le(r, 4)) {
                    (self.size, self.room) = (usize::from(size.max(27)), usize::from(room));
                }
            }
            0x1009 => {
                if let Some(a) = address(r, 1) {
                    self.is_ready = true;
                    self.news.push(News::Ready(a));
                }
            }
            0x0c03 if r.first() != Some(&0) => {
                self.news.push(News::Problem("The Bluetooth stick does not work.".into()));
            }
            _ => {}
        }
    }

    fn lost_link(&mut self, why: u8, now: Instant) {
        self.calling = None;
        if self.voice.take().is_some() {
            self.news.push(News::Silent);
        }
        (self.link, self.talk, self.voice_asked) = (None, Talk::default(), None);
        self.data.clear();
        if self.want > Want::Nothing && why != 0 {
            self.failures += 1;
            if self.failures == 2 {
                self.news.push(News::Problem(
                    "The phone is out of reach of Bluetooth, or Bluetooth is off there.".into(),
                ));
            }
        }
        self.retry = Some(now + Duration::from_millis(500));
    }

    fn on_data(&mut self, d: &[u8]) -> Option<()> {
        let (head, body) = (le(d, 0)?, d.get(4..)?);
        let l = self.link.as_mut().filter(|l| l.handle == head & 0xfff)?;
        if head >> 12 & 3 != 1 {
            l.partial.clear();
        }
        l.partial.extend(body);
        let len = usize::from(le(&l.partial, 0)?);
        if l.partial.len() < 4 + len {
            return None;
        }
        let whole = std::mem::take(&mut l.partial);
        let (channel, body) = (le(&whole, 2)?, &whole[4..4 + len]);
        if channel == 1 {
            let mut rest = body;
            while rest.len() >= 4 {
                let n = 4 + usize::from(le(rest, 2)?);
                self.on_signal(rest[0], rest[1], rest.get(4..n)?);
                rest = &rest[n..];
            }
            return Some(());
        }
        let l = self.link.as_mut()?;
        let psm = l.channels.get(&channel)?.psm;
        if psm == SDP {
            if let Some(a) = sdp::answer(body) {
                self.send(channel, &a);
                return Some(());
            }
            let (part, more) = sdp::part(body)?;
            l.found.extend(part);
            if !more.is_empty() && l.found.len() < 8192 {
                let q = sdp::question(more);
                self.send(channel, &q);
                return Some(());
            }
            l.port = sdp::channel(&std::mem::take(&mut l.found));
            if l.port.is_none() {
                self.want = Want::Near;
                self.news
                    .push(News::Problem("This phone does not offer its calls to headsets.".into()));
            }
            self.close_channel(channel);
        } else {
            let (_, session) = l.serial.as_mut().filter(|(c, _)| *c == channel)?;
            let event = session.take(body);
            self.serial_out();
            match event? {
                rfcomm::Event::Open => {
                    self.talk = Talk::default();
                    self.say(&format!("AT+BRSF={}", sdp::FEATURES));
                }
                rfcomm::Event::Text(t) => self.on_text(&t),
                rfcomm::Event::Closed => {
                    self.talk = Talk::default();
                    self.close_channel(channel);
                }
            }
        }
        Some(())
    }

    // ---- channels ----

    fn send(&mut self, ours: u16, body: &[u8]) {
        if let Some(theirs) =
            self.link.as_ref().and_then(|l| l.channels.get(&ours)).map(|c| c.theirs)
        {
            self.packet(theirs, body);
        }
    }

    fn packet(&mut self, channel: u16, body: &[u8]) {
        let Some(l) = &self.link else { return };
        let whole = [&(body.len() as u16).to_le_bytes()[..], &channel.to_le_bytes(), body].concat();
        for (i, part) in whole.chunks(self.size).enumerate() {
            let head = l.handle | if i == 0 { 0 } else { 1 << 12 };
            self.data.push_back(
                [&head.to_le_bytes()[..], &(part.len() as u16).to_le_bytes(), part].concat(),
            );
        }
        self.flush();
    }

    fn flush(&mut self) {
        while self.room > 0 {
            let Some(p) = self.data.pop_front() else { return };
            self.room -= 1;
            self.news.push(News::Radio(DATA, p));
        }
    }

    fn signal(&mut self, code: u8, id: u8, body: &[u8]) {
        let p = [&[code, id][..], &(body.len() as u16).to_le_bytes(), body].concat();
        self.packet(1, &p);
    }

    fn open_channel(&mut self, psm: u16) {
        let Some(l) = &mut self.link else { return };
        let ours = (0x40..).find(|n| !l.channels.contains_key(n)).unwrap_or(0x40);
        l.channels.insert(ours, Channel { psm, is_mine: true, ..Channel::default() });
        let (p, o) = (psm.to_le_bytes(), ours.to_le_bytes());
        self.signal(2, ours as u8, &[p[0], p[1], o[0], o[1]]);
    }

    fn close_channel(&mut self, ours: u16) {
        let Some(theirs) = self.link.as_ref().and_then(|l| l.channels.get(&ours)).map(|c| c.theirs)
        else {
            return;
        };
        let (t, o) = (theirs.to_le_bytes(), ours.to_le_bytes());
        self.signal(6, ours as u8, &[t[0], t[1], o[0], o[1]]);
    }

    fn configure(&mut self, ours: u16) {
        let Some(theirs) = self.link.as_ref().and_then(|l| l.channels.get(&ours)).map(|c| c.theirs)
        else {
            return;
        };
        let (t, m) = (theirs.to_le_bytes(), 1017u16.to_le_bytes());
        self.signal(4, ours as u8, &[t[0], t[1], 0, 0, 1, 2, m[0], m[1]]);
    }

    fn on_signal(&mut self, code: u8, id: u8, d: &[u8]) -> Option<()> {
        let l = self.link.as_mut()?;
        match code {
            2 => {
                let (psm, theirs) = (le(d, 0)?, le(d, 2)?);
                let is_known = psm == SDP || psm == SERIAL && l.is_safe && l.serial.is_none();
                let ours = (0x40..).find(|n| !l.channels.contains_key(n)).unwrap_or(0x40);
                if is_known {
                    l.channels.insert(ours, Channel { theirs, psm, ..Channel::default() });
                    if psm == SERIAL {
                        l.serial = Some((ours, Session::accept()));
                    }
                }
                let (o, t) = (if is_known { ours } else { 0 }.to_le_bytes(), theirs.to_le_bytes());
                self.signal(
                    3,
                    id,
                    &[o[0], o[1], t[0], t[1], if is_known { 0 } else { 2 }, 0, 0, 0],
                );
                if is_known {
                    self.configure(ours);
                }
            }
            3 => {
                let (theirs, ours, result) = (le(d, 0)?, le(d, 2)?, le(d, 4)?);
                match result {
                    0 => {
                        l.channels.get_mut(&ours)?.theirs = theirs;
                        self.configure(ours);
                    }
                    1 => {}
                    _ => {
                        l.channels.remove(&ours);
                    }
                }
            }
            4 => {
                let ours = le(d, 0)?;
                let c = l.channels.get_mut(&ours)?;
                let t = c.theirs.to_le_bytes();
                // Only the plain mode; the phone hears so and asks again.
                let mut options = d.get(4..)?;
                let mut wants_more = false;
                while let [kind, n, rest @ ..] = options {
                    let n = usize::from(*n);
                    wants_more |= kind & 0x7f == 4 && rest.first().is_some_and(|m| *m != 0);
                    options = rest.get(n..)?;
                }
                if wants_more {
                    self.signal(5, id, &[t[0], t[1], 0, 0, 1, 0, 4, 9, 0, 0, 0, 0, 0, 0, 0, 0, 0]);
                } else {
                    c.agreed = true;
                    self.signal(5, id, &[t[0], t[1], 0, 0, 0, 0]);
                    self.channel_ready(ours);
                }
            }
            5 => {
                let (ours, result) = (le(d, 0)?, le(d, 4)?);
                if result == 0 {
                    l.channels.get_mut(&ours)?.heard = true;
                    self.channel_ready(ours);
                } else {
                    self.close_channel(ours);
                }
            }
            6 => {
                let ours = le(d, 0)?;
                self.signal(7, id, d.get(..4)?);
                self.drop_channel(ours);
            }
            7 => self.drop_channel(le(d, 2)?),
            8 => self.signal(9, id, d),
            10 => {
                let kind = le(d, 0)?;
                let k = kind.to_le_bytes();
                match kind {
                    2 => self.signal(11, id, &[k[0], k[1], 0, 0, 0, 0, 0, 0]),
                    3 => self.signal(11, id, &[k[0], k[1], 0, 0, 2, 0, 0, 0, 0, 0, 0, 0]),
                    _ => self.signal(11, id, &[k[0], k[1], 1, 0]),
                }
            }
            1 | 9 | 11 => {}
            _ => self.signal(1, id, &[0, 0]),
        }
        Some(())
    }

    fn drop_channel(&mut self, ours: u16) {
        let Some(l) = &mut self.link else { return };
        l.channels.remove(&ours);
        if l.serial.as_ref().is_some_and(|(c, _)| *c == ours) {
            l.serial = None;
            self.talk = Talk::default();
        }
    }

    fn channel_ready(&mut self, ours: u16) {
        let Some(l) = &mut self.link else { return };
        let Some(c) = l.channels.get(&ours).filter(|c| c.is_ready()) else { return };
        if !c.is_mine {
            return;
        }
        match (c.psm, l.port) {
            (SERIAL, Some(port)) => {
                l.serial = Some((ours, Session::open(port)));
                self.serial_out();
            }
            (SDP, _) => {
                l.found.clear();
                self.send(ours, &sdp::question(&[]));
            }
            _ => {}
        }
    }

    fn serial_out(&mut self) {
        let Some((channel, session)) = self.link.as_mut().and_then(|l| l.serial.as_mut()) else {
            return;
        };
        let (channel, frames) = (*channel, std::mem::take(&mut session.out));
        for f in frames {
            self.send(channel, &f);
        }
    }

    // ---- the words of hands-free ----

    fn say(&mut self, ask: &str) {
        self.talk.asks.push_back(ask.to_owned());
        self.next_ask();
    }

    fn next_ask(&mut self) {
        if self.talk.is_busy {
            return;
        }
        let Some(ask) = self.talk.asks.pop_front() else { return };
        if let Some((_, s)) = self.link.as_mut().and_then(|l| l.serial.as_mut()) {
            self.talk.is_busy = true;
            s.send(format!("{ask}\r").as_bytes());
            self.serial_out();
        }
    }

    fn on_text(&mut self, t: &[u8]) {
        self.talk.text.extend(t);
        if self.talk.text.len() > 4096 {
            self.talk.text.clear();
        }
        while let Some(end) = self.talk.text.windows(2).position(|w| w == b"\r\n") {
            let line: Vec<u8> = self.talk.text.drain(..end + 2).collect();
            let line = String::from_utf8_lossy(&line).trim().to_owned();
            if !line.is_empty() {
                self.on_line(&line);
            }
        }
    }

    fn on_line(&mut self, line: &str) {
        let number = |s: &str| s.trim().parse::<u32>().unwrap_or(0);
        if let Some(bits) = line.strip_prefix("+BRSF:") {
            self.talk.can_choose = number(bits) & 1 << 9 != 0;
            if self.talk.can_choose {
                self.talk.asks.push_back("AT+BAC=1,2".into());
            }
            for a in ["AT+CIND=?", "AT+CIND?", "AT+CMER=3,0,0,1", "AT+NREC=0"] {
                self.talk.asks.push_back(a.into());
            }
        } else if let Some(codec) = line.strip_prefix("+BCS:") {
            let codec = number(codec);
            self.talk.is_wide = codec == 2;
            self.say(&format!("AT+BCS={codec}"));
        } else if line == "OK" || line == "ERROR" || line.starts_with("+CME ERROR") {
            self.talk.is_busy = false;
            if self.talk.asks.is_empty() {
                self.talk.is_ready = true;
            }
            self.next_ask();
        }
    }

    // ---- sound ----

    fn on_voice(&mut self, d: &[u8]) -> Option<()> {
        let (head, body) = (le(d, 0)?, d.get(3..)?);
        let v = self.voice.as_mut().filter(|v| v.handle == head & 0xfff)?;
        if v.is_wide {
            v.heard.extend(body);
            // Two bytes that count frames, one frame, one byte of nothing.
            while v.heard.len() >= 2 + msbc::BYTES {
                let is_head = v.heard[0] == 1 && matches!(v.heard[1], 0x08 | 0x38 | 0xc8 | 0xf8);
                if is_head && v.heard[2] == 0xad {
                    let sound = v.decoder.decode(Some(&v.heard[2..2 + msbc::BYTES]));
                    self.news.push(News::Sound(sound.to_vec()));
                    v.heard.drain(..2 + msbc::BYTES);
                } else {
                    v.heard.remove(0);
                    v.count += 1;
                    // A whole frame's worth was not one.
                    if v.count % 60 == 0 {
                        let sound = v.decoder.decode(None);
                        self.news.push(News::Sound(sound.to_vec()));
                    }
                }
            }
        } else {
            let pcm: Vec<i16> = body.as_chunks().0.iter().map(|b| i16::from_le_bytes(*b)).collect();
            self.news.push(News::Sound(v.up.take(&pcm)));
        }
        // The radio's clock is the only one: as much goes back as came.
        let n = body.len();
        let mut p = v.handle.to_le_bytes().to_vec();
        p.push(n as u8);
        p.extend((0..n).map(|_| v.said.pop_front().unwrap_or(0)));
        self.news.push(News::Radio(VOICE, p));
        Some(())
    }

    /// This Mac's microphone, 48 kHz.
    pub fn say_sound(&mut self, pcm: &[i16]) {
        let Some(v) = &mut self.voice else { return };
        let small = v.down.take(pcm);
        // More than a tenth of a second behind: the two clocks differ, or something stood still.
        let limit = if v.is_wide { 14 * 60 } else { 1600 };
        if v.said.len() > limit {
            let whole = if v.is_wide { 60 } else { 2 };
            let much = v.said.len() / 2 / whole * whole;
            v.said.drain(..much);
        }
        if !v.is_wide {
            v.said.extend(small.iter().flat_map(|s| s.to_le_bytes()));
            return;
        }
        v.down.held.extend(small);
        while v.down.held.len() >= msbc::SAMPLES {
            let mut piece = [0i16; msbc::SAMPLES];
            for (to, from) in piece.iter_mut().zip(v.down.held.drain(..msbc::SAMPLES)) {
                *to = from;
            }
            v.down.count += 1;
            v.said.extend([1, [0x08, 0x38, 0xc8, 0xf8][v.down.count % 4]]);
            v.said.extend(v.encoder.encode(&piece));
            v.said.push_back(0);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// A headset with the phone on the line, as after the radio's part is done.
    fn on_the_line() -> Host {
        let mut h = Host::new("Test", None);
        h.link = Some(Link {
            handle: 1,
            address: [1; 6],
            is_safe: true,
            partial: vec![],
            channels: HashMap::new(),
            port: Some(3),
            found: vec![],
            serial: Some((0x40, Session::open(3))),
        });
        h
    }

    fn in_a_call(is_wide: bool) -> Host {
        let mut h = on_the_line();
        h.talk.is_wide = is_wide;
        let mut e = [0u8; 19];
        (e[0], e[1], e[3], e[11]) = (0x2c, 17, 9, 2);
        h.take(EVENT, &e, Instant::now());
        assert!(h.news.iter().any(|n| matches!(n, News::Voices(w) if *w == is_wide)));
        h.news.clear();
        h
    }

    /// One packet from the phone: what goes back, and what is to be heard.
    fn exchange(h: &mut Host, body: &[u8]) -> (Vec<u8>, Vec<i16>) {
        h.take(VOICE, &[&[9, 0, body.len() as u8], body].concat(), Instant::now());
        let (mut back, mut heard) = (vec![], vec![]);
        for n in std::mem::take(&mut h.news) {
            match n {
                News::Radio(VOICE, p) => {
                    assert_eq!((&p[..2], usize::from(p[2])), (&[9u8, 0][..], p.len() - 3));
                    back.extend(&p[3..]);
                }
                News::Sound(s) => heard.extend(s),
                _ => {}
            }
        }
        (back, heard)
    }

    fn tone(samples: usize) -> Vec<i16> {
        (0..samples).map(|i| ((i as f32 * 0.06).sin() * 9000.0) as i16).collect()
    }

    fn peak(s: &[i16]) -> i32 {
        s.iter().map(|v| i32::from(*v).abs()).max().unwrap_or(0)
    }

    #[test]
    fn the_phone_is_asked_in_order() {
        let mut h = on_the_line();
        h.say("AT+BRSF=128");
        assert!(h.talk.is_busy);
        h.on_text(b"\r\n+BRSF: 10");
        assert!(h.talk.asks.is_empty(), "half a line says nothing");
        h.on_text(b"23\r\n");
        let asks: Vec<_> = h.talk.asks.iter().map(String::as_str).collect();
        assert_eq!(asks, ["AT+BAC=1,2", "AT+CIND=?", "AT+CIND?", "AT+CMER=3,0,0,1", "AT+NREC=0"]);
        // One at a time; a refusal is an answer too.
        for left in (0..5).rev() {
            assert!(!h.talk.is_ready);
            h.on_text(if left == 2 { b"\r\nERROR\r\n" } else { b"\r\nOK\r\n" });
            assert_eq!((h.talk.asks.len(), h.talk.is_busy), (left, true));
        }
        h.on_text(b"\r\nOK\r\n");
        assert!(h.talk.is_ready && !h.talk.is_busy);
        // The phone chooses HD voice, for the next call plain voice.
        h.on_text(b"\r\n+BCS: 2\r\n");
        assert!(h.talk.is_wide && h.talk.is_busy);
        h.on_text(b"\r\nOK\r\n\r\n+BCS: 1\r\n");
        assert!(!h.talk.is_wide);
    }

    #[test]
    fn an_old_phone_is_not_asked_for_codecs() {
        let mut h = on_the_line();
        h.on_line("+BRSF: 0");
        assert!(!h.talk.can_choose && h.talk.asks.iter().all(|a| !a.contains("BAC")));
    }

    #[test]
    fn plain_voice_goes_both_ways_and_survives_running_dry() {
        let mut h = in_a_call(false);
        let pcm: Vec<u8> = tone(30).iter().flat_map(|s| s.to_le_bytes()).collect();
        let (back, heard) = exchange(&mut h, &pcm);
        assert_eq!(
            (back, heard.len()),
            (vec![0; 60], 60),
            "nothing said yet: silence of the same length"
        );
        for _ in 0..2 {
            h.say_sound(&tone(480));
            assert!(exchange(&mut h, &pcm).0.iter().any(|b| *b != 0));
            for _ in 0..4 {
                assert_eq!(exchange(&mut h, &pcm).0.len(), 60);
            }
            assert_eq!(exchange(&mut h, &pcm).0, vec![0; 60], "dry again");
        }
    }

    #[test]
    fn hd_voice_arrives_also_after_lost_packets() {
        let (mut mac, mut phone) = (in_a_call(true), in_a_call(true));
        let (mut voice, mut late) = (vec![], vec![]);
        for i in 0..60 {
            mac.say_sound(&tone(360));
            let (back, _) = exchange(&mut mac, &[0; 60]);
            assert_eq!(back.len(), 60);
            // Two lost, one cut short.
            let part = if i == 20 || i == 21 {
                continue;
            } else if i == 30 {
                &back[..41]
            } else {
                &back[..]
            };
            let (_, heard) = exchange(&mut phone, part);
            if i < 20 {
                voice.extend(heard)
            } else if i > 40 {
                late.extend(heard)
            }
        }
        assert!(peak(&voice) > 4000 && peak(&late) > 4000, "{} {}", peak(&voice), peak(&late));
        assert!(late.len() >= 18 * msbc::SAMPLES);
    }

    #[test]
    fn a_microphone_that_runs_ahead_does_not_add_delay() {
        for wide in [false, true] {
            let mut h = in_a_call(wide);
            for _ in 0..200 {
                h.say_sound(&tone(480));
            }
            assert!(h.voice.as_ref().is_some_and(|v| v.said.len() <= 1800));
        }
    }

    #[test]
    fn nonsense_on_the_voice_link_is_ignored() {
        let mut h = in_a_call(true);
        for d in [&[][..], &[9], &[9, 0], &[8, 0, 2, 1, 1]] {
            h.take(VOICE, d, Instant::now());
        }
        assert!(!h.news.iter().any(|n| matches!(n, News::Radio(VOICE, _) | News::Sound(_))));
    }
}
