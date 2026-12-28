// crates/netlab/src/radio.rs
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
//! An emulated Wi-Fi link between two network namespaces. Both ends run the kernel's own TCP;
//! only the wire is ours: rate, delay, a FIFO queue, bursts, loss and outages.

use std::collections::VecDeque;
use std::ffi::CString;
use std::io;
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd, RawFd};
use std::process::Command;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::mpsc::{channel, Sender};
use std::sync::Arc;
use std::time::{Duration, Instant};

pub const A: &str = "10.77.0.1";
pub const B: &str = "10.77.0.2";
const MTU: usize = 1500;

#[derive(Clone, Copy, Debug)]
pub struct Radio {
    /// Bits per second in each direction.
    pub rate: f64,
    /// One way.
    pub delay: Duration,
    /// Packets the driver or access point will hold.
    pub queue: usize,
    /// Wi-Fi hands over packets in bursts, one per transmit opportunity.
    pub burst: Duration,
    /// Probability that a packet is lost after the radio's own retries.
    pub loss: f64,
}

type Job = Box<dyn FnOnce() + Send>;

/// Runs work on threads that live inside one side's namespace.
#[derive(Clone)]
pub struct Side(Sender<Job>);

impl Side {
    pub fn run<T: Send + 'static>(&self, f: impl FnOnce() -> T + Send + 'static) -> T {
        let (tx, rx) = channel();
        self.0.send(Box::new(move || drop(tx.send(f())))).unwrap();
        rx.recv().unwrap()
    }
}

pub struct Net {
    pub a: Side,
    pub b: Side,
    pub outage: Arc<AtomicBool>,
    pub deepest_queue: Arc<AtomicUsize>,
    stop: Arc<AtomicBool>,
}

impl Drop for Net {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::Relaxed);
    }
}

impl Net {
    pub fn new(radio: Radio) -> Self {
        let (a, tun_a) = side(A, B);
        let (b, tun_b) = side(B, A);
        let net = Self {
            a,
            b,
            outage: Arc::default(),
            deepest_queue: Arc::default(),
            stop: Arc::default(),
        };
        let (tun_a, tun_b) = (Arc::new(tun_a), Arc::new(tun_b));
        for (from, to, seed) in [(tun_a.clone(), tun_b.clone(), 1), (tun_b, tun_a, 2)] {
            let (out, deep, stop) =
                (net.outage.clone(), net.deepest_queue.clone(), net.stop.clone());
            std::thread::spawn(move || carry(&from, &to, radio, &out, &deep, &stop, seed));
        }
        net
    }
}

/// One direction of the air.
fn carry(
    from: &OwnedFd,
    to: &OwnedFd,
    radio: Radio,
    outage: &AtomicBool,
    deepest: &AtomicUsize,
    stop: &AtomicBool,
    mut seed: u64,
) {
    // A late wake-up would look like extra delay on the link.
    // SAFETY: plain call with a constant argument.
    unsafe { libc::prctl(libc::PR_SET_TIMERSLACK, 1) };
    let epoch = Instant::now();
    let mut queue: VecDeque<(Instant, Instant, Vec<u8>)> = VecDeque::new();
    let mut spare: Vec<Vec<u8>> = Vec::new();
    let mut air_free = epoch;
    while !stop.load(Ordering::Relaxed) {
        let now = Instant::now();
        while queue.front().is_some_and(|(_, due, _)| *due <= now) {
            let (_, _, p) = queue.pop_front().unwrap();
            if !outage.load(Ordering::Relaxed) {
                // SAFETY: the buffer is live and its length is passed with it.
                unsafe { libc::write(to.as_raw_fd(), p.as_ptr().cast(), p.len()) };
            }
            spare.push(p);
        }
        let wait = queue.front().map_or(Duration::from_millis(20), |(_, due, _)| {
            due.saturating_duration_since(Instant::now())
        });
        if !readable(from.as_raw_fd(), wait) {
            continue;
        }
        for _ in 0..32 {
            let mut p = spare.pop().unwrap_or_default();
            p.resize(MTU, 0);
            // SAFETY: the buffer is live and its length is passed with it.
            let n = unsafe { libc::read(from.as_raw_fd(), p.as_mut_ptr().cast(), MTU) };
            if n <= 0 {
                spare.push(p);
                break;
            }
            p.truncate(n as usize);
            let now = Instant::now();
            let waiting = queue.iter().rev().take_while(|(leaves, _, _)| *leaves > now).count();
            deepest.fetch_max(waiting, Ordering::Relaxed);
            seed ^= seed << 13;
            seed ^= seed >> 7;
            seed ^= seed << 17;
            let lost = (seed >> 11) as f64 / (1u64 << 53) as f64 >= 1.0 - radio.loss;
            if outage.load(Ordering::Relaxed) || lost || waiting >= radio.queue {
                spare.push(p);
                continue;
            }
            // 40 bytes stand in for radio framing.
            let airtime = Duration::from_secs_f64((n as f64 + 40.0) * 8.0 / radio.rate);
            air_free = air_free.max(now) + airtime;
            let burst = radio.burst.as_nanos().max(1);
            let slot = (air_free - epoch).as_nanos().div_ceil(burst) * burst;
            let due = epoch + Duration::from_nanos(slot as u64) + radio.delay;
            queue.push_back((air_free, due, p));
        }
    }
}

fn readable(fd: RawFd, wait: Duration) -> bool {
    let mut p = libc::pollfd { fd, events: libc::POLLIN, revents: 0 };
    let t = libc::timespec { tv_sec: wait.as_secs() as _, tv_nsec: wait.subsec_nanos().into() };
    // SAFETY: both pointers refer to live locals and the count matches.
    unsafe { libc::ppoll(&mut p, 1, &t, std::ptr::null()) > 0 }
}

/// Starts a thread in a namespace of its own, holding one end of the link.
fn side(own: &'static str, other: &'static str) -> (Side, OwnedFd) {
    let (tx, jobs) = channel::<Job>();
    let (ftx, frx) = channel();
    std::thread::spawn(move || {
        // SAFETY: affects only this thread and those it starts.
        assert_eq!(
            unsafe { libc::unshare(libc::CLONE_NEWNET) },
            0,
            "{}",
            io::Error::last_os_error()
        );
        let tun = open_tun("wifi0");
        for args in [
            "link set lo up".to_owned(),
            format!("addr add {own} peer {other} dev wifi0"),
            format!("link set wifi0 mtu {MTU} txqueuelen 100 up"),
        ] {
            assert!(Command::new("ip").args(args.split(' ')).status().unwrap().success());
        }
        ftx.send(tun).unwrap();
        for job in jobs {
            job();
        }
    });
    (Side(tx), frx.recv().unwrap())
}

fn open_tun(name: &str) -> OwnedFd {
    let path = CString::new("/dev/net/tun").unwrap();
    // SAFETY: valid path; the result is checked before it is owned.
    let fd =
        unsafe { libc::open(path.as_ptr(), libc::O_RDWR | libc::O_NONBLOCK | libc::O_CLOEXEC) };
    assert!(fd >= 0, "{}", io::Error::last_os_error());
    // SAFETY: just opened, owned by nobody else.
    let fd = unsafe { OwnedFd::from_raw_fd(fd) };
    // SAFETY: all-zero is a valid `ifreq`.
    let mut req: libc::ifreq = unsafe { std::mem::zeroed() };
    for (to, from) in req.ifr_name.iter_mut().zip(name.bytes()) {
        *to = from as libc::c_char;
    }
    req.ifr_ifru.ifru_flags = (libc::IFF_TUN | libc::IFF_NO_PI) as i16;
    // SAFETY: `req` is live and is the type this request expects.
    let rc = unsafe { libc::ioctl(fd.as_raw_fd(), libc::TUNSETIFF as _, &mut req) };
    assert_eq!(rc, 0, "{}", io::Error::last_os_error());
    fd
}
