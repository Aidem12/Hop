# AGENTS.md - Hop

- Project: `/home/aidem1262/Proyectos/Hop` in WSL (`wsl -d Ubuntu-24.04 -u aidem1262`), every command under `timeout`.
- "Hop" is a provisional name. The three apps share one version: `deck/package.json`, `android/app/build.gradle.kts`, and in `pc/` `package.json` and `src-tauri/Cargo.toml`.
- No AI attribution in commits or pull requests. Code, comments and documents in English; the interface in en and es: Spanish when the system's first language is Spanish of any country, English for all the others. Every text goes in both.

## Structure

- `docs/protocol.md`: the one protocol all three apps speak. Change it there first.
- `deck/`: Decky plugin. `main.py` only connects Decky with `backend/service.py`; `src/` is the panel. `backend/` uses only
  Python's standard library and the system's `openssl`:
  `wire.py` (messages), `identity.py` (certificate, paired devices, TLS), `pairing.py` (six digits),
  `receive.py`, `send.py` (routes, resume), `network.py` (server, finding devices), `library.py` (files to choose),
  `bluetooth.py` and `rfcomm.py` (Bluetooth, through a helper run by the system's Python: Decky's has no Bluetooth sockets; `bluetoothctl` sends the signal and pairs).
- `android/`: native Kotlin and Compose app. `core/` is the protocol and has nothing of Android; `data/` is keys, files, WiFi,
  Bluetooth and the service; `Hop.kt` is the shared state; `ui/` the screens.
- `pc/`: Tauri 2 app for Windows and Linux that stays in the tray. `src-tauri/src/` is the protocol in Rust, with a thread for each connection
  and nothing of the window (`service.rs` is the shared state, `linking.rs` the link screen, `bluetooth.rs` the Bluetooth);
  what depends on the system is in `system/` and `bluetooth/`, with a `windows.rs` and a `linux.rs` that offer the same functions (BlueZ over D-Bus on Linux); `main.rs` connects it with the window, the tray and the notices. `src/` is the window (Preact), which asks for `state`.
  `install.rs` and `src/installer.tsx` are the installer of Linux: Hop's own program, when it is opened from the marked AppImage or with `--uninstall`.
  `installer.nsh` adds the firewall rule: only the local network, only port 47321.

## Rules

- No "connected" state in the interface. The icons say which ways are ready, and green is the one a transfer would take now: WiFi
  when the device has just answered over it, or else Bluetooth, once it has answered too. Red is the one that
  cannot be used: turned off on either side or without an answer. Grey is ready, or not known yet. They never stop anybody from sending.
- The plugin and the Linux app can be on the same Deck, and only one can have the port and the Bluetooth channel. Turned off (`set_on`), Hop leaves
  both free before it returns, says nothing to anybody and stays so after a restart. The PC app offers it only on Linux.
- WiFi first; Bluetooth when WiFi does not answer. A cut transfer goes on where it was.
- Only paired devices send files. Never overwrite, never leave the folder, no partial files in sight.
- No `root` flag in the plugin.
- Do not claim something works on a Deck, phone or PC if it was only tested in WSL.

## Tests and builds

```bash
cd deck && python3 -m unittest discover -s tests          # backend
pnpm exec tsc --noEmit && pnpm run build                  # panel
node --test tests/frontend.test.mjs                       # after the build
python3 tools/package.py                                  # deck/out/Hop-v*.zip
```

Android builds on Windows, in a folder named `hop-build` outside the project: `android/tools/sync.sh <folder>` copies it and
`tools/build.ps1` there runs the tests and makes the APK. One build at a time.

The PC app also builds on Windows, in a folder named `hop-pc-build`: `pc/tools/sync.sh <folder>` copies it. There:

```bash
npm ci && npx tsc && npx vite build                       # the window; the Rust side needs dist/
cd src-tauri && cargo test --test devices                 # HOP_PEER=PORT also tries it against the Python side
npx tauri build                                           # target/release/bundle/nsis/Hop_*-setup.exe
```

To try the window without a second device nor the network: a debug build (`cargo build --features tauri/custom-protocol`) with
`HOP_TEST=<folder>`, and `cargo run --example peer -- <folder>` as the other device, at 127.0.0.2. `HOP_TEST_BLUETOOTH=1` adds the real Bluetooth, and
`HOP_TEST_LANGUAGE=en` (or `es`) stands for the language of the system.
For a release, build the installer with `RUSTFLAGS='--remap-path-prefix=C:\Users\NAME=~'`: without it, the program has the
builder's user folder in its messages.
`hop.log`, next to the lists of the app, says what went wrong since it started.

The Linux app is built by GitHub: `.github/workflows/linux.yml` runs the same tests on Linux, builds the AppImage (`appimage` in the
run's files), makes its installer (`pc/tools/installer.sh`: the same AppImage with a file that marks it) and tries both on three distributions
(`pc/tests/open.sh`, `pc/tests/install.sh`). `pc/tests/bluetooth/run.py` tries the Bluetooth of Linux with two simulated
controllers, against the Python side of the Deck and as a phone. Some of GitHub's machines cannot simulate it: the run says so in a warning; run that job again.

- Against the Python side: `python3 deck/tests/peer.py PORT` in WSL and `HOP_PEER=PORT` for Gradle. Start a new peer for each run.
  Without `HOP_PEER` that test is skipped.
- `ScreensTest` draws every screen to `app/build/screens`. Look at them after changing the interface.
