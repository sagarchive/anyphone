// crates/core/src/state_tests.rs
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
#![allow(clippy::unwrap_used)]
use super::*;
use crate::wire::MAX_HEADER;
use std::sync::mpsc::channel;

/// Deterministic generator (SplitMix64), so a failure names a seed that reproduces it.
struct Rng(u64);

impl Rng {
    fn next(&mut self) -> u64 {
        self.0 = self.0.wrapping_add(0x9E37_79B9_7F4A_7C15);
        let mut z = self.0;
        z = (z ^ (z >> 30)).wrapping_mul(0xBF58_476D_1CE4_E5B9);
        z = (z ^ (z >> 27)).wrapping_mul(0x94D0_49BB_1331_11EB);
        z ^ (z >> 31)
    }

    fn below(&mut self, n: u64) -> u64 {
        self.next() % n
    }
}

struct Side {
    state: State,
    wire: VecDeque<Vec<u8>>,
    got: Vec<(u8, Vec<u8>)>,
    live: Vec<Received>,
}

fn side() -> Side {
    Side { state: State::new(true), wire: VecDeque::new(), got: Vec::new(), live: Vec::new() }
}

fn connect(a: &mut Side, b: &mut Side) {
    a.wire.clear();
    b.wire.clear();
    let (sa, sb) = (a.state.settled(), b.state.settled());
    a.state.on_connect(2, sb);
    b.state.on_connect(1, sa);
}

fn transmit(s: &mut Side, now: Instant) {
    let mut plain = Vec::with_capacity(MAX_HEADER + MAX_BODY);
    if s.state.next_frame(now, &mut plain) {
        s.wire.push_back(plain);
    }
}

fn receive(from: &mut Side, to: &mut Side, now: Instant) {
    if let Some(buf) = from.wire.pop_front() {
        let more = !from.wire.is_empty();
        if let Some(m) = to.state.on_frame(Frame::decode(&buf).unwrap(), now, more).unwrap() {
            match m {
                Arrived::Message(m) => to.got.push((m.kind, m.body)),
                Arrived::Live(u) => to.live.push(u),
            }
        }
    }
}

#[test]
fn messages_arrive_exactly_once_and_in_order_across_random_disconnects() {
    for seed in 0..2000 {
        let mut rng = Rng(seed);
        let (mut a, mut b) = (side(), side());
        let now = Instant::now();
        connect(&mut a, &mut b);
        let (mut sent_a, mut sent_b) = (Vec::new(), Vec::new());
        for step in 0..400u32 {
            match rng.below(20) {
                0 => connect(&mut a, &mut b),
                1..=3 if step < 300 => {
                    let (s, log) = if rng.below(2) == 0 {
                        (&mut a, &mut sent_a)
                    } else {
                        (&mut b, &mut sent_b)
                    };
                    let body = vec![step as u8; rng.below(3 * MAX_BODY as u64) as usize];
                    s.state.push(Class::Normal, step as u8, body.clone().into()).unwrap();
                    log.push((step as u8, body));
                }
                4..=8 => transmit(&mut a, now),
                9..=13 => transmit(&mut b, now),
                14..=16 => receive(&mut a, &mut b, now),
                _ => receive(&mut b, &mut a, now),
            }
        }
        while a.state.has_work(now)
            || b.state.has_work(now)
            || !a.wire.is_empty()
            || !b.wire.is_empty()
        {
            transmit(&mut a, now);
            transmit(&mut b, now);
            receive(&mut a, &mut b, now);
            receive(&mut b, &mut a, now);
        }
        assert!(b.got == sent_a && a.got == sent_b, "seed {seed}");
        assert_eq!(a.state.silent_for(now), None, "seed {seed}: something still unacknowledged");
    }
}

#[test]
fn a_file_survives_random_disconnects_without_loss_or_repetition() {
    for seed in 0..500 {
        let mut rng = Rng(seed);
        let (mut a, mut b) = (side(), side());
        let mut now = Instant::now();
        connect(&mut a, &mut b);
        let file: Vec<u8> = (0..1_500_000u32).map(|i| (i ^ (i >> 8)) as u8).collect();
        let (tx, rx) = channel();
        b.state.bulk_expect(7, 0, Box::new(move |c| tx.send(c).unwrap()));
        let mut generation = a.state.bulk_start(7, 0);
        let (mut read, mut out) = (0usize, Vec::new());
        while out.len() < file.len() {
            now += Duration::from_micros(rng.below(300));
            if rng.below(400) == 0 {
                connect(&mut a, &mut b);
                read = b.state.bulk_received(7).unwrap() as usize;
                generation = a.state.bulk_start(7, read as u64);
            }
            if a.state.bulk_room(generation) == Some(true) && read < file.len() {
                let end = (read + 1 + rng.below(MAX_BODY as u64) as usize).min(file.len());
                a.state.bulk_push(generation, file[read..end].to_vec());
                read = end;
            }
            transmit(&mut a, now);
            receive(&mut a, &mut b, now);
            transmit(&mut b, now);
            receive(&mut b, &mut a, now);
            while let Ok(chunk) = rx.try_recv() {
                out.extend_from_slice(&chunk);
                b.state.bulk_consumed(7, out.len() as u64);
            }
        }
        assert!(out == file, "seed {seed}");
    }
}

#[test]
fn a_tap_overtakes_everything_already_queued() {
    let mut a = side();
    let now = Instant::now();
    a.state.on_connect(1, [0, 0]);
    let g = a.state.bulk_start(1, 0);
    a.state.bulk_push(g, vec![0; MAX_BODY]);
    a.state.push(Class::Normal, 1, vec![0; 10 * MAX_BODY].into()).unwrap();
    let mut plain = Vec::new();
    assert!(a.state.next_frame(now, &mut plain));
    a.state.push(Class::Interactive, 2, vec![1].into()).unwrap();
    assert!(a.state.next_frame(now, &mut plain));
    assert!(matches!(Frame::decode(&plain).unwrap(), Frame::Msg { class: Class::Interactive, .. }));
}

#[test]
fn a_stalled_disk_stops_the_file_but_not_the_messages() {
    let (mut a, mut b) = (side(), side());
    let mut now = Instant::now();
    connect(&mut a, &mut b);
    b.state.bulk_expect(1, 0, Box::new(|_| {}));
    let g = a.state.bulk_start(1, 0);
    for i in 0..4000u32 {
        now += Duration::from_micros(50);
        if a.state.bulk_room(g) == Some(true) {
            a.state.bulk_push(g, vec![0; MAX_BODY]);
        }
        if i == 3000 {
            a.state.push(Class::Normal, 9, b"still here".to_vec().into()).unwrap();
        }
        transmit(&mut a, now);
        receive(&mut a, &mut b, now);
        transmit(&mut b, now);
        receive(&mut b, &mut a, now);
    }
    let held = b.state.bulk_received(1).unwrap();
    assert!((CREDIT..=CREDIT + MAX_BODY as u64).contains(&held), "{held}");
    assert_eq!(b.got, [(9, b"still here".to_vec())]);
}

#[test]
fn protocol_violations_are_errors() {
    let now = Instant::now();
    let mut s = State::new(true);
    s.on_connect(1, [0, 0]);
    let class = Class::Normal;
    let skip = Frame::Msg { class, seq: 5, kind: 0, last: true, body: b"" };
    assert!(s.on_frame(skip, now, false).is_err());
    assert!(s.on_frame(Frame::Ack { class, seq: 1 }, now, false).is_err());
    s.bulk_expect(1, 0, Box::new(|_| {}));
    assert!(s.on_frame(Frame::Bulk { id: 1, offset: 10, body: b"x" }, now, false).is_err());
    assert!(s.on_frame(Frame::Bulk { id: 1, offset: u64::MAX, body: b"x" }, now, false).is_err());
}

#[test]
fn a_restarted_peer_is_noticed_and_not_sent_settled_messages() {
    let (mut a, mut b) = (side(), side());
    let now = Instant::now();
    connect(&mut a, &mut b);
    a.state.push(Class::Normal, 1, b"old".to_vec().into()).unwrap();
    for _ in 0..4 {
        transmit(&mut a, now);
        receive(&mut a, &mut b, now);
        transmit(&mut b, now);
        receive(&mut b, &mut a, now);
    }
    a.state.push(Class::Normal, 2, b"new".to_vec().into()).unwrap();
    let mut b = side();
    b.state.on_connect(1, a.state.settled());
    assert!(a.state.on_connect(99, [0, 0]));
    transmit(&mut a, now);
    receive(&mut a, &mut b, now);
    assert_eq!(b.got, [(2, b"new".to_vec())]);
}

/// Found by `netlab load`: the last file record of a burst followed by a message in the same read
/// was never acknowledged, and with a full window the copy then stood still for good.
#[test]
fn a_file_never_stalls_when_messages_are_mixed_in() {
    for seed in 0..300 {
        let mut rng = Rng(seed);
        let (mut a, mut b) = (side(), side());
        let mut now = Instant::now();
        connect(&mut a, &mut b);
        b.state.bulk_expect(1, 0, Box::new(|_| {}));
        let g = a.state.bulk_start(1, 0);
        for _ in 0..100 {
            a.state.bulk_push(g, vec![0; 1 + rng.below(MAX_BODY as u64) as usize]);
        }
        let mut quiet = 0;
        while quiet < 3 {
            now += Duration::from_micros(rng.below(2000));
            // Several records per read, as TCP delivers them, with taps landing between them.
            for _ in 0..=rng.below(4) {
                transmit(&mut a, now);
                if rng.below(3) == 0 {
                    a.state.push(Class::Interactive, 0, vec![0].into()).unwrap();
                }
            }
            let progress = !a.wire.is_empty();
            while !a.wire.is_empty() {
                receive(&mut a, &mut b, now);
            }
            while b.state.has_work(now) {
                transmit(&mut b, now);
            }
            while !b.wire.is_empty() {
                receive(&mut b, &mut a, now);
            }
            quiet = if progress && !a.state.bulk_out[0].chunks.is_empty() { 0 } else { quiet + 1 };
            assert_eq!(
                a.state.bulk_sent, a.state.bulk_acked,
                "seed {seed}: unacknowledged and idle"
            );
        }
        assert!(a.state.bulk_out[0].chunks.is_empty(), "seed {seed}: stalled");
    }
}

#[test]
fn live_pictures_messages_and_files_share_the_link() {
    let mut rng = Rng(5);
    let (mut a, mut b) = (side(), side());
    let mut now = Instant::now();
    connect(&mut a, &mut b);
    b.state.bulk_expect(1, 0, Box::new(|_| {}));
    let g = a.state.bulk_start(1, 0);
    let mut written = 0;
    a.state.push(Class::Normal, 1, vec![0; 40 * MAX_BODY].into()).unwrap();
    a.state.live_push(1, UnitKind::Key, vec![1; 60_000].into());
    for i in 0..3000u32 {
        now += Duration::from_micros(rng.below(400));
        if a.state.bulk_room(g) == Some(true) {
            a.state.bulk_push(g, vec![0; MAX_BODY]);
        }
        written = b.state.bulk_received(1).unwrap().max(written);
        b.state.bulk_consumed(1, written);
        if i % 20 == 0 && a.state.live_push(1, UnitKind::Delta, vec![2; 9000].into()) {
            a.state.live_push(1, UnitKind::Key, vec![1; 60_000].into());
        }
        transmit(&mut a, now);
        receive(&mut a, &mut b, now);
        transmit(&mut b, now);
        receive(&mut b, &mut a, now);
    }
    assert_eq!(b.got.len(), 1, "a long message must not wait for the video to end");
    assert!(b.live.len() > 120, "only {} pictures arrived", b.live.len());
    assert!(b.state.bulk_received(1).unwrap() > 1000 * MAX_BODY as u64, "the file starved");
}

#[test]
fn live_data_goes_on_through_a_burst_and_stops_when_the_link_is_too_slow() {
    let start = Instant::now();
    let at = |ms| start + Duration::from_millis(ms);
    let (mut a, mut b) = (side(), side());
    connect(&mut a, &mut b);
    // A picture every 10 ms, nothing acknowledged for 40 ms: twelve times what files may have out.
    for ms in (0..40).step_by(10) {
        a.state.live_push(1, UnitKind::Delta, vec![0; 200_000].into());
        while a.state.has_work(at(ms)) {
            transmit(&mut a, at(ms));
        }
    }
    assert_eq!(a.state.live.sent, 800_000, "held back although it was only a burst");
    a.state.live_push(1, UnitKind::Delta, vec![0; 1000].into());
    assert!(!a.state.has_work(at(100)), "goes on although nothing arrives");
    while !a.wire.is_empty() {
        receive(&mut a, &mut b, at(110));
    }
    while b.state.has_work(at(110)) {
        transmit(&mut b, at(110));
    }
    while !b.wire.is_empty() {
        receive(&mut b, &mut a, at(110));
    }
    assert!(a.state.has_work(at(110)), "still waiting although all arrived");
}
