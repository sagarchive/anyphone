// crates/headset/src/firmware.rs
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
//! What a Realtek RTL8761BU needs before it works. The file is Realtek's, unchanged; its licence is in
//! THIRD_PARTY_NOTICES.md.

static FILE: &[u8] = include_bytes!("../firmware/rtl8761bu_fw.bin");
static SETTINGS: &[u8] = include_bytes!("../firmware/rtl8761bu_config.bin");

fn number(at: usize, size: usize) -> Option<usize> {
    Some(FILE.get(at..at + size)?.iter().rev().fold(0, |n, b| n << 8 | usize::from(*b)))
}

/// The part for this version of the chip, with the file's version in its last four bytes.
fn image(version: u8) -> Option<Vec<u8>> {
    let count = number(12, 2).filter(|_| FILE.starts_with(b"Realtech"))?;
    let i = (0..count).find(|i| number(14 + 2 * i, 2) == Some(usize::from(version) + 1))?;
    let size = number(14 + 2 * count + 2 * i, 2)?;
    let at = number(14 + 4 * count + 4 * i, 4)?;
    Some([FILE.get(at..at + size - 4)?, &FILE[8..12], SETTINGS].concat())
}

/// Numbered pieces; the last one says so.
pub fn parts(version: u8) -> Vec<Vec<u8>> {
    let image = image(version).unwrap_or_default();
    let all: Vec<&[u8]> = image.chunks(252).collect();
    let last = all.len().saturating_sub(1);
    all.iter()
        .enumerate()
        .map(|(i, part)| {
            // After 127 it goes on with 1.
            let n = if i < 128 { i } else { (i - 1) % 127 + 1 } as u8;
            [&[if i == last { n | 0x80 } else { n }], *part].concat()
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn every_version_in_the_file_can_be_cut() {
        for version in [0, 1] {
            let p = parts(version);
            assert!(p.len() > 50 && p.iter().all(|x| x.len() <= 253));
            assert_eq!(p.iter().filter(|x| x[0] & 0x80 != 0).count(), 1);
            assert!(p[p.len() - 1][0] & 0x80 != 0);
            if p.len() > 129 {
                assert_eq!((p[127][0], p[128][0]), (127, 1));
            }
        }
        assert!(parts(9).is_empty());
    }
}
