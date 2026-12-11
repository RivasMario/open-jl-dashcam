<p align="center">
  <img src="docs/logo.png" alt="Open Dashcam logo" width="128" />
</p>

<h1 align="center">Open Dashcam (<code>open-jl-dashcam</code>)</h1>

<p align="center">
  <strong>A clean, offline, open-source replacement for FVision (<code>com.fvision.camera</code>) &amp; an ATOTO head-unit spyware audit toolkit.</strong><br />
  Drives cheap Jieli USB dashcams (VID <code>0x1902</code>, PID <code>0x3241</code> / <code>0x3333</code>) sold with ATOTO, FYT, Joying, Dasaita, and other Android car head units — with <strong>zero internet permission</strong>.
</p>

<p align="center">
  <a href="https://github.com/RivasMario/open-jl-dashcam/releases/latest"><strong>Download Latest Android APK</strong></a>
  &nbsp;&middot;&nbsp;
  <a href="docs/head-unit-findings.md">ATOTO &amp; Dashcam Security Audit</a>
  &nbsp;&middot;&nbsp;
  <a href="docs/ATOTO_HARDENING.md">ATOTO Hardening Guide</a>
  &nbsp;&middot;&nbsp;
  <a href="PRIVACY_POLICY.md">Privacy Policy</a>
</p>

---

## Download & Install (Android Head Unit)

<table>
  <tr>
    <td align="center" width="190">
      <a href="https://github.com/RivasMario/open-jl-dashcam/releases/latest">
        <img src="docs/download-qr.png" alt="Scan to download Open Dashcam APK" width="150" />
      </a>
      <br />
      <sub><strong>Scan to download</strong><br />Latest GitHub Release</sub>
    </td>
    <td>
      <ol>
        <li>Download <code>open-dashcam-*.apk</code> from <a href="https://github.com/RivasMario/open-jl-dashcam/releases/latest"><strong>Releases</strong></a> (or scan the QR code) and install it on your head unit (<code>adb install open-dashcam-*.apk</code>).</li>
        <li>Disable the stock FVision app so it stops fighting for USB access: <code>adb shell pm disable-user --user 0 com.fvision.camera</code> (or use <strong>Settings &rarr; Camera ownership</strong> inside the app).</li>
        <li>Plug in your USB dashcam and choose <strong>Open Dashcam &rarr; Always</strong>.</li>
      </ol>
      <p>
        <sub><strong>Play Protect note:</strong> Until the app is listed on Google Play or F-Droid, Android Play Protect warns about any APK signed with a new developer key ("Unrecognized developer / Unsafe app blocked"). Tap <strong>More details &rarr; Install anyway</strong> and verify the hash against <code>SHA256SUMS.txt</code>.</sub>
      </p>
    </td>
  </tr>
</table>

> **Beta status (`v0.2.0`):** Builds cleanly, passes all Kotlin &amp; Python unit tests, and includes a built-in **Demo Mode** (live feed + mock SD clips). **Live camera hardware verification is next** — reports and `lsusb -v` / `usbmon` captures from different camera models are very welcome!

---

## Why Replace the Stock FVision Dashcam App?

Static and runtime analysis of `com.fvision.camera` (Huiying `1108_v3.0.1`) revealed serious privacy and usability issues — full evidence in [docs/head-unit-findings.md](docs/head-unit-findings.md):

| Behavior | Stock FVision App (`com.fvision.camera`) | **Open Dashcam** |
|---|---|---|
| **Internet permission** | Yes — sends camera UID, model &amp; Android version over **plaintext HTTP** to `huiying616.com` | **None** — OS blocks every network socket |
| **Remote kill / blackout switch** | Server can reply `is_sanction=1` to black out your live video feed | **Impossible** — completely offline |
| **Unsigned self-updater** | Downloads APKs over plaintext HTTP with `REQUEST_INSTALL_PACKAGES` | **None** |
| **Hijacks your screen on ignition** | Launches full screen on top of CarPlay / Android Auto / Maps every drive | **Never** (opt-in only, off by default) |
| **Permissions** | Mic, fine location, phone state, draw over apps, boot receiver, install APKs | **USB only** (location strictly opt-in for on-device speed stamp) |
| **Native code** | Stripped 32-bit-only vendor `.so` + old libusb | **100% pure Kotlin**, 64-bit safe, MIT open source |

---

## Screenshots

| Live view (demo feed) | Settings |
|---|---|
| ![Live view](docs/screenshots/live-demo.png) | ![Settings](docs/screenshots/settings.png) |
| ![No camera](docs/screenshots/no-camera.png) | ![Camera and privacy](docs/screenshots/settings-camera.png) |

---

## Features

- **Live view &amp; car-safe controls:** Large touch targets for Record on/off, Lock/protect clip, Mic mute, and Snapshot.
- **Clip Browser (`v0.2.0`):** List SD card recordings (All / Locked / Photos), download clips directly to `Download/OpenDashcam` or `Pictures/OpenDashcam` via MediaStore, lock/protect clips, and delete clips with confirmation.
- **SD Card Format:** Two-step confirmation dialog in Settings.
- **Automatic clock sync &amp; optional speed stamp:** Syncs camera clock over USB; if you opt in to speed stamp, only the integer km/h value is sent locally over USB (never coordinates, never online).
- **PC Prototype CLI (`tools/jlcam.py`):** Probe camera, inspect status, capture JPEG frames, and inspect protocol packets from Linux/Windows/macOS.

---

## ATOTO Head-Unit Spyware Audit &amp; Debloat Tool

This repo also includes **[`tools/atoto_audit.py`](tools/atoto_audit.py)** (zero-dependency Python) and **[`docs/ATOTO_HARDENING.md`](docs/ATOTO_HARDENING.md)** for auditing and cleaning Android car head units across **both** major ATOTO firmware families:

- **NWD / ASR8662 ("lark", Android 15):** Disables TrackHu (`org.atoto.gps`), FVision (`com.fvision.camera`), third-party FOTA updaters (`com.abupdate.fota_*`), ATOTO Store, and bloat while **protecting** ZLink (CarPlay/AA), CAN, MCU, DSP, backup camera, and steering-wheel controls.
- **FYT / UIS7862 &amp; 8581 (ATOTO S8 / Joying / Dasaita, Android 10):** Targets known telemetry packages (`com.syu.ss` GPS reporter, `com.envo.monoauth`), warns before touching activation packages (`com.syu.us`), and documents AFWall+ UID 1000 firewalling.
- **Works offline on pulled APKs:** `python tools/atoto_audit.py scan-apk ./pulled_apks` scans APKs for plaintext `http://` URLs, hardcoded public IPv4 addresses, known tracker domains, and dangerous permissions.
- **Safe &amp; reversible:** `debloat` defaults to `--dry-run` and writes a one-command `pm enable` rollback script when run with `--apply`.

---

## Repository Layout

| File | What |
|---|---|
| `app/` | Pure Kotlin + Jetpack Compose Android app (zero `INTERNET` permission) |
| [`PROTOCOL.md`](PROTOCOL.md) | Clean-room Jieli USB SCSI `READ(10)`/`WRITE(10)` protocol spec (probe, LBA map, streaming, ops 0–48) |
| [`DESIGN.md`](DESIGN.md) | Security rules and replacement app architecture |
| [`tools/jlcam.py`](tools/jlcam.py) | PC/laptop Python CLI (`probe`, `status`, `cmd`, `grab`, `stream`, offline `demo-parse`) |
| [`tools/atoto_audit.py`](tools/atoto_audit.py) | Offline APK spyware scanner + reversible ADB debloat/restore CLI (NWD &amp; FYT) |
| [`docs/ATOTO_HARDENING.md`](docs/ATOTO_HARDENING.md) | Step-by-step ATOTO privacy hardening, ADB lockdown, and hotspot pcap guide |
| [`docs/head-unit-findings.md`](docs/head-unit-findings.md) | Field security audit of an ATOTO ASR8662 head unit and `com.fvision.camera` |
| [`PRIVACY_POLICY.md`](PRIVACY_POLICY.md) &amp; [`docs/STORE_RELEASE.md`](docs/STORE_RELEASE.md) | Store-ready privacy policy, Fastlane metadata (`fastlane/metadata/`), and Play Store / F-Droid publishing guide |
| `tools/resolve_pic.py` &amp; `tools/ghidra/*.java` | Original ARM PIC resolver and headless Ghidra RE helper scripts |

This repository contains **no vendor code or binaries**. Everything is an original clean-room specification or original tooling.

## Build From Source

```bash
./gradlew testDebugUnitTest assembleDebug   # JDK 17+ and Android SDK (platform 35)
python -m pytest tools/test_jlcam.py tools/test_atoto_audit.py -v
```

Release signing reads `OPENDASHCAM_KEYSTORE`, `OPENDASHCAM_KEY_ALIAS` and `OPENDASHCAM_KEY_PASSWORD` from `~/.gradle/gradle.properties`. No keys live in this repo.

## Related Spyware-Free Hardware Replacements

- **[open-thermal-print](https://github.com/RivasMario/open-thermal-print)** — Tracker-free, Bluetooth-only replacement for Fun Print &amp; iPrint for cheap BLE mini thermal printers (MXW01, V5G, X6, classic cat printers).

## Contributing &amp; License

Open an issue with your camera's `lsusb -v` output, head-unit model, and (ideally) a `usbmon` capture. Please do not attach vendor APKs or decompiled vendor source.

MIT — see [LICENSE](LICENSE).
