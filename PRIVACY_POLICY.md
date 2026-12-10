# Privacy Policy — Open Dashcam

**Effective Date:** December 10, 2026  
**Application:** Open Dashcam (`io.github.rivasmario.opendashcam`)  
**Repository:** https://github.com/RivasMario/open-jl-dashcam

## Summary

**Open Dashcam collects, stores, and transmits zero personal data.**  
The app is 100% offline. It contains no advertisements, no analytics, no crash-reporting SDKs, no cloud accounts, and no server communication.

## No Internet Permission

Open Dashcam deliberately does **not** request Android's `INTERNET` permission. Without this permission, the Android operating system blocks the app from opening any network socket, ensuring the app cannot phone home or transmit data over the network.

## Permissions and How They Are Used

| Permission / Capability | Required? | Purpose |
|---|---|---|
| `ACCESS_FINE_LOCATION` | Optional (off by default) | Requested **only** if you explicitly enable **"Stamp speed on video"** in Settings. When enabled and a compatible USB dashcam is connected in the foreground, the app reads your device's speed (in km/h) strictly on-device and sends only that integer speed value over the local USB cable so the dashcam hardware can stamp it onto video recorded on the camera's SD card. GPS coordinates (latitude/longitude) are never sent to the camera, logged, stored, or transmitted anywhere. |
| USB Host (`android.hardware.usb.host`) | Optional feature | Communicates directly over a physical USB cable with supported Jieli-based USB dashcams (`VID 0x1902`, `PID 0x3241` / `0x3333`) for live preview, recording control, clock synchronization, and snapshots. |
| Package Queries (`com.fvision.camera`, `com.fvacv.camera`) | Manifest declaration | Used strictly on-device in **Settings -> Camera ownership** to check whether the stock vendor app is still enabled and help you open its Android App Info page to stop it from hijacking USB attachment. |

## On-Device Storage

- App settings (such as auto-open behavior and speed-stamp preference) are stored strictly on-device with `android:allowBackup="false"` so settings are not backed up to cloud servers.
- Dashcam video recordings are stored on the camera's own SD card (not uploaded by this app).
- You can clear all local settings at any time by clearing app data or uninstalling Open Dashcam.

## Third-Party Services

Open Dashcam uses **no** third-party tracking, advertising, analytics, or remote-control services.

## Children's Privacy

Open Dashcam collects no personal information from any user.

## Changes to This Policy

Any future updates to this policy will be published in this repository with a revised effective date.

## Contact

Open Dashcam is open-source software licensed under the MIT License. Questions or privacy concerns can be reported at:  
https://github.com/RivasMario/open-jl-dashcam/issues
