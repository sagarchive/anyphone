// crates/netlab/src/main.rs
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
//! Measurements behind the design. Linux, root, `ip` from iproute2.

mod calibrate;
mod cost;
mod live;
mod load;
mod ours;
mod outage;
mod radio;
mod stats;

use anyphone_core::peer::Tuning;
use load::Design;
use radio::Radio;
use std::time::Duration;

/// Roughly a phone at mid range on 5 GHz: 400 Mbit/s of goodput, about 3 ms round trip.
const MID_RANGE: Radio = Radio {
    rate: 400e6,
    delay: Duration::from_micros(1000),
    queue: 1000,
    burst: Duration::from_millis(1),
    loss: 0.0,
};

const LINKS: [(&str, Radio); 3] = [
    ("mid range, 400 Mbit/s", MID_RANGE),
    ("far room, 60 Mbit/s", Radio { rate: 60e6, ..MID_RANGE }),
    ("mid range with 0.5% loss", Radio { loss: 0.005, ..MID_RANGE }),
];

fn main() {
    match std::env::args().nth(1).as_deref() {
        Some("calibrate") => {
            calibrate::run(MID_RANGE);
            calibrate::run(Radio { rate: 50e6, ..MID_RANGE });
            calibrate::run(Radio { loss: 0.001, ..MID_RANGE });
        }
        Some("load") => load_all(),
        // Only the shipped design, for tuning it.
        Some("tune") => {
            for (_, radio) in LINKS {
                let shipped = Design::Ours(Tuning::default());
                load::run(
                    &format!("{:.0} Mbit/s, loss {}%", radio.rate / 1e6, radio.loss * 100.0),
                    radio,
                    &shipped,
                    true,
                );
            }
        }
        Some("outage") => outage::run(MID_RANGE),
        Some("cost") => cost::run(MID_RANGE),
        Some("live") => live_all(),
        _ => eprintln!("usage: netlab calibrate | load | tune | outage | cost | live"),
    }
}

fn live_all() {
    let still = live::Screen { picture: 12_500, every: Duration::from_millis(500) };
    let video = live::Screen { picture: 20_000, every: Duration::from_micros(16_667) };
    let far = Radio { rate: 5e6, ..MID_RANGE };
    let uneven = Radio { burst: Duration::from_millis(40), ..MID_RANGE };
    let slow_path = Radio { delay: Duration::from_millis(60), ..MID_RANGE };
    println!("age on arrival: median, 99%, worst");
    for (screen, radio) in
        [("taps", still), ("video, 10 Mbit/s", video)].iter().flat_map(|(n, s)| {
            LINKS
                .into_iter()
                .chain([
                    ("very far, 5 Mbit/s", far),
                    ("40 ms bursts", uneven),
                    ("120 ms round trip", slow_path),
                ])
                .map(move |l| ((*n, *s), l))
        })
    {
        live::run(&format!("{}; {}", screen.0, radio.0), radio.1, screen.1);
    }
}

fn load_all() {
    let ours = |unsent, bounded_delay| Design::Ours(Tuning { unsent, bounded_delay });
    for (name, radio) in LINKS {
        println!(
            "{name}\n  {:<44} {:>9} {:>9} {:>9}",
            "message delay during a file copy", "p50", "p95", "p99"
        );
        load::run("ours, nothing else on the link", radio, &ours(Some(64 * 1024), true), false);
        load::run("one socket, one queue", radio, &Design::OneSocket, true);
        load::run("separate socket for messages", radio, &Design::TwoSockets, true);
        load::run("ours: priority only", radio, &ours(None, false), true);
        load::run("ours: + 64 KB unsent limit", radio, &ours(Some(64 * 1024), false), true);
        load::run("ours: + bounded delay (shipped)", radio, &ours(Some(64 * 1024), true), true);
    }
}
