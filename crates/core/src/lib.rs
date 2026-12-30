// crates/core/src/lib.rs
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
//! The part of AnyPhone that is identical on the Mac and the phone: pairing, encryption, delivery,
//! files and clipboard rules. The native apps supply screens and operating-system hooks.

pub mod clip;
pub mod codec;
pub mod dial;
pub mod digits;
pub mod events;
pub mod files;
pub mod local;
mod names;
pub mod pairing;
pub mod peer;
pub mod secure;
pub mod state;
pub mod stream;
mod sys;
pub mod window;
pub mod wire;
