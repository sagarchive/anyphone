// crates/core/tests/devices.rs
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
//! Two devices over real sockets, through a relay that can cut or freeze the path.
#![allow(clippy::unwrap_used, clippy::expect_used)]

use std::io::{self, Read, Write};
use std::net::{Shutdown, SocketAddr, TcpListener, TcpStream};
use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::{channel, Receiver, Sender};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use anyphone_core::dial::{listen, spawn_knocker, Dialer, Gate};
use anyphone_core::files::{FileEvent, Files, KINDS};
use anyphone_core::peer::{Handler, Link, Peer, Tuning};
use anyphone_core::secure::{accept, dial, Hello, Identity, Key, Secured};
use anyphone_core::state::Message;
use anyphone_core::wire::Class;

struct Device {
    peer: Arc<Peer>,
    files: Arc<Files>,
    messages: Receiver<Vec<u8>>,
    events: Receiver<FileEvent>,
}

struct Hooks {
    files: Arc<Files>,
    messages: Mutex<Sender<Vec<u8>>>,
}

impl Handler for Hooks {
    fn on_message(&self, peer: &Arc<Peer>, m: Message) {
        if KINDS.contains(&m.kind) {
            self.files.on_message(peer, &m);
        } else {
            let _ = self.messages.lock().unwrap().send(m.body);
        }
    }

    fn on_up(&self, peer: &Arc<Peer>, restarted: bool) {
        self.files.on_up(peer, restarted);
    }
}

fn device(peer_key: Key, epoch: u64, dir: &Path) -> Device {
    let (etx, events) = channel();
    let (mtx, messages) = channel();
    let files = Files::new(dir.to_owned(), etx);
    let hooks = Hooks { files: files.clone(), messages: Mutex::new(mtx) };
    let peer = Peer::new(peer_key, epoch, Box::new(hooks), Tuning::default());
    Device { peer, files, messages, events }
}

struct OnePeer(Arc<Peer>);

impl Gate for OnePeer {
    fn secret(&self) -> Option<Key> {
        None
    }

    fn authorize(&self, key: &Key, _pairing: bool) -> Option<Hello> {
        (*key == self.0.key).then(|| self.0.hello("mac", 0))
    }

    fn connected(&self, conn: Secured) {
        self.0.attach(conn).unwrap();
    }
}

/// Listens on loopback; serve() can be repeated to imitate an app restart on the same port.
fn serve(peer: &Arc<Peer>, me: &Arc<Identity>, listener: &TcpListener) {
    let (l, me) = (listener.try_clone().unwrap(), me.clone());
    let gate: Arc<dyn Gate> = Arc::new(OnePeer(peer.clone()));
    std::thread::spawn(move || listen(&l, &me, &gate));
    spawn_knocker(peer.clone()).unwrap();
}

/// Copies bytes both ways. `freeze` swallows nothing and forwards nothing, like a dead radio.
struct Relay {
    addr: SocketAddr,
    pairs: Arc<Mutex<Vec<TcpStream>>>,
    frozen: Arc<AtomicBool>,
}

impl Relay {
    fn new(target: SocketAddr) -> Self {
        let l = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = l.local_addr().unwrap();
        let pairs: Arc<Mutex<Vec<TcpStream>>> = Arc::default();
        let frozen = Arc::new(AtomicBool::new(false));
        let (p, f) = (pairs.clone(), frozen.clone());
        std::thread::spawn(move || {
            for a in l.incoming().flatten() {
                if f.load(Ordering::SeqCst) {
                    // A dead path answers nothing; closing is the closest a relay can do.
                    continue;
                }
                let b = TcpStream::connect(target).unwrap();
                p.lock().unwrap().extend([a.try_clone().unwrap(), b.try_clone().unwrap()]);
                let gate = Arc::new(AtomicBool::new(false));
                for (from, to) in [(a.try_clone().unwrap(), b.try_clone().unwrap()), (b, a)] {
                    let (f, dead) = (f.clone(), gate.clone());
                    std::thread::spawn(move || pump(from, to, &f, &dead));
                }
            }
        });
        Self { addr, pairs, frozen }
    }

    fn cut(&self) {
        for s in self.pairs.lock().unwrap().drain(..) {
            let _ = s.shutdown(Shutdown::Both);
        }
    }
}

/// Once frozen, a connection stays dead: only a new one gets through.
fn pump(mut from: TcpStream, mut to: TcpStream, frozen: &AtomicBool, dead: &AtomicBool) {
    let mut buf = [0u8; 65536];
    while let Ok(n @ 1..) = from.read(&mut buf) {
        if frozen.load(Ordering::SeqCst) {
            dead.store(true, Ordering::SeqCst);
        }
        if !dead.load(Ordering::SeqCst) && to.write_all(&buf[..n]).is_err() {
            break;
        }
    }
    let _ = to.shutdown(Shutdown::Both);
}

struct Pair {
    mac: Device,
    phone: Device,
    relay: Relay,
    dir: tempfile::TempDir,
    _dialer: Dialer,
}

fn pair() -> Pair {
    let dir = tempfile::tempdir().unwrap();
    let (mac_dir, phone_dir) = (dir.path().join("mac"), dir.path().join("phone"));
    std::fs::create_dir_all(&mac_dir).unwrap();
    std::fs::create_dir_all(&phone_dir).unwrap();
    let mac_id = Arc::new(Identity::generate().unwrap());
    let phone_id = Arc::new(Identity::generate().unwrap());
    let mac = device(phone_id.public, 11, &mac_dir);
    let phone = device(mac_id.public, 22, &phone_dir);
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let relay = Relay::new(listener.local_addr().unwrap());
    serve(&mac.peer, &mac_id, &listener);
    let dialer =
        Dialer::spawn(phone.peer.clone(), phone_id, "phone".into(), vec![relay.addr], None)
            .unwrap();
    assert!(phone.peer.wait_up(Duration::from_secs(5)));
    Pair { mac, phone, relay, dir, _dialer: dialer }
}

const LONG: Duration = Duration::from_secs(20);

fn next(events: &Receiver<FileEvent>) -> FileEvent {
    loop {
        match events.recv_timeout(LONG).unwrap() {
            FileEvent::Progress { done, size, .. } => assert!(done <= size),
            e => return e,
        }
    }
}

fn noise(len: usize) -> Vec<u8> {
    let mut out = vec![0u8; len];
    blake3::Hasher::new().finalize_xof().fill(&mut out);
    out
}

#[test]
fn messages_flow_both_ways() {
    let p = pair();
    let big = noise(3_000_000);
    p.phone.peer.send(Class::Normal, 1, big.clone()).unwrap();
    p.mac.peer.send(Class::Interactive, 1, b"tap".to_vec()).unwrap();
    assert!(p.mac.messages.recv_timeout(LONG).unwrap() == big);
    assert_eq!(p.phone.messages.recv_timeout(LONG).unwrap(), b"tap");
}

#[test]
fn a_file_cut_off_eight_times_arrives_intact() {
    let p = pair();
    let data = noise(300_000_000);
    let src = p.dir.path().join("clip.mov");
    std::fs::write(&src, &data).unwrap();
    p.phone.files.send(&p.phone.peer, &src).unwrap();
    for _ in 0..8 {
        std::thread::sleep(Duration::from_millis(40));
        p.relay.cut();
    }
    let FileEvent::Received { path, size } = next(&p.mac.events) else { panic!("transfer failed") };
    assert_eq!((size, path.file_name().unwrap()), (300_000_000, "clip.mov".as_ref()));
    assert!(std::fs::read(path).unwrap() == data);
    assert!(matches!(next(&p.phone.events), FileEvent::Sent { .. }));
    assert_eq!(p.phone.files.pending(), 0);
}

#[test]
fn many_small_and_empty_files_all_arrive() {
    let p = pair();
    for i in 0..200usize {
        let src = p.dir.path().join(format!("{i}.txt"));
        std::fs::write(&src, noise(i * 37)).unwrap();
        p.mac.files.send(&p.mac.peer, &src).unwrap();
    }
    for _ in 0..200 {
        let FileEvent::Received { path, size } = next(&p.phone.events) else {
            panic!("transfer failed")
        };
        assert!(std::fs::read(&path).unwrap() == noise(size as usize));
    }
}

#[test]
fn a_corrupt_leftover_is_replaced_by_a_clean_copy() {
    let p = pair();
    let data = noise(5_000_000);
    let src = p.dir.path().join("a.bin");
    std::fs::write(&src, &data).unwrap();
    // Learn the id from the first transfer's partial name by planting garbage under every
    // possible part file: here, send once, then plant and send again.
    let id = p.phone.files.send(&p.phone.peer, &src).unwrap();
    next(&p.mac.events);
    next(&p.phone.events);
    let part = p.dir.path().join("mac").join(format!(".{id:016x}.part"));
    std::fs::write(&part, vec![1u8; 2_000_000]).unwrap();
    p.phone.files.send(&p.phone.peer, &src).unwrap();
    assert!(matches!(next(&p.mac.events), FileEvent::Failed { .. }));
    let FileEvent::Received { path, .. } = next(&p.mac.events) else { panic!("retry failed") };
    assert!(path.ends_with("a (1).bin") && std::fs::read(path).unwrap() == data);
}

#[test]
fn either_side_recovers_from_a_silently_dead_path() {
    let p = pair();
    for (from, to) in [(&p.phone, &p.mac), (&p.mac, &p.phone)] {
        // Freeze long enough for the connection to be marked dead, with data on it.
        p.relay.frozen.store(true, Ordering::SeqCst);
        from.peer.send(Class::Normal, 1, b"during the gap".to_vec()).unwrap();
        std::thread::sleep(Duration::from_millis(1500));
        p.relay.frozen.store(false, Ordering::SeqCst);
        let back = Instant::now();
        assert_eq!(to.messages.recv_timeout(LONG).unwrap(), b"during the gap");
        assert!(back.elapsed() < Duration::from_millis(2500), "took {:?}", back.elapsed());
        assert!(to.messages.recv_timeout(Duration::from_millis(300)).is_err(), "delivered twice");
    }
}

// ---- who may connect --------------------------------------------------------------------------

/// The network goes just after something was answered: nothing is owed, so only the nudge tells.
#[test]
fn a_network_lost_right_after_an_answer_is_noticed() {
    let p = pair();
    p.phone.peer.send(Class::Normal, 1, b"battery".to_vec()).unwrap();
    assert_eq!(p.mac.messages.recv_timeout(LONG).unwrap(), b"battery");
    let end = Instant::now() + LONG;
    while !p.phone.peer.is_settled() && Instant::now() < end {
        std::thread::sleep(Duration::from_millis(1));
    }
    p.relay.frozen.store(true, Ordering::SeqCst);
    p.phone.peer.nudge();
    p.phone.peer.drop_if_silent(Duration::from_secs(2));
    assert_ne!(p.phone.peer.link(), Link::Up);
}

fn hello() -> Hello {
    Hello { epoch: 1, settled: [0, 0], knock_port: 0, name: "x".into() }
}

fn handshake(
    dialer: &Identity,
    acceptor: &Arc<Identity>,
    expected: Key,
    offered: Option<Key>,
    wanted: Option<Key>,
) -> (io::Result<Secured>, io::Result<Secured>) {
    let l = TcpListener::bind("127.0.0.1:0").unwrap();
    let addr = l.local_addr().unwrap();
    let me = acceptor.clone();
    let t = std::thread::spawn(move || {
        accept(l.accept().unwrap().0, &me, wanted.as_ref(), |_, _| Some(hello()))
    });
    let d = dial(TcpStream::connect(addr).unwrap(), dialer, &expected, offered.as_ref(), &hello());
    if d.is_err() {
        return (d, t.join().unwrap());
    }
    (d, t.join().unwrap())
}

#[test]
fn only_the_right_keys_and_secret_connect() {
    let phone = Identity::generate().unwrap();
    let mac = Arc::new(Identity::generate().unwrap());
    let stranger = Identity::generate().unwrap();
    let (d, a) = handshake(&phone, &mac, mac.public, None, None);
    assert_eq!((d.unwrap().peer, a.unwrap().peer), (mac.public, phone.public));
    // Someone who answers in place of the Mac cannot complete the handshake.
    let (d, a) = handshake(&phone, &mac, stranger.public, None, None);
    assert!(d.is_err() && a.is_err());
    let (d, a) = handshake(&phone, &mac, mac.public, Some([7; 32]), Some([7; 32]));
    let (d, a) = (d.unwrap(), a.unwrap());
    assert!(d.pairing && a.pairing && d.check == a.check);
    let (_, a) = handshake(&phone, &mac, mac.public, Some([8; 32]), Some([7; 32]));
    assert!(a.is_err(), "wrong QR secret");
    let (_, a) = handshake(&phone, &mac, mac.public, Some([7; 32]), None);
    assert!(a.is_err(), "pairing is closed");
}

/// The first handshake message can be recorded and sent again by anyone. It must not be enough to
/// be taken for the phone, or a replay could push the real phone off its connection.
#[test]
fn a_replayed_handshake_gets_nowhere() {
    let phone = Identity::generate().unwrap();
    let mac = Arc::new(Identity::generate().unwrap());
    for secret in [None, Some([7; 32])] {
        let tap = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = tap.local_addr().unwrap();
        let recorder = std::thread::spawn(move || {
            let mut s = tap.accept().unwrap().0;
            s.set_read_timeout(Some(Duration::from_millis(300))).unwrap();
            let mut first = Vec::new();
            let _timed_out = s.read_to_end(&mut first);
            first
        });
        let real = TcpStream::connect(addr).unwrap();
        assert!(dial(real, &phone, &mac.public, secret.as_ref(), &hello()).is_err());
        let recorded = recorder.join().unwrap();
        assert!(recorded.len() > 100);

        let l = TcpListener::bind("127.0.0.1:0").unwrap();
        let mut attacker = TcpStream::connect(l.local_addr().unwrap()).unwrap();
        attacker.write_all(&recorded).unwrap();
        // The right length for a confirmation, but without the key.
        attacker.write_all(&[&[16, 0][..], &[0xaa; 16]].concat()).unwrap();
        let stream = l.accept().unwrap().0;
        assert!(accept(stream, &mac, secret.as_ref(), |_, _| Some(hello())).is_err());
    }
}

#[test]
fn an_unknown_device_is_refused_and_a_known_one_unaffected() {
    let p = pair();
    let stranger = Identity::generate().unwrap();
    let conn = dial(
        TcpStream::connect(p.relay.addr).unwrap(),
        &stranger,
        &p.phone.peer.key,
        None,
        &hello(),
    );
    assert!(conn.is_err());
    p.phone.peer.send(Class::Normal, 1, b"ok".to_vec()).unwrap();
    assert_eq!(p.mac.messages.recv_timeout(LONG).unwrap(), b"ok");
}
