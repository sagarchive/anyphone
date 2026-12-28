// crates/netlab/src/calibrate.rs
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
//! Before trusting any result: does the emulated link behave as configured?

use std::io::{Read, Write};
use std::net::{TcpListener, TcpStream};
use std::sync::atomic::Ordering;
use std::time::{Duration, Instant};

use crate::radio::{Net, Radio, A};
use crate::stats::Samples;

pub fn run(radio: Radio) {
    let net = Net::new(radio);
    let listener = net.a.run(|| TcpListener::bind((A, 5000)).unwrap());
    let (mut out, mut inn) =
        (net.b.run(|| TcpStream::connect((A, 5000)).unwrap()), listener.accept().unwrap().0);
    out.set_nodelay(true).unwrap();
    inn.set_nodelay(true).unwrap();
    let mut echo = inn.try_clone().unwrap();
    let t = std::thread::spawn(move || {
        let mut b = [0u8; 1];
        for _ in 0..200 {
            echo.read_exact(&mut b).unwrap();
            echo.write_all(&b).unwrap();
        }
    });
    let mut rtt = Samples::default();
    for _ in 0..200 {
        let t = Instant::now();
        out.write_all(&[1]).unwrap();
        out.read_exact(&mut [0u8; 1]).unwrap();
        rtt.push(t.elapsed());
        std::thread::sleep(Duration::from_millis(3));
    }
    t.join().unwrap();
    let writer = std::thread::spawn(move || {
        let chunk = vec![0u8; 256 * 1024];
        while out.write_all(&chunk).is_ok() {}
    });
    let mut buf = vec![0u8; 1 << 20];
    let warm = Instant::now();
    while warm.elapsed() < Duration::from_secs(1) {
        let _warming_up = inn.read(&mut buf).unwrap();
    }
    let (start, mut bytes) = (Instant::now(), 0);
    while start.elapsed() < Duration::from_secs(4) {
        bytes += inn.read(&mut buf).unwrap();
    }
    let rate = bytes as f64 / start.elapsed().as_secs_f64();
    drop(inn);
    writer.join().unwrap();
    println!(
        "link: {:.0} Mbit/s, {:?} each way, queue {}, burst {:?}, loss {}%",
        radio.rate / 1e6,
        radio.delay,
        radio.queue,
        radio.burst,
        radio.loss * 100.0
    );
    println!("  idle round trip  p50 {}  p99 {}", rtt.show(0.5), rtt.show(0.99));
    println!(
        "  raw TCP          {:.1} MB/s of {:.1} possible; queue reached {} packets",
        rate / 1e6,
        radio.rate / 8e6 * 1448.0 / 1540.0,
        net.deepest_queue.load(Ordering::Relaxed)
    );
}
