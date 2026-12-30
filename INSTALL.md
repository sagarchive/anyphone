# Install AnyPhone

You need a Mac with macOS 14 or later, a phone with Android 10 or later, and one Wi-Fi network for both.
Install the Mac app first. It brings the phone app with it.

## Mac

1. Download [AnyPhone.dmg](https://github.com/sagarchive/anyphone/releases/latest/download/AnyPhone.dmg), open it and drag **AnyPhone** to **Applications**.
2. Open it. If macOS says it cannot check the app, go to **System Settings, Privacy & Security**, scroll down and
   choose **Open Anyway**. The button stays for about an hour after you tried to open the app.
3. Allow **Local Network** and **Notifications** when macOS asks. Without Local Network it cannot find the phone.

## Android

1. On a Samsung phone, turn off **Settings, Security and privacy, Auto Blocker** while you install.
2. On the Mac choose **Add Phone**, and scan the code with the phone's camera.
3. On the page that opens, download AnyPhone and allow your browser to install it. You can also install
   [AnyPhone.apk](https://github.com/sagarchive/anyphone/releases/latest/download/AnyPhone.apk) yourself.
4. Go back to the page, tap **Pair**, compare the six digits and choose **Allow** on the Mac.
5. The phone app now asks for each permission, with the steps. Skip what you do not want.
6. Turn Auto Blocker on again.

If a switch is grey in Android's settings: **Settings, Apps, AnyPhone**, then **Allow restricted
settings**, behind the menu at the top right or at the end of the page.

## Optional: talk through the Mac, app windows, locked screen

These need USB debugging and a cable for about two minutes. Everything else works without.

1. On the phone open **About phone, Software information** and tap **Build number** seven times.
2. Go back, open **Developer options** and turn on **USB debugging**.
3. Connect the cable, choose **Set Up More** in the Mac app's settings, and allow this Mac on the phone.

After the phone restarts, connect the cable again to bring them back. Talking through the Mac needs Android 13
or later, and some phones do not allow it. App windows need Android 14 or later.

## Optional: talk through the Mac with a USB Bluetooth adapter

This way needs no USB debugging and nothing after a restart. Android hands the sound of a call to a Bluetooth headset, and
with an adapter of its own the Mac can be one. macOS keeps the Mac's built-in Bluetooth from doing that.

You need a USB adapter for Bluetooth 4.0 or later. AnyPhone brings the firmware for the common Realtek RTL8761BU; other
adapters work only if they need none.

1. With the Mac already running, plug the adapter in and open AnyPhone's settings.
2. Next to **Calls through this Mac** choose **Set Up**, then tap **Pair** on the phone.
3. When the phone rings, answer on the Mac. **Use Phone** moves the call to your hand.

Unplug the adapter before you restart the Mac. macOS can otherwise take it as the Mac's own Bluetooth, and your mouse,
keyboard or headphones may not connect until you unplug it and restart.

The phone connects to this headset only for calls, so its music stays where it is. This is new and has been tried with an
emulated Android 15 phone, not yet with a real adapter. [Tell us](https://github.com/sagarchive/anyphone/issues) how yours does.

## Optional: connect without Wi-Fi

For a train, a hotel or a park: the Mac finds the phone over Bluetooth, and the phone opens a small network just
for the two. It needs Android 13 or later, and the Mac has no internet meanwhile.

1. In the phone app turn on **Connect without Wi-Fi** while both are connected as usual.
2. Later, with the phone close by, choose **Without Wi-Fi** next to it in the Mac app. Allow Bluetooth when macOS asks.
   It took 12 to 23 seconds when we tried it.
3. **Phone, Back to Wi-Fi** in the menu bar ends it. It also ends by itself when the phone is gone.

Turn the phone's own hotspot off first; it cannot do both.

## Disconnect, or use another phone

**Disconnect** on the Mac or on the phone holds until you choose **Connect** on either. The Mac then shows nothing of
the phone but its name.

To add a phone, choose **+** in the Mac app. The Mac uses one phone at a time: choose the other one at the arrows next
to the phone's name, and the first is disconnected. On the phone, **Add a Mac** pairs it with a second Mac.

## Check a download

In Terminal, in the folder with the files: `shasum -a 256 -c SHA256SUMS`

## Update and remove

Install the new version over the old one, on both. To remove it, choose **Remove** in the Mac app's settings, move
AnyPhone from Applications to the Trash, and uninstall it on the phone like any other app.

## If something goes wrong

| | |
|---|---|
| They do not find each other | Same Wi-Fi, no guest network, no VPN. Mac: Privacy & Security, Local Network, AnyPhone on |
| The link ends after a while | Phone: turn on *Stay connected*. Samsung: Battery, Background usage limits, *Never sleeping apps*. Xiaomi: *Autostart*. Oppo, OnePlus, realme: *Allow background activity*. The app shows the way for each |
| No notifications on the Mac | System Settings, Notifications, AnyPhone, *Allow notifications* |
| Android refuses the update | The versions were signed differently. Uninstall the old one, install the new one, and pair again |
