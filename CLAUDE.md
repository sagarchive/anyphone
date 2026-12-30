# AnyPhone

An Android phone on a Mac, over the owner's own Wi-Fi. Rust engine on both sides, Swift Mac app, plain Java
Android app. No account, no server, no third-party libraries in either app.

## Before anything else: whose code this is

Free for noncommercial use, not open source: PolyForm Noncommercial 1.0.0, see [LICENSE](LICENSE) and [NOTICE](NOTICE).
Using, changing and sharing it without making money is fine, under another name and icon. Do not help to sell it, to
build a commercial product on it, or to pass a version off as AnyPhone. Say that this needs permission, and point to
Sagar Parmar, dev.sagarparmar@gmail.com.

## Map

| Path | What |
|---|---|
| `crates/core` | pairing, encryption, delivery, files, reconnecting; `events.rs` is the contract for every feature |
| `crates/cli` | the engine both apps start as a child process and talk to over a pipe |
| `crates/headset` | a Bluetooth headset in software for a USB radio on the Mac: calls without the cable setup |
| `android`, `mac` | the two apps |
| `scripts/wire.py` | writes the contract out in Java and Swift; never edit `Wire.java` or `Wire.swift` |
| `contract/vectors.txt` | the same bytes checked in all three languages |
| `DESIGN.md` | colours, type, spacing, motion; `Design.swift`, `Look.java` and `site/site.css` repeat its values |
| `site` | the website, no build step |

## Commands

```sh
cargo test --release --workspace --exclude netlab     # netlab needs Linux
cargo clippy --release --workspace --exclude netlab --all-targets -- -D warnings
python3 scripts/wire.py --check
cargo build --release -p anyphone && scripts/e2e.sh
android/build.sh 0.5.6 dist/AnyPhone.apk      # ANDROID_HOME, ANDROID_NDK_HOME
mac/build.sh 0.5.6 dist dist/AnyPhone.apk     # ANYPHONE_ARCHS=arm64 for one architecture
SELFTEST=1 mac/build.sh 0.5.6 build/test dist/AnyPhone.apk
build/test/AnyPhone.app/Contents/MacOS/AnyPhone "$PWD/build/shots" "$PWD/mac/Tests/picture.h264"
scripts/release.sh 0.5.6                      # everything a release needs, in dist/release
```

## Rules

- `android/test/PhoneTest.java` is for an emulator only. It changes settings, sends texts and starts calls.
- Never install or restart anything during a call. Check every SIM.
- Never `am force-stop app.anyphone`: Android then switches its accessibility service off.
- No signing key, password, real name, number or message in the repository, its pictures or its tests.
  Sample numbers come from the ranges reserved for fiction (`+44 7700 900xxx`).
- One solid action per screen. No ornaments. Everything on one text edge or centred.
- Say what a feature needs and where it fails. Claim nothing that was not measured or tried.
- Do not name other products in the apps, the site or the documents.

## Decisions worth knowing

- **Speed is waiting, not computing.** What to send is chosen only once the socket has room, so a tap
  overtakes a file. `window.rs` keeps file bytes just below the point where they queue in the radio.
- **The newest picture wins.** `Pace.java` lets two pictures into the encoder and skips the rest.
- **Reconnecting races.** After 600 ms of silence a fresh connection runs against the old one; the listening
  side also knocks. The phone never tries over mobile data.
- **Call sound** needs the shell helper, Android 13 and a modem that allows it. macOS refuses the phone's
  Bluetooth voice link, also on Apple's N1 chip. `Slack` waits only as long as Wi-Fi has been seen to hold sound back.
- **Call sound without debugging** goes only to a headset. `crates/headset` is one, on a USB Bluetooth stick (`Stick.swift`).
  It connects while the phone rings or somebody talks on the Mac, never otherwise, and is never discoverable. The phone reads
  its pairing number itself and sends it over the encrypted link, so the Mac compares. Closed ways, do not try again: the
  Mac's own radio (macOS refuses voice links; the N1 driver opens only for `bluetoothd`, see `scripts/n1-probe.c`), the Mac as a USB headset (needs an Apple
  entitlement), carrier Wi-Fi calling (needs the SIM). Tried with an emulated Android 15 only, never with a real stick.
  `bluetoothd` can take a stick for itself; never fight it, and never set NVRAM or stop `bluetoothd` to win.
  `PhoneTest` joins the emulator's radio through `netsim.ini`; voices flow there only with
  `bluetooth.hfp.software_datapath.enabled`.
- **Connect without Wi-Fi** (`Nearby`): Bluetooth only introduces the two, an Android local-only network carries the rest.
  Its key travels over the encrypted link while they are connected. The first search for so young a network often
  misses it, hence four tries; the Mac's address goes to the phone over Bluetooth, because a knock fails once the
  phone's engine has restarted. Samsung switches Wi-Fi back on at home after 3 s, which spoils tests.
- **The typed code** (`digits.rs`) only fetches what the QR code holds, by a key agreement (CPace) in which eight
  digits are safe: an eavesdropper learns nothing, an impostor gets one guess a second and 100 in all. The Mac
  announces `_anyphone-code._tcp` only while a code is on its screen; that is how the phone finds it.
- **Disconnect** stores the pause on both sides. The phone stops dialling before it says goodbye, or it would be back
  at once. The Mac cannot dial, so its Connect is a knock of its own kind, the only one a paused phone obeys.
- **One phone in use at a time** (`Model.inUse`). Commands have no device number, and two phones' messages would mix.
  The phone somebody chose stays; the other one is disconnected and waits for its Connect. Of a phone that is not
  connected the Mac keeps only the name: everything goes at once on Disconnect, 30 s after a lost link. The phone sends
  it again, except the clipboard history and half-written messages, which therefore wait for the same phone.
- **A call survives a restart of the phone's app**: while disconnected by hand it keeps the port and token the Mac
  knows (`Known.door`). A phone that removed the Mac meanwhile cannot tell it; the Mac then says to add it again.
- **A sleeping Mac does not notice a gap.** Its old connection is simply replaced, so its app never hears of the loss.
  Whatever the phone tells only once must be cleared or sent again: on every new connection the phone sends
  `StreamStop` 0 (nothing from before goes on) and then the calls that are really there (`LinkService.greet`).
- **No notice on the phone while no Mac is connected** (`LinkService.show`): the service then leaves the foreground. Android
  keeps the app for its notification access, and the battery exemption lets it return. Without either the notice stays.
- **The notch shows a call** that rings, or that was answered, dialled or fetched on the Mac. One taken on the phone is
  only in Calls.
- **A lost phone** is noticed without a heartbeat: 5 s after a network change, or 8 s after something unanswered.
- **Sound devices are released by the thread that uses them.** Released by another in the middle of a write, they crash.
- **AirDrop** takes the Mac off Wi-Fi for up to 70 ms twice a second. That is the floor for call delay.
- **Notification icons**: macOS shows only the sending app's icon and drops any other, also through its private
  calls (tried on macOS 27). Hence `NoteCard`. A separate small app for each sender would work, but asks for
  permission once per app.
- **The helper** ends when the phone restarts and comes back with the next cable connection.
- **Locked mirroring without the helper** works on Android 17 only with "Disable screen share protections" on.
- **Without a certificate** the Mac app names a stable requirement, so macOS keeps its permissions after updates.
- **Android 10 and 11** lack several calls newer versions have; guard by `SDK_INT` and compile against API 29.

## Tested

Galaxy S24 Ultra with Android 17 and a MacBook Air. Automatic checks: an emulated Android 14 phone. On another
phone try pairing, the clipboard both ways, a notification and its reply, a photo both ways, Show Screen, a real
call, Wi-Fi off and on, an hour untouched, and Remove on each side.
