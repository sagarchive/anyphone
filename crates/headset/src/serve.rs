// crates/headset/src/serve.rs
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
//! The headset as a program of its own, which the Mac app starts when a Bluetooth stick is there.
//! Frame: length (2 bytes, little endian, of what follows), kind, body. The app carries the radio's
//! packets to the stick and back, because macOS has a proper interface for USB only in its own languages.

use std::fs::OpenOptions;
use std::io::{self, Read, Write};
use std::os::unix::fs::OpenOptionsExt;
use std::path::Path;
use std::sync::mpsc::{channel, RecvTimeoutError};
use std::time::{Duration, Instant};

use crate::host::{Bond, Host, News, Want, DATA, EVENT, VOICE};

fn load(file: &Path) -> Option<Bond> {
    let d = std::fs::read(file).ok().filter(|d| d.len() == 22)?;
    Some(Bond { address: d[..6].try_into().ok()?, key: d[6..].try_into().ok()? })
}

fn save(file: &Path, b: &Bond) -> io::Result<()> {
    // Never readable by others, not even for a moment.
    let _ = std::fs::remove_file(file);
    let mut f = OpenOptions::new().write(true).create_new(true).mode(0o600).open(file)?;
    f.write_all(&[&b.address[..], &b.key].concat())
}

fn samples(d: &[u8]) -> Vec<i16> {
    d.as_chunks().0.iter().map(|b| i16::from_le_bytes(*b)).collect()
}

pub fn run(file: &Path, name: &str) -> io::Result<()> {
    let (tx, rx) = channel::<(u8, Vec<u8>)>();
    std::thread::spawn(move || {
        let mut from = io::stdin().lock();
        let mut head = [0u8; 2];
        while from.read_exact(&mut head).is_ok() {
            let mut body = vec![0u8; usize::from(u16::from_le_bytes(head))];
            if body.is_empty() || from.read_exact(&mut body).is_err() {
                return;
            }
            let rest = body.split_off(1);
            if tx.send((body[0], rest)).is_err() {
                return;
            }
        }
    });
    let mut to = io::stdout().lock();
    let bond = load(file);
    let mut host = Host::new(name, bond);
    let mut tell = |kind: u8, body: &[u8]| {
        let head = ((body.len() + 1) as u16).to_le_bytes();
        to.write_all(&[&head[..], &[kind], body].concat()).and_then(|()| to.flush())
    };
    if bond.is_some() {
        tell(b'B', &[])?;
    }
    let mut is_idle = false;
    loop {
        let wait = Duration::from_millis(if is_idle { 5000 } else { 100 });
        match rx.recv_timeout(wait) {
            Ok((kind, d)) => {
                let (first, now) = (d.first().copied().unwrap_or(0), Instant::now());
                match kind {
                    EVENT | DATA | VOICE => host.take(kind, &d, now),
                    b'C' => host.open_for_pairing(first == 1),
                    b'Y' => host.compared(first == 1),
                    b'S' => host.say_sound(&samples(&d)),
                    b'F' => {
                        let _ = std::fs::remove_file(file);
                        host.forget();
                    }
                    b'W' => {
                        is_idle = first == 0;
                        let want = [Want::Nothing, Want::Near, Want::Voices];
                        host.want(want[usize::from(first.min(2))], first == 3, now);
                    }
                    _ => {}
                }
            }
            Err(RecvTimeoutError::Timeout) => {}
            Err(RecvTimeoutError::Disconnected) => return Ok(()),
        }
        host.tick(Instant::now());
        for n in std::mem::take(&mut host.news) {
            match n {
                News::Radio(kind, p) => tell(kind, &p)?,
                News::Ready(a) => {
                    let text: Vec<String> = a.iter().rev().map(|b| format!("{b:02X}")).collect();
                    tell(b'R', text.join(":").as_bytes())?;
                }
                News::Compare(n) => tell(b'N', &n.to_le_bytes())?,
                News::Bonded(b) => match save(file, &b) {
                    Ok(()) => tell(b'B', &[])?,
                    Err(e) => tell(b'P', format!("The pairing could not be kept: {e}").as_bytes())?,
                },
                News::Unknown => {
                    let _ = std::fs::remove_file(file);
                    tell(b'U', &[])?;
                }
                News::Voices(wide) => tell(b'V', &[u8::from(wide)])?,
                News::Silent => tell(b'X', &[])?,
                News::Sound(s) => {
                    tell(b'S', &s.iter().flat_map(|v| v.to_le_bytes()).collect::<Vec<_>>())?;
                }
                News::Problem(p) => tell(b'P', p.as_bytes())?,
            }
        }
    }
}
