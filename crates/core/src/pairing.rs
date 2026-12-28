// crates/core/src/pairing.rs
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
//! The text inside the pairing QR code: who to trust, a one-time secret, and where to connect.

use std::net::SocketAddr;

use crate::secure::Key;

const PREFIX: &str = "ANYPHONE1:";
/// RFC 4648 base32. Upper-case letters and digits use the QR code's compact alphanumeric mode.
const ALPHABET: &[u8; 32] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
const MAX_ADDRS: usize = 8;

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Ticket {
    pub key: Key,
    pub secret: Key,
    pub addrs: Vec<SocketAddr>,
}

impl Ticket {
    pub fn encode(&self) -> String {
        let mut raw = [self.key, self.secret].concat();
        for a in self.addrs.iter().take(MAX_ADDRS) {
            match a {
                SocketAddr::V4(a) => {
                    raw.push(4);
                    raw.extend_from_slice(&a.ip().octets());
                }
                SocketAddr::V6(a) => {
                    raw.push(6);
                    raw.extend_from_slice(&a.ip().octets());
                }
            }
            raw.extend_from_slice(&a.port().to_be_bytes());
        }
        format!("{PREFIX}{}", to_base32(&raw))
    }

    pub fn decode(text: &str) -> Option<Self> {
        let raw = from_base32(text.trim().strip_prefix(PREFIX)?)?;
        let (key, rest) = raw.split_first_chunk::<32>()?;
        let (secret, mut rest) = rest.split_first_chunk::<32>()?;
        let mut addrs = Vec::new();
        while let Some((family, tail)) = rest.split_first() {
            let (addr, tail) = read_addr(*family, tail)?;
            addrs.push(addr);
            rest = tail;
        }
        (!addrs.is_empty() && addrs.len() <= MAX_ADDRS).then_some(Self {
            key: *key,
            secret: *secret,
            addrs,
        })
    }
}

fn read_addr(family: u8, raw: &[u8]) -> Option<(SocketAddr, &[u8])> {
    let (ip, rest): (std::net::IpAddr, _) = match family {
        4 => raw.split_first_chunk::<4>().map(|(ip, r)| ((*ip).into(), r))?,
        6 => raw.split_first_chunk::<16>().map(|(ip, r)| ((*ip).into(), r))?,
        _ => return None,
    };
    let (port, rest) = rest.split_first_chunk::<2>()?;
    Some((SocketAddr::new(ip, u16::from_be_bytes(*port)), rest))
}

fn to_base32(raw: &[u8]) -> String {
    let mut out = String::with_capacity(raw.len().div_ceil(5) * 8);
    let (mut acc, mut bits) = (0u32, 0);
    for &b in raw {
        acc = acc << 8 | u32::from(b);
        bits += 8;
        while bits >= 5 {
            bits -= 5;
            out.push(char::from(ALPHABET[(acc >> bits & 31) as usize]));
        }
        acc &= (1 << bits) - 1;
    }
    if bits > 0 {
        out.push(char::from(ALPHABET[(acc << (5 - bits) & 31) as usize]));
    }
    out
}

fn from_base32(text: &str) -> Option<Vec<u8>> {
    let mut out = Vec::with_capacity(text.len() * 5 / 8);
    let (mut acc, mut bits) = (0u32, 0);
    for c in text.bytes() {
        let v = ALPHABET.iter().position(|a| *a == c.to_ascii_uppercase())?;
        acc = acc << 5 | v as u32;
        bits += 5;
        if bits >= 8 {
            bits -= 8;
            out.push((acc >> bits) as u8);
        }
        acc &= (1 << bits) - 1;
    }
    Some(out)
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;

    #[test]
    fn matches_the_rfc_4648_vectors() {
        for (raw, text) in [("", ""), ("f", "MY"), ("fo", "MZXQ"), ("foobar", "MZXW6YTBOI")] {
            assert_eq!(to_base32(raw.as_bytes()), text);
            assert_eq!(from_base32(text).unwrap(), raw.as_bytes());
        }
    }

    #[test]
    fn tickets_round_trip_and_reject_damage() {
        let addrs = ["192.168.0.105:47800".parse().unwrap(), "[fe80::1]:47800".parse().unwrap()];
        let t = Ticket { key: [1; 32], secret: [200; 32], addrs: addrs.to_vec() };
        let text = t.encode();
        assert_eq!(Ticket::decode(&text), Some(t));
        for cut in 0..text.len() {
            // A shorter code may still name fewer addresses, but must never invent one.
            let part = Ticket::decode(&text[..cut]);
            assert!(part.is_none_or(|p| p.addrs == addrs[..p.addrs.len()]), "cut at {cut}");
        }
        assert_eq!(Ticket::decode("https://example.com"), None);
        assert_eq!(Ticket::decode("ANYPHONE1:0189"), None);
    }
}
