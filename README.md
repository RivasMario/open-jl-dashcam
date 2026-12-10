<p align="center">
  <img src="docs/logo.png" alt="Open Dashcam logo" width="128" />
</p>

<h1 align="center">open-jl-dashcam</h1>

<p align="center">
  An open, offline replacement for the stock Android app that drives cheap <strong>USB dashcams built on Jieli recorders</strong> (USB VID <code>0x1902</code>, PID <code>0x3241</code> / <code>0x3333</code>). These cams are sold with many Android car head units (ATOTO, FYT/Joying/Dasaita-style units and others). Their stock app usually ships as <code>com.fvision.camera</code> ("FVision", by Huiying).
</p>

<p align="center">
  <a href="https://github.com/RivasMario/open-jl-dashcam/releases/latest"><strong>Download latest Android APK (GitHub Releases)</strong></a>
</p>

Status: **v0.2.0 beta.** The app builds, its protocol layer passes unit tests, and the UI runs (demo feed & demo clip browser below). It has **not yet been tested against a real camera**; that's the next step. Help is welcome, especially reports and wire captures from different camera models.

| Live view (demo feed) | Settings |
|---|---|
| ![Live view](docs/screenshots/live-demo.png) | ![Settings](docs/screenshots/settings.png) |
| ![No camera](docs/screenshots/no-camera.png) | ![Camera and privacy](docs/screenshots/settings-camera.png) |

## Install

1. Download `open-dashcam-v0.2.0.apk` from [Releases](https://github.com/RivasMario/open-jl-dashcam/releases/latest) and install it on the head unit (or `adb install open-dashcam-v0.2.0.apk`).
2. Stop the stock app from grabbing the camera: `adb shell pm disable-user --user 0 com.fvision.camera`. Without ADB, open the app's **Settings → Camera ownership** and follow the button there.
3. Plug in the camera. When Android asks which app to open it with, pick **Open Dashcam** and tap **Always**. From then on, the camera goes to this app on every head unit where you've done this.

The app requests **no internet permission**. Location is only requested if you turn on **Stamp speed on video**, and only speed (km/h) is sent to the camera.

## Why

The stock app (`com.fvision.camera` 1108_v3.0.1) does more than show the camera feed:

- **Phones home over plaintext HTTP.** 10 seconds after starting, it sends the camera's UID, firmware version, app version, head-unit model and Android version to `huiying616.com`.
- **Can be blocked remotely.** The server can reply `is_sanction=1`, which makes the app draw a large box over the live view. The vendor can switch off your camera's video per device or per reseller.
- **Self-updates.** It downloads new APKs over plaintext HTTP and holds `REQUEST_INSTALL_PACKAGES`.
- **Over-permissioned:** microphone, fine location, phone state, draw over other apps, start at boot.
- **Steals the screen.** It launches full screen every time the camera re-enumerates, which happens on every ignition, on top of CarPlay/Android Auto or navigation.
- **32-bit-only native code** with a bundled, old copy of libusb.

## What's here

| File | What |
|---|---|
| [`PROTOCOL.md`](PROTOCOL.md) | The USB protocol: SCSI `READ(10)`/`WRITE(10)` to magic LBAs on bulk endpoints `0x01`/`0x81`. Covers the probe, LBA map, command framing, opcodes (including clip listing/download ops 33–48), streaming loop and state-block fields. |
| [`DESIGN.md`](DESIGN.md) | Plan for the replacement app: no `INTERNET` permission, minimal permissions, no auto-launch, no native vendor code. |
| [`tools/jlcam.py`](tools/jlcam.py) | PC/laptop Python CLI (`probe`, `status`, `cmd`, `grab`, `stream`, offline `demo-parse`) for testing Jieli dashcams without a head unit. |
| [`tools/atoto_audit.py`](tools/atoto_audit.py) | Offline APK spyware scanner + reversible ADB audit/debloat/restore CLI for both NWD (ASR8662 Android 15) and FYT (UIS7862 S8) ATOTO head units. |
| [`docs/ATOTO_HARDENING.md`](docs/ATOTO_HARDENING.md) | Practical head-unit hardening guide (NWD & FYT), safe ADB lockdown, pcap verification, and firewalling caveats. |
| [`docs/head-unit-findings.md`](docs/head-unit-findings.md) | Post-game analysis of the ATOTO head unit and the dashcam app: phone-home, remote blackout switch, ADB exposure, tracking, China-region defaults. |
| [`PRIVACY_POLICY.md`](PRIVACY_POLICY.md) & [`docs/STORE_RELEASE.md`](docs/STORE_RELEASE.md) | Store-ready zero-data privacy policy, Fastlane metadata (`fastlane/metadata/`), and Google Play / F-Droid publishing guide. |
| `tools/resolve_pic.py` | Resolves Ghidra `DAT_x + 0xY` PIC expressions in ARM `.so` decompiles to GOT symbol names. |
| `tools/ghidra/*.java` | Headless Ghidra scripts: dump JNI exports plus callees, decompile by name or address, list functions. |

This repo contains **no vendor code or binaries**. Everything is an original description or original tooling. To reproduce the analysis, pull the APK from your own head unit (`adb shell pm path com.fvision.camera`, then `adb pull`) and run the Ghidra scripts against `lib/armeabi-v7a/libuvccamera-lib.so`.

## Roadmap

1. Confirm the protocol on the wire (`usbmon` + Wireshark with the cam plugged into Linux, plus `tools/jlcam.py` live test).
2. ~~`tools/jlcam.py`: pyusb proof of concept for live JPEG frames and the REC/LOCK/MUTE toggles.~~ Done (+ unit tests).
3. ~~Android app in Kotlin~~: live view, record / protect clip / mic / snapshot, clock sync, speed stamp, stock-app takeover, **clip browser (list / download to MediaStore / lock / delete)**, **two-step SD card format**, and **Demo Mode** for hardware-free testing & store review.
4. ~~ATOTO hardening toolkit & store prep~~: `tools/atoto_audit.py`, `docs/ATOTO_HARDENING.md`, `PRIVACY_POLICY.md`, Fastlane metadata, CI/release workflows, and `docs/STORE_RELEASE.md`.
5. Hardware verification on a real Jieli camera, then F-Droid and Play Store submission.

## Contributing

Open an issue with your camera's `lsusb -v` output, the head-unit model, and (ideally) a `usbmon` capture. Don't attach vendor APKs or decompiled vendor source.

## License

MIT. See [LICENSE](LICENSE).

## Build

```bash
./gradlew testDebugUnitTest assembleDebug   # needs JDK 17+ and the Android SDK (platform 35)
```

Release signing reads `OPENDASHCAM_KEYSTORE`, `OPENDASHCAM_KEY_ALIAS` and `OPENDASHCAM_KEY_PASSWORD` from `~/.gradle/gradle.properties`. No keys live in this repo.
