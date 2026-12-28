// crates/netlab/src/cost.rs
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
//! Processor time to move one gigabyte through the complete stack, both ends together, with no
//! radio in the way. Compare with `bench/Cost.java`.

use std::sync::atomic::Ordering;
use std::time::{Duration, Instant};

use anyphone_core::peer::Tuning;

use crate::ours;
use crate::radio::{Net, Radio, A};

pub fn run(radio: Radio) {
    loopback();
    bare_tcp(radio);
    over_radio(radio);
}

/// The same work at the speed a phone actually sees. Wake-ups weigh more here, because data
/// trickles in instead of arriving in floods.
fn over_radio(radio: Radio) {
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
    let bytes = ours::flood(&phone.peer, &mac.peer);
    report("ours", &bytes);
}

/// Run time of the connection threads of both ends, without the emulator's.
fn own_threads_cpu() -> Duration {
    let ours = |dir: &std::path::Path| {
        let name = std::fs::read_to_string(dir.join("comm")).ok()?;
        let stat = std::fs::read_to_string(dir.join("schedstat")).ok()?;
        name.starts_with("anyphone").then(|| stat.split(' ').next()?.parse::<u64>().ok())?
    };
    let tasks = std::fs::read_dir("/proc/self/task").unwrap().flatten();
    Duration::from_nanos(tasks.filter_map(|t| ours(&t.path())).sum())
}

/// Control: nothing but `write` and `read` in 48 KiB pieces, so the price of the emulated network
/// card and the kernel's TCP can be told apart from ours.
fn bare_tcp(radio: Radio) {
    use std::io::{Read, Write};
    let net = Net::new(radio);
    let l = net.a.run(|| std::net::TcpListener::bind((A, 5000)).unwrap());
    let mut out = net.b.run(|| std::net::TcpStream::connect((A, 5000)).unwrap());
    let mut inn = l.accept().unwrap().0;
    let got = std::sync::Arc::new(std::sync::atomic::AtomicU64::new(0));
    let count = got.clone();
    let start = |name: &str, f: Box<dyn FnOnce() + Send>| {
        std::thread::Builder::new().name(name.into()).spawn(f).unwrap();
    };
    start("anyphone-ctl-w", Box::new(move || while out.write_all(&[0u8; 48 * 1024]).is_ok() {}));
    start(
        "anyphone-ctl-r",
        Box::new(move || {
            let mut buf = vec![0u8; 128 * 1024];
            while let Ok(n @ 1..) = inn.read(&mut buf) {
                count.fetch_add(n as u64, Ordering::Relaxed);
            }
        }),
    );
    report("bare TCP copy", &got);
}

fn report(what: &str, bytes: &std::sync::atomic::AtomicU64) {
    std::thread::sleep(Duration::from_secs(2));
    let (cpu, t, b) = (own_threads_cpu(), Instant::now(), bytes.load(Ordering::Relaxed));
    std::thread::sleep(Duration::from_secs(5));
    let mb = (bytes.load(Ordering::Relaxed) - b) as f64 / 1e6;
    let (used, secs) = ((own_threads_cpu() - cpu).as_secs_f64(), t.elapsed().as_secs_f64());
    println!(
        "  at Wi-Fi speed, {what:<16} {:.0} MB/s, {:.2} s per GB, {:.1}% of one core per device",
        mb / secs,
        used / mb * 1e3,
        used / secs * 50.0
    );
}

fn loopback() {
    let ids = ours::ids();
    let mac = ours::end(ids.phone.public, 1, Tuning::default());
    let phone = ours::end(ids.mac.public, 2, Tuning::default());
    let addr = ours::serve(&mac.peer, ids.mac, ([127, 0, 0, 1], 0).into());
    let _dialer = ours::connect(&phone.peer, ids.phone, addr);
    assert!(phone.peer.wait_up(Duration::from_secs(5)));
    let idle = process_cpu();
    std::thread::sleep(Duration::from_secs(3));
    println!(
        "  idle, connected: {:?} of processor time in 3 s, {} KB resident",
        process_cpu() - idle,
        resident_kb()
    );
    let bytes = ours::flood(&phone.peer, &mac.peer);
    std::thread::sleep(Duration::from_secs(2));
    let (cpu, t, b) = (process_cpu(), Instant::now(), bytes.load(Ordering::Relaxed));
    std::thread::sleep(Duration::from_secs(5));
    let gb = (bytes.load(Ordering::Relaxed) - b) as f64 / 1e9;
    let used = (process_cpu() - cpu).as_secs_f64();
    println!(
        "  Rust, full stack: {:.0} MB/s, {:.2} s of processor time per GB",
        gb * 1e3 / t.elapsed().as_secs_f64(),
        used / gb
    );
}

fn process_cpu() -> Duration {
    // SAFETY: `t` is live and the clock id is valid.
    unsafe {
        let mut t: libc::timespec = std::mem::zeroed();
        libc::clock_gettime(libc::CLOCK_PROCESS_CPUTIME_ID, &mut t);
        Duration::new(t.tv_sec as u64, t.tv_nsec as u32)
    }
}

fn resident_kb() -> u64 {
    let status = std::fs::read_to_string("/proc/self/status").unwrap();
    let line = status.lines().find(|l| l.starts_with("VmRSS")).unwrap();
    line.split_whitespace().nth(1).unwrap().parse().unwrap()
}
