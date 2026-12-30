// crates/cli/src/main.rs
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
//! Command-line form of AnyPhone's core, for trying it between real devices before the apps exist.

mod node;
mod page;
mod probe;
mod serve;
mod store;

use std::collections::HashMap;
use std::io;
use std::net::{Ipv4Addr, SocketAddr, TcpListener, TcpStream, UdpSocket};
use std::path::PathBuf;
use std::process::ExitCode;
use std::sync::mpsc::channel;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use anyphone_core::dial::{listen, Dialer, Gate};
use anyphone_core::files::FileEvent;
use anyphone_core::pairing::Ticket;
use anyphone_core::secure::{self, Hello, Identity, Key};
use anyphone_core::wire::Class;

use node::{Door, Node, Note, TEXT};
use store::{Known, Store};

const PORT: u16 = 47800;
const USAGE: &str = "\
anyphone pair   [--dir FOLDER] [--port N] [--addr IP]   show a pairing code, then receive
anyphone listen [--dir FOLDER] [--port N]               receive from devices already paired
anyphone join CODE                                      pair with the device showing CODE
anyphone send FILE...                                   send files to the paired device
anyphone say TEXT                                       send a line of text
anyphone probe                                          measure the real link";

struct Args {
    command: String,
    dir: PathBuf,
    port: u16,
    addr: Option<std::net::IpAddr>,
    rest: Vec<String>,
}

fn args() -> Option<Args> {
    let mut it = std::env::args().skip(1);
    let command = it.next()?;
    let mut a = Args { command, dir: ".".into(), port: PORT, addr: None, rest: Vec::new() };
    while let Some(arg) = it.next() {
        match arg.as_str() {
            "--dir" => a.dir = it.next()?.into(),
            "--port" => a.port = it.next()?.parse().ok()?,
            "--addr" => a.addr = Some(it.next()?.parse().ok()?),
            _ => a.rest.push(arg),
        }
    }
    Some(a)
}

fn main() -> ExitCode {
    if std::env::args().nth(1).as_deref() == Some("serve") {
        return finish(serve_config().and_then(serve::run));
    }
    // `headset FILE NAME`, used by the Mac app. FILE keeps the pairing.
    #[cfg(not(target_os = "android"))]
    if let [Some("headset"), Some(file), Some(name)] =
        [1, 2, 3].map(|i| std::env::args().nth(i)).each_ref().map(|a| a.as_deref())
    {
        return finish(anyphone_headset::serve::run(file.as_ref(), name));
    }
    let Some(a) = args() else {
        eprintln!("{USAGE}");
        return ExitCode::from(2);
    };
    let run = || -> io::Result<()> {
        let store = Store::open(Store::default_dir())?;
        match (a.command.as_str(), a.rest.as_slice()) {
            ("pair", []) => receive(store, &a, true),
            ("listen", []) => receive(store, &a, false),
            ("join", [code]) => join(&store, code),
            ("send", files @ [_, ..]) => send(&store, files),
            ("say", words @ [_, ..]) => say(&store, &words.join(" ")),
            ("probe", []) => connect(&store).and_then(|(node, _dialer)| probe::run(&node)),
            _ => Err(io::Error::new(io::ErrorKind::InvalidInput, USAGE)),
        }
    };
    finish(run())
}

fn finish(result: io::Result<()>) -> ExitCode {
    match result {
        Ok(()) => ExitCode::SUCCESS,
        Err(e) => {
            eprintln!("{e}");
            ExitCode::FAILURE
        }
    }
}

/// `serve --home DIR --downloads DIR --name NAME [--listen PORT] [--apk FILE]`, used by the apps.
fn serve_config() -> io::Result<serve::Config> {
    let mut given: HashMap<String, String> = HashMap::new();
    let mut it = std::env::args().skip(2);
    while let (Some(k), Some(v)) = (it.next(), it.next()) {
        given.insert(k, v);
    }
    let mut need = |k: &str| {
        given.remove(k).ok_or_else(|| io::Error::new(io::ErrorKind::InvalidInput, format!("{k}?")))
    };
    let (home, downloads, name) = (need("--home")?, need("--downloads")?, need("--name")?);
    let port = given.remove("--listen").map(|p| p.parse()).transpose().map_err(io::Error::other)?;
    let apk = given.remove("--apk").map(PathBuf::from).filter(|p| p.is_file());
    Ok(serve::Config { home: home.into(), downloads: downloads.into(), name, port, apk })
}

fn device_name() -> String {
    let read = |p: &str| std::fs::read_to_string(p).ok().map(|s| s.trim().to_owned());
    std::env::var("ANYPHONE_NAME")
        .ok()
        .or_else(|| read("/proc/sys/kernel/hostname"))
        .filter(|s| !s.is_empty())
        .unwrap_or_else(|| std::env::consts::OS.into())
}

/// The address other devices on this network can reach. Connecting a UDP socket sends nothing; it
/// only makes the system choose a route.
fn local_ip() -> io::Result<std::net::IpAddr> {
    let s = UdpSocket::bind((Ipv4Addr::UNSPECIFIED, 0))?;
    s.connect((Ipv4Addr::new(192, 0, 2, 1), 9))?;
    Ok(s.local_addr()?.ip())
}

fn receive(store: Store, a: &Args, pairing: bool) -> io::Result<()> {
    let me = Arc::new(store.identity()?);
    std::fs::create_dir_all(&a.dir)?;
    let listener = TcpListener::bind((Ipv4Addr::UNSPECIFIED, a.port))?;
    let secret = if pairing { Some(new_secret()?) } else { None };
    if let Some(secret) = secret {
        let addr = SocketAddr::new(a.addr.map_or_else(local_ip, Ok)?, a.port);
        let ticket = Ticket { key: me.public, secret, addrs: vec![addr] };
        println!("On the other device:\n\n  anyphone join {}\n", ticket.encode());
    } else if store.known()?.is_empty() {
        return Err(io::Error::new(
            io::ErrorKind::NotFound,
            "nothing paired yet; use `anyphone pair`",
        ));
    }
    let (tx, notes) = channel();
    let gate: Arc<dyn Gate> = Arc::new(Door {
        store,
        dir: a.dir.clone(),
        name: device_name(),
        notes: Mutex::new(tx),
        secret: Mutex::new(secret),
        peers: Mutex::new(HashMap::new()),
    });
    let (l, id) = (listener.try_clone()?, me);
    std::thread::spawn(move || eprintln!("stopped listening: {}", listen(&l, &id, &gate)));
    for n in notes {
        match n {
            Note::Up(who) => println!("connected: {who}"),
            Note::Down(why) => println!("disconnected: {why}"),
            Note::Text(t) => println!("text: {t}"),
            Note::File(FileEvent::Received { path, size }) => {
                println!("received {} ({size} bytes)", path.display());
            }
            Note::File(FileEvent::Failed { name, reason }) => println!("failed {name}: {reason}"),
            Note::File(FileEvent::Sent { .. } | FileEvent::Progress { .. }) | Note::Echoed => {}
        }
    }
    Ok(())
}

fn new_secret() -> io::Result<Key> {
    let mut s = [0u8; 32];
    getrandom::fill(&mut s).map_err(io::Error::other)?;
    Ok(s)
}

fn join(store: &Store, code: &str) -> io::Result<()> {
    let bad =
        || io::Error::new(io::ErrorKind::InvalidInput, "that is not an AnyPhone pairing code");
    let ticket = Ticket::decode(code).ok_or_else(bad)?;
    let me = store.identity()?;
    let mut last = bad();
    for addr in &ticket.addrs {
        match pair_with(&me, &ticket, addr) {
            Ok(name) => {
                println!("paired with {name}");
                let addrs = ticket.addrs.clone();
                return store.trust(Known {
                    key: ticket.key,
                    addrs,
                    name,
                    parted: false,
                    door: None,
                });
            }
            Err(e) if e.kind() == io::ErrorKind::ConnectionAborted => {
                let why = "refused: a code works once; run `anyphone pair` again for a new one";
                last = io::Error::new(e.kind(), why);
            }
            Err(e) => last = e,
        }
    }
    Err(last)
}

fn pair_with(me: &Identity, ticket: &Ticket, addr: &SocketAddr) -> io::Result<String> {
    let stream = TcpStream::connect_timeout(addr, Duration::from_secs(5))?;
    let hello = Hello { epoch: 0, settled: [0, 0], knock_port: 0, name: device_name() };
    secure::dial(stream, me, &ticket.key, Some(&ticket.secret), &hello).map(|c| c.hello.name)
}

fn connect(store: &Store) -> io::Result<(Node, Dialer)> {
    let none =
        || io::Error::new(io::ErrorKind::NotFound, "nothing paired yet; use `anyphone join`");
    let to = store.known()?.into_iter().find(|k| !k.addrs.is_empty()).ok_or_else(none)?;
    let node = node::node(to.key, ".".into())?;
    let me = Arc::new(store.identity()?);
    let dialer = Dialer::spawn(node.peer.clone(), me, device_name(), to.addrs, None)?;
    if !node.peer.wait_up(Duration::from_secs(10)) {
        let what = format!("{} is not answering", to.name);
        return Err(io::Error::new(io::ErrorKind::TimedOut, what));
    }
    Ok((node, dialer))
}

fn send(store: &Store, files: &[String]) -> io::Result<()> {
    let (node, _dialer) = connect(store)?;
    let mut failed = 0;
    for f in files {
        if let Err(e) = node.files.send(&node.peer, f.as_ref()) {
            eprintln!("{f}: {e}");
            failed += 1;
        }
    }
    while node.files.pending() > 0 {
        match node.notes.recv().map_err(io::Error::other)? {
            Note::File(FileEvent::Sent { path, size }) => {
                println!("sent {} ({size} bytes)", path.display());
            }
            Note::File(FileEvent::Failed { name, reason }) => {
                eprintln!("{name}: {reason}");
                failed += 1;
            }
            Note::Down(why) => eprintln!("connection lost ({why}); reconnecting"),
            _ => {}
        }
    }
    if failed == 0 {
        Ok(())
    } else {
        Err(io::Error::other(format!("{failed} not sent")))
    }
}

fn say(store: &Store, text: &str) -> io::Result<()> {
    let (node, _dialer) = connect(store)?;
    let queued = node.peer.send(Class::Normal, TEXT, text.as_bytes().to_vec());
    queued.map_err(|e| io::Error::other(format!("{e:?}")))?;
    while !node.peer.is_settled() {
        std::thread::sleep(Duration::from_millis(2));
    }
    Ok(())
}
