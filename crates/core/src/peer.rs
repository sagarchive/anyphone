// crates/core/src/peer.rs
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
//! A paired device. Outlives connections: queues survive while it is away, and `attach` plugs in
//! whichever connection arrives next. Two threads per connection, both asleep when idle; there is
//! no timer and no heartbeat, so an idle link costs no battery.

use rustix::event::{poll, PollFd, PollFlags};
use std::io::{self, Write};
use std::net::{Shutdown, SocketAddr, TcpStream};
use std::sync::{Arc, Condvar, Mutex, MutexGuard, PoisonError};
use std::time::{Duration, Instant};

use crate::secure::{Hello, Key, Opener, Sealer, Secured};
use crate::state::{Arrived, Message, SendError, Sink, State};
use crate::stream::{Received, UnitKind};
use crate::wire::{Class, Frame, MAX_BODY, MAX_HEADER};

/// Unacknowledged data plus this much total silence means the path is gone. Longer than Wi-Fi's
/// usual hiccups; a false alarm only costs one spare handshake, because the old connection stays
/// in use until a new one has fully authenticated.
pub const SILENCE: Duration = Duration::from_millis(600);
/// Silence this long, with something unanswered: the other device is not there, and the app should say so.
const GONE: Duration = Duration::from_secs(8);

/// Frames per write. Costs no latency beyond `Tuning::unsent`, which already allows this much.
const BATCH: usize = 3;

#[derive(Clone, Copy, Debug)]
pub struct Tuning {
    /// Bytes the kernel may hold that are not yet on the wire. They can no longer be overtaken,
    /// so this is latency; too few and the link idles between wake-ups.
    pub unsent: Option<u32>,
    /// Hold file traffic to `window::TARGET` of queueing delay.
    pub bounded_delay: bool,
}

impl Default for Tuning {
    fn default() -> Self {
        Self { unsent: Some(64 * 1024), bounded_delay: true }
    }
}

/// Callbacks run on the connection's reader thread and must return quickly.
pub trait Handler: Send + Sync {
    fn on_message(&self, peer: &Arc<Peer>, message: Message);
    /// `restarted`: the peer lost its memory since last time.
    fn on_up(&self, _peer: &Arc<Peer>, _restarted: bool) {}
    fn on_live(&self, _peer: &Arc<Peer>, _unit: Received) {}
    /// The encoder of this stream must produce a key picture now.
    fn on_key_wanted(&self, _peer: &Arc<Peer>, _stream: u32) {}
    fn on_down(&self, _peer: &Arc<Peer>, _reason: &io::Error) {}
    /// The other side, disconnected by hand, asks for the connection again.
    fn on_called(&self, _peer: &Arc<Peer>) {}
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Link {
    Up,
    /// Connected, but the other side has stopped answering.
    Silent,
    Down,
}

struct Live {
    id: u64,
    socket: TcpStream,
}

struct Shared {
    state: State,
    live: Option<Live>,
    connections: u64,
    silent: bool,
    /// Bumped by `nudge`; ends any back-off early.
    nudges: u64,
    addr: Option<SocketAddr>,
    knock: Option<(SocketAddr, u64)>,
    /// Waking a condition variable is a system call even when nobody waits on it, and doing that
    /// per chunk once cost more than the encryption. These say whether anyone does.
    writer_asleep: bool,
    readers_asleep: usize,
    retired: bool,
    /// Disconnected by hand: neither dials nor knocks.
    parted: bool,
}

pub struct Peer {
    pub key: Key,
    pub epoch: u64,
    handler: Box<dyn Handler>,
    tuning: Tuning,
    shared: Mutex<Shared>,
    /// Wakes the writer thread.
    work: Condvar,
    /// Wakes file readers waiting for queue space.
    room: Condvar,
    /// Wakes whoever maintains the connection.
    status: Condvar,
}

impl Peer {
    pub fn new(key: Key, epoch: u64, handler: Box<dyn Handler>, tuning: Tuning) -> Arc<Self> {
        Arc::new(Self {
            key,
            epoch,
            handler,
            tuning,
            shared: Mutex::new(Shared {
                state: State::new(tuning.bounded_delay),
                live: None,
                connections: 0,
                silent: false,
                nudges: 0,
                addr: None,
                knock: None,
                writer_asleep: false,
                readers_asleep: 0,
                retired: false,
                parted: false,
            }),
            work: Condvar::new(),
            room: Condvar::new(),
            status: Condvar::new(),
        })
    }

    fn lock(&self) -> MutexGuard<'_, Shared> {
        // Panics abort in release builds; in tests the state itself is still consistent.
        self.shared.lock().unwrap_or_else(PoisonError::into_inner)
    }

    fn wake_writer(&self, mut s: MutexGuard<'_, Shared>) {
        let wake = s.writer_asleep && s.state.has_work(Instant::now());
        s.writer_asleep &= !wake;
        drop(s);
        if wake {
            self.work.notify_all();
        }
    }

    pub fn hello(&self, name: &str, knock_port: u16) -> Hello {
        let settled = self.lock().state.settled();
        Hello { epoch: self.epoch, settled, knock_port, name: name.to_owned() }
    }

    /// Queues a message. Delivered in order, exactly once per peer process, across reconnects.
    pub fn send(
        &self,
        class: Class,
        kind: u8,
        body: impl Into<Arc<[u8]>>,
    ) -> Result<(), SendError> {
        let mut s = self.lock();
        s.state.push(class, kind, body.into())?;
        if Self::status_of(&s) != Link::Up {
            self.status.notify_all();
        }
        self.wake_writer(s);
        Ok(())
    }

    /// Sends a live picture or sound. Dropped rather than delayed when the link is too slow.
    pub fn send_live(self: &Arc<Self>, stream: u32, kind: UnitKind, data: impl Into<Arc<[u8]>>) {
        let mut s = self.lock();
        if s.live.is_none() {
            return;
        }
        let key_wanted = s.state.live_push(stream, kind, data.into());
        self.wake_writer(s);
        if key_wanted {
            self.handler.on_key_wanted(self, stream);
        }
    }

    pub fn stop_live(&self, stream: u32) {
        self.lock().state.live_stop(stream);
    }

    pub fn link(&self) -> Link {
        Self::status_of(&self.lock())
    }

    fn status_of(s: &Shared) -> Link {
        match (&s.live, s.silent) {
            (None, _) => Link::Down,
            (Some(_), true) => Link::Silent,
            (Some(_), false) => Link::Up,
        }
    }

    /// Everything queued so far has been acknowledged.
    pub fn is_settled(&self) -> bool {
        self.lock().state.is_settled()
    }

    /// Address of the current or most recent connection.
    pub fn addr(&self) -> Option<SocketAddr> {
        self.lock().addr
    }

    /// Where, and with which token, to wake a dialing peer whose path died without it noticing.
    pub fn knock_target(&self) -> Option<(SocketAddr, u64)> {
        self.lock().knock
    }

    /// Where the other side listened for knocks before this process began.
    pub fn restore_knock(&self, addr: SocketAddr, token: u64) {
        self.lock().knock.get_or_insert((addr, token));
    }

    /// The operating system reported a network change, or the peer knocked: reconnect now.
    pub fn nudge(&self) {
        let mut s = self.lock();
        s.nudges += 1;
        s.silent |= s.live.is_some();
        self.status.notify_all();
    }

    /// After a nudge: if nothing was heard within `patience`, the old connection is closed, so that the app
    /// learns that the other device is gone. An idle link would not notice by itself.
    pub fn drop_if_silent(&self, patience: Duration) {
        if !self.wait_up(patience) && self.link() == Link::Silent {
            self.disconnect();
        }
    }

    /// Blocks until `ready(link, settled)`. Returns a nudge counter to pass to `pause`.
    pub fn wait_status(&self, ready: impl Fn(Link, bool) -> bool) -> u64 {
        let not_yet =
            |s: &mut Shared| !s.retired && !ready(Self::status_of(s), s.state.is_settled());
        let s = self.status.wait_while(self.lock(), not_yet);
        s.unwrap_or_else(PoisonError::into_inner).nudges
    }

    /// Like `wait_status`, but gives up after `timeout`; false means it did.
    pub fn wait_up(&self, timeout: Duration) -> bool {
        let down = |s: &mut Shared| Self::status_of(s) != Link::Up;
        let r = self.status.wait_timeout_while(self.lock(), timeout, down);
        !r.unwrap_or_else(PoisonError::into_inner).1.timed_out()
    }

    /// Sleeps, but not through a nudge or a connection that arrives meanwhile.
    pub fn pause(&self, time: Duration, nudges: u64) {
        let s = self.lock();
        let _unused = self
            .status
            .wait_timeout_while(s, time, |s| s.nudges == nudges && (s.live.is_none() || s.silent));
    }

    // ---- file streams -------------------------------------------------------------------------

    pub fn bulk_start(&self, id: u64, offset: u64) -> u64 {
        let generation = self.lock().state.bulk_start(id, offset);
        self.room.notify_all();
        generation
    }

    /// Blocks while the queue is full. False: the stream was stopped or restarted elsewhere.
    pub fn bulk_push(&self, generation: u64, chunk: Vec<u8>) -> bool {
        let mut s = self.lock();
        loop {
            match s.state.bulk_room(generation) {
                None => return false,
                Some(true) => break,
                Some(false) => {
                    s.readers_asleep += 1;
                    s = self.room.wait(s).unwrap_or_else(PoisonError::into_inner);
                    s.readers_asleep -= 1;
                }
            }
        }
        s.state.bulk_push(generation, chunk);
        self.wake_writer(s);
        true
    }

    pub fn bulk_stop(&self, id: u64) {
        self.lock().state.bulk_stop(id);
        self.room.notify_all();
    }

    pub fn bulk_expect(&self, id: u64, offset: u64, sink: Sink) {
        self.lock().state.bulk_expect(id, offset, sink);
    }

    pub fn bulk_received(&self, id: u64) -> Option<u64> {
        self.lock().state.bulk_received(id)
    }

    pub fn bulk_consumed(&self, id: u64, consumed: u64) {
        let mut s = self.lock();
        s.state.bulk_consumed(id, consumed);
        self.wake_writer(s);
    }

    pub fn bulk_forget(&self, id: u64) {
        self.lock().state.bulk_forget(id);
    }

    // ---- connections --------------------------------------------------------------------------

    /// Makes `conn` the connection to this peer, replacing any other.
    pub fn attach(self: &Arc<Self>, conn: Secured) -> io::Result<()> {
        if let Some(limit) = self.tuning.unsent {
            crate::sys::set_notsent_lowat(&conn.stream, limit)?;
        }
        let hello = conn.hello.clone();
        let from = conn.stream.peer_addr()?;
        let (sealer, opener, socket) = conn.split()?;
        let writer_socket = socket.try_clone()?;
        let mut s = self.lock();
        // Somebody disconnected while this connection was being made.
        if s.parted {
            return Err(io::Error::other("disconnected by hand"));
        }
        if let Some(old) = s.live.take() {
            let _already_closed = old.socket.shutdown(Shutdown::Both);
        }
        let restarted = s.state.on_connect(hello.epoch, hello.settled);
        let restart = s.state.live_restart();
        s.connections += 1;
        let id = s.connections;
        s.live = Some(Live { id, socket });
        s.silent = false;
        s.writer_asleep = false;
        s.addr = Some(from);
        s.knock = (hello.knock_port != 0)
            .then(|| (SocketAddr::new(from.ip(), hello.knock_port), hello.epoch));
        drop(s);
        self.work.notify_all();
        self.room.notify_all();
        self.status.notify_all();
        let me = self.clone();
        std::thread::Builder::new().name("anyphone-send".into()).spawn(move || {
            if let Err(e) = me.write_loop(id, sealer, writer_socket) {
                me.detach(id, &e);
            }
        })?;
        let me = self.clone();
        std::thread::Builder::new().name("anyphone-recv".into()).spawn(move || {
            me.handler.on_up(&me, restarted);
            restart.iter().for_each(|s| me.handler.on_key_wanted(&me, *s));
            if let Err(e) = me.read_loop(id, opener) {
                me.detach(id, &e);
            }
        })?;
        Ok(())
    }

    /// Closes the current connection; queues are kept.
    pub fn disconnect(&self) {
        if let Some(live) = &self.lock().live {
            let _already_closed = live.socket.shutdown(Shutdown::Both);
        }
    }

    /// The device was removed: closes the connection and ends every thread that maintains it.
    pub fn retire(&self) {
        self.lock().retired = true;
        self.disconnect();
        self.status.notify_all();
    }

    pub fn is_retired(&self) -> bool {
        self.lock().retired
    }

    /// From now on there is no new connection, or there may be one again. One that is up stays, so
    /// that the other side can still be told.
    pub fn part(&self, on: bool) {
        self.lock().parted = on;
        if !on {
            self.nudge();
        }
    }

    pub fn is_parted(&self) -> bool {
        self.lock().parted
    }

    /// Returns once this device is wanted, at once if it always was.
    pub fn wait_wanted(&self) {
        let _unused = self.status.wait_while(self.lock(), |s| s.parted && !s.retired);
    }

    pub fn called(self: &Arc<Self>) {
        self.handler.on_called(self);
    }

    fn detach(self: &Arc<Self>, id: u64, reason: &io::Error) {
        let mut s = self.lock();
        if s.live.as_ref().is_none_or(|l| l.id != id) {
            return;
        }
        if let Some(live) = s.live.take() {
            let _already_closed = live.socket.shutdown(Shutdown::Both);
        }
        s.silent = false;
        drop(s);
        self.work.notify_all();
        self.status.notify_all();
        self.handler.on_down(self, reason);
    }

    fn is_live(s: &Shared, id: u64) -> bool {
        s.live.as_ref().is_some_and(|l| l.id == id)
    }

    fn check_silence(&self, s: &mut Shared, now: Instant) -> Duration {
        match s.state.silent_for(now) {
            Some(quiet) if quiet >= SILENCE => {
                if !std::mem::replace(&mut s.silent, true) {
                    self.status.notify_all();
                }
                SILENCE
            }
            Some(quiet) => SILENCE - quiet,
            None => {
                if std::mem::take(&mut s.silent) {
                    self.status.notify_all();
                }
                Duration::MAX
            }
        }
    }

    fn write_loop(&self, id: u64, mut sealer: Sealer, mut socket: TcpStream) -> io::Result<()> {
        let mut frames: [Vec<u8>; BATCH] =
            std::array::from_fn(|_| Vec::with_capacity(MAX_HEADER + MAX_BODY));
        loop {
            // Wait for the socket first and choose what to send second. The other way round would
            // commit to a file chunk that a tap could no longer overtake.
            let ready = writable(&socket, SILENCE)?;
            let mut s = self.lock();
            loop {
                if !Self::is_live(&s, id) {
                    return Ok(());
                }
                let patience = self.check_silence(&mut s, Instant::now());
                if s.state.silent_for(Instant::now()).is_some_and(|quiet| quiet >= GONE) {
                    return Err(io::ErrorKind::TimedOut.into());
                }
                if !ready || s.state.has_work(Instant::now()) {
                    break;
                }
                s.writer_asleep = true;
                s = if patience == Duration::MAX {
                    self.work.wait(s).unwrap_or_else(PoisonError::into_inner)
                } else {
                    let r = self.work.wait_timeout(s, patience);
                    r.unwrap_or_else(PoisonError::into_inner).0
                };
            }
            s.writer_asleep = false;
            if !ready {
                continue;
            }
            let now = Instant::now();
            let mut fill = |f| s.state.next_frame(now, f).then_some(());
            let filled = frames.iter_mut().map_while(&mut fill).count();
            let wake_readers = s.readers_asleep > 0 && s.state.wants_chunks();
            drop(s);
            if wake_readers {
                self.room.notify_all();
            }
            socket.write_all(sealer.seal(&frames[..filled])?)?;
        }
    }

    fn read_loop(self: &Arc<Self>, id: u64, mut opener: Opener) -> io::Result<()> {
        loop {
            let (plain, more) = opener.read()?;
            let frame = Frame::decode(plain)
                .map_err(|_| io::Error::new(io::ErrorKind::InvalidData, "malformed frame"))?;
            let mut s = self.lock();
            if !Self::is_live(&s, id) {
                return Ok(());
            }
            let arrived = s
                .state
                .on_frame(frame, Instant::now(), more)
                .map_err(|v| io::Error::new(io::ErrorKind::InvalidData, v.0))?;
            if std::mem::take(&mut s.silent) {
                self.status.notify_all();
            }
            self.wake_writer(s);
            match arrived {
                Some(Arrived::Message(m)) => self.handler.on_message(self, m),
                Some(Arrived::Live(u)) => self.handler.on_live(self, u),
                None => {}
            }
        }
    }
}

fn writable(socket: &TcpStream, timeout: Duration) -> io::Result<bool> {
    let mut fds = [PollFd::new(socket, PollFlags::OUT)];
    let timeout = timeout.try_into().map_err(io::Error::other)?;
    match poll(&mut fds, Some(&timeout)) {
        Ok(n) => Ok(n > 0),
        Err(rustix::io::Errno::INTR) => Ok(false),
        Err(e) => Err(e.into()),
    }
}
