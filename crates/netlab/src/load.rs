// crates/netlab/src/load.rs
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
//! How long does a tap or a clipboard change take to arrive while a large file is copying?

use std::io::{BufReader, Read, Write};
use std::net::{TcpListener, TcpStream};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::mpsc::{channel, sync_channel, Receiver};
use std::sync::Arc;
use std::time::{Duration, Instant};

use anyphone_core::peer::Tuning;
use anyphone_core::wire::Class;

use crate::ours;
use crate::radio::{Net, Radio, A};
use crate::stats::Samples;

const WARM_UP: Duration = Duration::from_secs(2);
const RUN: Duration = Duration::from_secs(8);
const GAP: Duration = Duration::from_millis(17);

pub enum Design {
    /// Everything through one queue into one socket.
    OneSocket,
    /// A second connection for urgent messages, the usual advice.
    TwoSockets,
    Ours(Tuning),
}

struct Rig {
    send: Box<dyn FnMut(Vec<u8>)>,
    arrivals: Receiver<(Instant, Vec<u8>)>,
    bytes: Arc<AtomicU64>,
    _keep: Box<dyn std::any::Any>,
}

/// `copying: false` gives the floor: the same messages on an otherwise idle link.
pub fn run(name: &str, radio: Radio, design: &Design, copying: bool) {
    let net = Net::new(radio);
    let mut rig = match design {
        Design::OneSocket => plain(&net, false),
        Design::TwoSockets => plain(&net, true),
        Design::Ours(t) => anyphone(&net, *t, copying),
    };
    std::thread::sleep(WARM_UP);
    let zero = Instant::now();
    let before = rig.bytes.load(Ordering::Relaxed);
    let mut sent = 0u32;
    while zero.elapsed() < RUN {
        (rig.send)((zero.elapsed().as_nanos() as u64).to_le_bytes().to_vec());
        sent += 1;
        std::thread::sleep(GAP);
    }
    let rate = (rig.bytes.load(Ordering::Relaxed) - before) as f64 / zero.elapsed().as_secs_f64();
    // A copy that has stopped makes every delay look excellent.
    assert!(!copying || rate > radio.rate / 8.0 / 4.0, "{name}: copy stalled at {rate:.0} B/s");
    let mut lat = Samples::default();
    for _ in 0..sent {
        let (at, body) = rig.arrivals.recv_timeout(Duration::from_secs(5)).unwrap();
        let stamp = u64::from_le_bytes(body[..8].try_into().unwrap());
        lat.push(at.duration_since(zero).saturating_sub(Duration::from_nanos(stamp)));
    }
    println!(
        "  {name:<44} {:>9} {:>9} {:>9} {:>7.1} MB/s",
        lat.show(0.5),
        lat.show(0.95),
        lat.show(0.99),
        rate / 1e6
    );
}

fn plain(net: &Net, two: bool) -> Rig {
    let listener = net.a.run(|| TcpListener::bind((A, 5000)).unwrap());
    let open = || {
        let out = net.b.run(|| TcpStream::connect((A, 5000)).unwrap());
        out.set_nodelay(true).unwrap();
        (out, listener.accept().unwrap().0)
    };
    let bytes = Arc::new(AtomicU64::new(0));
    let (atx, arrivals) = channel();
    // Frame: length, then body. Bodies of 8 bytes are messages.
    let read = |s: TcpStream, bytes: Arc<AtomicU64>, atx: std::sync::mpsc::Sender<_>| {
        std::thread::spawn(move || {
            let mut s = BufReader::with_capacity(128 * 1024, s);
            let mut len = [0u8; 4];
            while s.read_exact(&mut len).is_ok() {
                let mut body = vec![0u8; u32::from_le_bytes(len) as usize];
                if s.read_exact(&mut body).is_err() {
                    break;
                }
                if body.len() == 8 {
                    let _ = atx.send((Instant::now(), body));
                } else {
                    bytes.fetch_add(body.len() as u64, Ordering::Relaxed);
                }
            }
        });
    };
    let write = |mut s: TcpStream, depth: usize| {
        let (tx, rx) = sync_channel::<Vec<u8>>(depth);
        std::thread::spawn(move || {
            for body in rx {
                let frame = [&(body.len() as u32).to_le_bytes()[..], &body].concat();
                if s.write_all(&frame).is_err() {
                    break;
                }
            }
        });
        tx
    };
    let (out, inn) = open();
    read(inn, bytes.clone(), atx.clone());
    // One megabyte of read-ahead, the same as ours.
    let bulk = write(out, 64);
    let urgent = if two {
        let (out, inn) = open();
        read(inn, bytes.clone(), atx);
        write(out, 64)
    } else {
        bulk.clone()
    };
    std::thread::spawn(move || while bulk.send(vec![0u8; 16 * 1024]).is_ok() {});
    Rig {
        send: Box::new(move |m| urgent.send(m).unwrap()),
        arrivals,
        bytes,
        _keep: Box::new(listener),
    }
}

fn anyphone(net: &Net, tuning: Tuning, copying: bool) -> Rig {
    let ids = ours::ids();
    let mac = ours::end(ids.phone.public, 1, tuning);
    let phone = ours::end(ids.mac.public, 2, tuning);
    let addr = (A.parse::<std::net::IpAddr>().unwrap(), 5000).into();
    let (p, id) = (mac.peer.clone(), ids.mac);
    net.a.run(move || ours::serve(&p, id, addr));
    let (p, id) = (phone.peer.clone(), ids.phone);
    let dialer = net.b.run(move || ours::connect(&p, id, addr));
    assert!(phone.peer.wait_up(Duration::from_secs(5)));
    let bytes =
        if copying { ours::flood(&phone.peer, &mac.peer) } else { Arc::new(AtomicU64::new(0)) };
    let sender = phone.peer.clone();
    Rig {
        send: Box::new(move |m| sender.send(Class::Interactive, 1, m).unwrap()),
        arrivals: mac.arrivals,
        bytes,
        _keep: Box::new(dialer),
    }
}
