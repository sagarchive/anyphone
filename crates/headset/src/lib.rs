// crates/headset/src/lib.rs
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
//! A Bluetooth headset in software. Android gives the sound of calls to headsets and to nobody else,
//! and macOS refuses it on the Mac's own radio, so this runs on a radio of its own.

mod firmware;
pub mod host;
pub mod msbc;
pub mod rfcomm;
pub mod sdp;
pub mod serve;
pub mod sound;
