// crates/netlab/src/stats.rs
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
use std::time::Duration;

#[derive(Default, Clone)]
pub struct Samples(Vec<Duration>);

impl Samples {
    pub fn push(&mut self, d: Duration) {
        self.0.push(d);
    }

    pub fn count(&self) -> usize {
        self.0.len()
    }

    pub fn quantile(&self, q: f64) -> Duration {
        let mut v = self.0.clone();
        v.sort_unstable();
        let i = (q * (v.len().saturating_sub(1)) as f64).round() as usize;
        v.get(i).copied().unwrap_or_default()
    }

    pub fn show(&self, q: f64) -> String {
        format!("{:.1} ms", self.quantile(q).as_secs_f64() * 1e3)
    }
}
