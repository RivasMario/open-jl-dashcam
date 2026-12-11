# Replacement app — design

Goal: a small app that does what `com.fvision.camera` does for this dashcam, and nothing else.

## Security requirements (hard rules)

| Rule | How it's enforced |
|---|---|
| No network at all | No `INTERNET` permission in the manifest, so the OS blocks every socket. No update check, no sanction check, no analytics SDK. |
| Minimal permissions | Only USB host access (runtime grant via `UsbManager`), `FOREGROUND_SERVICE` + `FOREGROUND_SERVICE_CONNECTED_DEVICE` (only while recording or downloading), and `POST_NOTIFICATIONS`. No mic, location, phone state, overlay, package installs or boot receiver. |
| Doesn't steal the screen | No `USB_DEVICE_ATTACHED` launcher intent by default. A setting can enable "open on attach", off by default. |
| Downloads stay local | Clips are saved to app-scoped storage or a folder the user picks (SAF). No `WRITE_EXTERNAL_STORAGE`. |
| Untrusted device input | Every length and offset read from the cam is bounds-checked before use. The frame parser is pure Kotlin (no native code) and runs on its own thread with a size cap per frame. |
| Reproducible | Open source, Gradle build, signed with my own key. Debuggable builds are kept separate from the release build. |

## Stack

- Kotlin, minSdk 29, targetSdk 35, 64-bit-safe (no vendor `.so`).
- `android.hardware.usb` host API for bulk and control transfers.
- Live view: MJPEG frames → `BitmapFactory`/`ImageDecoder` → `SurfaceView`. Upgrade to `MediaCodec` only if the cam turns out to send H.264.
- Jetpack Compose UI with large touch targets for in-car use.

## Features (v1)

1. Detect the cam (VID `0x1902`, PID `0x3241`/`0x3333`) and request permission.
2. Live view.
3. Buttons: record on/off, mic mute, lock current clip, snapshot.
4. Sync the cam's clock to the head unit (`CAM_SET_TIME`, opcode 11).
5. File browser: list, play back, download, delete, lock.
6. Format the SD card (with a confirm step).

Out of scope for v1: ADAS/lane overlay, dashcam firmware upgrade.

## Protocol work needed first

The command set is known from `util/Cmd_Const.java`, for example `CAM_SET_REC=1`, `CAM_SET_LOCK=2`, `CAM_SET_MUTE=6`, `CAM_SET_PICTURE=7`, `CAM_SET_TIME=11`, `CAM_SET_FORMAT=15`, `CAM_SET_DEL_FILE=18`, `CAM_GET_DVR_UID=26`, `CAM_GET_VENDOR=28`. The calls go `CmdManager.sendCommand(op, len, buf)` → `UvcCamera.sendCmd(-1, op, -1, -1, len, buf)` → `nativeSendCmd`.

What's unknown is the **wire format** inside `libuvccamera-lib.so`. The device presents as Mass Storage, so the likely candidate is vendor SCSI CDBs inside Bulk-Only Transport (`USBC` CBW / `USBS` CSW). That's common on Jieli recorders.

Steps:
1. **Ghidra** on `lib/armeabi-v7a/libuvccamera-lib.so`. Start at `nativeSendCmd` (0x1f209), `nativeInitEndPointCamera` (0x1e8f1), `startPreview` (0x1ef71) and `nativeGetFile` (0x1f9d5). Recover the CDB layout, frame header, and the endpoints/ioctls used.
2. **Capture**: plug the cam into the Fedora laptop and record traffic with `usbmon` + Wireshark while the stock app runs on the head unit, or replay the commands from a script.
3. **Laptop prototype** (`tools/jlcam.py`, pyusb): live frames to a window, the record toggle, and a file list. Fast to iterate, and it proves the protocol before writing any Android code.
4. **Android app**: port the proven protocol to Kotlin.

## Install on the head unit

Install with `adb install` (or from a store), then run `adb shell pm disable-user --user 0 com.fvision.camera` so the stock app doesn't fight the new one for the USB device.

## Opt-in home-server clip off-load (`sync` flavor)

Implemented in v0.3.0 as a separate Gradle product flavor (`flavorDimensions += "network"`) so the default build stays strictly zero-network:

- **`offline` flavor (default, `io.github.rivasmario.opendashcam`)**: zero `INTERNET`, `ACCESS_NETWORK_STATE`, or `ACCESS_WIFI_STATE` permissions. Uses a no-op `PlatformSyncController` with zero network imports, and CI/Release workflows fail the build if any network permission ever enters its merged manifest.
- **`sync` flavor (opt-in, `io.github.rivasmario.opendashcam.sync`, app name `Open Dashcam Sync`)**: declares `INTERNET`, `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE`, and `POST_NOTIFICATIONS` exclusively in `app/src/sync/AndroidManifest.xml`.
- **Upload path**: pure Java stdlib (`java.net.HttpURLConnection`) WebDAV `PUT` (with optional Basic Auth) to the owner's own server — no third-party cloud and no heavy networking libraries.
- **Planner rules (`SyncPlanner`, JVM unit-tested)**:
  - Matches an optional home Wi-Fi SSID (case-insensitive, stripping Android quotes and refusing `<unknown ssid>` when a specific SSID is configured).
  - Prioritizes protected (`LOK`/`LOB`) clips first, then newest-first, skipping already-uploaded filenames.
  - Optional cellular SIM upload with a configurable monthly MB cap and protected-clips-only enforced by default.
  - Rejects non-`http://`/`https://` URLs and unsafe clip filenames.
- **Notifications**: posts a local Android completion notification (guarded for `POST_NOTIFICATIONS` on API 33+) and optionally `POST`s a plain-text summary to the owner's own webhook (e.g. self-hosted `ntfy` or Gotify).
