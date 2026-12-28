// crates/netlab/src/outage.rs
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
//! The radio goes quiet and comes back. How long until a message sent meanwhile arrives?

use std::io::{Read, Write};
use std::net::{TcpListener, TcpStream};
use std::sync::atomic::Ordering;
use std::time::{Duration, Instant};

use anyphone_core::peer::Tuning;
use anyphone_core::wire::Class;

use crate::ours;
use crate::radio::{Net, Radio, A};

const TRIES: usize = 5;

pub fn run(radio: Radio) {
    println!("  {:<34} {:>12} {:>12} {:>12}", "seconds without Wi-Fi", "3", "10", "30");
    type Trial = fn(Radio, Duration, Duration) -> Duration;
    let rows: [(&str, Trial); 3] = [
        ("plain TCP connection, kept open", plain),
        ("ours, phone has something to send", |r, o, j| anyphone(r, o, j, true)),
        ("ours, Mac has something to send", |r, o, j| anyphone(r, o, j, false)),
    ];
    for (name, trial) in rows {
        let cells: Vec<String> = [3u64, 10, 30]
            .map(|secs| {
                // Links are independent, so tries run side by side, each with its own offset
                // against the retry timers.
                let tries: Vec<_> = (0..TRIES)
                    .map(|i| {
                        let jitter = Duration::from_millis(137 * i as u64);
                        std::thread::spawn(move || trial(radio, Duration::from_secs(secs), jitter))
                    })
                    .collect();
                let mut t: Vec<Duration> = tries.into_iter().map(|t| t.join().unwrap()).collect();
                t.sort_unstable();
                format!("{:.2} s", t[TRIES / 2].as_secs_f64())
            })
            .to_vec();
        println!("  {name:<34} {:>12} {:>12} {:>12}", cells[0], cells[1], cells[2]);
    }
    println!("  (median of {TRIES}, counted from the moment the radio is back)");
}

fn gap(net: &Net, outage: Duration, jitter: Duration, send: impl FnOnce()) -> Instant {
    std::thread::sleep(Duration::from_millis(300));
    net.outage.store(true, Ordering::Relaxed);
    std::thread::sleep(Duration::from_millis(100));
    send();
    std::thread::sleep(outage + jitter);
    net.outage.store(false, Ordering::Relaxed);
    Instant::now()
}

fn plain(radio: Radio, outage: Duration, jitter: Duration) -> Duration {
    let net = Net::new(radio);
    let l = net.a.run(|| TcpListener::bind((A, 5000)).unwrap());
    let mut out = net.b.run(|| TcpStream::connect((A, 5000)).unwrap());
    let mut inn = l.accept().unwrap().0;
    let back = gap(&net, outage, jitter, || out.write_all(b"x").unwrap());
    inn.read_exact(&mut [0u8; 1]).unwrap();
    back.elapsed()
}

fn anyphone(radio: Radio, outage: Duration, jitter: Duration, phone_sends: bool) -> Duration {
    let net = Net::new(radio);
    let ids = ours::ids();
    let mac = ours::end(ids.phone.public, 1, Tuning::default());
    let phone = ours::end(ids.mac.public, 2, Tuning::default());
    let addr = (A.parse::<std::net::IpAddr>().unwrap(), 5000).into();
    let (p, id) = (mac.peer.clone(), ids.mac);
    net.a.run(move || ours::serve(&p, id, addr));
    let (p, id) = (phone.peer.clone(), ids.phone);
    let _dialer = net.b.run(move || ours::connect(&p, id, addr));
    assert!(phone.peer.wait_up(Duration::from_secs(5)));
    let (from, to) = if phone_sends { (&phone, &mac) } else { (&mac, &phone) };
    let back = gap(&net, outage, jitter, || {
        from.peer.send(Class::Normal, 1, b"x".to_vec()).unwrap();
    });
    let (at, _) = to.arrivals.recv_timeout(Duration::from_secs(90)).unwrap();
    at.duration_since(back)
}
