// crates/core/src/local.rs
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
//! What an app and its own engine say to each other on the same device. Same encoding as
//! `events`, but never sent to the other device. Live data uses `LIVE_KIND` with a raw body.

use crate::codec::Bytes;
use crate::{choice, events, record};

/// Body: stream number (4 bytes, little endian), unit kind (1 byte), data.
pub const LIVE_KIND: u8 = 250;
/// Device number meaning "every device that is connected right now".
pub const EVERYONE: u8 = 255;

choice! {
    /// `Parted`: disconnected by hand, until someone chooses Connect on either side.
    LinkState { Away, Connecting, Connected, Parted }
}

record! {
    // ---- app to engine ----
    /// Addresses the other device can reach this one at, best first.
    StartPairing { addrs: Vec<String> }
    StopPairing { unused: Option<bool> }
    ConfirmPairing { accept: bool }
    /// What the QR code holds, or the eight digits below it; then `near` says where Macs show such a code.
    Join { code: String, near: Vec<String> }
    SendFile { path: String, delete_after: bool }
    /// `concealed`: marked secret by the app that copied it.
    ClipChanged { format: u8, data: Bytes, concealed: bool }
    /// The operating system reported a network change.
    NetworkChanged { unused: Option<bool> }
    Forget { unused: Option<bool> }
    /// Where the other device is now. The side that is called knocks there; the ports do not matter then.
    Addresses { addrs: Vec<String> }
    StopStream { stream: u32 }
    /// Disconnects and stays paired, or connects again.
    Part { on: bool }
    // ---- engine to app ----
    Ready { name: String, id: String, port: u16 }
    /// `digits`: the same for typing.
    PairingOffer { code: String, page: String, digits: String }
    /// The user must compare `check` with the other screen.
    PairingRequest { name: String, check: String }
    /// Shown by the device that scanned the code.
    PairingCheck { name: String, check: String }
    Device { id: String, name: String, link: LinkState }
    FileProgress { id: u64, name: String, done: u64, size: u64, incoming: bool }
    FileDone { name: String, path: String, size: u64, incoming: bool, error: Option<String> }
    ClipArrived { format: u8, data: Bytes }
    /// The link fell behind or is new: the encoder must produce a complete picture.
    KeyPictureWanted { stream: u32 }
    Problem { text: String }
    // ---- helper to app, on the phone ----
    HelperReady { calls: bool, panes: bool }
}

events! { Local
    200 Normal StartPairing(StartPairing);
    201 Normal StopPairing(StopPairing);
    202 Normal ConfirmPairing(ConfirmPairing);
    203 Normal Join(Join);
    204 Normal SendFile(SendFile);
    205 Normal ClipChanged(ClipChanged);
    206 Normal NetworkChanged(NetworkChanged);
    207 Normal Forget(Forget);
    208 Normal Addresses(Addresses);
    209 Normal StopStream(StopStream);
    210 Normal Part(Part);
    220 Normal Ready(Ready);
    221 Normal PairingOffer(PairingOffer);
    222 Normal PairingRequest(PairingRequest);
    223 Normal PairingCheck(PairingCheck);
    224 Normal Device(Device);
    225 Normal FileProgress(FileProgress);
    226 Normal FileDone(FileDone);
    227 Normal ClipArrived(ClipArrived);
    228 Normal KeyPictureWanted(KeyPictureWanted);
    229 Normal Problem(Problem);
    231 Normal HelperReady(HelperReady);
}

#[cfg(test)]
mod tests {
    use super::*;

    /// The Mac and Android code decodes and re-encodes this file in its own tests.
    /// `ANYPHONE_WRITE=1 cargo test vectors` renews it after a change to the contract.
    #[test]
    fn the_shared_test_vectors_are_current() {
        use crate::events::Event;
        let line = |kind: u8, body: Vec<u8>| {
            let hex: String = body.iter().map(|b| format!("{b:02x}")).collect();
            format!("{kind} {hex}\n")
        };
        let mut text = String::new();
        for e in Event::varied(6) {
            assert_eq!(Event::decode(e.kind(), &e.encode()), Some(e.clone()));
            text += &line(e.kind(), e.encode());
        }
        for l in Local::varied(6) {
            text += &line(l.kind(), l.encode());
        }
        let path = concat!(env!("CARGO_MANIFEST_DIR"), "/../../contract/vectors.txt");
        if std::env::var_os("ANYPHONE_WRITE").is_some() {
            assert!(std::fs::write(path, &text).is_ok());
        }
        assert_eq!(std::fs::read_to_string(path).unwrap_or_default(), text, "renew the vectors");
    }

    #[test]
    fn local_and_shared_kinds_never_overlap() {
        for l in Local::samples() {
            assert!(l.kind() >= 200 && l.kind() != LIVE_KIND);
            assert_eq!(Local::decode(l.kind(), &l.encode()), Some(l));
        }
        assert!(crate::events::Event::samples().iter().all(|e| e.kind() < 200));
    }
}
