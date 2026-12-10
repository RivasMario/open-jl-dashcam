# open-jl-dashcam

An open, offline replacement for the stock Android app that drives cheap **USB dashcams built on Jieli recorders** (USB VID `0x1902`, PID `0x3241` / `0x3333`). These cams are sold with many Android car head units (ATOTO, FYT/Joying/Dasaita-style units and others). Their stock app usually ships as `com.fvision.camera` ("FVision", by Huiying).

Status: **protocol documented, app not written yet.** Help is welcome, especially wire captures from different camera models.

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
| [`PROTOCOL.md`](PROTOCOL.md) | The USB protocol: SCSI `READ(10)`/`WRITE(10)` to magic LBAs on bulk endpoints `0x01`/`0x81`. Covers the probe, LBA map, command framing, opcode table, streaming loop and state-block fields. |
| [`DESIGN.md`](DESIGN.md) | Plan for the replacement app: no `INTERNET` permission, minimal permissions, no auto-launch, no native vendor code. |
| `tools/resolve_pic.py` | Resolves Ghidra `DAT_x + 0xY` PIC expressions in ARM `.so` decompiles to GOT symbol names. |
| [`docs/head-unit-findings.md`](docs/head-unit-findings.md) | Post-game analysis of the ATOTO head unit and the dashcam app: phone-home, remote blackout switch, ADB exposure, tracking, China-region defaults. |
| `tools/ghidra/*.java` | Headless Ghidra scripts: dump JNI exports plus callees, decompile by name or address, list functions. |

This repo contains **no vendor code or binaries**. Everything is an original description or original tooling. To reproduce the analysis, pull the APK from your own head unit (`adb shell pm path com.fvision.camera`, then `adb pull`) and run the Ghidra scripts against `lib/armeabi-v7a/libuvccamera-lib.so`.

## Roadmap

1. Confirm the protocol on the wire (`usbmon` + Wireshark with the cam plugged into Linux).
2. `tools/jlcam.py`: pyusb proof of concept for live JPEG frames and the REC/LOCK/MUTE toggles.
3. Android app in Kotlin: live view, controls, clock sync, clip browser and download, SD format. Built for F-Droid / Play Store, with no network permission.

## Contributing

Open an issue with your camera's `lsusb -v` output, the head-unit model, and (ideally) a `usbmon` capture. Don't attach vendor APKs or decompiled vendor source.

## License

MIT. See [LICENSE](LICENSE).
