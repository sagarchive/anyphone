// crates/core/src/dial.rs
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
//! Keeping two devices connected.
//!
//! TCP doubles its retry interval after every loss, so a connection that sat through a 30 s Wi-Fi
//! gap may stay quiet for another 20 s after the radio is back. Nothing can shorten that timer
//! from outside, so on silence the dialing side opens a fresh connection next to the old one, and
//! the first to authenticate wins.

use std::io;
use std::net::{IpAddr, SocketAddr, TcpListener, TcpStream, UdpSocket};
use std::sync::{Arc, Mutex, PoisonError};
use std::time::{Duration, Instant};

use crate::peer::{Link, Peer};
use crate::secure::{self, Hello, Identity, Key, Secured};
use crate::sys;

const FIRST_TRY: Duration = Duration::from_millis(250);
const SLOWEST_TRY: Duration = Duration::from_secs(2);
/// After this long without an answer the peer is most likely elsewhere. Dialing every two seconds
/// all day would drain a phone for nothing, so from here on the operating system's network events
/// (`Peer::nudge`) do the work, with a rare attempt as a safety net.
const EAGER_FOR: Duration = Duration::from_secs(60);
const RARE_TRY: Duration = Duration::from_secs(60);
/// Follows the token when somebody chose Connect, and does not only happen to be reachable.
const CALL: u8 = 1;

/// Keeps `peer` connected by dialing it. Runs until the process ends.
pub struct Dialer {
    addrs: Arc<Mutex<Vec<SocketAddr>>>,
    peer: Arc<Peer>,
    old: Door,
    new: Door,
}

/// Where a call reaches this side, and the token it has to bring.
pub type Door = (u16, u64);

impl Dialer {
    /// `door`: the one the other side last heard of, from before this program was started. Only calls use it.
    pub fn spawn(
        peer: Arc<Peer>,
        me: Arc<Identity>,
        name: String,
        addrs: Vec<SocketAddr>,
        door: Option<Door>,
    ) -> io::Result<Self> {
        let addrs = Arc::new(Mutex::new(addrs));
        let learned = Arc::new(Mutex::new(None));
        let any = if has_v6(&addrs) { "[::]" } else { "0.0.0.0" };
        let bind = |port: u16| UdpSocket::bind(format!("{any}:{port}"));
        let knocks = bind(door.map_or(0, |d| d.0)).or_else(|_| bind(0))?;
        let port = knocks.local_addr()?.port();
        let listening = peer.clone();
        let new = (port, peer.epoch);
        let old = door.unwrap_or(new);
        std::thread::Builder::new().name("anyphone-knock".into()).spawn({
            let (a, l) = (addrs.clone(), learned.clone());
            move || hear_knocks(&knocks, &listening, old.1, &a, &l)
        })?;
        let (p, a) = (peer.clone(), addrs.clone());
        std::thread::Builder::new()
            .name("anyphone-dial".into())
            .spawn(move || dial_loop(&p, &me, &name, &a, &learned, port))?;
        Ok(Self { addrs, peer, old, new })
    }

    /// To be kept while disconnected by hand, so that a call still arrives after a restart.
    pub fn door(&self) -> Door {
        // The other side learns the new one with the first connection.
        if self.peer.addr().is_some() {
            self.new
        } else {
            self.old
        }
    }

    /// New addresses, for example from Bonjour after the other device changed networks.
    pub fn set_addrs(&self, addrs: Vec<SocketAddr>) {
        *self.addrs.lock().unwrap_or_else(PoisonError::into_inner) = addrs;
        self.peer.nudge();
    }

    /// Puts the address that just worked first and keeps a few older ones, such as the one at home.
    /// Returns the new list if it changed.
    pub fn worked(&self, addr: SocketAddr) -> Option<Vec<SocketAddr>> {
        let mut addrs = self.addrs.lock().unwrap_or_else(PoisonError::into_inner);
        let new = put_first(&addrs, addr);
        (new != *addrs).then(|| {
            addrs.clone_from(&new);
            new
        })
    }
}

/// The newest first, and a few older ones: at home the one from there still holds.
pub fn put_first(addrs: &[SocketAddr], addr: SocketAddr) -> Vec<SocketAddr> {
    std::iter::once(addr).chain(addrs.iter().copied().filter(|a| *a != addr)).take(4).collect()
}

fn has_v6(addrs: &Mutex<Vec<SocketAddr>>) -> bool {
    addrs.lock().unwrap_or_else(PoisonError::into_inner).iter().any(SocketAddr::is_ipv6)
}

fn dial_loop(
    peer: &Arc<Peer>,
    me: &Identity,
    name: &str,
    addrs: &Mutex<Vec<SocketAddr>>,
    learned: &Mutex<Option<SocketAddr>>,
    knock_port: u16,
) {
    let mut patience = FIRST_TRY;
    let mut seen = 0;
    let mut eager_until = Instant::now() + EAGER_FOR;
    let mut was_up = false;
    loop {
        peer.wait_wanted();
        let nudges = peer.wait_status(|link, _| link != Link::Up);
        // First: for a removed one the waits above no longer wait.
        if peer.is_retired() {
            return;
        }
        if peer.is_parted() {
            continue;
        }
        let started = Instant::now();
        if nudges != seen {
            (seen, patience, eager_until) = (nudges, FIRST_TRY, started + EAGER_FOR);
        }
        // Eager from the moment the link was lost, however long it had lasted.
        if std::mem::take(&mut was_up) {
            eager_until = started + EAGER_FOR;
        }
        let mut targets = addrs.lock().unwrap_or_else(PoisonError::into_inner).clone();
        let new = *learned.lock().unwrap_or_else(PoisonError::into_inner);
        if let Some(new) = new.filter(|n| !targets.contains(n)) {
            targets.insert(0, new);
        }
        targets.retain(|a| !sys::is_mobile(*a));
        if targets.is_empty() {
            // Away from home. The operating system says when there is another network.
            peer.pause(RARE_TRY, nudges);
            continue;
        }
        let share = patience / targets.len().max(1) as u32;
        let connected = targets.iter().any(|addr| {
            TcpStream::connect_timeout(addr, share)
                .and_then(|s| secure::dial(s, me, &peer.key, None, &peer.hello(name, knock_port)))
                .and_then(|c| peer.attach(c))
                .is_ok()
        });
        if connected {
            (patience, was_up) = (FIRST_TRY, true);
        } else {
            let gap = if started < eager_until { patience } else { RARE_TRY };
            peer.pause(gap.saturating_sub(started.elapsed()), nudges);
            patience = (patience * 2).min(SLOWEST_TRY);
        }
    }
}

/// A knock is a hint, never trusted: the worst a forged one can cause is one extra handshake, and
/// it must carry a token only the paired device was told.
///
/// Where it came from is where the other device is now, also on a network neither has used before.
fn hear_knocks(
    socket: &UdpSocket,
    peer: &Arc<Peer>,
    old: u64,
    addrs: &Mutex<Vec<SocketAddr>>,
    learned: &Mutex<Option<SocketAddr>>,
) {
    let mut buf = [0u8; 10];
    while let Ok((n, from)) = socket.recv_from(&mut buf) {
        let token = peer.epoch.to_le_bytes();
        let is_call = n == 9
            && buf[8] == CALL
            && (buf[..8] == token || peer.is_parted() && buf[..8] == old.to_le_bytes());
        if is_call || buf[..n] == token {
            let known = addrs.lock().unwrap_or_else(PoisonError::into_inner).first().copied();
            if let Some(known) = known {
                *learned.lock().unwrap_or_else(PoisonError::into_inner) =
                    Some(SocketAddr::new(from.ip().to_canonical(), known.port()));
            }
            if is_call && peer.is_parted() {
                peer.called();
            }
            peer.nudge();
        }
    }
}

/// Run by the side that cannot dial: while it has something to deliver and the link is silent,
/// it wakes the other side, which may not have noticed that anything is wrong.
pub fn spawn_knocker(peer: Arc<Peer>) -> io::Result<()> {
    std::thread::Builder::new().name("anyphone-knocker".into()).spawn(move || loop {
        let nudges = peer.wait_status(|link, settled| link != Link::Up && !settled);
        if peer.is_retired() {
            return;
        }
        let (started, mut wait) = (Instant::now(), FIRST_TRY);
        while peer.link() != Link::Up && !peer.is_settled() && !peer.is_retired() {
            if let Some((addr, token)) = peer.knock_target().filter(|_| !peer.is_parted()) {
                let _best_effort = knock(addr, &token.to_le_bytes());
            }
            peer.pause(wait, nudges);
            let slowest = if started.elapsed() < EAGER_FOR { SLOWEST_TRY } else { RARE_TRY };
            wait = (wait * 2).min(slowest);
        }
    })?;
    Ok(())
}

/// Tells the other side once that this one is reachable (again), also with nothing to deliver.
pub fn knock_now(peer: &Peer) {
    if let Some((addr, token)) = peer.knock_target().filter(|_| !peer.is_parted()) {
        knock_around(addr, &token.to_le_bytes());
    }
}

/// Somebody chose Connect here. The only knock that a device disconnected by hand obeys.
///
/// `wide`: also at every address around. A device that is disconnected does not tell when it gets a new one.
pub fn call(peer: &Peer, wide: bool) {
    let Some((addr, token)) = peer.knock_target() else { return };
    let what = [&token.to_le_bytes()[..], &[CALL]].concat();
    knock_around(addr, &what);
    if wide {
        for ip in sys::gateway().into_iter().flat_map(neighbours) {
            let _best_effort = knock(SocketAddr::new(ip, addr.port()), &what);
        }
    }
}

// ponytail: the 254 addresses of a home network; a larger one needs the netmask.
fn neighbours(gateway: IpAddr) -> Vec<IpAddr> {
    let IpAddr::V4(g) = gateway else { return Vec::new() };
    let [a, b, c, _] = g.octets();
    (1..255).map(|d| IpAddr::from([a, b, c, d])).collect()
}

fn knock_around(addr: SocketAddr, what: &[u8]) {
    let _best_effort = knock(addr, what);
    // On the phone's own hotspot the phone is the gateway, at an address nobody knew before.
    if let Some(gateway) = sys::gateway().filter(|g| *g != addr.ip()) {
        let _best_effort = knock(SocketAddr::new(gateway, addr.port()), what);
    }
}

/// The same, where the app knows the other device to be.
pub fn knock_at(peer: &Peer, at: IpAddr) {
    if let Some((addr, token)) = peer.knock_target().filter(|_| !peer.is_parted()) {
        let _best_effort = knock(SocketAddr::new(at, addr.port()), &token.to_le_bytes());
    }
}

fn knock(addr: SocketAddr, what: &[u8]) -> io::Result<usize> {
    let bind = if addr.is_ipv6() { "[::]:0" } else { "0.0.0.0:0" };
    UdpSocket::bind(bind)?.send_to(what, addr)
}

/// Decides who may connect.
pub trait Gate: Send + Sync {
    /// The QR secret while pairing is open.
    fn secret(&self) -> Option<Key>;
    /// Our hello for this device, or `None` to refuse it.
    fn authorize(&self, key: &Key, pairing: bool) -> Option<Hello>;
    fn connected(&self, conn: Secured);
}

/// Accepts connections until the listener is beyond saving.
pub fn listen(listener: &TcpListener, me: &Arc<Identity>, gate: &Arc<dyn Gate>) -> io::Error {
    let mut failures = 0;
    loop {
        let stream = match listener.accept() {
            Ok((stream, _)) => stream,
            // Running out of descriptors, or a caller that hung up, passes. Only an endless
            // series means the socket itself is gone.
            Err(e) => {
                failures += 1;
                if failures > 50 {
                    return e;
                }
                std::thread::sleep(Duration::from_millis(100));
                continue;
            }
        };
        failures = 0;
        let (me, gate) = (me.clone(), gate.clone());
        // One short-lived thread per handshake, so a stranger that connects and says nothing
        // cannot hold up the real device.
        let spawned = std::thread::Builder::new().name("anyphone-accept".into()).spawn(move || {
            let secret = gate.secret();
            let auth = |key: &Key, pairing| gate.authorize(key, pairing);
            if let Ok(conn) = secure::accept(stream, &me, secret.as_ref(), auth) {
                gate.connected(conn);
            }
        });
        if let Err(e) = spawned {
            return e;
        }
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;
    use crate::peer::{Handler, Tuning};

    struct Nobody;
    impl Handler for Nobody {
        fn on_message(&self, _peer: &Arc<Peer>, _message: crate::state::Message) {}
    }

    #[test]
    fn the_address_that_worked_comes_first_and_home_is_kept() {
        let [home, cafe]: [SocketAddr; 2] =
            ["192.168.1.2:47800", "10.0.0.9:47800"].map(|a| a.parse().unwrap());
        assert_eq!(put_first(&[home], cafe), [cafe, home]);
        assert_eq!(put_first(&[cafe, home], home), [home, cafe]);
        let many = [home, cafe, "10.0.0.1:1".parse().unwrap(), "10.0.0.2:1".parse().unwrap()];
        assert_eq!(put_first(&many, "10.0.0.3:1".parse().unwrap()).len(), 4);
    }

    #[test]
    fn a_call_reaches_the_whole_home_network() {
        let all = neighbours([192, 168, 1, 1].into());
        assert_eq!(all.len(), 254);
        assert!(all.contains(&[192, 168, 1, 109].into()));
        assert!(neighbours("fe80::1".parse().unwrap()).is_empty());
    }

    #[test]
    fn a_knock_tells_where_the_other_device_is_now() {
        let peer = Peer::new([7; 32], 5, Box::new(Nobody), Tuning::default());
        let (addrs, learned) =
            (Mutex::new(vec!["192.0.2.1:47800".parse().unwrap()]), Mutex::new(None));
        let socket = UdpSocket::bind("127.0.0.1:0").unwrap();
        socket.set_read_timeout(Some(Duration::from_millis(200))).unwrap();
        let at = socket.local_addr().unwrap();
        knock(at, &(peer.epoch ^ 1).to_le_bytes()).unwrap();
        hear_knocks(&socket, &peer, peer.epoch, &addrs, &learned);
        assert_eq!(*learned.lock().unwrap(), None, "a wrong token teaches nothing");
        knock(at, &peer.epoch.to_le_bytes()).unwrap();
        hear_knocks(&socket, &peer, peer.epoch, &addrs, &learned);
        assert_eq!(*learned.lock().unwrap(), Some("127.0.0.1:47800".parse().unwrap()));
    }
}
