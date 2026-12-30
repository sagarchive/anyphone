// crates/cli/src/serve.rs
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
//! The engine as each app runs it: a child process that talks frames over its standard input and
//! output. One program for both systems, no glue code per language, and if it ever fails the app
//! only has to start it again.
//!
//! Frame: length (4 bytes, little endian, of what follows), kind, device number, body.

use std::collections::HashMap;
use std::io::{self, Read, Write};
use std::net::{Ipv4Addr, SocketAddr, TcpListener};
use std::path::PathBuf;
use std::sync::mpsc::{channel, Sender};
use std::sync::{Arc, Mutex, MutexGuard, OnceLock, PoisonError, Weak};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use anyphone_core::clip::{Clip, ClipSync, Format};
use anyphone_core::codec::Bytes;
use anyphone_core::dial::{
    call, knock_at, knock_now, listen, put_first, spawn_knocker, Dialer, Gate,
};
use anyphone_core::digits;
use anyphone_core::events::{self, Event};
use anyphone_core::files::{FileEvent, Files, KINDS};
use anyphone_core::local::{self, LinkState, Local, EVERYONE, LIVE_KIND};
use anyphone_core::pairing::Ticket;
use anyphone_core::peer::{Handler, Link, Peer, Tuning};
use anyphone_core::secure::{self, Hello, Identity, Key, Secured};
use anyphone_core::state::Message;
use anyphone_core::stream::{Received, UnitKind};
use anyphone_core::wire::Class;

use crate::page::{self, Page};
use crate::store::{Known, Store};

const CLIPBOARD: u8 = 1;
const PARTED: u8 = 68;
const MAX_FRAME: usize = 64 * 1024 * 1024;
const PAIRING_OPEN: Duration = Duration::from_secs(300);
/// With a guess a second and this many at most, the chance to hit eight digits is one in a million.
const GUESSES: u32 = 100;
/// How long a phone may take to answer when somebody chose Connect here.
const CALLING: Duration = Duration::from_secs(8);
/// A clip copied this recently is still offered to a device that connects now.
const CLIP_FRESH: Duration = Duration::from_secs(120);

pub struct Config {
    pub home: PathBuf,
    pub downloads: PathBuf,
    pub name: String,
    /// `None` for the phone, which only dials.
    pub port: Option<u16>,
    pub apk: Option<PathBuf>,
}

struct Device {
    number: u8,
    known: Known,
    peer: Arc<Peer>,
    files: Arc<Files>,
    dialer: Option<Dialer>,
}

struct Pairing {
    secret: Key,
    until: Instant,
    /// The whole code, and the digits that stand for it.
    code: String,
    digits: String,
    /// How often somebody asked with digits. Each time is one guess.
    guesses: u32,
}

pub struct Engine {
    config: Config,
    store: Store,
    me: Arc<Identity>,
    out: Mutex<Sender<Vec<u8>>>,
    devices: Mutex<HashMap<Key, Device>>,
    pairing: Mutex<Option<Pairing>>,
    asking: Mutex<()>,
    /// Authenticated, but waiting for the user to compare the digits.
    candidate: Mutex<Option<Secured>>,
    clip: Mutex<ClipSync>,
    last_clip: Mutex<Option<(Instant, Arc<[u8]>)>>,
    delete_after: Mutex<Vec<PathBuf>>,
    myself: OnceLock<Weak<Engine>>,
    /// The ports really in use: for devices, and for the pairing page.
    ports: OnceLock<(u16, u16)>,
}

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(PoisonError::into_inner)
}

fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

fn frame(kind: u8, device: u8, body: &[u8]) -> Vec<u8> {
    let mut f = Vec::with_capacity(6 + body.len());
    f.extend_from_slice(&(body.len() as u32 + 2).to_le_bytes());
    f.extend_from_slice(&[kind, device]);
    f.extend_from_slice(body);
    f
}

pub fn run(config: Config) -> io::Result<()> {
    let store = Store::open(config.home.clone())?;
    let me = Arc::new(store.identity()?);
    std::fs::create_dir_all(&config.downloads)?;
    let (out, frames) = channel::<Vec<u8>>();
    std::thread::spawn(move || {
        let mut stdout = io::stdout().lock();
        // The app is gone when its end of the pipe is; so is the reason to run.
        for f in frames {
            if stdout.write_all(&f).and_then(|()| stdout.flush()).is_err() {
                std::process::exit(0);
            }
        }
    });
    let number = me.public.first_chunk::<8>().map_or(0, |b| u64::from_le_bytes(*b));
    let engine = Arc::new(Engine {
        config,
        store,
        me: me.clone(),
        out: Mutex::new(out),
        devices: Mutex::default(),
        pairing: Mutex::default(),
        asking: Mutex::default(),
        candidate: Mutex::default(),
        clip: Mutex::new(ClipSync::new(number)),
        last_clip: Mutex::default(),
        delete_after: Mutex::default(),
        myself: OnceLock::new(),
        ports: OnceLock::new(),
    });
    let _set_once = engine.myself.set(Arc::downgrade(&engine));
    let port = engine.open_door()?;
    let (name, id) = (engine.config.name.clone(), hex(&me.public));
    engine.tell(0, &Local::Ready(local::Ready { name, id, port }));
    for known in engine.store.known()?.into_iter().rev() {
        engine.add(known)?;
    }
    engine.obey(&mut io::stdin().lock())
}

impl Engine {
    fn tell(&self, device: u8, l: &Local) {
        self.raw(l.kind(), device, &l.encode());
    }

    fn raw(&self, kind: u8, device: u8, body: &[u8]) {
        // Fails only while the process exits.
        let _ = lock(&self.out).send(frame(kind, device, body));
    }

    fn problem(&self, text: impl ToString) {
        self.tell(0, &Local::Problem(local::Problem { text: text.to_string() }));
    }

    /// Starts listening. Returns the port, or 0 for a device that only dials.
    fn open_door(self: &Arc<Self>) -> io::Result<u16> {
        let Some(wanted) = self.config.port else { return Ok(0) };
        let any = Ipv4Addr::UNSPECIFIED;
        // Another copy, or another program, may hold the usual port or the one after it.
        let bind = |p| TcpListener::bind((any, p)).or_else(|_| TcpListener::bind((any, 0)));
        let listener = bind(wanted)?;
        let port = listener.local_addr()?.port();
        let pages = bind(port.checked_add(1).unwrap_or(0))?;
        let _set_once = self.ports.set((port, pages.local_addr()?.port()));
        let me = self.clone();
        let open = Box::new(move || me.pairing_secret().is_some());
        let (name, apk) = (self.config.name.clone(), self.config.apk.clone());
        let me = self.clone();
        let typed = Box::new(move |share: &digits::Share| me.answer_digits(share));
        page::serve(pages, Page { name, apk, open, typed })?;
        let (gate, id): (Arc<dyn Gate>, _) = (self.clone(), self.me.clone());
        let engine = self.clone();
        std::thread::spawn(move || engine.problem(listen(&listener, &id, &gate)));
        Ok(port)
    }

    fn pairing_secret(&self) -> Option<Key> {
        let mut p = lock(&self.pairing);
        if p.as_ref().is_some_and(|p| p.until < Instant::now()) {
            *p = None;
        }
        p.as_ref().map(|p| p.secret)
    }

    /// The ticket, sealed for whoever knows the digits. Whether that was so only shows when the
    /// phone then connects, so every question counts as a guess.
    fn answer_digits(&self, share: &digits::Share) -> Option<Vec<u8>> {
        // Slow on purpose, and one at a time: typing is slower still.
        let _one_at_a_time = lock(&self.asking);
        std::thread::sleep(Duration::from_secs(1));
        self.pairing_secret()?;
        let mut pairing = lock(&self.pairing);
        let p = pairing.as_mut().filter(|p| p.guesses < GUESSES)?;
        p.guesses += 1;
        digits::answer(&p.digits, share, p.code.as_bytes()).ok()
    }

    fn add(self: &Arc<Self>, known: Known) -> io::Result<()> {
        let mut devices = lock(&self.devices);
        let taken: Vec<u8> = devices.values().map(|d| d.number).collect();
        let number = (0..EVERYONE)
            .find(|n| !taken.contains(n))
            .ok_or_else(|| io::Error::other("too many devices"))?;
        let (tx, rx) = channel();
        let files = Files::new(self.config.downloads.clone(), tx);
        let engine = self.clone();
        std::thread::spawn(move || rx.iter().for_each(|e| engine.on_file(number, e)));
        let hooks = Hooks { engine: Arc::downgrade(self), files: files.clone(), number };
        let epoch = getrandom::u64().map_err(io::Error::other)?;
        let peer = Peer::new(known.key, epoch, Box::new(hooks), Tuning::default());
        if known.parted {
            peer.part(true);
        }
        let dialer = if self.config.port.is_none() {
            let (p, me) = (peer.clone(), self.me.clone());
            Some(Dialer::spawn(p, me, self.config.name.clone(), known.addrs.clone(), known.door)?)
        } else {
            spawn_knocker(peer.clone())?;
            if let Some((addr, token)) = self.store.knock(&known.key) {
                peer.restore_knock(addr, token);
                let p = peer.clone();
                // More than once: a radio that sleeps may miss the first.
                std::thread::spawn(move || {
                    for wait in [0, 200, 800] {
                        std::thread::sleep(std::time::Duration::from_millis(wait));
                        if p.link() != Link::Up {
                            knock_now(&p);
                        }
                    }
                });
            }
            None
        };
        let device = Device { number, known, peer, files, dialer };
        self.show(&device, if device.known.parted { LinkState::Parted } else { LinkState::Away });
        devices.insert(device.known.key, device);
        Ok(())
    }

    fn show(&self, d: &Device, link: LinkState) {
        let (id, name) = (hex(&d.known.key), d.known.name.clone());
        self.tell(d.number, &Local::Device(local::Device { id, name, link }));
    }

    fn with_device<T>(&self, number: u8, f: impl FnOnce(&Device) -> T) -> Option<T> {
        lock(&self.devices).values().find(|d| d.number == number).map(f)
    }

    /// The device with this number, or all connected ones for `EVERYONE`.
    fn targets(&self, number: u8) -> Vec<Arc<Peer>> {
        let devices = lock(&self.devices);
        let wanted =
            |d: &&Device| d.number == number || (number == EVERYONE && d.peer.link() != Link::Down);
        devices.values().filter(wanted).map(|d| d.peer.clone()).collect()
    }

    // ---- from the app -------------------------------------------------------------------------

    fn obey(self: &Arc<Self>, input: &mut impl Read) -> io::Result<()> {
        loop {
            let mut len = [0u8; 4];
            match input.read_exact(&mut len) {
                Err(e) if e.kind() == io::ErrorKind::UnexpectedEof => return Ok(()),
                r => r?,
            }
            let len = u32::from_le_bytes(len) as usize;
            if !(2..=MAX_FRAME).contains(&len) {
                return Err(io::Error::new(io::ErrorKind::InvalidData, "bad frame from the app"));
            }
            let mut f = vec![0u8; len];
            input.read_exact(&mut f)?;
            let (kind, device, body) = (f[0], f[1], &f[2..]);
            if kind == LIVE_KIND {
                self.send_live(device, body);
            } else if let Some(l) = Local::decode(kind, body) {
                if let Err(e) = self.on_local(device, l) {
                    self.problem(e);
                }
            } else if let Some(e) = Event::decode(kind, body) {
                for p in self.targets(device) {
                    if p.send(e.class(), kind, body.to_vec()).is_err() {
                        self.problem("too much is waiting for the other device");
                    }
                }
            } else {
                self.problem(format!("the app sent an unreadable message of kind {kind}"));
            }
        }
    }

    fn send_live(&self, device: u8, body: &[u8]) {
        let Some((head, data)) = body.split_first_chunk::<5>() else { return };
        let stream = u32::from_le_bytes([head[0], head[1], head[2], head[3]]);
        let Some(kind) = UnitKind::from_u8(head[4]) else { return };
        for p in self.targets(device) {
            p.send_live(stream, kind, data.to_vec());
        }
    }

    fn on_local(self: &Arc<Self>, device: u8, l: Local) -> io::Result<()> {
        match l {
            Local::StartPairing(s) => self.start_pairing(&s.addrs)?,
            Local::StopPairing(_) => {
                *lock(&self.pairing) = None;
                *lock(&self.candidate) = None;
            }
            Local::ConfirmPairing(c) => {
                let conn = lock(&self.candidate).take();
                if !c.accept {
                    return Ok(());
                }
                let gone = || io::Error::other("the phone is gone. Scan the code again");
                let conn = conn.ok_or_else(gone)?;
                if !conn.is_waiting()? {
                    return Err(gone());
                }
                self.welcome(conn.peer, conn.hello.name.clone(), Vec::new())?;
                conn.allow()?;
            }
            Local::Join(j) => {
                let me = self.clone();
                std::thread::spawn(move || {
                    if let Err(e) = me.join(&j.code, &j.near) {
                        me.problem(format!("Pairing failed: {e}"));
                    }
                });
            }
            Local::SendFile(f) => self.send_file(device, f)?,
            Local::ClipChanged(c) => self.on_local_clip(c),
            Local::NetworkChanged(_) => {
                lock(&self.devices).values().for_each(|d| {
                    d.peer.nudge();
                    knock_now(&d.peer);
                    let p = d.peer.clone();
                    std::thread::spawn(move || p.drop_if_silent(Duration::from_secs(5)));
                });
            }
            Local::Forget(_) => self.forget(device)?,
            Local::Addresses(a) => self.new_addresses(device, &a.addrs)?,
            Local::Part(p) => self.part_by_hand(device, p.on),
            Local::StopStream(s) => {
                self.targets(device).iter().for_each(|p| p.stop_live(s.stream));
            }
            // The rest only ever travels the other way.
            _ => {}
        }
        Ok(())
    }

    fn start_pairing(&self, addrs: &[String]) -> io::Result<()> {
        let &(port, page) =
            self.ports.get().ok_or_else(|| io::Error::other("start pairing on the Mac"))?;
        let addrs: Vec<SocketAddr> =
            addrs.iter().filter_map(|a| Some(SocketAddr::new(a.parse().ok()?, port))).collect();
        let first = addrs.first().ok_or_else(|| io::Error::other("no network connection"))?;
        let host = SocketAddr::new(first.ip(), page);
        let mut secret = [0u8; 32];
        getrandom::fill(&mut secret).map_err(io::Error::other)?;
        let code = Ticket { key: self.me.public, secret, addrs }.encode();
        *lock(&self.candidate) = None;
        let digits = digits::fresh()?;
        *lock(&self.pairing) = Some(Pairing {
            secret,
            until: Instant::now() + PAIRING_OPEN,
            code: code.clone(),
            digits: digits.clone(),
            guesses: 0,
        });
        let page = format!("http://{host}/#{code}");
        self.tell(0, &Local::PairingOffer(local::PairingOffer { code, page, digits }));
        Ok(())
    }

    /// Trades the digits for the whole code, at whichever Mac shows them.
    fn look_up(digits: &str, near: &[String]) -> io::Result<String> {
        let mut last = "no Mac with a code was found. Both need the same Wi-Fi";
        for at in near {
            let q = digits::ask(digits)?;
            let Ok(answer) = page::ask(at, &q.share) else { continue };
            match q.open(&answer).and_then(|t| String::from_utf8(t).ok()) {
                Some(code) => return Ok(code),
                None => last = "the code is not right. Check it on the Mac",
            }
        }
        Err(io::Error::other(last))
    }

    fn join(self: &Arc<Self>, code: &str, near: &[String]) -> io::Result<()> {
        let bad = || io::Error::other("this is not an AnyPhone code");
        let looked_up = digits::typed(code).map(|d| Self::look_up(&d, near)).transpose()?;
        let ticket = Ticket::decode(looked_up.as_deref().unwrap_or(code)).ok_or_else(bad)?;
        let mut last = bad();
        for addr in &ticket.addrs {
            let hello =
                Hello { epoch: 0, settled: [0, 0], knock_port: 0, name: self.config.name.clone() };
            let dialed = std::net::TcpStream::connect_timeout(addr, Duration::from_secs(4))
                .and_then(|s| secure::dial(s, &self.me, &ticket.key, Some(&ticket.secret), &hello));
            match dialed {
                Ok(conn) => {
                    let (name, check) = (conn.hello.name.clone(), format!("{:06}", conn.check));
                    self.tell(0, &Local::PairingCheck(local::PairingCheck { name, check }));
                    let mac = (conn.peer, conn.hello.name.clone());
                    // The digits must stay until someone at the Mac compared them and allowed us.
                    conn.wait_allowed(PAIRING_OPEN)?;
                    return self.welcome(mac.0, mac.1, ticket.addrs.clone());
                }
                Err(e) if e.kind() == io::ErrorKind::ConnectionAborted => {
                    last = io::Error::other("the code was already used. Show a new one on the Mac");
                }
                Err(e) => last = e,
            }
        }
        Err(last)
    }

    /// Trusts this device from now on. The phone then connects by itself.
    fn welcome(self: &Arc<Self>, key: Key, name: String, addrs: Vec<SocketAddr>) -> io::Result<()> {
        let known = Known { key, addrs, name, parted: false, door: None };
        self.store.trust(known.clone())?;
        if let Some(d) = lock(&self.devices).get_mut(&key) {
            // Paired before, and one side forgot: same device, perhaps at a new address.
            d.known = known;
            d.peer.part(false);
            if let Some(dialer) = &d.dialer {
                dialer.set_addrs(d.known.addrs.clone());
            }
            return Ok(());
        }
        self.add(known)
    }

    fn send_file(&self, device: u8, f: local::SendFile) -> io::Result<()> {
        let number = if device == EVERYONE {
            lock(&self.devices).values().find(|d| d.peer.link() == Link::Up).map(|d| d.number)
        } else {
            Some(device)
        };
        let path = PathBuf::from(f.path);
        if f.delete_after {
            lock(&self.delete_after).push(path.clone());
        }
        let sent = number.and_then(|n| self.with_device(n, |d| d.files.send(&d.peer, &path)));
        sent.unwrap_or_else(|| Err(io::Error::other("no device is connected"))).map(drop)
    }

    fn on_local_clip(&self, c: local::ClipChanged) {
        let Some(format) = Format::from_u8(c.format) else { return };
        let clip = Clip { format, data: c.data.0 };
        let now =
            SystemTime::now().duration_since(UNIX_EPOCH).unwrap_or_default().as_millis() as u64;
        let Some(m) = lock(&self.clip).on_local(&clip, c.concealed, now) else { return };
        self.spread_clip(m.into(), None);
    }

    fn spread_clip(&self, message: Arc<[u8]>, except: Option<&Key>) {
        *lock(&self.last_clip) = Some((Instant::now(), message.clone()));
        for p in self.targets(EVERYONE).iter().filter(|p| Some(&p.key) != except) {
            // A full queue means the link is failing; the clip is offered again on reconnect.
            let _ = p.send(Class::Normal, CLIPBOARD, message.clone());
        }
    }

    fn forget(&self, number: u8) -> io::Result<()> {
        let key = self.with_device(number, |d| d.known.key);
        let Some(key) = key else { return Ok(()) };
        self.store.forget(&key)?;
        if let Some(d) = lock(&self.devices).remove(&key) {
            d.peer.retire();
        }
        Ok(())
    }

    /// Somebody here chose Disconnect or Connect.
    fn part_by_hand(self: &Arc<Self>, number: u8, on: bool) {
        let Some(peer) = self.with_device(number, |d| d.peer.clone()) else { return };
        let me = self.clone();
        std::thread::spawn(move || {
            if on {
                // First of all, or it would dial again as soon as the other side hangs up.
                me.want(number, !on);
                let parted = Event::Parted(events::Parted { unused: None });
                if peer.link() == Link::Up
                    && peer.send(parted.class(), parted.kind(), parted.encode()).is_ok()
                {
                    // The other side has to hear it, or it would call again at once.
                    let end = Instant::now() + Duration::from_secs(1);
                    while !peer.is_settled() && peer.link() == Link::Up && Instant::now() < end {
                        std::thread::sleep(Duration::from_millis(5));
                    }
                }
                return me.part(number, true);
            }
            if me.config.port.is_none() {
                return me.part(number, false);
            }
            // This side cannot dial. It asks the phone to, which obeys only this kind of knock.
            me.with_device(number, |d| me.show(d, LinkState::Connecting));
            let end = Instant::now() + CALLING;
            for tries in 0.. {
                if peer.link() == Link::Up || Instant::now() >= end {
                    break;
                }
                // Around only after no answer: a second knock that comes late would undo a Disconnect.
                call(&peer, tries % 5 == 1);
                peer.wait_up(Duration::from_millis(400));
            }
            if peer.link() != Link::Up {
                me.part(number, true);
                me.problem("The phone did not answer. Open AnyPhone on it and tap Connect. If this Mac is not listed there, choose Add Phone here.");
            }
        });
    }

    fn part(&self, number: u8, on: bool) {
        let Some(peer) = self.want(number, !on) else { return };
        let link = if on { LinkState::Parted } else { LinkState::Connecting };
        self.with_device(number, |d| self.show(d, link));
        if on {
            peer.disconnect();
        }
    }

    /// Whether this device is wanted, now and after a restart.
    fn want(&self, number: u8, wanted: bool) -> Option<Arc<Peer>> {
        let mut devices = lock(&self.devices);
        let d = devices.values_mut().find(|d| d.number == number)?;
        if d.known.parted == wanted {
            d.known.parted = !wanted;
            d.known.door = d.dialer.as_ref().filter(|_| !wanted).map(Dialer::door);
            if let Err(e) = self.store.trust(d.known.clone()) {
                self.problem(e);
            }
        }
        let peer = d.peer.clone();
        drop(devices);
        peer.part(!wanted);
        Some(peer)
    }

    fn new_addresses(&self, number: u8, addrs: &[String]) -> io::Result<()> {
        let parsed: Vec<SocketAddr> = addrs.iter().filter_map(|a| a.parse().ok()).collect();
        let mut devices = lock(&self.devices);
        let Some(d) = devices.values_mut().find(|d| d.number == number) else { return Ok(()) };
        if d.dialer.is_none() {
            parsed.iter().for_each(|a| knock_at(&d.peer, a.ip()));
            return Ok(());
        }
        if parsed.is_empty() || d.known.addrs.starts_with(&parsed) {
            return Ok(());
        }
        let all = parsed.iter().rev().fold(d.known.addrs.clone(), |all, a| put_first(&all, *a));
        d.known.addrs = all.clone();
        self.store.trust(d.known.clone())?;
        if let Some(dialer) = &d.dialer {
            dialer.set_addrs(all);
        }
        Ok(())
    }

    // ---- from the other device ----------------------------------------------------------------

    fn on_file(&self, number: u8, e: FileEvent) {
        let done = |name, path: String, size, incoming, error| {
            Local::FileDone(local::FileDone { name, path, size, incoming, error })
        };
        let name_of =
            |p: &std::path::Path| p.file_name().unwrap_or_default().to_string_lossy().into_owned();
        let l = match e {
            FileEvent::Progress { id, name, done, size, incoming } => {
                Local::FileProgress(local::FileProgress { id, name, done, size, incoming })
            }
            FileEvent::Received { path, size } => {
                done(name_of(&path), path.display().to_string(), size, true, None)
            }
            FileEvent::Sent { path, size } => {
                let mut temporary = lock(&self.delete_after);
                if let Some(i) = temporary.iter().position(|p| *p == path) {
                    let _already_gone = std::fs::remove_file(temporary.swap_remove(i));
                }
                done(name_of(&path), path.display().to_string(), size, false, None)
            }
            FileEvent::Failed { name, reason } => done(name, String::new(), 0, false, Some(reason)),
        };
        self.tell(number, &l);
    }

    fn on_clip(&self, from: &Key, number: u8, body: Vec<u8>) {
        let Some(clip) = lock(&self.clip).on_remote(&body) else { return };
        let (format, data) = (clip.format as u8, Bytes(clip.data));
        self.tell(number, &Local::ClipArrived(local::ClipArrived { format, data }));
        self.spread_clip(body.into(), Some(from));
    }

    fn on_up(&self, peer: &Arc<Peer>, number: u8) {
        self.with_device(number, |d| self.show(d, LinkState::Connected));
        if let Some(d) = lock(&self.devices).values_mut().find(|d| d.number == number) {
            let at = peer.addr().and_then(|a| d.dialer.as_ref()?.worked(a));
            if let Some(addrs) = at {
                d.known.addrs = addrs;
                // Only makes the next start quicker.
                let _best_effort = self.store.trust(d.known.clone());
            }
        }
        let last = lock(&self.last_clip).clone();
        if let Some((_, m)) = last.filter(|(at, _)| at.elapsed() < CLIP_FRESH) {
            let _ = peer.send(Class::Normal, CLIPBOARD, m);
        }
    }
}

impl Gate for Engine {
    fn secret(&self) -> Option<Key> {
        self.pairing_secret()
    }

    fn authorize(&self, key: &Key, pairing: bool) -> Option<Hello> {
        if let Some(d) = lock(&self.devices).get(key) {
            return Some(d.peer.hello(&self.config.name, 0));
        }
        let name = self.config.name.clone();
        pairing.then_some(Hello { epoch: 0, settled: [0, 0], knock_port: 0, name })
    }

    fn connected(&self, conn: Secured) {
        if conn.pairing {
            // One code, one device.
            if lock(&self.pairing).take().is_none() {
                return;
            }
            let (name, check) = (conn.hello.name.clone(), format!("{:06}", conn.check));
            *lock(&self.candidate) = Some(conn);
            self.tell(0, &Local::PairingRequest(local::PairingRequest { name, check }));
            return;
        }
        let peer = lock(&self.devices).get(&conn.peer).map(|d| d.peer.clone());
        let Some(peer) = peer else { return };
        let key = conn.peer;
        // A phone that was disconnected by hand only comes back because somebody chose Connect there.
        if peer.is_parted() {
            let number = lock(&self.devices).get(&key).map(|d| d.number);
            number.into_iter().for_each(|n| self.part(n, false));
        }
        if let Err(e) = peer.attach(conn) {
            return self.problem(e);
        }
        if let Some(at) = peer.knock_target() {
            // Only makes the next start quicker.
            let _best_effort = self.store.remember_knock(&key, at);
        }
    }
}

struct Hooks {
    engine: Weak<Engine>,
    files: Arc<Files>,
    number: u8,
}

impl Handler for Hooks {
    fn on_message(&self, peer: &Arc<Peer>, m: Message) {
        let Some(engine) = self.engine.upgrade() else { return };
        match m.kind {
            k if KINDS.contains(&k) => self.files.on_message(peer, &m),
            CLIPBOARD => engine.on_clip(&peer.key, self.number, m.body),
            PARTED => engine.part(self.number, true),
            // Checked here, so an app never sees bytes that do not decode.
            k if Event::decode(k, &m.body).is_some() => engine.raw(k, self.number, &m.body),
            // From a newer version of the other app.
            _ => {}
        }
    }

    fn on_live(&self, _: &Arc<Peer>, u: Received) {
        let Some(engine) = self.engine.upgrade() else { return };
        let head = [&u.stream.to_le_bytes()[..], &[u.kind as u8]].concat();
        engine.raw(LIVE_KIND, self.number, &[&head[..], &u.data].concat());
    }

    fn on_key_wanted(&self, _: &Arc<Peer>, stream: u32) {
        if let Some(engine) = self.engine.upgrade() {
            let l = Local::KeyPictureWanted(local::KeyPictureWanted { stream });
            engine.tell(self.number, &l);
        }
    }

    fn on_up(&self, peer: &Arc<Peer>, restarted: bool) {
        self.files.on_up(peer, restarted);
        if let Some(engine) = self.engine.upgrade() {
            engine.on_up(peer, self.number);
        }
    }

    fn on_down(&self, _: &Arc<Peer>, _: &io::Error) {
        if let Some(engine) = self.engine.upgrade() {
            engine.with_device(self.number, |d| {
                engine.show(
                    d,
                    if d.known.parted { LinkState::Parted } else { LinkState::Connecting },
                );
            });
        }
    }

    fn on_called(&self, _: &Arc<Peer>) {
        if let Some(engine) = self.engine.upgrade() {
            engine.part(self.number, false);
        }
    }
}
