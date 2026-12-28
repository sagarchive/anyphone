// crates/core/src/files.rs
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
//! File transfer with resume. The receiver always says where to continue, so a dropped
//! connection, a restarted app and a fresh transfer are the same case.

use std::collections::HashMap;
use std::fs::{self, File, OpenOptions};
use std::io::{self, Read, Seek, SeekFrom, Write};
use std::path::{Path, PathBuf};
use std::sync::mpsc::{channel, Receiver, Sender};
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};
use std::time::{Duration, Instant, UNIX_EPOCH};

use crate::names::{claim, safe_name};
use crate::peer::Peer;
use crate::state::Message;
use crate::wire::{Class, MAX_BODY};

/// Message kinds owned by this module.
pub const KINDS: std::ops::RangeInclusive<u8> = 16..=19;
const OFFER: u8 = 16;
const ACCEPT: u8 = 17;
const END: u8 = 18;
const DONE: u8 = 19;

/// Distance between saved hash states, so resuming never re-reads more than this in-process.
const CHECKPOINT: u64 = 16 * 1024 * 1024;

/// Tell the connection about bytes on disk in steps of this size, well below its credit limit.
const REPORT: u64 = 1024 * 1024;

#[derive(Debug, PartialEq, Eq)]
pub enum FileEvent {
    Progress { id: u64, name: String, done: u64, size: u64, incoming: bool },
    Received { path: PathBuf, size: u64 },
    Sent { path: PathBuf, size: u64 },
    Failed { name: String, reason: String },
}

struct Outgoing {
    path: PathBuf,
    name: String,
    size: u64,
    retried: bool,
    checkpoints: Arc<Mutex<Vec<(u64, blake3::Hasher)>>>,
}

enum Piece {
    Data(Vec<u8>),
    End([u8; 32]),
}

struct Incoming {
    end: Sender<Piece>,
}

pub struct Files {
    dir: PathBuf,
    outgoing: Mutex<HashMap<u64, Outgoing>>,
    incoming: Mutex<HashMap<u64, Incoming>>,
    events: Sender<FileEvent>,
}

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(PoisonError::into_inner)
}

impl Files {
    pub fn new(dir: PathBuf, events: Sender<FileEvent>) -> Arc<Self> {
        Arc::new(Self { dir, outgoing: Mutex::default(), incoming: Mutex::default(), events })
    }

    fn emit(&self, e: FileEvent) {
        // Nobody listening is a valid way to use this module.
        let _ = self.events.send(e);
    }

    fn fail(&self, name: impl Into<String>, reason: impl ToString) {
        self.emit(FileEvent::Failed { name: name.into(), reason: reason.to_string() });
    }

    /// Often enough for a smooth bar, rarely enough to cost nothing.
    fn progress(
        &self,
        shown: &mut Instant,
        id: u64,
        name: &str,
        done: u64,
        size: u64,
        incoming: bool,
    ) {
        if shown.elapsed() >= Duration::from_millis(100) {
            *shown = Instant::now();
            self.emit(FileEvent::Progress { id, name: name.to_owned(), done, size, incoming });
        }
    }

    pub fn send(&self, peer: &Peer, path: &Path) -> io::Result<u64> {
        let meta = fs::metadata(path)?;
        if !meta.is_file() {
            return Err(io::Error::new(io::ErrorKind::InvalidInput, "not a regular file"));
        }
        let name = path.file_name().unwrap_or_default().to_string_lossy().into_owned();
        let modified = meta.modified()?.duration_since(UNIX_EPOCH).unwrap_or_default();
        // Same file, same id: that is what lets a transfer continue after a restart.
        let mut h = blake3::Hasher::new();
        h.update(name.as_bytes()).update(&meta.len().to_le_bytes());
        h.update(&modified.as_nanos().to_le_bytes());
        let id = first_word(h.finalize().as_bytes());
        let out = Outgoing {
            path: path.to_owned(),
            name,
            size: meta.len(),
            retried: false,
            checkpoints: Arc::default(),
        };
        let offer = offer(id, &out);
        lock(&self.outgoing).insert(id, out);
        peer.send(Class::Normal, OFFER, offer).map_err(|e| io::Error::other(format!("{e:?}")))?;
        Ok(id)
    }

    pub fn pending(&self) -> usize {
        lock(&self.outgoing).len()
    }

    /// Call from `Handler::on_up`.
    pub fn on_up(&self, peer: &Peer, restarted: bool) {
        for id in lock(&self.incoming).keys() {
            if let Some(received) = peer.bulk_received(*id) {
                reply(peer, ACCEPT, *id, &received.to_le_bytes());
            }
        }
        if restarted {
            for (id, out) in lock(&self.outgoing).iter() {
                reply(peer, OFFER, *id, &offer(*id, out)[8..]);
            }
        }
    }

    /// Call from `Handler::on_message` for every kind in `KINDS`.
    pub fn on_message(self: &Arc<Self>, peer: &Arc<Peer>, m: &Message) {
        let Some((id, rest)) = m.body.split_first_chunk::<8>() else { return };
        let id = u64::from_le_bytes(*id);
        match m.kind {
            OFFER => self.on_offer(peer, id, rest),
            ACCEPT => {
                if let Ok(offset) = rest.try_into().map(u64::from_le_bytes) {
                    self.on_accept(peer, id, offset);
                }
            }
            END => {
                if let (Ok(hash), Some(t)) = (rest.try_into(), lock(&self.incoming).get(&id)) {
                    // The writer is gone only if it already reported a failure.
                    let _ = t.end.send(Piece::End(hash));
                }
            }
            DONE => self.on_done(peer, id, rest == [1]),
            _ => {}
        }
    }

    // ---- receiving ----------------------------------------------------------------------------

    fn on_offer(self: &Arc<Self>, peer: &Arc<Peer>, id: u64, rest: &[u8]) {
        let Some((size, name)) = rest.split_first_chunk::<8>() else { return };
        let size = u64::from_le_bytes(*size);
        let name = safe_name(&String::from_utf8_lossy(name));
        if lock(&self.incoming).contains_key(&id) {
            // Offered again by a restarted sender while our half is still running.
            if let Some(received) = peer.bulk_received(id) {
                reply(peer, ACCEPT, id, &received.to_le_bytes());
            }
            return;
        }
        if let Err(e) = self.start_receiving(peer, id, size, &name) {
            self.fail(name, e);
            reply(peer, DONE, id, &[0]);
        }
    }

    fn start_receiving(
        self: &Arc<Self>,
        peer: &Arc<Peer>,
        id: u64,
        size: u64,
        name: &str,
    ) -> io::Result<()> {
        let part = self.dir.join(format!(".{id:016x}.part"));
        let mut file =
            OpenOptions::new().create(true).truncate(false).read(true).write(true).open(&part)?;
        if file.metadata()?.len() > size {
            file.set_len(0)?;
        }
        let offset = file.seek(SeekFrom::End(0))?;
        let (tx, rx) = channel();
        let end = tx.clone();
        // A closed channel means the transfer ended here; late bytes no longer matter.
        peer.bulk_expect(id, offset, Box::new(move |chunk| drop(tx.send(Piece::Data(chunk)))));
        lock(&self.incoming).insert(id, Incoming { end });
        let (me, to, name) = (self.clone(), peer.clone(), name.to_owned());
        spawn("anyphone-file-write", move || {
            let mut shown = Instant::now();
            let report = |done| {
                to.bulk_consumed(id, done);
                me.progress(&mut shown, id, &name, done, size, true);
            };
            let result = write_all(report, file, offset, size, &rx)
                .and_then(|()| claim(&me.dir, &name, &part));
            to.bulk_forget(id);
            lock(&me.incoming).remove(&id);
            reply(&to, DONE, id, &[u8::from(result.is_ok())]);
            match result {
                Ok(path) => me.emit(FileEvent::Received { path, size }),
                Err(e) => {
                    if e.kind() == io::ErrorKind::InvalidData {
                        // Wrong bytes must not be resumed from.
                        let _already_gone = fs::remove_file(&part);
                    }
                    me.fail(name, e);
                }
            }
        })?;
        reply(peer, ACCEPT, id, &offset.to_le_bytes());
        Ok(())
    }

    // ---- sending ------------------------------------------------------------------------------

    fn on_accept(self: &Arc<Self>, peer: &Arc<Peer>, id: u64, offset: u64) {
        let (path, name, size, checkpoints) = match lock(&self.outgoing).get(&id) {
            Some(o) if offset <= o.size => {
                (o.path.clone(), o.name.clone(), o.size, o.checkpoints.clone())
            }
            _ => return,
        };
        let generation = peer.bulk_start(id, offset);
        let (me, to) = (self.clone(), peer.clone());
        let spawned = spawn("anyphone-file-read", move || {
            let mut shown = Instant::now();
            let mut push = |chunk: Vec<u8>, done| {
                me.progress(&mut shown, id, &name, done, size, false);
                to.bulk_push(generation, chunk)
            };
            match read_all(&mut push, &path, offset, size, &checkpoints) {
                Ok(Some(hash)) => reply(&to, END, id, hash.as_bytes()),
                // The stream was restarted from another offset; its own thread takes over.
                Ok(None) => {}
                Err(e) => {
                    to.bulk_stop(id);
                    lock(&me.outgoing).remove(&id);
                    me.fail(name, e);
                }
            }
        });
        if let Err(e) = spawned {
            self.fail("transfer", e);
        }
    }

    fn on_done(&self, peer: &Peer, id: u64, ok: bool) {
        peer.bulk_stop(id);
        let mut outgoing = lock(&self.outgoing);
        let Some(mut out) = outgoing.remove(&id) else { return };
        if ok {
            self.emit(FileEvent::Sent { path: out.path, size: out.size });
        } else if out.retried {
            self.fail(out.name, "the other device could not store the file");
        } else {
            // Most likely a stale partial file; it has been deleted, so start from zero once.
            out.retried = true;
            out.checkpoints = Arc::default();
            let again = offer(id, &out);
            outgoing.insert(id, out);
            reply(peer, OFFER, id, &again[8..]);
        }
    }
}

fn first_word(hash: &[u8; 32]) -> u64 {
    hash.first_chunk::<8>().map_or(0, |b| u64::from_le_bytes(*b))
}

fn offer(id: u64, o: &Outgoing) -> Vec<u8> {
    [&id.to_le_bytes(), &o.size.to_le_bytes(), o.name.as_bytes()].concat()
}

fn reply(peer: &Peer, kind: u8, id: u64, body: &[u8]) {
    // Fails only when 64 MiB of messages already wait for this peer; the transfer then resumes
    // from the next connection.
    let _ = peer.send(Class::Normal, kind, [&id.to_le_bytes(), body].concat());
}

fn spawn(name: &str, f: impl FnOnce() + Send + 'static) -> io::Result<()> {
    std::thread::Builder::new().name(name.into()).spawn(f).map(drop)
}

/// Hashes what an earlier attempt left behind, then appends until the file is complete.
fn write_all(
    mut report: impl FnMut(u64),
    mut file: File,
    offset: u64,
    size: u64,
    rx: &Receiver<Piece>,
) -> io::Result<()> {
    let mut hasher = blake3::Hasher::new();
    if offset > 0 {
        file.rewind()?;
        hasher.update_reader(&mut file)?;
    }
    let (mut written, mut reported, mut expected) = (offset, offset, None);
    while written < size || expected.is_none() {
        match rx.recv().map_err(|_| io::Error::other("transfer abandoned"))? {
            Piece::Data(chunk) => {
                file.write_all(&chunk)?;
                hasher.update(&chunk);
                written += chunk.len() as u64;
                if written - reported >= REPORT || written == size {
                    report(written);
                    reported = written;
                }
            }
            Piece::End(hash) => expected = Some(hash),
        }
    }
    if written != size || expected != Some(*hasher.finalize().as_bytes()) {
        return Err(io::Error::new(io::ErrorKind::InvalidData, "checksum mismatch"));
    }
    Ok(())
}

fn read_all(
    push: &mut impl FnMut(Vec<u8>, u64) -> bool,
    path: &Path,
    offset: u64,
    size: u64,
    checkpoints: &Mutex<Vec<(u64, blake3::Hasher)>>,
) -> io::Result<Option<blake3::Hash>> {
    let mut file = File::open(path)?;
    let (mut at, mut hasher) = lock(checkpoints)
        .iter()
        .rev()
        .find(|(pos, _)| *pos <= offset)
        .cloned()
        .unwrap_or_else(|| (0, blake3::Hasher::new()));
    file.seek(SeekFrom::Start(at))?;
    if at < offset {
        hasher.update_reader(Read::by_ref(&mut file).take(offset - at))?;
        at = offset;
    }
    while at < size {
        let want = (size - at).min(MAX_BODY as u64) as usize;
        let mut chunk = vec![0u8; want];
        file.read_exact(&mut chunk)?;
        hasher.update(&chunk);
        at += want as u64;
        if at.is_multiple_of(CHECKPOINT) {
            let mut saved = lock(checkpoints);
            if saved.last().is_none_or(|(pos, _)| *pos < at) {
                saved.push((at, hasher.clone()));
            }
        }
        if !push(chunk, at) {
            return Ok(None);
        }
    }
    Ok(Some(hasher.finalize()))
}
