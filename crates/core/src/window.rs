// crates/core/src/window.rs
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
//! Delay-bounded window for bulk data.
//!
//! Loss-based TCP keeps adding data until some queue overflows. On Wi-Fi that queue is in the
//! phone's driver or the access point, and a tap sent during a file copy waits behind all of it.
//! No socket option reaches that queue, so the only fix is to never fill it: measure how long
//! bulk bytes take to be acknowledged, subtract the unloaded time, and hold the difference (the
//! queue we created) near a target.

use std::collections::VecDeque;
use std::time::{Duration, Instant};

const SEGMENT: u64 = crate::wire::MAX_BODY as u64;
const MIN_WINDOW: u64 = 2 * SEGMENT;
const MAX_WINDOW: u64 = 16 * 1024 * 1024;
/// Queueing delay we allow ourselves to create.
pub const TARGET: Duration = Duration::from_millis(4);
/// The unloaded delay must be re-measured now and then, otherwise our own standing queue is
/// slowly mistaken for the path (the classic flaw of delay-based control).
const REMEASURE_EVERY: Duration = Duration::from_secs(5);

#[derive(Debug)]
pub struct DelayWindow {
    window: u64,
    sent: VecDeque<(u64, Instant)>,
    acked: u64,
    head: u64,
    base: Option<Duration>,
    /// Lowest delay seen in the current round trip; jitter only ever adds delay, so the minimum
    /// is the honest sample.
    round_min: Option<Duration>,
    round_ends_at: u64,
    startup: bool,
    next_remeasure: Option<Instant>,
    /// While set, one lone segment is in flight up to this offset. Anything more would measure our
    /// own bytes as path delay, and on a slow link that error compounds every cycle.
    draining_until: Option<u64>,
}

impl Default for DelayWindow {
    fn default() -> Self {
        Self::new()
    }
}

impl DelayWindow {
    pub fn new() -> Self {
        Self {
            window: 16 * SEGMENT,
            sent: VecDeque::new(),
            acked: 0,
            head: 0,
            base: None,
            round_min: None,
            round_ends_at: 0,
            startup: true,
            next_remeasure: None,
            draining_until: None,
        }
    }

    pub fn in_flight(&self) -> u64 {
        self.head - self.acked
    }

    pub fn window(&self) -> u64 {
        if self.draining_until.is_some() {
            SEGMENT
        } else {
            self.window
        }
    }

    pub fn may_send(&self) -> bool {
        self.in_flight() < self.window()
    }

    pub fn on_sent(&mut self, end: u64, now: Instant) {
        debug_assert!(end >= self.head);
        self.head = end;
        self.sent.push_back((end, now));
    }

    pub fn on_acked(&mut self, received: u64, now: Instant) {
        if received <= self.acked || received > self.head {
            return;
        }
        self.acked = received;
        let mut newest = None;
        while let Some(&(end, at)) = self.sent.front() {
            if end > received {
                break;
            }
            newest = Some(at);
            self.sent.pop_front();
        }
        if let Some(at) = newest {
            let rtt = now.saturating_duration_since(at);
            if let Some(until) = self.draining_until {
                if received >= until {
                    self.base = Some(rtt);
                    self.draining_until = None;
                    self.round_min = None;
                }
                return;
            }
            self.round_min = Some(self.round_min.map_or(rtt, |m| m.min(rtt)));
        }
        if received >= self.round_ends_at {
            self.end_round(now);
            self.round_ends_at = self.head.max(received + 1);
        }
    }

    fn end_round(&mut self, now: Instant) {
        let Some(rtt) = self.round_min.take() else { return };
        let base = self.base.map_or(rtt, |b| b.min(rtt));
        self.base = Some(base);
        self.adjust(rtt.saturating_sub(base));
        let due = *self.next_remeasure.get_or_insert(now + REMEASURE_EVERY);
        if now >= due {
            self.next_remeasure = Some(now + REMEASURE_EVERY);
            self.draining_until = Some(self.head + SEGMENT);
        }
    }

    fn adjust(&mut self, queue: Duration) {
        if queue > TARGET {
            self.startup = false;
            // Remove the excess queue in one step, but never more than half at once.
            let keep = TARGET.as_secs_f64() / queue.as_secs_f64();
            self.window = (self.window as f64 * keep.max(0.5)) as u64;
        } else if self.startup {
            self.window *= 2;
        } else {
            // Step in proportion to the window: a fixed step that suits a fast link is several
            // whole queues on a slow one.
            let room = 1.0 - queue.as_secs_f64() / TARGET.as_secs_f64();
            self.window += (room * self.window as f64 / 8.0) as u64;
        }
        self.window = self.window.clamp(MIN_WINDOW, MAX_WINDOW);
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;

    /// Single-bottleneck path: fixed rate, fixed delay, infinite FIFO queue.
    struct Path {
        rate: f64,
        delay: Duration,
        free_at: Instant,
    }

    /// Runs the window against `path` for `secs`; returns (throughput B/s, worst queue delay
    /// after the first second).
    fn run(w: &mut DelayWindow, path: &mut Path, t0: Instant, secs: f64) -> (f64, Duration) {
        let end = t0 + Duration::from_secs_f64(secs);
        let (mut now, mut head) = (t0, w.head);
        let first = head;
        let mut acks: VecDeque<(Instant, u64)> = VecDeque::new();
        let mut worst = Duration::ZERO;
        while now < end {
            while w.may_send() {
                head += SEGMENT;
                w.on_sent(head, now);
                let start = path.free_at.max(now);
                if now > t0 + Duration::from_secs(1) {
                    worst = worst.max(start - now);
                }
                path.free_at = start + Duration::from_secs_f64(SEGMENT as f64 / path.rate);
                acks.push_back((path.free_at + path.delay, head));
            }
            let (at, off) = acks.pop_front().unwrap();
            now = at;
            w.on_acked(off, now);
        }
        ((w.acked - first) as f64 / secs, worst)
    }

    #[test]
    fn fills_the_link_without_building_a_queue() {
        for mb in [5.0, 25.0, 75.0, 150.0] {
            let t0 = Instant::now();
            let rate = mb * 1e6;
            let mut p = Path { rate, delay: Duration::from_millis(3), free_at: t0 };
            let (got, worst) = run(&mut DelayWindow::new(), &mut p, t0, 20.0);
            println!("{mb:>5} MB/s link: got {:.1} MB/s, worst queue {worst:?}", got / 1e6);
            assert!(got > 0.88 * rate, "{mb} MB/s link: only {:.1} MB/s", got / 1e6);
            // At 5 MB/s the smallest window alone is 13 ms of airtime.
            let floor = Duration::from_secs_f64(MIN_WINDOW as f64 / rate);
            assert!(worst < TARGET * 3 + floor, "{mb} MB/s link: queue {worst:?}");
        }
    }

    /// On a slow link, a baseline read with more than one segment in flight counts our own bytes
    /// as distance, and grows with every re-measurement.
    #[test]
    fn the_baseline_does_not_drift_over_minutes() {
        for mb in [1.0, 3.0] {
            let t0 = Instant::now();
            let delay = Duration::from_millis(3);
            let mut p = Path { rate: mb * 1e6, delay, free_at: t0 };
            let mut w = DelayWindow::new();
            run(&mut w, &mut p, t0, 120.0);
            let alone = delay + Duration::from_secs_f64(SEGMENT as f64 / p.rate);
            let base = w.base.unwrap();
            assert!(base < alone + alone / 10, "{mb} MB/s: {base:?}, really {alone:?}");
        }
    }

    #[test]
    fn follows_a_link_that_slows_down_tenfold() {
        let t0 = Instant::now();
        let mut w = DelayWindow::new();
        let mut p = Path { rate: 80e6, delay: Duration::from_millis(3), free_at: t0 };
        run(&mut w, &mut p, t0, 5.0);
        p.rate = 8e6;
        let t1 = t0 + Duration::from_secs(5);
        let (got, worst) = run(&mut w, &mut p, t1, 10.0);
        assert!(got > 0.85 * 8e6, "{:.1} MB/s", got / 1e6);
        assert!(worst < Duration::from_millis(25), "{worst:?}");
    }

    #[test]
    fn a_longer_path_is_not_mistaken_for_a_queue_forever() {
        let t0 = Instant::now();
        let mut w = DelayWindow::new();
        let mut p = Path { rate: 50e6, delay: Duration::from_millis(2), free_at: t0 };
        run(&mut w, &mut p, t0, 6.0);
        // Phone roams to a farther access point: 15 ms of pure path delay.
        p.delay = Duration::from_millis(15);
        let (got, _) = run(&mut w, &mut p, t0 + Duration::from_secs(6), 30.0);
        assert!(got > 0.75 * 50e6, "{:.1} MB/s", got / 1e6);
    }

    #[test]
    fn bogus_acks_are_ignored() {
        let mut w = DelayWindow::new();
        w.on_sent(100, Instant::now());
        w.on_acked(5000, Instant::now());
        assert_eq!(w.in_flight(), 100);
        w.on_acked(60, Instant::now());
        w.on_acked(50, Instant::now());
        assert_eq!(w.in_flight(), 40);
    }
}
