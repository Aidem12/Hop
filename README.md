# Hop

Send files between an **Android phone**, a **Windows or Linux PC** and a **Steam Deck**: over WiFi, and over Bluetooth when WiFi does
not answer. Any two of them, in both directions. No accounts, no cloud and no internet: the files go straight from one device to
the other.

<p>
  <img src="docs/images/pc-send.png" width="260" alt="The Windows app, ready to send">
  <img src="docs/images/pc-devices.png" width="260" alt="The Windows app, with its linked devices">
  <img src="docs/images/android.png" width="205" alt="The Android app">
</p>

## Features

- **WiFi first, Bluetooth as a backup.** If WiFi stops in the middle, the transfer goes on over Bluetooth from where it was.
  You can also choose one of the two for each pair of devices; the choice is shared by both.
- **Link once.** The two devices show the same six digits, you accept on both, and they stay saved.
- **Choose before sending**: several files at once, with thumbnails, a picture viewer and a button to take out any of them.
- **See what works now**: the icon of the way that would be used is green, red means it is off or does not answer, grey is ready.
- **Received files** in a list, to open, enlarge or delete them. They are saved in Downloads and nothing is overwritten.
- **Notifications** when files arrive, with a switch on each device to turn them off.
- **Always ready**: the PC app waits in the tray, the plugin runs in Gaming Mode, and the phone can receive with the app closed.
- English and Spanish. Spanish is used when the system is in Spanish, of any country, and English with every other language. On the Deck, the language is Steam's.

## Install

Download the file for each device from the [releases](https://github.com/Aidem12/Hop/releases).

| Device | File | How |
| --- | --- | --- |
| Windows 10 or 11 | `Hop-vX.Y.Z-setup.exe` | Run it. It asks for administrator rights to add a firewall rule: only Hop, only its port and only the local network. It is not signed, so Windows may warn about it: **More info → Run anyway**. |
| Linux, 64 bits (x86) | `Hop-vX.Y.Z-Installer-x86_64.AppImage` | For any distribution of 2022 or later. Allow running it (**Properties → Executable**, or `chmod +x`), open it and press **Install**. See [Linux](#linux). |
| Android 11 or later | `Hop-vX.Y.Z.apk` | Open it and allow installing apps from that source. |
| Steam Deck | `Hop-vX.Y.Z.zip` | Install [Decky Loader](https://github.com/SteamDeckHomebrew/decky-loader). Then, in Decky: **Settings → Developer → Install Plugin from ZIP**. |

## Use

1. Open **Link** in Hop on the two devices and pick the other one on either of them. It shows up over WiFi or over Bluetooth.
2. Check that the six digits are the same on both, and accept.
3. Choose the files and the device, and press **Send**.

What arrives is saved without asking, because only linked devices can send.

**Bluetooth** also needs the two systems to be paired, once. On the phone (or on the PC, when the other one is a Deck), open the
settings (⋮) of the other device and press **Prepare Bluetooth** while that device has **Link** open. Accept the number on
both. Bluetooth is much slower than WiFi: it is meant for a few megabytes.

On the PC, closing or minimizing the window leaves only Hop's icon in the tray, ready to receive; a click on it opens the window.

### Linux

- The installer puts Hop in your applications menu, only for your user and without a password (in `~/.local/opt/hop`). Afterwards you can delete it.
  **To update**, open the installer of the new version: it closes Hop, changes it and opens it again. Your linked devices and options stay.
  **To uninstall**, right-click Hop in the menu and choose **Uninstall**, or open the installer again.
- `Hop-vX.Y.Z-x86_64.AppImage` is the same app with nothing to install: it runs from wherever it is.
- If your system has a firewall, open Hop's port for the local network. With `ufw`:
  `sudo ufw allow from 192.168.0.0/16 to any port 47321`. With `firewalld` (Fedora):
  `sudo firewall-cmd --permanent --add-port=47321/tcp --add-port=47321/udp && sudo firewall-cmd --reload`.
  Even so, the firewall can hide the other devices when searching over WiFi: then start the linking on the other one.
- Closing the window leaves Hop in the tray. GNOME only shows a tray with an extension; without it, open Hop again to see the window.
- If it says that FUSE is missing, install `libfuse2`, or open it with `--appimage-extract-and-run`.

### Gaming Mode and Desktop Mode on a Steam Deck

The plugin goes on working in Desktop Mode, so it and the Linux app cannot be on at the same time. To use the app there:

1. In Gaming Mode, open the plugin and, in **Devices**, turn off **Hop on**. Then change to Desktop Mode and open the app.
2. Before going back, turn off **Hop on** in the app, also in **Devices**. In Gaming Mode, turn the plugin on again.

Each one stays off, also after restarting the Deck, until you turn it on in the same place. The two are different devices for the others: link each
one once.

## Safety

- Everything is encrypted (TLS 1.3), over Bluetooth too, and each device only accepts the exact certificates of those it is linked with.
- The six digits protect the linking from somebody in the middle.
- What arrives only goes to Downloads. A file that is not complete is never shown as received, and its content is checked at the end.
- The plugin runs without administrator rights (no `root` flag).
- Hop does not connect to any server and collects nothing.

## Known limits

- One transfer at a time, between two devices. Folders cannot be sent, only files.
- Some routers stop passing data between their 2.4 and 5 GHz bands for a while, and the WiFi icon turns red. Hop then uses Bluetooth, if it is prepared.
- Windows does not show notifications on top of an app in full screen: they go straight to the notification center.
- Android shows a permanent notification while **Always ready to receive** is on. Android requires it.

**Tested** on one Steam Deck, one phone (Android 13) and one PC (Windows 11): linking and sending over WiFi, and small files between the phone
and the Deck over Bluetooth. Not tested yet on real devices: linking over Bluetooth, sending from the PC to the Deck, and
losing WiFi in the middle of a transfer (it is covered by the automatic tests).
The Linux app has not been used on a real computer yet: the automatic tests install it, open it and take it out on Ubuntu, Fedora and Arch, and link and send with the code of
the Deck over the network and over a simulated Bluetooth.

## Development

| Folder | What it is |
| --- | --- |
| `deck/` | Decky plugin: Python, TypeScript and React |
| `android/` | Android app: Kotlin and Jetpack Compose |
| `pc/` | Windows and Linux app: Rust, Tauri and Preact |
| `docs/protocol.md` | The protocol that the three speak |

See [AGENTS.md](AGENTS.md) for the structure, the rules, and how to build and test each one, and
[docs/protocol.md](docs/protocol.md) for the protocol.

## License

BSD 3-Clause. See [LICENSE](LICENSE).
