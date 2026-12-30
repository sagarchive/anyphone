// crates/core/src/digits.rs
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
//! Pairing with a code short enough to type. Eight digits are far too few to encrypt with: who
//! records the exchange could try them all at home. So both sides mix them into a key agreement
//! (CPace, over ristretto255), which shows an eavesdropper nothing and gives an impostor one guess
//! for each try. What the phone gets this way is the same ticket the QR code holds.

use std::io;

use curve25519_dalek::ristretto::CompressedRistretto;
use curve25519_dalek::traits::IsIdentity;
use curve25519_dalek::{RistrettoPoint, Scalar};
use ring::aead::{Aad, LessSafeKey, Nonce, UnboundKey, AES_256_GCM};
use ring::rand::{SecureRandom, SystemRandom};

pub const LENGTH: usize = 8;
pub type Share = [u8; 32];

/// What the phone keeps while it waits for the answer.
pub struct Question {
    secret: Scalar,
    pub share: Share,
    code: String,
}

/// A fresh code.
pub fn fresh() -> io::Result<String> {
    // 64 random bits leave no digit noticeably more likely than another.
    Ok(format!("{:08}", u64::from_le_bytes(random()?) % 100_000_000))
}

/// The digits of what was typed, if it can be such a code: "4829 1735" and "48291735" are the same.
pub fn typed(text: &str) -> Option<String> {
    let t: String = text.chars().filter(|c| !c.is_whitespace() && *c != '-').collect();
    (t.len() == LENGTH && t.bytes().all(|b| b.is_ascii_digit())).then_some(t)
}

pub fn ask(code: &str) -> io::Result<Question> {
    let secret = Scalar::from_bytes_mod_order_wide(&random()?);
    let share = (generator(code) * secret).compress().to_bytes();
    Ok(Question { secret, share, code: code.into() })
}

/// The Mac's share, then the ticket, which only opens for who knew the code.
pub fn answer(code: &str, asked: &Share, ticket: &[u8]) -> io::Result<Vec<u8>> {
    let mine = ask(code)?;
    let key = agree(&mine.secret, asked, asked, &mine.share).ok_or_else(|| bad("not a share"))?;
    let mut sealed = ticket.to_vec();
    key.seal_in_place_append_tag(once(), Aad::empty(), &mut sealed)
        .map_err(|_| bad("the ticket is too long"))?;
    Ok([&mine.share[..], &sealed].concat())
}

impl Question {
    /// `None` if the code was wrong, or somebody else answered.
    pub fn open(self, answer: &[u8]) -> Option<Vec<u8>> {
        let (theirs, sealed) = answer.split_first_chunk::<32>()?;
        debug_assert_eq!(self.share, (generator(&self.code) * self.secret).compress().to_bytes());
        let key = agree(&self.secret, theirs, &self.share, theirs)?;
        let mut sealed = sealed.to_vec();
        key.open_in_place(once(), Aad::empty(), &mut sealed).ok().map(|t| t.to_vec())
    }
}

fn generator(code: &str) -> RistrettoPoint {
    let mut wide = [0u8; 64];
    let mut h = blake3::Hasher::new_derive_key("AnyPhone 2026-12 typed pairing code: generator");
    h.update(code.as_bytes()).finalize_xof().fill(&mut wide);
    RistrettoPoint::from_uniform_bytes(&wide)
}

fn agree(secret: &Scalar, theirs: &Share, asked: &Share, answered: &Share) -> Option<LessSafeKey> {
    let shared = CompressedRistretto(*theirs).decompress()? * secret;
    // The one point that would give the same key whatever the code is.
    if shared.is_identity() {
        return None;
    }
    let mut h = blake3::Hasher::new_derive_key("AnyPhone 2026-12 typed pairing code: key");
    h.update(shared.compress().as_bytes()).update(asked).update(answered);
    let key = UnboundKey::new(&AES_256_GCM, h.finalize().as_bytes()).ok()?;
    Some(LessSafeKey::new(key))
}

/// Every key here seals exactly one message.
fn once() -> Nonce {
    Nonce::assume_unique_for_key([0; 12])
}

fn random<const N: usize>() -> io::Result<[u8; N]> {
    let mut b = [0u8; N];
    SystemRandom::new().fill(&mut b).map_err(|_| io::Error::other("no random numbers"))?;
    Ok(b)
}

fn bad(what: &'static str) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, what)
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;

    #[test]
    fn only_the_right_code_opens_the_ticket() {
        let q = ask("48291735").unwrap();
        let a = answer("48291735", &q.share, b"ticket").unwrap();
        assert_eq!(q.open(&a).unwrap(), b"ticket");
        let q = ask("48291736").unwrap();
        let a = answer("48291735", &q.share, b"ticket").unwrap();
        assert!(q.open(&a).is_none());
    }

    #[test]
    fn a_changed_or_empty_answer_opens_nothing() {
        let a = answer("00000000", &ask("00000000").unwrap().share, b"ticket").unwrap();
        // An answer to another question, although the code is right.
        assert!(ask("00000000").unwrap().open(&a).is_none());
        assert!(ask("00000000").unwrap().open(&[]).is_none());
        // The point that would make every code agree.
        assert!(answer("00000000", &[0; 32], b"ticket").is_err());
        assert!(ask("00000000").unwrap().open(&[0; 80]).is_none());
    }

    #[test]
    fn codes_are_typed_in_more_than_one_way() {
        assert_eq!(typed(" 4829 1735").unwrap(), "48291735");
        assert_eq!(typed("4829-1735").unwrap(), "48291735");
        for no in ["4829173", "482917355", "4829173a", "ANYPHONE1:AAAA", "४८२९१७३५"]
        {
            assert_eq!(typed(no), None);
        }
        assert!(typed(&fresh().unwrap()).is_some());
    }
}
