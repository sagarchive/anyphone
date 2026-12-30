// crates/core/src/events.rs
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
//! Everything the two apps can say to each other, apart from clipboard and file contents, which
//! have modules of their own. This is the contract the Mac and Android apps are written against.
//!
//! Kind numbers are permanent. 1 is the clipboard, 16 to 19 are files.

use crate::codec::Bytes;
use crate::{choice, events, record};

choice! {
    CallState { Ringing, Dialing, Active, Ended, Missed }
    CallAct { Answer, Decline, HangUp, Silence, Mute, Unmute, SpeakOnMac, SpeakOnPhone }
    MediaAct { Toggle, Next, Previous, Seek, Volume }
    Ringer { Normal, Vibrate, Silent }
    Network { None, Wifi, Mobile2g, Mobile3g, Mobile4g, Mobile5g }
    SmsState { Received, Sending, Sent, Delivered, Failed }
    PointerPhase { Down, Move, Up, Cancel, Hover }
    Codec { H264, H265, Av1 }
    CaptureKind { Photo, Scan, Sketch, Markup }
    TouchStage { Begin, Move, Lift }
}

record! {
    // ---- notifications ----
    Action {
        title: String,
        /// Accepts typed text.
        reply: bool,
    }
    Notification {
        /// Android's own key; also identifies updates and removals.
        key: String,
        app: String,
        app_name: String,
        title: String,
        text: String,
        when_ms: u64,
        actions: Vec<Action>,
        /// Timers, rides, deliveries: shown live rather than as an alert.
        ongoing: bool,
        /// 0 to 100 for progress notifications.
        progress: Option<u8>,
        /// One-time code found by the phone, offered for copying.
        code: Option<String>,
        picture: Option<Bytes>,
        /// The few characters that count, such as "4 min", for small places.
        brief: Option<String>,
    }
    Removed { key: String }
    Acted { key: String, action: u32, reply: Option<String> }
    AppIcon { app: String, png: Bytes }
    IconWanted { app: String }
    // ---- messages and contacts ----
    Sms {
        id: u64,
        thread: u64,
        /// The other side's number; several for a group.
        with: Vec<String>,
        body: String,
        when_ms: u64,
        outgoing: bool,
        state: SmsState,
        sim: Option<u32>,
        pictures: Vec<Bytes>,
    }
    SmsSend { token: u64, to: Vec<String>, body: String, sim: Option<u32>, picture: Option<Bytes> }
    SmsResult { token: u64, state: SmsState }
    SmsHistory { thread: Option<u64>, before_ms: u64, limit: u32 }
    Contact { id: u64, name: String, numbers: Vec<String>, photo: Option<Bytes> }
    Contacts { all: Vec<Contact> }
    // ---- calls ----
    Call {
        id: String,
        /// Phone, WhatsApp, Signal and so on.
        app_name: String,
        name: String,
        number: String,
        state: CallState,
        since_ms: u64,
        can: Vec<CallAct>,
    }
    CallCommand { id: String, act: CallAct, decline_text: Option<String> }
    Dial { number: String, sim: Option<u32> }
    CallLogEntry { name: String, number: String, when_ms: u64, seconds: u32, outgoing: bool, missed: bool }
    CallLog { entries: Vec<CallLogEntry> }
    // ---- media and device ----
    NowPlaying {
        app_name: String,
        title: String,
        artist: String,
        playing: bool,
        position_ms: u64,
        length_ms: u64,
        volume: u8,
        art: Option<Bytes>,
    }
    MediaCommand { act: MediaAct, value: u64 }
    Status {
        battery: u8,
        charging: bool,
        /// 0 to 4.
        signal: u8,
        network: Network,
        ringer: Ringer,
        do_not_disturb: bool,
        locked: bool,
        /// Battery of connected earbuds or watch.
        accessory_battery: Option<u8>,
    }
    Settings {
        ringer: Option<Ringer>,
        do_not_disturb: Option<bool>,
        torch: Option<bool>,
        hotspot: Option<bool>,
        lock: Option<bool>,
    }
    Ring { on: bool }
    /// From the Mac: what it proves itself with over Bluetooth when there is no Wi-Fi both can use, and
    /// whether the phone's own network is still in use.
    Nearby { key: Bytes, open: bool }
    /// From the phone: whether it can be found that way.
    NearbyState { on: bool }
    /// Disconnected by hand here. Neither side calls the other until someone chooses Connect.
    Parted { unused: Option<bool> }
    Hotspot { ssid: String, password: String }
    Link { url: String }
    /// The web page open on this device right now, so that the other can go on with it. Without an
    /// address: none.
    Page { url: String, title: String }
    // ---- phone storage ----
    ListWanted { request: u64, path: String }
    Entry { name: String, size: u64, modified_ms: u64, folder: bool }
    Listing { request: u64, entries: Vec<Entry>, error: Option<String> }
    Fetch { path: String }
    Remove { path: String }
    ThumbnailWanted { request: u64, path: String, pixels: u32 }
    Thumbnail { request: u64, jpeg: Bytes }
    // ---- mirroring, input, camera, sound ----
    App { id: String, name: String }
    Apps { all: Vec<App> }
    MirrorStart {
        /// `None` mirrors the real screen; otherwise the app opens on a virtual one.
        app: Option<String>,
        width: u32,
        height: u32,
        dpi: u32,
        fps: u32,
        codec: Codec,
        sound: bool,
        /// 1 for the real screen, 16 and up for app windows. Asking again gives it another size.
        stream: u32,
    }
    /// 0 from the phone: the link was down there, and nothing from before it goes on.
    StreamStop { stream: u32 }
    StreamInfo { stream: u32, width: u32, height: u32, rotation: u32, codec: Codec }
    /// The decoder lost a frame and needs a complete one.
    KeyframeWanted { stream: u32 }
    CameraStart { front: bool, width: u32, height: u32, fps: u32, codec: Codec }
    MicStart { sample_rate: u32 }
    /// Coordinates in 1/65535 of the stream's size, so neither side needs the other's pixels.
    Pointer { stream: u32, finger: u8, phase: PointerPhase, x: u16, y: u16, buttons: u8 }
    /// `stage`: from fingers on glass, so that it can glide on after them.
    Scroll {
        stream: u32,
        x: u16,
        y: u16,
        dx: i32,
        dy: i32,
        stage: Option<TouchStage>,
        /// With `Lift`: how fast the fingers were, in the units of `dx` per second.
        speed_x: Option<i32>,
        speed_y: Option<i32>,
        /// Two fingers moving apart rather than along: growth since the last one, in 1/10000.
        zoom: Option<i32>,
    }
    Key { stream: u32, usage: u16, modifiers: u8, down: bool }
    Typed { stream: u32, text: String }
    AppsWanted { unused: Option<bool> }
    /// The phone's screen as it is held now, and whether it can be used from the Mac.
    Screen { width: u32, height: u32, dpi: u32, usable: bool }
    /// The phone asks the Mac to open one of its windows.
    Show { stream: u32 }
    // ---- the phone as the Mac's second display, stream 7 from Mac to phone ----
    DisplayWanted { on: bool }
    DisplayReady { width: u32, height: u32, dpi: u32, fps: u32 }
    // ---- photos, scans and drawings made on the phone for the Mac ----
    /// `picture`: what is to be drawn on.
    CaptureWanted { request: u64, kind: CaptureKind, picture: Option<Bytes> }
    /// Without a picture: cancelled.
    Captured { request: u64, picture: Option<Bytes> }
    // ---- widgets ----
    WidgetsWanted { unused: Option<bool> }
    Widget { id: String, app: String, name: String, width: u32, height: u32 }
    Widgets { all: Vec<Widget> }
    /// Sizes in dp. `slot` is the Mac's number for this one.
    WidgetShow { slot: u32, id: String, width: u32, height: u32, scale: u32 }
    WidgetPicture { slot: u32, png: Bytes, problem: Option<String> }
    WidgetTap { slot: u32, x: u16, y: u16 }
    WidgetHide { slot: u32 }
    // ---- what the one-time setup adds ----
    /// Sent by the phone whenever something about it changes.
    Extras {
        /// The helper is there.
        running: bool,
        /// The one-time setup was done, so the Mac may start the helper again.
        trusted: bool,
        /// This phone's hardware hands over the sound of calls.
        calls: bool,
        /// Apps can have windows of their own.
        panes: bool,
        android: u32,
        /// Where the app is installed; the helper is started from there.
        apk: String,
    }
    /// Who carries the voices of the current call.
    CallSound { on_mac: bool, problem: Option<String> }
    /// Pairing was ended on the other side, so there is nobody to look for any more.
    Unpaired { unused: Option<bool> }
    /// The Mac has a Bluetooth headset made of software, which phones give the sound of calls to.
    /// From the Mac: pair with this address. From the phone: the number it shows, or what went wrong.
    Headset { address: String, number: Option<u32>, problem: Option<String> }
}

events! { Event
    32 Normal Notification(Notification);
    33 Normal NotificationRemoved(Removed);
    34 Interactive NotificationAction(Acted);
    35 Normal AppIcon(AppIcon);
    36 Normal IconWanted(IconWanted);
    40 Normal Sms(Sms);
    41 Normal SmsSend(SmsSend);
    42 Normal SmsResult(SmsResult);
    43 Normal SmsHistory(SmsHistory);
    44 Normal Contacts(Contacts);
    48 Interactive Call(Call);
    49 Interactive CallCommand(CallCommand);
    50 Interactive Dial(Dial);
    51 Normal CallLog(CallLog);
    52 Interactive CallSound(CallSound);
    56 Normal NowPlaying(NowPlaying);
    57 Interactive MediaCommand(MediaCommand);
    60 Normal Status(Status);
    61 Normal Settings(Settings);
    62 Interactive Ring(Ring);
    63 Normal Hotspot(Hotspot);
    64 Normal Link(Link);
    65 Normal Page(Page);
    66 Normal Nearby(Nearby);
    67 Normal NearbyState(NearbyState);
    68 Normal Parted(Parted);
    72 Normal ListWanted(ListWanted);
    73 Normal Listing(Listing);
    74 Normal Fetch(Fetch);
    75 Normal Remove(Remove);
    76 Normal ThumbnailWanted(ThumbnailWanted);
    77 Normal Thumbnail(Thumbnail);
    80 Normal Apps(Apps);
    81 Interactive MirrorStart(MirrorStart);
    82 Interactive StreamStop(StreamStop);
    83 Interactive StreamInfo(StreamInfo);
    84 Interactive KeyframeWanted(KeyframeWanted);
    85 Interactive CameraStart(CameraStart);
    86 Interactive MicStart(MicStart);
    87 Interactive Show(Show);
    88 Interactive Pointer(Pointer);
    89 Interactive Scroll(Scroll);
    90 Interactive Key(Key);
    91 Interactive Typed(Typed);
    92 Normal AppsWanted(AppsWanted);
    93 Normal Extras(Extras);
    94 Normal Screen(Screen);
    95 Interactive DisplayWanted(DisplayWanted);
    96 Interactive DisplayReady(DisplayReady);
    97 Interactive CaptureWanted(CaptureWanted);
    98 Normal Captured(Captured);
    100 Normal WidgetsWanted(WidgetsWanted);
    101 Normal Widgets(Widgets);
    102 Normal WidgetShow(WidgetShow);
    103 Normal WidgetPicture(WidgetPicture);
    104 Interactive WidgetTap(WidgetTap);
    105 Normal WidgetHide(WidgetHide);
    106 Normal Unpaired(Unpaired);
    107 Normal Headset(Headset);
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;
    use crate::codec::{Field, Reader};
    use std::collections::HashSet;

    fn rich() -> Vec<Event> {
        vec![
            Event::Notification(Notification {
                key: "0|com.whatsapp|1".into(),
                app: "com.whatsapp".into(),
                app_name: "WhatsApp".into(),
                title: "આઈ".into(),
                text: "કેમ છો? 👋".into(),
                when_ms: 1_798_000_000_000,
                actions: vec![Action { title: "Reply".into(), reply: true }],
                code: Some("482913".into()),
                picture: Some(Bytes(vec![0xff; 300])),
                ..Default::default()
            }),
            Event::Scroll(Scroll {
                stream: 1,
                x: 65535,
                y: 0,
                dx: i32::MIN,
                dy: -1,
                ..Default::default()
            }),
            Event::Scroll(Scroll {
                stream: 7,
                stage: Some(TouchStage::Lift),
                speed_x: Some(-1),
                speed_y: Some(i32::MAX),
                zoom: Some(-250),
                ..Default::default()
            }),
            Event::Settings(Settings { torch: Some(true), ..Default::default() }),
        ]
    }

    #[test]
    fn every_event_round_trips_with_a_unique_kind() {
        let mut kinds = HashSet::new();
        for e in Event::samples() {
            assert!(kinds.insert(e.kind()), "kind {} used twice", e.kind());
            assert!(e.kind() != 1 && !crate::files::KINDS.contains(&e.kind()));
        }
        for e in Event::samples().into_iter().chain(rich()) {
            assert_eq!(Event::decode(e.kind(), &e.encode()), Some(e));
        }
    }

    #[test]
    fn a_tap_is_tiny() {
        let tap = Pointer {
            stream: 1,
            finger: 0,
            phase: PointerPhase::Down,
            x: 40000,
            y: 9000,
            buttons: 1,
        };
        assert!(Event::Pointer(tap).encode().len() <= 10);
    }

    #[test]
    fn damaged_or_newer_input_never_panics() {
        for e in Event::samples().into_iter().chain(rich()) {
            let good = e.encode();
            for cut in 0..good.len() {
                let _ = Event::decode(e.kind(), &good[..cut]);
            }
            for i in 0..good.len().min(200) {
                for v in 0..=255u8 {
                    let mut bad = good.clone();
                    bad[i] = v;
                    let _ = Event::decode(e.kind(), &bad);
                }
            }
            let newer = [good, vec![1, 2, 3]].concat();
            assert_eq!(Event::decode(e.kind(), &newer), Some(e));
        }
        assert_eq!(Event::decode(255, b""), None);
        // A length of 2^63 must not reserve memory.
        let huge = [0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x01];
        assert_eq!(Vec::<String>::get(&mut Reader(&huge)), None);
        assert_eq!(u64::get(&mut Reader(&[0xff; 10])), None);
    }

    #[test]
    fn numbers_survive_at_their_limits() {
        for v in [0, 1, 127, 128, u64::from(u32::MAX), u64::MAX] {
            let mut b = Vec::new();
            v.put(&mut b);
            assert_eq!(u64::get(&mut Reader(&b)), Some(v));
        }
        for v in [0, 1, -1, i32::MAX, i32::MIN] {
            let mut b = Vec::new();
            v.put(&mut b);
            assert_eq!(i32::get(&mut Reader(&b)), Some(v));
        }
    }
}
