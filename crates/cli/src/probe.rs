// crates/cli/src/probe.rs
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
//! Measures the real link between two devices the way the lab measures the emulated one.

use std::io;
use std::sync::mpsc::Receiver;
use std::time::{Duration, Instant};

use anyphone_core::peer::Peer;
use anyphone_core::wire::{Class, MAX_BODY};

use crate::node::{Node, Note, ECHO, FLOOD};

const RUN: Duration = Duration::from_secs(8);
const GAP: Duration = Duration::from_millis(17);

pub fn run(node: &Node) -> io::Result<()> {
    println!("{:<28} {:>9} {:>9} {:>9}", "round trip of a tap", "p50", "p95", "p99");
    show("link idle", &mut echoes(&node.peer, &node.notes)?);
    let id = getrandom::u64().map_err(io::Error::other)?;
    let send = |body: Vec<u8>| node.peer.send(Class::Normal, FLOOD, body);
    send(id.to_le_bytes().to_vec()).map_err(|e| io::Error::other(format!("{e:?}")))?;
    let generation = node.peer.bulk_start(id, 0);
    let feeder = node.peer.clone();
    let started = Instant::now();
    let feed = std::thread::spawn(move || {
        let mut chunks = 0u64;
        while feeder.bulk_push(generation, vec![0x5a; MAX_BODY]) {
            chunks += 1;
        }
        chunks
    });
    let mut during = echoes(&node.peer, &node.notes)?;
    let seconds = started.elapsed().as_secs_f64();
    node.peer.bulk_stop(id);
    let chunks = feed.join().map_err(|_| io::Error::other("feeder stopped"))?;
    show("while copying a large file", &mut during);
    println!("copy speed: {:.0} MB/s", chunks as f64 * MAX_BODY as f64 / 1e6 / seconds);
    Ok(())
}

fn echoes(peer: &Peer, notes: &Receiver<Note>) -> io::Result<Vec<Duration>> {
    let (started, mut samples) = (Instant::now(), Vec::new());
    while started.elapsed() < RUN {
        let sent = Instant::now();
        peer.send(Class::Interactive, ECHO, vec![0u8; 16])
            .map_err(|e| io::Error::other(format!("{e:?}")))?;
        loop {
            match notes.recv_timeout(Duration::from_secs(10)) {
                Ok(Note::Echoed) => break,
                Ok(_) => {}
                Err(_) => return Err(io::Error::new(io::ErrorKind::TimedOut, "no reply")),
            }
        }
        samples.push(sent.elapsed());
        std::thread::sleep(GAP);
    }
    Ok(samples)
}

fn show(what: &str, samples: &mut [Duration]) {
    samples.sort_unstable();
    let q = |q: f64| {
        let i = (q * (samples.len() - 1) as f64).round() as usize;
        format!("{:.1} ms", samples[i].as_secs_f64() * 1e3)
    };
    println!("{what:<28} {:>9} {:>9} {:>9}", q(0.5), q(0.95), q(0.99));
}
