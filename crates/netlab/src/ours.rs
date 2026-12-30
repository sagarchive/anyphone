// crates/netlab/src/ours.rs
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
//! Two `anyphone-core` peers wired together for measurements.

use std::net::{SocketAddr, TcpListener};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::mpsc::{channel, Receiver, Sender};
use std::sync::{Arc, Mutex};
use std::time::Instant;

use anyphone_core::dial::{listen, spawn_knocker, Dialer, Gate};
use anyphone_core::peer::{Handler, Peer, Tuning};
use anyphone_core::secure::{Hello, Identity, Key, Secured};
use anyphone_core::state::Message;

struct Arrivals(Mutex<Sender<(Instant, Vec<u8>)>>);

impl Handler for Arrivals {
    fn on_message(&self, _: &Arc<Peer>, m: Message) {
        let _receiver_finished = self.0.lock().unwrap().send((Instant::now(), m.body));
    }
}

struct Open(Arc<Peer>);

impl Gate for Open {
    fn secret(&self) -> Option<Key> {
        None
    }

    fn authorize(&self, key: &Key, _: bool) -> Option<Hello> {
        (*key == self.0.key).then(|| self.0.hello("mac", 0))
    }

    fn connected(&self, conn: Secured) {
        self.0.attach(conn).unwrap();
    }
}

pub struct End {
    pub peer: Arc<Peer>,
    pub arrivals: Receiver<(Instant, Vec<u8>)>,
}

pub fn end(remote: Key, epoch: u64, tuning: Tuning) -> End {
    let (tx, arrivals) = channel();
    End { peer: Peer::new(remote, epoch, Box::new(Arrivals(Mutex::new(tx))), tuning), arrivals }
}

pub struct Ids {
    pub mac: Arc<Identity>,
    pub phone: Arc<Identity>,
}

pub fn ids() -> Ids {
    Ids {
        mac: Arc::new(Identity::generate().unwrap()),
        phone: Arc::new(Identity::generate().unwrap()),
    }
}

/// Call on the Mac side's thread.
pub fn serve(peer: &Arc<Peer>, me: Arc<Identity>, addr: SocketAddr) -> SocketAddr {
    let l = TcpListener::bind(addr).unwrap();
    let addr = l.local_addr().unwrap();
    let gate: Arc<dyn Gate> = Arc::new(Open(peer.clone()));
    std::thread::spawn(move || listen(&l, &me, &gate));
    spawn_knocker(peer.clone()).unwrap();
    addr
}

/// Call on the phone side's thread.
pub fn connect(peer: &Arc<Peer>, me: Arc<Identity>, addr: SocketAddr) -> Dialer {
    Dialer::spawn(peer.clone(), me, "phone".into(), vec![addr], None).unwrap()
}

/// Endless file from `from` to `to`; returns the counter of bytes that arrived.
pub fn flood(from: &Arc<Peer>, to: &Arc<Peer>) -> Arc<AtomicU64> {
    let got = Arc::new(AtomicU64::new(0));
    let (tx, rx) = channel::<u64>();
    let count_up = move |chunk: Vec<u8>| {
        let _receiver_finished = tx.send(chunk.len() as u64);
    };
    to.bulk_expect(1, 0, Box::new(count_up));
    let (to, count) = (to.clone(), got.clone());
    std::thread::spawn(move || {
        for n in rx {
            let total = count.fetch_add(n, Ordering::Relaxed) + n;
            if total >> 20 != (total - n) >> 20 {
                to.bulk_consumed(1, total);
            }
        }
    });
    let from = from.clone();
    let generation = from.bulk_start(1, 0);
    std::thread::spawn(move || while from.bulk_push(generation, vec![0u8; 16 * 1024]) {});
    got
}
