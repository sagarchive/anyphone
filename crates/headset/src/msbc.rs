// crates/headset/src/msbc.rs
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
//! The codec of calls in wide band: 120 samples at 16 kHz become 57 bytes. SBC as the Bluetooth
//! specification describes it, with every parameter fixed.

use std::f32::consts::PI;

pub const SAMPLES: usize = 120;
pub const BYTES: usize = 57;
const BANDS: usize = 8;
const BLOCKS: usize = 15;
const POOL: i32 = 26;
const LOUDNESS: [i32; BANDS] = [-2, 0, 0, 0, 0, 0, 0, 1];

/// The first half of the prototype filter; the second mirrors it.
#[allow(clippy::excessive_precision)]
const HALF: [f32; 41] = [
    0.0,
    1.565_754e-4,
    3.432_564e-4,
    5.546_202e-4,
    8.239_195e-4,
    1.139_925e-3,
    1.476_401_7e-3,
    1.783_717_3e-3,
    2.011_825_4e-3,
    2.103_72e-3,
    1.994_545_5e-3,
    1.616_562_8e-3,
    9.021_545e-4,
    -1.788_053_6e-4,
    -1.649_731e-3,
    -3.497_174_5e-3,
    5.659_495e-3,
    8.029_412e-3,
    1.045_844_4e-2,
    1.274_723_35e-2,
    1.465_252_6e-2,
    1.590_456e-2,
    1.622_084_7e-2,
    1.531_841e-2,
    1.293_718_1e-2,
    8.857_575e-3,
    2.924_084_4e-3,
    -4.915_78e-3,
    -1.464_040_8e-2,
    -2.610_987_5e-2,
    -3.907_514e-2,
    -5.318_73e-2,
    6.799_894e-2,
    8.298_476e-2,
    9.757_539e-2,
    1.111_966_9e-1,
    1.232_645_5e-1,
    1.332_644_2e-1,
    1.407_535e-1,
    1.453_898_5e-1,
    1.469_550_7e-1,
];

fn window(i: usize) -> f32 {
    match i {
        0..=40 => HALF[i],
        // The signs change where a new sixteen begins, so those four do not mirror.
        48 | 64 => -HALF[80 - i],
        _ => HALF[80 - i],
    }
}

/// CRC-8 with the polynomial 0x1D over the two empty header bytes and the scale factors.
fn check(factors: &[u8; 4]) -> u8 {
    [0, 0].iter().chain(factors).fold(0x0f, |crc, b| {
        (0..8).fold(crc ^ b, |c: u8, _| if c & 0x80 == 0 { c << 1 } else { (c << 1) ^ 0x1d })
    })
}

/// How many of the 26 bits of a block each band gets.
fn share(factors: &[u8; BANDS]) -> [u32; BANDS] {
    let need: [i32; BANDS] = std::array::from_fn(|b| match i32::from(factors[b]) {
        0 => -5,
        f if f > LOUDNESS[b] => (f - LOUDNESS[b]) / 2,
        f => f - LOUDNESS[b],
    });
    let (mut count, mut slice_count) = (0, 0);
    let mut slice = need.iter().max().copied().unwrap_or(0) + 1;
    loop {
        slice -= 1;
        count += slice_count;
        slice_count = need
            .iter()
            .map(|&n| match n - slice {
                1 => 2,
                2..=15 => 1,
                _ => 0,
            })
            .sum();
        if count + slice_count >= POOL {
            break;
        }
    }
    if count + slice_count == POOL {
        count += slice_count;
        slice -= 1;
    }
    let mut bits: [i32; BANDS] =
        std::array::from_fn(|b| if need[b] < slice + 2 { 0 } else { (need[b] - slice).min(16) });
    for b in 0..BANDS {
        if count >= POOL {
            break;
        }
        if (2..16).contains(&bits[b]) {
            bits[b] += 1;
            count += 1;
        } else if need[b] == slice + 1 && POOL > count + 1 {
            bits[b] = 2;
            count += 2;
        }
    }
    for b in &mut bits {
        if count < POOL && *b < 16 {
            *b += 1;
            count += 1;
        }
    }
    bits.map(|b| b as u32)
}

pub struct Encoder {
    x: [f32; 80],
    cos: [[f32; 16]; BANDS],
}

impl Default for Encoder {
    fn default() -> Self {
        let cos = std::array::from_fn(|b| {
            std::array::from_fn(|k| ((b as f32 + 0.5) * (k as f32 - 4.0) * PI / 8.0).cos())
        });
        Encoder { x: [0.0; 80], cos }
    }
}

impl Encoder {
    pub fn encode(&mut self, pcm: &[i16; SAMPLES]) -> [u8; BYTES] {
        let mut bands = [[0f32; BANDS]; BLOCKS];
        for (block, new) in bands.iter_mut().zip(pcm.as_chunks::<BANDS>().0) {
            self.x.copy_within(0..72, 8);
            for (i, s) in new.iter().enumerate() {
                self.x[7 - i] = f32::from(*s);
            }
            let y: [f32; 16] = std::array::from_fn(|i| {
                (0..5).map(|k| window(i + 16 * k) * self.x[i + 16 * k]).sum()
            });
            *block = std::array::from_fn(|b| (0..16).map(|k| self.cos[b][k] * y[k]).sum());
        }
        let factors: [u8; BANDS] = std::array::from_fn(|b| {
            let top = bands.iter().fold(0f32, |m, block| m.max(block[b].abs()));
            (0..15).find(|f| top < (2u32 << f) as f32).unwrap_or(15)
        });
        let packed: [u8; 4] = std::array::from_fn(|i| factors[2 * i] << 4 | factors[2 * i + 1]);
        let mut out = [0u8; BYTES];
        out[0] = 0xad;
        out[3] = check(&packed);
        out[4..8].copy_from_slice(&packed);
        let bits = share(&factors);
        let mut at = 64;
        for block in &bands {
            for b in 0..BANDS {
                if bits[b] == 0 {
                    continue;
                }
                let levels = ((1u32 << bits[b]) - 1) as f32;
                let size = (2u32 << factors[b]) as f32;
                let q = ((block[b] / size + 1.0) * levels / 2.0).clamp(0.0, levels) as u32;
                for i in (0..bits[b]).rev() {
                    out[at / 8] |= ((q >> i & 1) as u8) << (7 - at % 8);
                    at += 1;
                }
            }
        }
        out
    }
}

pub struct Decoder {
    v: [f32; 160],
    cos: [[f32; BANDS]; 16],
    last: [i16; SAMPLES],
    lost: u32,
}

impl Default for Decoder {
    fn default() -> Self {
        let cos = std::array::from_fn(|k| {
            std::array::from_fn(|b| ((b as f32 + 0.5) * (k as f32 + 4.0) * PI / 8.0).cos())
        });
        Decoder { v: [0.0; 160], cos, last: [0; SAMPLES], lost: 0 }
    }
}

impl Decoder {
    pub fn is_good(frame: &[u8]) -> bool {
        frame.len() >= BYTES
            && frame[0] == 0xad
            && frame[4..8].try_into().is_ok_and(|f| check(f) == frame[3])
    }

    /// A frame that arrived broken, or not at all, is the last one again, quieter each time.
    pub fn decode(&mut self, frame: Option<&[u8]>) -> [i16; SAMPLES] {
        let Some(frame) = frame.filter(|f| Self::is_good(f)) else {
            self.lost += 1;
            self.last = self.last.map(|s| if self.lost > 6 { 0 } else { s / 4 * 3 });
            return self.last;
        };
        self.lost = 0;
        let factors: [u8; BANDS] =
            std::array::from_fn(|b| frame[4 + b / 2] >> (4 * (1 - b % 2)) & 15);
        let bits = share(&factors);
        let (mut at, mut out) = (64, [0i16; SAMPLES]);
        for block in out.as_chunks_mut::<BANDS>().0 {
            let bands: [f32; BANDS] = std::array::from_fn(|b| {
                if bits[b] == 0 {
                    return 0.0;
                }
                let mut q = 0u32;
                for _ in 0..bits[b] {
                    q = q << 1 | u32::from(frame[at / 8] >> (7 - at % 8) & 1);
                    at += 1;
                }
                let levels = ((1u32 << bits[b]) - 1) as f32;
                (2u32 << factors[b]) as f32 * ((q * 2 + 1) as f32 / levels - 1.0)
            });
            self.v.copy_within(0..144, 16);
            for k in 0..16 {
                self.v[k] = (0..BANDS).map(|b| self.cos[k][b] * bands[b]).sum();
            }
            for (j, s) in block.iter_mut().enumerate() {
                let sum: f32 = (0..5)
                    .map(|i| {
                        self.v[i * 32 + j] * window(i * 16 + j)
                            + self.v[i * 32 + 24 + j] * window(i * 16 + 8 + j)
                    })
                    .sum();
                *s = (-8.0 * sum).round() as i16;
            }
        }
        self.last = out;
        out
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn tone(hz: f32, n: usize) -> Vec<i16> {
        (0..n).map(|i| ((i as f32 * hz * 2.0 * PI / 16000.0).sin() * 9000.0) as i16).collect()
    }

    #[test]
    fn what_goes_in_comes_out() {
        for hz in [300.0, 1000.0, 3100.0, 6200.0] {
            let pcm = tone(hz, SAMPLES * 40);
            let (mut e, mut d, mut back) = (Encoder::default(), Decoder::default(), Vec::new());
            for f in pcm.as_chunks::<SAMPLES>().0 {
                back.extend(d.decode(Some(&e.encode(f))));
            }
            // Both filters together hold the sound back by 73 samples.
            let (mut signal, mut noise) = (0f64, 0f64);
            for i in 1000..4000 {
                signal += f64::from(pcm[i]).powi(2);
                noise += (f64::from(pcm[i]) - f64::from(back[i + 73])).powi(2);
            }
            let db = 10.0 * (signal / noise).log10();
            assert!(db > 18.0, "{hz} Hz comes back with {db:.1} dB");
        }
    }

    #[test]
    fn a_broken_frame_fades_and_does_no_harm() {
        let (mut e, mut d) = (Encoder::default(), Decoder::default());
        let good = e.encode(&tone(1000.0, SAMPLES).as_chunks().0[0]);
        d.decode(Some(&good));
        let mut bad = good;
        bad[5] ^= 0x10;
        let peak = |s: [i16; SAMPLES]| s.iter().map(|v| v.unsigned_abs()).max().unwrap_or(0);
        let first = peak(d.decode(Some(&bad)));
        let second = peak(d.decode(None));
        assert!(second < first);
        for _ in 0..8 {
            d.decode(None);
        }
        assert_eq!(peak(d.decode(None)), 0);
    }
}
