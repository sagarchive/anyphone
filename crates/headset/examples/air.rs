// crates/headset/examples/air.rs
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
//! The headset on the radio of an emulated phone: `air HOST:PORT`, then words on standard input:
//! open, close, yes, near, talk, answer, off. Prints what happens; sends a tone while talking.

use std::io::{BufRead, Read, Write};
use std::net::TcpStream;
use std::sync::mpsc::{channel, RecvTimeoutError};
use std::time::{Duration, Instant};

use anyphone_headset::host::{Host, News, Want, COMMAND, DATA, EVENT, VOICE};

enum In {
    Packet(u8, Vec<u8>),
    Word(String),
}

fn main() -> std::io::Result<()> {
    let at = std::env::args().nth(1).unwrap_or_else(|| "127.0.0.1:6402".into());
    let mut radio = TcpStream::connect(at)?;
    radio.set_nodelay(true)?;
    let mut from = radio.try_clone()?;
    let (tx, rx) = channel();
    let words = tx.clone();
    std::thread::spawn(move || {
        for l in std::io::stdin().lock().lines().map_while(Result::ok) {
            let _ = words.send(In::Word(l));
        }
    });
    std::thread::spawn(move || loop {
        let mut kind = [0u8; 1];
        if from.read_exact(&mut kind).is_err() {
            return;
        }
        let n = match kind[0] {
            EVENT => 2,
            DATA => 4,
            VOICE => 3,
            _ => return,
        };
        let mut p = vec![0u8; n];
        if from.read_exact(&mut p).is_err() {
            return;
        }
        let more = match kind[0] {
            DATA => usize::from(u16::from_le_bytes([p[2], p[3]])),
            _ => usize::from(p[n - 1]),
        };
        p.resize(n + more, 0);
        if from.read_exact(&mut p[n..]).is_err() || tx.send(In::Packet(kind[0], p)).is_err() {
            return;
        }
    });
    let start = Instant::now();
    let shows = std::env::var_os("TRACE").is_some();
    let mut host = Host::new("Sample Mac", None);
    let (mut heard, mut loud, mut t) = (0usize, 0u32, 0usize);
    let mut last = Instant::now();
    loop {
        match rx.recv_timeout(Duration::from_millis(10)) {
            Ok(In::Packet(k, p)) => {
                if shows && k != VOICE {
                    println!("{:7} < {k} {p:02x?}", start.elapsed().as_millis());
                }
                host.take(k, &p, Instant::now());
            }
            Ok(In::Word(w)) => match w.as_str() {
                "open" => host.open_for_pairing(true),
                // Findable by anybody, which the headset itself never is: for a phone without the app.
                "show" => radio.write_all(&[COMMAND, 0x1a, 0x0c, 1, 3])?,
                "close" => host.open_for_pairing(false),
                "yes" => host.compared(true),
                "near" => host.want(Want::Near, false, Instant::now()),
                "talk" => host.want(Want::Voices, false, Instant::now()),
                "answer" => host.want(Want::Voices, true, Instant::now()),
                "off" => host.want(Want::Nothing, false, Instant::now()),
                _ => return Ok(()),
            },
            Err(RecvTimeoutError::Timeout) => {}
            Err(RecvTimeoutError::Disconnected) => return Ok(()),
        }
        host.tick(Instant::now());
        while last.elapsed() > Duration::from_millis(10) {
            last += Duration::from_millis(10);
            let pcm: Vec<i16> = (0..480)
                .map(|i| {
                    (((t + i) as f32 * 440.0 * std::f32::consts::TAU / 48000.0).sin() * 8000.0)
                        as i16
                })
                .collect();
            t += 480;
            host.say_sound(&pcm);
        }
        for n in std::mem::take(&mut host.news) {
            match n {
                News::Radio(k, p) => {
                    if shows && k != VOICE {
                        println!(
                            "{:7} > {k} {:02x?}",
                            start.elapsed().as_millis(),
                            &p[..p.len().min(40)]
                        );
                    }
                    debug_assert!(matches!(k, COMMAND | DATA | VOICE));
                    radio.write_all(&[&[k][..], &p].concat())?;
                }
                News::Sound(s) => {
                    heard += s.len();
                    loud =
                        loud.max(s.iter().map(|v| u32::from(v.unsigned_abs())).max().unwrap_or(0));
                    if heard >= 16000 {
                        println!("{:7} heard a second, peak {loud}", start.elapsed().as_millis());
                        (heard, loud) = (0, 0);
                    }
                }
                other => println!("{:7} {other:x?}", start.elapsed().as_millis()),
            }
            std::io::stdout().flush()?;
        }
    }
}
