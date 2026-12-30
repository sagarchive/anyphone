// crates/cli/src/node.rs
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
//! This device on the network: reacts to messages and decides who may connect.

use std::collections::HashMap;
use std::io;
use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::mpsc::{channel, Receiver, Sender};
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};

use anyphone_core::dial::{spawn_knocker, Gate};
use anyphone_core::files::{FileEvent, Files, KINDS};
use anyphone_core::peer::{Handler, Peer, Tuning};
use anyphone_core::secure::{Hello, Key, Secured};
use anyphone_core::state::Message;
use anyphone_core::wire::Class;

use crate::store::{Known, Store};

/// Kinds used only by this command-line tool.
pub const TEXT: u8 = 2;
pub const ECHO: u8 = 3;
pub const ECHOED: u8 = 4;
pub const FLOOD: u8 = 5;

pub enum Note {
    Up(String),
    Down(String),
    Text(String),
    File(FileEvent),
    Echoed,
}

struct Hooks {
    files: Arc<Files>,
    notes: Mutex<Sender<Note>>,
}

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(PoisonError::into_inner)
}

impl Hooks {
    fn note(&self, n: Note) {
        // The receiver is gone only while the program exits.
        let _ = lock(&self.notes).send(n);
    }
}

fn short(key: &Key) -> String {
    key[..4].iter().map(|b| format!("{b:02x}")).collect()
}

impl Handler for Hooks {
    fn on_message(&self, peer: &Arc<Peer>, m: Message) {
        match m.kind {
            k if KINDS.contains(&k) => self.files.on_message(peer, &m),
            TEXT => self.note(Note::Text(String::from_utf8_lossy(&m.body).into_owned())),
            ECHO => {
                // Full queue: the other side is gone, and so is its interest in this reply.
                let _ = peer.send(Class::Interactive, ECHOED, m.body);
            }
            ECHOED => self.note(Note::Echoed),
            FLOOD => {
                if let Ok(id) = m.body.as_slice().try_into().map(u64::from_le_bytes) {
                    swallow(peer, id);
                }
            }
            // A newer version may say more than this one understands.
            _ => {}
        }
    }

    fn on_up(&self, peer: &Arc<Peer>, restarted: bool) {
        self.files.on_up(peer, restarted);
        self.note(Note::Up(short(&peer.key)));
    }

    fn on_down(&self, _: &Arc<Peer>, reason: &io::Error) {
        self.note(Note::Down(reason.to_string()));
    }
}

/// Receives file bytes and throws them away, to measure the link rather than the disk.
fn swallow(peer: &Arc<Peer>, id: u64) {
    let (total, to) = (AtomicU64::new(0), Arc::downgrade(peer));
    let (tx, rx) = channel::<u64>();
    peer.bulk_expect(
        id,
        0,
        Box::new(move |chunk| {
            let before = total.fetch_add(chunk.len() as u64, Ordering::Relaxed);
            let now = before + chunk.len() as u64;
            if before >> 20 != now >> 20 {
                // Reported from another thread, because this one holds the connection lock.
                let _ = tx.send(now);
            }
        }),
    );
    std::thread::spawn(move || {
        for n in rx {
            if let Some(p) = to.upgrade() {
                p.bulk_consumed(id, n);
            }
        }
    });
}

/// A peer plus its hooks.
pub struct Node {
    pub peer: Arc<Peer>,
    pub files: Arc<Files>,
    pub notes: Receiver<Note>,
}

pub fn node(key: Key, dir: PathBuf) -> io::Result<Node> {
    let (tx, notes) = channel();
    let (peer, files) = build(key, dir, tx)?;
    Ok(Node { peer, files, notes })
}

fn build(key: Key, dir: PathBuf, notes: Sender<Note>) -> io::Result<(Arc<Peer>, Arc<Files>)> {
    let (ftx, frx) = channel();
    let files = Files::new(dir, ftx);
    let forward = notes.clone();
    std::thread::spawn(move || frx.iter().try_for_each(|e| forward.send(Note::File(e))));
    let epoch = getrandom::u64().map_err(io::Error::other)?;
    let hooks = Hooks { files: files.clone(), notes: Mutex::new(notes) };
    Ok((Peer::new(key, epoch, Box::new(hooks), Tuning::default()), files))
}

/// The listening side: many devices, one door.
pub struct Door {
    pub store: Store,
    pub dir: PathBuf,
    pub name: String,
    pub notes: Mutex<Sender<Note>>,
    pub secret: Mutex<Option<Key>>,
    pub peers: Mutex<HashMap<Key, Arc<Peer>>>,
}

impl Door {
    fn peer(&self, key: &Key) -> io::Result<Arc<Peer>> {
        let mut peers = lock(&self.peers);
        if let Some(p) = peers.get(key) {
            return Ok(p.clone());
        }
        let (peer, _) = build(*key, self.dir.clone(), lock(&self.notes).clone())?;
        spawn_knocker(peer.clone())?;
        peers.insert(*key, peer.clone());
        Ok(peer)
    }
}

impl Gate for Door {
    fn secret(&self) -> Option<Key> {
        *lock(&self.secret)
    }

    fn authorize(&self, key: &Key, pairing: bool) -> Option<Hello> {
        let known = self.store.known().ok()?.iter().any(|k| k.key == *key);
        (known || pairing).then(|| self.peer(key).ok())?.map(|p| p.hello(&self.name, 0))
    }

    fn connected(&self, conn: Secured) {
        if conn.pairing {
            // One code, one device. Taking it here also settles a race between two of them.
            if lock(&self.secret).take().is_none() {
                return;
            }
            let device = Known {
                key: conn.peer,
                addrs: Vec::new(),
                name: conn.hello.name.clone(),
                parted: false,
                door: None,
            };
            if let Err(e) = self.store.trust(device) {
                eprintln!("could not save the new device: {e}");
            }
            // It connects again the normal way, now that it is known.
            return;
        }
        if let Err(e) = self.peer(&conn.peer).and_then(|p| p.attach(conn)) {
            eprintln!("could not start the connection: {e}");
        }
    }
}
