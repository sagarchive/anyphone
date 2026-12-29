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
5. In the phone app tap **Start** and choose what the Mac may use.
6. Turn Auto Blocker on again.

If a switch is grey in Android's settings: **Settings, Apps, AnyPhone**, the menu at the top right, **Allow
restricted settings**.

## Optional: talk through the Mac, app windows, locked screen

These need USB debugging and a cable for about two minutes. Everything else works without.

1. On the phone open **About phone, Software information** and tap **Build number** seven times.
2. Go back, open **Developer options** and turn on **USB debugging**.
3. Connect the cable, choose **Set Up More** in the Mac app's settings, and allow this Mac on the phone.

After the phone restarts, connect the cable again to bring them back. Talking through the Mac needs Android 13
or later, and some phones do not allow it. App windows need Android 14 or later.

## Optional: connect without Wi-Fi

For a train, a hotel or a park: the Mac finds the phone over Bluetooth, and the phone opens a small network just
for the two. It needs Android 13 or later, and the Mac has no internet meanwhile.

1. In the phone app turn on **Connect without Wi-Fi** while both are connected as usual.
2. Later, with the phone close by, choose **Connect Without Wi-Fi** in the Mac app. Allow Bluetooth when macOS asks.
   It took 12 to 23 seconds when we tried it.
3. **Phone, Back to Wi-Fi** in the menu bar ends it. It also ends by itself when the phone is gone.

Turn the phone's own hotspot off first; it cannot do both.

## Check a download

In Terminal, in the folder with the files: `shasum -a 256 -c SHA256SUMS`

## Update and remove

Install the new version over the old one, on both. To remove it, choose **Remove** in the Mac app's settings, move
AnyPhone from Applications to the Trash, and uninstall it on the phone like any other app.

## If something goes wrong

| | |
|---|---|
| They do not find each other | Same Wi-Fi, no guest network, no VPN. Mac: Privacy & Security, Local Network, AnyPhone on |
| The link ends after a while | Phone: turn on *Stay connected*. Samsung: Battery, Background usage limits, *Never sleeping apps* |
| No notifications on the Mac | System Settings, Notifications, AnyPhone, *Allow notifications* |
| Android refuses the update | The versions were signed differently. Uninstall the old one, install the new one, and pair again |
