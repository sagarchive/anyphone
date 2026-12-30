// crates/headset/src/sound.rs
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
//! From one sample rate to another, by whole numbers.

use std::f32::consts::PI;

/// Keeps one of `down` samples, or makes two of each, behind a filter that removes what the lower
/// rate cannot hold.
pub struct Rate {
    down: usize,
    up: usize,
    taps: Vec<f32>,
    past: Vec<f32>,
    phase: usize,
    /// For the codec, which takes 120 samples at a time.
    pub held: Vec<i16>,
    pub count: usize,
}

impl Rate {
    pub fn new(down: usize, up: usize) -> Self {
        let step = down.max(up);
        let n = 16 * step + 1;
        // A little below half of the lower rate, with a Hann window.
        let cut = 0.45 / step as f32;
        let mut taps: Vec<f32> = (0..n)
            .map(|i| {
                let x = i as f32 - (n / 2) as f32;
                let s = if x == 0.0 { 2.0 * cut } else { (2.0 * PI * cut * x).sin() / (PI * x) };
                s * (0.5 - 0.5 * (2.0 * PI * (i as f32 + 0.5) / n as f32).cos())
            })
            .collect();
        let sum: f32 = taps.iter().sum();
        taps.iter_mut().for_each(|t| *t *= up as f32 / sum);
        Rate { down, up, past: vec![0.0; n], taps, phase: 0, held: Vec::new(), count: 0 }
    }

    pub fn take(&mut self, pcm: &[i16]) -> Vec<i16> {
        let mut out = Vec::with_capacity(pcm.len() * self.up / self.down + 1);
        for s in pcm {
            for u in 0..self.up {
                self.past.rotate_right(1);
                self.past[0] = if u == 0 { f32::from(*s) } else { 0.0 };
                self.phase += 1;
                if self.phase >= self.down {
                    self.phase = 0;
                    let v: f32 = self.past.iter().zip(&self.taps).map(|(a, b)| a * b).sum();
                    out.push(v.round() as i16);
                }
            }
        }
        out
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn level(down: usize, up: usize, hz: f32, from: f32) -> f32 {
        let pcm: Vec<i16> =
            (0..9600).map(|i| ((i as f32 * hz * 2.0 * PI / from).sin() * 8000.0) as i16).collect();
        let out = Rate::new(down, up).take(&pcm);
        assert_eq!(out.len(), 9600 * up / down);
        let rest = &out[out.len() / 4..];
        (rest.iter().map(|s| f32::from(*s).powi(2)).sum::<f32>() / rest.len() as f32).sqrt()
            / 5657.0
    }

    #[test]
    fn a_voice_passes_and_what_would_fold_back_does_not() {
        for (down, up, from) in [(3, 1, 48000.0), (6, 1, 48000.0), (1, 2, 8000.0)] {
            assert!((level(down, up, 1000.0, from) - 1.0).abs() < 0.05);
        }
        assert!(level(3, 1, 11000.0, 48000.0) < 0.02);
        assert!(level(6, 1, 6000.0, 48000.0) < 0.02);
    }
}
