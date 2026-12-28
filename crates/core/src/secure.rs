// crates/core/src/secure.rs
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
//! Identity, handshake and record encryption, on top of the Noise protocol framework.
//!
//! Paired devices use `IK` (one round trip, both sides prove a known key). First contact uses
//! `IKpsk2`, whose extra secret travels only inside the QR code.

use snow::{Builder, HandshakeState, StatelessTransportState};
use std::io::{self, BufReader, Read, Write};
use std::net::TcpStream;
use std::sync::Arc;
use std::time::Duration;
use zeroize::Zeroizing;

use crate::wire::{Class, MAX_BODY, MAX_HEADER};

const PAIRED: &str = "Noise_IK_25519_AESGCM_BLAKE2s";
const PAIRING: &str = "Noise_IKpsk2_25519_AESGCM_BLAKE2s";
const PROLOGUE: &[u8] = b"anyphone/1";
const TAG: usize = 16;
const MAX_RECORD: usize = MAX_HEADER + MAX_BODY + TAG;
const MAX_HANDSHAKE: usize = 1024;
const HANDSHAKE_TIMEOUT: Duration = Duration::from_secs(3);
/// AES-GCM wears out: after 2^24 full records (256 GiB) the session ends and a new one, with new
/// keys, takes its place.
const MAX_RECORDS: u64 = 1 << 24;

pub type Key = [u8; 32];

pub struct Identity {
    private: Zeroizing<Key>,
    pub public: Key,
}

impl Identity {
    pub fn generate() -> io::Result<Self> {
        let pair = Builder::new(params(PAIRED)?).generate_keypair().map_err(crypto)?;
        let mut bytes = Zeroizing::new([0u8; 64]);
        bytes[..32].copy_from_slice(&pair.private);
        bytes[32..].copy_from_slice(&pair.public);
        Ok(Self::from_bytes(&bytes))
    }

    pub fn from_bytes(bytes: &[u8; 64]) -> Self {
        let mut private = Zeroizing::new([0u8; 32]);
        let mut public = [0u8; 32];
        private.copy_from_slice(&bytes[..32]);
        public.copy_from_slice(&bytes[32..]);
        Self { private, public }
    }

    pub fn to_bytes(&self) -> Zeroizing<[u8; 64]> {
        let mut out = Zeroizing::new([0u8; 64]);
        out[..32].copy_from_slice(&*self.private);
        out[32..].copy_from_slice(&self.public);
        out
    }
}

/// Sent encrypted inside the handshake by both sides.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Hello {
    /// Random per process; a changed epoch tells the peer its counters for us are void.
    pub epoch: u64,
    /// Highest message already settled per class; anything newer may be (re)sent.
    pub settled: [u64; Class::COUNT],
    /// UDP port that wakes the dialing side, 0 if it has none.
    pub knock_port: u16,
    pub name: String,
}

impl Hello {
    const FIXED: usize = 8 + 8 * Class::COUNT + 2;
    pub const MAX_NAME: usize = 64;

    fn encode(&self) -> Vec<u8> {
        let mut out = Vec::with_capacity(Self::FIXED + self.name.len());
        out.extend_from_slice(&self.epoch.to_le_bytes());
        for s in self.settled {
            out.extend_from_slice(&s.to_le_bytes());
        }
        out.extend_from_slice(&self.knock_port.to_le_bytes());
        let cut = self.name.char_indices().map(|(i, c)| i + c.len_utf8());
        let end = cut.take_while(|e| *e <= Self::MAX_NAME).last().unwrap_or(0);
        out.extend_from_slice(&self.name.as_bytes()[..end]);
        out
    }

    fn decode(buf: &[u8]) -> io::Result<Self> {
        let word = |i: usize| {
            let bytes = buf.get(i * 8..i * 8 + 8)?.try_into().ok()?;
            Some(u64::from_le_bytes(bytes))
        };
        let parse = || {
            let port = buf.get(Self::FIXED - 2..Self::FIXED)?.try_into().ok()?;
            let name = std::str::from_utf8(&buf[Self::FIXED..]).ok()?;
            (name.len() <= Self::MAX_NAME).then_some(Self {
                epoch: word(0)?,
                settled: [word(1)?, word(2)?],
                knock_port: u16::from_le_bytes(port),
                name: name.chars().filter(|c| !c.is_control()).collect(),
            })
        };
        parse().ok_or_else(|| invalid("malformed hello"))
    }
}

/// An authenticated connection, ready for traffic.
pub struct Secured {
    pub stream: TcpStream,
    pub peer: Key,
    pub hello: Hello,
    /// The peer proved the QR secret on this connection.
    pub pairing: bool,
    /// Six digits both screens show while pairing. They differ if anyone sits in between.
    pub check: u32,
    keys: Arc<StatelessTransportState>,
    initiator: bool,
}

impl Secured {
    pub fn split(self) -> io::Result<(Sealer, Opener, TcpStream)> {
        // The dialer's record 0 was the confirmation sent by `dial`.
        let (send, recv) = if self.initiator { (1, 0) } else { (0, 1) };
        let sealer = Sealer { keys: self.keys.clone(), nonce: send, wire: Vec::new() };
        let opener = Opener {
            keys: self.keys,
            nonce: recv,
            input: BufReader::with_capacity(128 * 1024, self.stream.try_clone()?),
            cipher: vec![0; MAX_RECORD],
            plain: vec![0; MAX_RECORD],
        };
        Ok((sealer, opener, self.stream))
    }

    /// Tells the device that is pairing that it may connect from now on. A pairing connection
    /// carries nothing else: the device then connects like at any other time.
    pub fn allow(self) -> io::Result<()> {
        let (mut sealer, _, mut stream) = self.split()?;
        stream.write_all(sealer.seal(&[ALLOWED.to_vec()])?)
    }

    /// Waits for `allow` on the other side. Hanging up instead is a no.
    pub fn wait_allowed(self, patience: Duration) -> io::Result<()> {
        self.stream.set_read_timeout(Some(patience))?;
        let (_, mut opener, _stream) = self.split()?;
        let said = opener.read().is_ok_and(|(plain, _)| plain == ALLOWED);
        said.then_some(()).ok_or_else(|| io::Error::other("the Mac did not allow this phone"))
    }

    /// The device that is pairing is still there. It says nothing before it is allowed.
    pub fn is_waiting(&self) -> io::Result<bool> {
        self.stream.set_nonblocking(true)?;
        let said = self.stream.peek(&mut [0]);
        self.stream.set_nonblocking(false)?;
        Ok(said.is_err_and(|e| e.kind() == io::ErrorKind::WouldBlock))
    }
}

const ALLOWED: &[u8] = b"allowed";

pub fn dial(
    mut stream: TcpStream,
    me: &Identity,
    peer: &Key,
    secret: Option<&Key>,
    hello: &Hello,
) -> io::Result<Secured> {
    prepare(&stream)?;
    let mut hs = builder(me, secret)?
        .remote_public_key(peer)
        .and_then(Builder::build_initiator)
        .map_err(crypto)?;
    stream.write_all(&[u8::from(secret.is_some())])?;
    send_handshake(&mut stream, &mut hs, &hello.encode())?;
    let hello = Hello::decode(&recv_handshake(&mut stream, &mut hs)?)?;
    let check = check_digits(&hs);
    let keys = Arc::new(hs.into_stateless_transport_mode().map_err(crypto)?);
    // Without this the acceptor cannot tell a live dialer from a replayed first message, and in
    // pairing mode would not yet know that we hold the QR secret.
    let mut confirm = [0u8; 2 + TAG];
    confirm[..2].copy_from_slice(&(TAG as u16).to_le_bytes());
    keys.write_message(0, &[], &mut confirm[2..]).map_err(crypto)?;
    stream.write_all(&confirm)?;
    stream.set_read_timeout(None)?;
    let pairing = secret.is_some();
    Ok(Secured { stream, peer: *peer, hello, pairing, check, keys, initiator: true })
}

/// `authorize` receives the peer's key and whether it is pairing, and returns our hello, or
/// `None` to refuse.
pub fn accept(
    mut stream: TcpStream,
    me: &Identity,
    secret: Option<&Key>,
    authorize: impl FnOnce(&Key, bool) -> Option<Hello>,
) -> io::Result<Secured> {
    prepare(&stream)?;
    let mut mode = [0u8; 1];
    stream.read_exact(&mut mode)?;
    let secret = match (mode[0], secret) {
        (0, _) => None,
        (1, Some(s)) => Some(s),
        _ => return Err(refused("not accepting pairing")),
    };
    let mut hs = builder(me, secret)?.build_responder().map_err(crypto)?;
    let hello = Hello::decode(&recv_handshake(&mut stream, &mut hs)?)?;
    let peer: Key = hs
        .get_remote_static()
        .and_then(|k| k.try_into().ok())
        .ok_or_else(|| invalid("no peer key"))?;
    let mine = authorize(&peer, secret.is_some()).ok_or_else(|| refused("unknown device"))?;
    send_handshake(&mut stream, &mut hs, &mine.encode())?;
    let check = check_digits(&hs);
    let keys = Arc::new(hs.into_stateless_transport_mode().map_err(crypto)?);
    let mut confirm = [0u8; 2 + TAG];
    stream.read_exact(&mut confirm)?;
    keys.read_message(0, &confirm[2..], &mut [0u8; TAG]).map_err(crypto)?;
    stream.set_read_timeout(None)?;
    let pairing = secret.is_some();
    Ok(Secured { stream, peer, hello, pairing, check, keys, initiator: false })
}

pub struct Sealer {
    keys: Arc<StatelessTransportState>,
    nonce: u64,
    wire: Vec<u8>,
}

impl Sealer {
    /// Encrypts each frame as its own record; the result is ready for the socket.
    pub fn seal(&mut self, frames: &[Vec<u8>]) -> io::Result<&[u8]> {
        if self.nonce >= MAX_RECORDS {
            return Err(io::Error::other("session key is used up"));
        }
        let total: usize = frames.iter().map(|f| 2 + f.len() + TAG).sum();
        if self.wire.len() < total {
            self.wire.resize(total, 0);
        }
        let mut at = 0;
        for plain in frames {
            let len = plain.len() + TAG;
            let out = &mut self.wire[at..at + 2 + len];
            out[..2].copy_from_slice(&(len as u16).to_le_bytes());
            self.keys.write_message(self.nonce, plain, &mut out[2..]).map_err(crypto)?;
            self.nonce += 1;
            at += 2 + len;
        }
        Ok(&self.wire[..total])
    }
}

pub struct Opener {
    keys: Arc<StatelessTransportState>,
    nonce: u64,
    input: BufReader<TcpStream>,
    cipher: Vec<u8>,
    plain: Vec<u8>,
}

impl Opener {
    /// Returns the next frame, and whether another complete record is already here. A partial one
    /// does not count: on a slow link the rest of it is still milliseconds away.
    pub fn read(&mut self) -> io::Result<(&[u8], bool)> {
        let mut len = [0u8; 2];
        self.input.read_exact(&mut len).map_err(closed)?;
        let len = usize::from(u16::from_le_bytes(len));
        if !(TAG..=MAX_RECORD).contains(&len) {
            return Err(invalid("bad record length"));
        }
        let cipher = &mut self.cipher[..len];
        self.input.read_exact(cipher)?;
        let n = self.keys.read_message(self.nonce, cipher, &mut self.plain).map_err(crypto)?;
        self.nonce += 1;
        let rest = self.input.buffer();
        let next = rest.first_chunk::<2>().map(|l| 2 + usize::from(u16::from_le_bytes(*l)));
        Ok((&self.plain[..n], next.is_some_and(|len| rest.len() >= len)))
    }
}

fn check_digits(hs: &HandshakeState) -> u32 {
    let hash = hs.get_handshake_hash();
    let word = hash.first_chunk::<4>().map_or(0, |b| u32::from_be_bytes(*b));
    word % 1_000_000
}

fn params(name: &str) -> io::Result<snow::params::NoiseParams> {
    name.parse().map_err(crypto)
}

fn builder<'a>(me: &'a Identity, secret: Option<&'a Key>) -> io::Result<Builder<'a>> {
    let b = Builder::new(params(if secret.is_some() { PAIRING } else { PAIRED })?);
    let b = b.prologue(PROLOGUE).and_then(|b| b.local_private_key(&*me.private));
    match secret {
        Some(s) => b.and_then(|b| b.psk(2, s)),
        None => b,
    }
    .map_err(crypto)
}

fn prepare(stream: &TcpStream) -> io::Result<()> {
    stream.set_nodelay(true)?;
    notice_absence(stream)?;
    stream.set_read_timeout(Some(HANDSHAKE_TIMEOUT))?;
    stream.set_write_timeout(None)
}

/// With nothing to send, a device that left would look connected forever. The operating system asks
/// after two quiet minutes, which costs no wake-up of ours, and gives up after three unanswered tries.
fn notice_absence(stream: &TcpStream) -> io::Result<()> {
    use rustix::net::sockopt;
    sockopt::set_socket_keepalive(stream, true)?;
    sockopt::set_tcp_keepidle(stream, Duration::from_secs(120))?;
    sockopt::set_tcp_keepintvl(stream, Duration::from_secs(10))?;
    sockopt::set_tcp_keepcnt(stream, 3)?;
    Ok(())
}

fn send_handshake(s: &mut TcpStream, hs: &mut HandshakeState, body: &[u8]) -> io::Result<()> {
    let mut msg = [0u8; 2 + MAX_HANDSHAKE];
    let n = hs.write_message(body, &mut msg[2..]).map_err(crypto)?;
    msg[..2].copy_from_slice(&(n as u16).to_le_bytes());
    s.write_all(&msg[..2 + n])
}

fn recv_handshake(s: &mut TcpStream, hs: &mut HandshakeState) -> io::Result<Vec<u8>> {
    let mut len = [0u8; 2];
    s.read_exact(&mut len).map_err(closed)?;
    let len = usize::from(u16::from_le_bytes(len));
    if len > MAX_HANDSHAKE {
        return Err(invalid("oversized handshake"));
    }
    let mut msg = vec![0u8; len];
    s.read_exact(&mut msg)?;
    let mut body = vec![0u8; MAX_HANDSHAKE];
    let n = hs.read_message(&msg, &mut body).map_err(crypto)?;
    body.truncate(n);
    Ok(body)
}

fn closed(e: io::Error) -> io::Error {
    match e.kind() {
        io::ErrorKind::UnexpectedEof => {
            io::Error::new(io::ErrorKind::ConnectionAborted, "closed by the other device")
        }
        _ => e,
    }
}

fn crypto(e: snow::Error) -> io::Error {
    io::Error::new(io::ErrorKind::PermissionDenied, e)
}

fn invalid(what: &'static str) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, what)
}

fn refused(what: &'static str) -> io::Error {
    io::Error::new(io::ErrorKind::PermissionDenied, what)
}
