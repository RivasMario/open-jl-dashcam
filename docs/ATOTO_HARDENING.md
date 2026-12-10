# ATOTO Head-Unit Hardening & Audit Guide

A practical, reversible guide for auditing and hardening ATOTO Android head units alongside a bundled Jieli USB dashcam. Covers both major ATOTO hardware/firmware families:

| Platform | Typical Models | SoC / Android | Characteristic Packages |
|---|---|---|---|
| **NWD ("lark")** | ATOTO S9-series / newer vehicle-specific units | ASR ASR8662 (`ro.product.model=LarkEVB`), Android 15 | `com.nwd.*`, `org.atoto.*`, `com.abupdate.fota_*` |
| **FYT** | ATOTO S8 / Joying / Dasaita | Spreadtrum UIS7862 / 8581, Android 10 | `com.syu.*`, `com.envo.monoauth` |

> **All package disables below use `pm disable-user --user 0` and are 100% reversible with `pm enable`.** Do not uninstall system packages or disable core MCU/CAN/DSP/ZLink services.

---

## 1. Connect Safely Over ADB (and Lock It Down Afterwards)

Only enable debugging while connected to a **trusted, isolated network** (for example, your phone's hotspot or a private bench SSID)—never on public or shared Wi-Fi.

### NWD / ASR8662 (Android 15)
- Enabling *Wireless debugging* on observed NWD firmware exposes **legacy unencrypted `_adb._tcp` on TCP port `6688`** (`service.adb.tcp.port=6688`) alongside TLS wireless debugging, requiring no pairing code—only the on-screen RSA prompt.
- Connect:
  ```bash
  adb connect <head-unit-ip>:6688
  ```
- **When finished**, turn off *Wireless debugging* and *USB debugging* in Developer Options, then verify `service.adb.tcp.port` is cleared or reboot the head unit.

### FYT / UIS7862 (S8, Android 10)
- Stock FYT S8 firmware normally blocks USB ADB, but public research (`atoto-adb-via-wifi`) shows that `com.syu.ms` (`ToolkitService`) can open legacy ADB on **TCP port `5555`**.
- Connect:
  ```bash
  adb connect <head-unit-ip>:5555
  ```
- **When finished**, close TCP ADB immediately:
  ```bash
  adb usb
  # or reboot the head unit and confirm port 5555 is no longer reachable
  ```

---

## 2. Inspect the Unit & Audit Vendor APKs Offline

`tools/atoto_audit.py` requires only Python 3.12+ (zero third-party dependencies).

### Step A: Read-only platform & security check
```bash
python tools/atoto_audit.py inspect
```
This detects **NWD vs FYT** automatically and checks:
- `service.adb.tcp.port` (warns if port 6688 or 5555 is exposed)
- `persist.sys.timezone` (flags China-region default `Asia/Shanghai`)
- Captive portal URLs (`connectivitycheck.gstatic.cn`, `google.cn`)
- Presence of `su` binaries
- Which telemetry, FOTA, bloat, and protected core packages are installed and enabled

### Step B: Pull vendor APKs and scan them completely offline
```bash
python tools/atoto_audit.py pull-vendor --out-dir ./pulled_apks
python tools/atoto_audit.py scan-apk ./pulled_apks --out audit_report.md
```
`scan-apk` inspects `AndroidManifest.xml` (binary AXML string pool), `classes*.dex`, `resources.arsc`, `assets/`, and native `lib/**/*.so` binaries offline for:
- Plaintext `http://` endpoints (excluding standard XML schema namespaces)
- Hardcoded public IPv4 addresses (including `39.108.148.86:8211` and `120.79.53.92:8080`)
- Known telematics, ad, tracking, and FOTA domains (`huiying616.com`, `gs-car.com.cn`, `carsql.com`, `mob.com`, `igexin.com`, `dcloud.io`, `bytedance.com`, `aliyuncs.com`, `gstatic.cn`, `abupdate.com`, etc.)
- High-risk permissions (`REQUEST_INSTALL_PACKAGES`, `SYSTEM_ALERT_WINDOW`, `READ_PHONE_STATE`, `RECORD_AUDIO`, `ACCESS_FINE_LOCATION`, `RECEIVE_BOOT_COMPLETED`)

> Tip: `scan-apk` works without ADB on any local APK file or folder (`--format markdown` or `--format json`).

---

## 3. Reversible Debloating

Always preview first—`debloat` defaults to `--dry-run` unless `--apply` is passed:

```bash
# Preview commands for auto-detected platform (safe, read-only)
python tools/atoto_audit.py debloat --profile auto

# Include optional safe bloat (unused IMEs, Easter egg, PDF manual, vendor TV/voice)
python tools/atoto_audit.py debloat --profile auto --include-bloat

# Apply and save a rollback script
python tools/atoto_audit.py debloat --profile auto --apply --rollback-script rollback.sh
```

To undo everything at any time:
```bash
python tools/atoto_audit.py restore --profile nwd --apply   # or --profile fyt
# or run the generated rollback script:
sh rollback.sh
```

### NWD / ASR8662 Package Breakdown
- **Disable (primary):**
  - `org.atoto.gps` — TrackHu remote vehicle tracking
  - `com.fvision.camera` — Bundled USB dashcam app (plaintext HTTP telemetry to `huiying616.com`, remote blackout "sanction" switch, unsigned HTTP self-update, USB screen hijack)
  - `com.abupdate.fota_demo_iot`, `com.abupdate.fota_demo_iot_can`, `com.abupdate.fota_demo_iot_mcu` — System-privileged FOTA updaters (re-enable temporarily if taking an official update)
  - `com.aidl.atoto.store`, `net.esimx.lpaui`, `com.atoto.speechtotext`, `com.nwd.ysvoiceadapter`
- **Optional bloat (`--include-bloat`):** `com.android.egg`, `com.nwd.tv`, `com.nwd.pdfmanual`, unused Japanese/Pinyin IMEs
- **DO NOT DISABLE:** `com.zjinnova.zlink` (CarPlay/Android Auto), CAN bus (`com.nwd.can*`), DSP/EQ (`com.nwd.dsp*`), backup/reverse camera services, and ATOTO keepalive/vendor/hub core services.

### FYT / UIS7862 (S8) Package Breakdown
- **Disable (primary):**
  - `com.syu.ss` — Documented sending periodic GPS/telemetry beacons to `39.108.148.86:8211`
  - `com.envo.monoauth` — Documented contacting `120.79.53.92:8080`
  - `com.fvision.camera` — If bundled USB dashcam app is present
- **AUDIT / FIREWALL — DO NOT BLINDLY DISABLE:**
  - `com.syu.us` — May handle FYT system licensing/activation. Audit its traffic and firewall its destinations rather than blindly disabling it.
  - `com.syu.ms` — Core MCU/ToolkitService required for hardware buttons, CAN, and audio. Never disable it; instead lock down Wi-Fi ADB and firewall egress.
- **DO NOT DISABLE:** `com.syu.ms`, `com.syu.canbus`, `com.syu.eq`, `com.zjinnova.zlink`.

---

## 4. Fix China-Region System Defaults (Optional)

If `inspect` reports `Asia/Shanghai` or `*.gstatic.cn` captive portal endpoints on a non-China unit:

```bash
# Set timezone (example: America/Los_Angeles)
adb shell service call alarm 3 s16 America/Los_Angeles

# Switch captive portal checks to standard global endpoints
adb shell settings put global captive_portal_http_url http://connectivitycheck.gstatic.com/generate_204
adb shell settings put global captive_portal_https_url https://connectivitycheck.gstatic.com/generate_204
```

*(Note: on NWD units, `com.zjinnova.zlink` creates a tethered Wi-Fi hotspot for wireless CarPlay/Android Auto, which drops the head unit's STA Wi-Fi connection due to single-radio AP/STA mutex contention—this is normal hardware behavior, not a captive-portal failure.)*

---

## 5. Replace `com.fvision.camera` with Open Dashcam

The bundled `com.fvision.camera` APK requests `INTERNET`, `REQUEST_INSTALL_PACKAGES`, `SYSTEM_ALERT_WINDOW`, `RECORD_AUDIO`, `ACCESS_FINE_LOCATION`, and `READ_PHONE_STATE` while running at `targetSdk 26`, phones home over plaintext HTTP to `huiying616.com` with your camera UID, supports a remote blackout "sanction" overlay, and hijacks the screen on every ignition wake.

1. Disable it reversibly:
   ```bash
   adb shell pm disable-user --user 0 com.fvision.camera
   ```
2. Build and install Open Dashcam from this repository (`./gradlew installDebug` or sideload the signed APK). Open Dashcam speaks directly to the Jieli USB camera (`0x1902:0x3241` / `0x3333`) over local USB Mass Storage SCSI BOT with **no network permissions**.

---

## 6. Network Verification (Hotspot `tcpdump` / Wireshark Capture)

Logcat does **not** capture per-app sockets. To verify what actually leaves the head unit during normal driving, capture packets on the router/hotspot side (a travel router running OpenWrt, a Linux laptop hotspot, or a Raspberry Pi AP) over a 24-hour / multi-trip window:

```bash
# On an OpenWrt travel router or Linux hotspot (replace wlan0 with the AP interface)
tcpdump -i wlan0 -s 0 -w atoto_drive_capture.pcap \
  'not (port 5353 or arp)'
```

Open `atoto_drive_capture.pcap` in Wireshark and check these display filters:
- **All DNS lookups:** `dns.qry.name`
- **All plaintext HTTP requests:** `http.request`
- **Non-HTTPS / unusual TCP ports (e.g., 8211, 8080, 6688, 5555):**
  `tcp.flags.syn == 1 and tcp.flags.ack == 0 and !(tcp.dstport in {80, 443, 5228})`
- **Known telemetry IPs / domains:**
  `ip.addr == 39.108.148.86 or ip.addr == 120.79.53.92 or dns.qry.name contains "huiying616" or dns.qry.name contains "gs-car" or dns.qry.name contains "carsql" or dns.qry.name contains "abupdate" or dns.qry.name contains "mob.com"`

If anything unexpected phones home, pull that APK with `pull-vendor` and inspect it with `scan-apk`.

---

## 7. Firewalling & the System UID 1000 Caveat

Many vendor services on both FYT (`com.syu.*`) and NWD (`org.atoto.gps`, `com.abupdate.fota_*`, `com.nwd.*`) are signed with the platform key and run as **shared UID 1000 (`android.uid.system`)**.

**Why per-app UID firewalls (AFWall+, NetGuard, etc.) have a blind spot:**
- Android/Linux netfilter `--uid-owner` rules operate on **UID**, not package name.
- Blocking UID `1000` in AFWall+ blocks *all* system-UID services together (potentially breaking time sync, captive portal checks, or vendor features you want to keep).
- Allowing UID `1000` allows *every* platform-signed vendor app—including `com.syu.ss` or `com.syu.us`—to bypass per-app blocks.

**Recommended layered mitigations:**
1. **Disable unnecessary telemetry packages first** via `pm disable-user --user 0` (stops them from running at all, regardless of UID 1000).
2. **Block specific destination IPs/ports** (on rooted units via AFWall+ custom `iptables` script, or on your hotspot/travel router):
   ```sh
   # Example iptables custom rules (AFWall+ custom script or router firewall)
   iptables -I OUTPUT -d 39.108.148.86 -j REJECT
   iptables -I OUTPUT -d 120.79.53.92 -j REJECT
   ```
3. **DNS sinkholing (no root required):** Point Android *Private DNS* (Settings -> Network -> Private DNS) or your travel router's DNS (NextDNS / AdGuard DNS / Pi-hole) to a blocklist that sinks `huiying616.com`, `gs-car.com.cn`, `carsql.com`, `abupdate.com`, `adups.com`, `apicloud.mob.com`, and `igexin.com`.
4. **Offline-by-default operation:** If you primarily use wireless CarPlay / Android Auto via ZLink, the head unit itself rarely needs continuous internet access at all—keep its Wi-Fi client disconnected except when you explicitly tether for updates.
