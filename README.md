<div align="center">

<img src="docs/images/icon.svg" width="104" height="104" alt="AnyPhone">

# AnyPhone

**Your Android phone, at home on your Mac.**

Calls, texts, notifications, clipboard, files and the phone's screen, over your own Wi-Fi.<br>
No account, and no server in between.

**[sagarchive.github.io/anyphone](https://sagarchive.github.io/anyphone/)**

[**Download**](https://github.com/sagarchive/anyphone/releases/latest) &nbsp;·&nbsp; [Install guide](INSTALL.md) &nbsp;·&nbsp; [Report a problem](https://github.com/sagarchive/anyphone/issues)

[![check](https://github.com/sagarchive/anyphone/actions/workflows/check.yml/badge.svg)](https://github.com/sagarchive/anyphone/actions/workflows/check.yml)
&nbsp; macOS 14 or later &nbsp;·&nbsp; Android 10 or later

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/images/phone-dark.png">
  <img src="docs/images/phone-light.png" width="900" alt="AnyPhone on the Mac: battery, music, notifications and what the phone can do">
</picture>

</div>

## What works, and what it needs

- 🟢 **Works right away**, once phone and Mac are paired
- 🟡 **One permission**: allow it once, on the phone or the Mac. AnyPhone explains what it is for
- 🟠 **Cable**: a two-minute setup with USB debugging, [explained below](#more-with-a-cable)

| Feature | What you get | Needs |
|---|---|:---:|
| **Send files** | Drop them on the Mac app, or share them from the phone. An interrupted copy continues | 🟢 |
| **Clipboard, Mac to phone** | Copy on the Mac, paste on the phone. Text and pictures | 🟢 |
| **Battery, find my phone, torch** | Seen and used from the Mac. The phone rings even on silent | 🟢 |
| **Clipboard, phone to Mac** | Copy on the phone, paste on the Mac | 🟡 |
| **Notifications and music** | At the notch with their own app's icon. Answer, open, copy one-time codes, control what is playing | 🟡 |
| **Texts** | Read, search and send, with pictures and groups | 🟡 |
| **Calls** | See who is calling, answer, decline, dial. You talk on the phone | 🟡 |
| **Browse files and photos** | The phone's folders in a Mac window | 🟡 |
| **Camera, scans and sketches** | Straight into the Mac app you are writing in | 🟡 |
| **Show the screen** | In a window with sound. Android asks each time | 🟡 |
| **Phone as second display** | An extra Mac display with touch, up to 120 Hz | 🟡 |
| **Mouse and keyboard** | Control the phone with the Mac's | 🟡 |
| **Connect without Wi-Fi** | The Mac finds the phone over Bluetooth and joins a small network of its own. No internet on the Mac meanwhile. Android 13 or later | 🟡 |
| **Ringer and Do Not Disturb** | Switched from the Mac | 🟡 |
| **Talk through the Mac** | The Mac's microphone and speakers during a call. Android 13 or later, not every phone. Or without the setup, through a [USB Bluetooth adapter](INSTALL.md#optional-talk-through-the-mac-with-a-usb-bluetooth-adapter) | 🟠 |
| **App windows** | Each phone app in a Mac window of its own. Android 14 or later | 🟠 |
| **Screen without a question** | Also while the phone is locked | 🟠 |

<p align="center">
<img src="docs/images/messages.png" width="49%" alt="Messages on the Mac">
<img src="docs/images/calls.png" width="49%" alt="Calls and keypad on the Mac">
</p>

## Get started

1. [Download AnyPhone](https://github.com/sagarchive/anyphone/releases/latest) for the Mac and open it. It shows a code.
2. Scan the code with the phone's camera. The page that opens has the phone app. With the app already there, you can also
   tap **Enter code** and type the eight digits below the picture.
3. Compare the six digits on both screens and choose **Allow**.

Both devices need the same network the first time. Your phone's own hotspot works too. The [install guide](INSTALL.md) covers the
questions macOS and Android ask on the way.

### More with a cable

Android keeps three things from ordinary apps: the sound of calls, windows for single apps, and a locked screen. To add them:

1. Turn on USB debugging on the phone. The [install guide](INSTALL.md#optional-talk-through-the-mac-app-windows-locked-screen) shows where.
2. Connect the cable and choose **Set Up More** in the Mac app's settings.

Connect the cable again after the phone restarts. Wireless debugging and root are never needed.

## Privacy

- Your phone and Mac talk to each other directly. AnyPhone has no server, analytics or advertising.
- Every connection is encrypted with new keys (Noise, AES-256-GCM). The six digits show that nobody sits in between.
- Each permission belongs to one feature, stays off until you allow it, and can be taken back.
- What a password manager marks as secret never leaves the Mac. Private browser tabs are never read.

## How fast

Measured on a Galaxy S24 Ultra and a MacBook Air:

| | |
|---|---|
| From opening the Mac app to connected | 0.3 s |
| From copying on the phone to pasting on the Mac | 0.14 to 0.29 s |
| From joining the phone's hotspot to connected | 1 s |
| Share of the phone's battery use, without the cable setup's helper | 0.13 % |

## Limits

- Phone and Mac have to be on the same network, or close to each other for **Connect Without Wi-Fi**.
- Banking apps and some video services forbid showing their screen, so it stays black.
- The phone's camera appears in AnyPhone's window. It is not a webcam for other apps.
- Chats from messaging services can be answered from their notifications, but not read as conversations.
- Talking through a USB Bluetooth adapter has only been tried with an emulated Android 15 phone, not yet with a real adapter.
- Only the Galaxy S24 Ultra has been used daily so far. Other models may differ in details.

If you have another phone, [tell us how it went](https://github.com/sagarchive/anyphone/issues).

## How it is built

| Part | Made with |
|---|---|
| **Engine**, the same on both devices | Rust. Pairing, encryption, delivery, reconnecting |
| **Mac app** | Swift, no third-party libraries |
| **Android app** | Plain Java, no third-party libraries |

- [CLAUDE.md](CLAUDE.md): map of the code, commands and decisions
- [DESIGN.md](DESIGN.md): colours, type and spacing
- [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md): what the engine builds on

## Contributing

- **Found a bug?** Open an [issue](https://github.com/sagarchive/anyphone/issues) with your phone's model and Android version.
- **Have an idea?** An [issue](https://github.com/sagarchive/anyphone/issues) works for that too.
- **Have a fix?** Send a pull request. By offering it you agree to the short [terms for contributions](NOTICE).
- **Found a security problem?** Report it [privately](https://github.com/sagarchive/anyphone/security/advisories/new).

## Licence

Free for everyone, as long as nobody makes money with it: [PolyForm Noncommercial 1.0.0](LICENSE).

| | |
|---|---|
| Use it at home, study it, change it, share it for free | ✅ |
| Use it in a school, a charity or a public institution | ✅ |
| Use it at work in a company | Ask first |
| Sell it, or build a paid product or service on it | Ask first |
| Publish your version under the name or icon of AnyPhone | ❌ |

- Name, icon, contributions and AI: [NOTICE](NOTICE)
- Commercial licence: dev.sagarparmar@gmail.com

<div align="center"><br>© 2026 Sagar Parmar</div>
