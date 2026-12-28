// crates/core/src/codec.rs
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
//! Smallest possible encoding for `events`: fields in order, no names, no tags, varint lengths.
//!
//! Compatibility rule: only ever append fields to an event. A newer peer's extra bytes are
//! ignored; an older peer's missing fields fail the decode, so appended fields are `Option`,
//! which reads as `None` when the bytes run out.

pub struct Reader<'a>(pub &'a [u8]);

pub trait Field: Sized {
    fn put(&self, out: &mut Vec<u8>);
    fn get(r: &mut Reader<'_>) -> Option<Self>;
    /// A varied value, for the test vectors the Mac and Android code is checked against.
    #[doc(hidden)]
    fn sample(n: &mut u64) -> Self;
}

impl Reader<'_> {
    fn take(&mut self, n: usize) -> Option<&[u8]> {
        let (head, rest) = self.0.split_at_checked(n)?;
        self.0 = rest;
        Some(head)
    }
}

impl Field for u64 {
    fn put(&self, out: &mut Vec<u8>) {
        let mut v = *self;
        while v >= 0x80 {
            out.push(v as u8 | 0x80);
            v >>= 7;
        }
        out.push(v as u8);
    }

    fn get(r: &mut Reader<'_>) -> Option<Self> {
        let mut v = 0u64;
        for shift in (0..64).step_by(7) {
            let b = r.take(1)?[0];
            let bits = u64::from(b & 0x7f);
            // The tenth byte has room for one bit only.
            if shift == 63 && b > 1 {
                return None;
            }
            v |= bits << shift;
            if b & 0x80 == 0 {
                return Some(v);
            }
        }
        None
    }

    fn sample(n: &mut u64) -> Self {
        *n += 1;
        // Walks through every encoded length.
        u64::MAX >> (*n * 7 % 64)
    }
}

macro_rules! small_ints {
    ($($t:ty),*) => {$(
        impl Field for $t {
            fn put(&self, out: &mut Vec<u8>) {
                u64::from(*self).put(out);
            }

            fn get(r: &mut Reader<'_>) -> Option<Self> {
                u64::get(r)?.try_into().ok()
            }

            fn sample(n: &mut u64) -> Self {
                u64::sample(n) as $t
            }
        }
    )*};
}
small_ints!(u8, u16, u32);

impl Field for i32 {
    fn put(&self, out: &mut Vec<u8>) {
        // Zigzag, so small negative numbers stay small.
        (((self << 1) ^ (self >> 31)) as u32).put(out);
    }

    fn get(r: &mut Reader<'_>) -> Option<Self> {
        let v = u32::get(r)?;
        Some((v >> 1) as i32 ^ -((v & 1) as i32))
    }

    fn sample(n: &mut u64) -> Self {
        let v = u64::sample(n) as i32;
        if n.is_multiple_of(2) {
            v
        } else {
            v.wrapping_neg()
        }
    }
}

impl Field for bool {
    fn put(&self, out: &mut Vec<u8>) {
        out.push(u8::from(*self));
    }

    fn get(r: &mut Reader<'_>) -> Option<Self> {
        match r.take(1)?[0] {
            0 => Some(false),
            1 => Some(true),
            _ => None,
        }
    }

    fn sample(n: &mut u64) -> Self {
        *n += 1;
        n.is_multiple_of(2)
    }
}

impl Field for String {
    fn put(&self, out: &mut Vec<u8>) {
        (self.len() as u64).put(out);
        out.extend_from_slice(self.as_bytes());
    }

    fn get(r: &mut Reader<'_>) -> Option<Self> {
        let n = u64::get(r)?.try_into().ok()?;
        String::from_utf8(r.take(n)?.to_vec()).ok()
    }

    fn sample(n: &mut u64) -> Self {
        *n += 1;
        let words = ["", "plain", "કેમ છો? 👋", "tab\tline\nend", "é"];
        words[(*n % 5) as usize].repeat(1 + (*n % 60) as usize)
    }
}

/// Raw bytes, for pictures. A wrapper, because `Vec<u8>` would be one varint per byte.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Bytes(pub Vec<u8>);

impl Field for Bytes {
    fn put(&self, out: &mut Vec<u8>) {
        (self.0.len() as u64).put(out);
        out.extend_from_slice(&self.0);
    }

    fn get(r: &mut Reader<'_>) -> Option<Self> {
        let n = u64::get(r)?.try_into().ok()?;
        Some(Self(r.take(n)?.to_vec()))
    }

    fn sample(n: &mut u64) -> Self {
        *n += 1;
        Self((0..*n * 13 % 400).map(|i| i as u8).collect())
    }
}

impl<T: Field> Field for Vec<T> {
    fn put(&self, out: &mut Vec<u8>) {
        (self.len() as u64).put(out);
        self.iter().for_each(|v| v.put(out));
    }

    fn get(r: &mut Reader<'_>) -> Option<Self> {
        let n: usize = u64::get(r)?.try_into().ok()?;
        // Every element takes at least one byte, so a huge claimed length cannot reserve memory.
        if n > r.0.len() {
            return None;
        }
        (0..n).map(|_| T::get(r)).collect()
    }

    fn sample(n: &mut u64) -> Self {
        *n += 1;
        (0..*n % 4).map(|_| T::sample(n)).collect()
    }
}

impl<T: Field> Field for Option<T> {
    fn put(&self, out: &mut Vec<u8>) {
        self.is_some().put(out);
        if let Some(v) = self {
            v.put(out);
        }
    }

    fn get(r: &mut Reader<'_>) -> Option<Self> {
        if r.0.is_empty() {
            return Some(None);
        }
        if bool::get(r)? {
            T::get(r).map(Some)
        } else {
            Some(None)
        }
    }

    fn sample(n: &mut u64) -> Self {
        *n += 1;
        (!n.is_multiple_of(3)).then(|| T::sample(n))
    }
}

/// A plain struct whose fields are encoded in order.
#[macro_export]
macro_rules! record {
    ($($(#[$doc:meta])* $name:ident { $($(#[$fdoc:meta])* $f:ident: $t:ty),* $(,)? })*) => {$(
        $(#[$doc])*
        #[derive(Clone, Debug, Default, PartialEq, Eq)]
        pub struct $name { $($(#[$fdoc])* pub $f: $t),* }

        impl $crate::codec::Field for $name {
            fn put(&self, out: &mut Vec<u8>) {
                $(self.$f.put(out);)*
            }

            fn get(r: &mut $crate::codec::Reader<'_>) -> Option<Self> {
                Some(Self { $($f: $crate::codec::Field::get(r)?),* })
            }

            fn sample(n: &mut u64) -> Self {
                Self { $($f: $crate::codec::Field::sample(n)),* }
            }
        }
    )*};
}

/// A field-less enum sent as one byte. Unknown values fail the decode.
#[macro_export]
macro_rules! choice {
    ($($(#[$doc:meta])* $name:ident { $first:ident $(, $v:ident)* $(,)? })*) => {$(
        $(#[$doc])*
        #[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
        pub enum $name { #[default] $first $(, $v)* }

        impl $crate::codec::Field for $name {
            fn put(&self, out: &mut Vec<u8>) {
                out.push(*self as u8);
            }

            fn get(r: &mut $crate::codec::Reader<'_>) -> Option<Self> {
                let v = <u8 as $crate::codec::Field>::get(r)?;
                [Self::$first $(, Self::$v)*].into_iter().find(|c| *c as u8 == v)
            }

            fn sample(n: &mut u64) -> Self {
                *n += 1;
                let all = [Self::$first $(, Self::$v)*];
                all[*n as usize % all.len()]
            }
        }
    )*};
}

/// An event enum: each variant has a fixed kind number and a scheduling class.
#[macro_export]
macro_rules! events {
    ($Enum:ident $($(#[$doc:meta])* $kind:literal $class:ident $name:ident($t:ty);)*) => {
        #[derive(Clone, Debug, PartialEq, Eq)]
        pub enum $Enum { $($(#[$doc])* $name($t)),* }

        impl $Enum {
            pub fn kind(&self) -> u8 {
                match self { $(Self::$name(_) => $kind),* }
            }

            pub fn class(&self) -> $crate::wire::Class {
                match self { $(Self::$name(_) => $crate::wire::Class::$class),* }
            }

            pub fn encode(&self) -> Vec<u8> {
                let mut out = Vec::new();
                match self { $(Self::$name(v) => $crate::codec::Field::put(v, &mut out)),* }
                out
            }

            /// `None`: a kind or value this version does not know. Ignore it; the peer is newer.
            pub fn decode(kind: u8, body: &[u8]) -> Option<Self> {
                let mut r = $crate::codec::Reader(body);
                match kind {
                    $($kind => <$t as $crate::codec::Field>::get(&mut r).map(Self::$name),)*
                    _ => None,
                }
            }

            /// `count` varied values of every event.
            #[doc(hidden)]
            pub fn varied(count: usize) -> Vec<Self> {
                let mut n = 0;
                let mut out = Vec::new();
                for _ in 0..count {
                    $(out.push(Self::$name($crate::codec::Field::sample(&mut n)));)*
                }
                out
            }

            /// One default value of every event, for tests.
            pub fn samples() -> Vec<Self> {
                vec![$(Self::$name(Default::default())),*]
            }
        }
    };
}
