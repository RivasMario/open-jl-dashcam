# Post-game analysis: ATOTO head unit + bundled USB dashcam

Field notes from one unit, December 2026. Everything here was either **observed** on the device over ADB, or **read in code** from the vendor app/library. Claims made by other people are labelled as such. Nothing here is a guess dressed up as a finding.

## Device

| | |
|---|---|
| Head unit | ATOTO, NWD "Carkit" firmware on an ASR ASR8662 "lark" SoC (`ro.product.model=LarkEVB`). App naming suggests the S9 series. |
| Android | 15, build `SL32_YS_S217101-20260929`, security patch 2025-02-05, `user/dev-keys` |
| MCU | `DQ7603-20260627-V1.92_FF` |
| Dashcam | Jieli-based USB cam, VID `0x1902` PID `0x3241`, driven by `com.fvision.camera` 1108_v3.0.1 |

This is **not** the FYT/UIS7862 platform covered by most ATOTO S8 write-ups. None of the FYT `com.syu.*` packages are present.

## Severity summary

| # | Finding | Where | Evidence | Severity |
|---|---|---|---|---|
| 1 | Dashcam app sends camera UID + device info to a Chinese server over plaintext HTTP | `com.fvision.camera` | code | High |
| 2 | Vendor can remotely black out the dashcam's live view per camera | `com.fvision.camera` | code | High |
| 3 | Dashcam app can download and install APKs over plaintext HTTP | `com.fvision.camera` | code + manifest | High |
| 4 | Network ADB is exposed on a fixed port with no pairing step | firmware | observed | High (on untrusted WiFi) |
| 5 | Preinstalled remote vehicle tracking (TrackHu) | `org.atoto.gps` | preinstalled | Medium (opt-in service, but shipped) |
| 6 | Three third-party FOTA updaters with system privileges | `com.abupdate.fota_*` | preinstalled | Medium |
| 7 | China-region system defaults | firmware | observed | Low / informational |
| 8 | Wireless CarPlay/AA silently kills the unit's WiFi | `com.zjinnova.zlink` | observed | Functional |
| 9 | Dashcam app hijacks the screen on every ignition | `com.fvision.camera` | observed | Functional |
| 10 | Over-permissioned dashcam app | `com.fvision.camera` | manifest | Medium |

## Details

### 1. Phone-home from the dashcam app
`MainPresenter` waits 10 s, then sends a plaintext `GET` to
`http://www.huiying616.com/watch/index.php?r=api/package/get-sanction&...`. The request carries:

- `recorder_id`: the camera's unique ID, read over USB (op 26)
- recorder firmware version and app version
- `car_pad_model` (`Build.MODEL`) and Android version
- `local_vendor_id` / `local_vendor_name`: which reseller the camera was made for

The `imei` and `gps_address` fields exist in the request but are sent **empty** in this build. The plumbing is there; this version just doesn't fill them.

A second endpoint, `http://apicloud.mob.com/v1/mobile/address/query?`, is a MobTech phone-number location lookup.

### 2. Remote "sanction" switch
The server replies `{"status":true,"data":{"is_sanction":1}}`. The app stores the flag and shows `sanction_tips`, a 500×300 dp dark box drawn over the centre of the live video. The log text `制裁请求成功` means "sanction request succeeded". This is a remote off-switch for grey-market or out-of-region units. Your dashcam's view can be blocked by someone else's server.

### 3. Unsigned self-update path
`/package/check-update&` runs over HTTP with no TLS, and the app holds `REQUEST_INSTALL_PACKAGES`. Anyone who can tamper with the network path (a rogue hotspot, DNS hijack) can offer an "update". Android would still show an install prompt, so this isn't silent, but nothing checks that the APK actually came from the vendor.

### 4. ADB on a fixed port without pairing
After turning on Wireless debugging, the unit advertised `_adb._tcp` (legacy, non-TLS) on **port 6688** (`service.adb.tcp.port=6688`), alongside the normal TLS wireless-debugging port. Connecting to 6688 needed only the RSA "Allow" prompt. There was no pairing code, unlike stock Android 11+ wireless debugging.

A separate X10 project (`brandonjank/ATOTO-X10-Debloat`, SECURITY.md) reports a related weakness: their stock firmware **accepted a never-paired ADB TLS client**. A different FYT-based S8 tool (`lrehmann/atoto-adb-via-wifi`) shows that any installed app can ask the FYT `com.syu.ms` ToolkitService to open ADB on 5555. These are three different firmware families with three different ADB weaknesses.

**Mitigation:** only enable debugging on a network you control, and turn it off afterwards.

### 5. TrackHu remote tracking
`org.atoto.gps` (`/system/app/TrackHu`) is preinstalled. ATOTO markets TrackHu as a vehicle-tracking feature. It was not seen sending anything in the captured logs, but it ships enabled at the system level. The X10 project lists it as "remote vehicle tracking".

**Mitigation:** `pm disable-user --user 0 org.atoto.gps`

Note: the widely shared report of "GPS to China every 25 s" (`com.syu.ss` → `39.108.148.86:8211`) is about **FYT S8 firmware**. That package isn't on this unit.

### 6. FOTA updaters
`com.abupdate.fota_demo_iot`, `..._can` and `..._mcu` are three system updaters, for Android, the CAN box and the MCU. They're system apps, so they can push firmware to the car-interface MCU. They were disabled here. Re-enable them only to take an official update.

### 7. China-region defaults
- `persist.sys.timezone=Asia/Shanghai` (confidence 100) on a US unit (US locale and carrier).
- Connectivity and captive-portal checks hit `connectivitycheck.gstatic.cn`, `www.google.cn` and `www.googleapis.cn`.
- TXZ (`com.txznet.*`) cloud voice stack is preinstalled. It was disabled out of the box on this unit.

These suggest the firmware is a China build lightly localised. They aren't malicious by themselves.

### 8. ZLink kills WiFi
`com.zjinnova.zlink` (wireless CarPlay/AA) calls `startTetheredHotspot`. The WiFi chip can't run AP and STA at the same time (`WifiActiveModeWarden: mutex close`), so the head unit drops its WiFi client connection every time ZLink looks for a phone. Users see this as "WiFi turns itself off after I start the car".

### 9. Screen hijack
The cam re-enumerates on every head-unit wake: 15 `USB_DEVICE_ATTACHED` events in about 4 days. The app's intent filter launches `GuideActivity` full screen each time, on top of navigation or CarPlay. The head unit's own kernel service force-stopped it 12 times in the same window, and it restarted itself each time.

### 10. Permissions
The dashcam app requests `RECORD_AUDIO`, `ACCESS_FINE_LOCATION`, `READ_PHONE_STATE`, `SYSTEM_ALERT_WINDOW`, `REQUEST_INSTALL_PACKAGES`, `RECEIVE_BOOT_COMPLETED` and `GET_TASKS`, with `targetSdk 26`. That old target exempts it from most modern runtime-permission and background limits. Its boot receiver listens for 11 broadcasts, including FYT `com.syu.ms` ACC events, so the same APK is shipped across head-unit brands.

## What was NOT found
- No vendor app traffic was seen in the captured logcat window, apart from Google services (`*:5228`, GMS push). Logcat doesn't record per-app sockets, and the unit was offline most of the time. Absence here is **not** proof of no traffic. A pcap from the hotspot side is the next step.
- No contacts, SMS or call-log harvesting found in the dashcam app.
- Couldn't yet check this unit for the stock `su 0,2000` route the X10 project documents.

## What was done on this unit
Disabled with `pm disable-user`, reversible with `pm enable`: `org.atoto.gps`, `com.abupdate.fota_demo_iot{,_can,_mcu}`, `com.aidl.atoto.store`, `net.esimx.lpaui`, `com.atoto.speechtotext`, `com.nwd.ysvoiceadapter`, plus bloat (Japanese/Pinyin IMEs, `com.android.egg`, `com.nwd.tv`, `com.nwd.pdfmanual`). Kept: ZLink, CAN, cameras, DSP, ATOTO keepalive/vendor/hub services.

## Next steps
1. Packet capture on the hotspot side for 24 h of normal driving, to see what actually leaves the unit.
2. Check for `su` / privileged command routes on NWD firmware.
3. Replace `com.fvision.camera` with the offline app from this repo.
