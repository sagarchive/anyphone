// crates/netlab/src/live.rs
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
//! The phone's screen with sound: how old pictures and sound are when they reach the Mac.

use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use anyphone_core::peer::{Handler, Peer, Tuning};
use anyphone_core::state::Message;
use anyphone_core::stream::{Received, UnitKind};

use crate::ours;
use crate::radio::{Net, Radio, A};
use crate::stats::Samples;

const RUN: Duration = Duration::from_secs(12);
const SOUND: Duration = Duration::from_millis(10);

/// What the encoder makes of the screen.
#[derive(Clone, Copy)]
pub struct Screen {
    pub picture: usize,
    pub every: Duration,
}

struct Ages {
    zero: Instant,
    pictures: Arc<Mutex<Samples>>,
    sound: Arc<Mutex<Samples>>,
}

impl Handler for Ages {
    fn on_message(&self, _: &Arc<Peer>, _: Message) {}

    fn on_live(&self, _: &Arc<Peer>, u: Received) {
        let made = Duration::from_nanos(u64::from_le_bytes(u.data[..8].try_into().unwrap()));
        let to = if u.stream == 1 { &self.pictures } else { &self.sound };
        to.lock().unwrap().push(self.zero.elapsed().saturating_sub(made));
    }
}

struct Phone(Arc<AtomicUsize>);

impl Handler for Phone {
    fn on_message(&self, _: &Arc<Peer>, _: Message) {}

    fn on_key_wanted(&self, _: &Arc<Peer>, _: u32) {
        self.0.fetch_add(1, Ordering::Relaxed);
    }
}

pub fn run(name: &str, radio: Radio, screen: Screen) {
    let net = Net::new(radio);
    let zero = Instant::now();
    let (pictures, sound) = (Arc::default(), Arc::default());
    let asked = Arc::new(AtomicUsize::new(0));
    let ids = ours::ids();
    let ages = Ages { zero, pictures: Arc::clone(&pictures), sound: Arc::clone(&sound) };
    let mac = Peer::new(ids.phone.public, 1, Box::new(ages), Tuning::default());
    let phone = Peer::new(ids.mac.public, 2, Box::new(Phone(asked.clone())), Tuning::default());
    let (m, id) = (mac.clone(), ids.mac.clone());
    let addr =
        net.a.run(move || ours::serve(&m, id, (A.parse::<std::net::IpAddr>().unwrap(), 0).into()));
    let (p, id) = (phone.clone(), ids.phone.clone());
    let _dialer = net.b.run(move || ours::connect(&p, id, addr));
    assert!(phone.wait_up(Duration::from_secs(5)), "no connection");
    let unit = |size: usize| {
        let mut b = vec![0u8; size];
        b[..8].copy_from_slice(&(zero.elapsed().as_nanos() as u64).to_le_bytes());
        b
    };
    let start = Instant::now();
    let (mut next_sound, mut next_picture, mut made, mut seen) = (start, start, 0usize, 0usize);
    let (mut kind, mut share, mut trouble) = (UnitKind::Key, 1.0f64, start);
    while start.elapsed() < RUN {
        let now = Instant::now();
        if now >= next_sound {
            phone.send_live(2, UnitKind::Sound, unit(1920));
            next_sound += SOUND;
        }
        if now >= next_picture {
            // The app's encoder does the same: smaller pictures for a slow link, larger ones again
            // once it has been calm for three seconds. A complete one is about eight times as large.
            let size = (screen.picture as f64 * share) as usize
                * if kind == UnitKind::Key { 8 } else { 1 };
            phone.send_live(1, kind, unit(size.max(1000)));
            made += 1;
            next_picture += screen.every;
            let wanted = asked.load(Ordering::Relaxed);
            if wanted > seen {
                kind = UnitKind::Key;
                share = (share * 0.7).max(0.06);
                trouble = now;
            } else {
                kind = UnitKind::Delta;
                if now - trouble > Duration::from_secs(3) {
                    share = (share * 1.15f64.powf(screen.every.as_secs_f64())).min(1.0);
                }
            }
            seen = wanted;
        }
        std::thread::sleep(next_sound.min(next_picture).saturating_duration_since(Instant::now()));
    }
    std::thread::sleep(Duration::from_secs(2));
    let (p, s) = (pictures.lock().unwrap(), sound.lock().unwrap());
    println!(
        "  {name:<44} pictures {:>9} {:>9} {:>9}  {:>4} of {made}, sound {:>9} {:>9}, {:>3} restarts",
        p.show(0.5),
        p.show(0.99),
        p.show(1.0),
        p.count(),
        s.show(0.5),
        s.show(0.99),
        asked.load(Ordering::Relaxed),
    );
}
