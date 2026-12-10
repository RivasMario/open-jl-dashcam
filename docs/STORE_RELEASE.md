# Store Release Checklist — Open Dashcam

Practical release checklist for publishing **Open Dashcam** (`io.github.rivasmario.opendashcam`) on **Google Play** and **F-Droid / IzzyOnDroid**.

---

## Pre-Release Verification (All Stores)

1. Bump `versionCode` and `versionName` in `app/build.gradle.kts`.
2. Add changelog notes in `fastlane/metadata/android/en-US/changelogs/<versionCode>.txt` (<= 500 characters for Google Play).
3. Run tests and build checks locally:
   ```bash
   ./gradlew testDebugUnitTest assembleDebug assembleRelease bundleRelease
   ```
4. Ensure `PRIVACY_POLICY.md` is live at a stable public URL:
   `https://github.com/RivasMario/open-jl-dashcam/blob/main/PRIVACY_POLICY.md`

---

## 1. Google Play

### 1.1 Keystore Setup (`OPENDASHCAM_KEYSTORE`)

Generate an upload keystore **outside** the repository and back it up safely:

```bash
keytool -genkeypair -v \
  -keystore ~/keys/open-dashcam-upload.jks \
  -keyalg RSA -keysize 2048 -validity 10000 \
  -alias opendashcam
```

Configure `~/.gradle/gradle.properties` (never commit secrets into the repo):

```properties
OPENDASHCAM_KEYSTORE=/absolute/path/to/open-dashcam-upload.jks
OPENDASHCAM_KEY_ALIAS=opendashcam
OPENDASHCAM_KEY_PASSWORD=YOUR_KEYSTORE_AND_KEY_PASSWORD
```

> Note: `app/build.gradle.kts` currently reads `OPENDASHCAM_KEY_PASSWORD` for both `storePassword` and `keyPassword`, so use the same password for the keystore and key alias (PKCS12 default).

### 1.2 Build the Signed Release AAB

```bash
./gradlew bundleRelease
# Output: app/build/outputs/bundle/release/app-release.aab
```

Optional CI release signing: configure GitHub Actions secrets `OPENDASHCAM_KEYSTORE_BASE64`, `OPENDASHCAM_KEY_ALIAS`, and `OPENDASHCAM_KEY_PASSWORD`, then push a version tag `v0.1.0`.

### 1.3 Play Console Declarations

- **Privacy Policy URL:** Link to `PRIVACY_POLICY.md`.
- **Data Safety Form:**
  - Does your app collect or share any of the required user data types? -> **No**.
  - The app deliberately omits `android.permission.INTERNET` — Android blocks all outbound network sockets.
  - Optional GPS speed is read strictly on-device when enabled by the user and sent only as a km/h integer over local USB to the camera; it is never stored or transmitted off-device.
- **Justifying Optional `ACCESS_FINE_LOCATION`:**
  - Feature: **Stamp speed on video** (off by default in Settings).
  - Request timing: prompted **only** when the user explicitly toggles the setting on.
  - Scope: **Foreground only** (no `ACCESS_BACKGROUND_LOCATION`), reads velocity (`Location.speed`) solely to forward integer km/h over local USB so the dashcam can overlay speed onto its local SD card recording. Coordinates are never logged or transmitted.
- **Querying Packages (`<queries>`):**
  - Manifest declares targeted `<package>` entries for `com.fvision.camera` and `com.fvacv.camera` (NOT `QUERY_ALL_PACKAGES`), used solely to help users see whether the stock vendor dashcam app is still claiming USB attach intents.
- **App Review Instructions (Using Built-In Demo Mode):**
  > Open Dashcam drives Jieli USB dashcams (VID 0x1902, PID 0x3241 / 0x3333) over Android USB Host. Reviewers do not need a physical camera to test the app: open Open Dashcam and enable **Demo Mode** to inspect the live preview screen, recording/protect/mute/snapshot controls, and Settings (including Camera Ownership and the optional Speed Stamp toggle). With real hardware attached, Android's standard USB permission dialog prompts once before streaming begins.
- **Android Automotive OS vs. Regular Android Head Units:**
  - **List under standard Android (Phone / Tablet)** — aftermarket Android car head units (ATOTO, FYT/Joying/Dasaita, etc.) run standard AOSP Android and use regular Google Play listings.
  - **Do NOT opt into the Android Automotive OS (AAOS) form factor track** unless the app is explicitly redesigned around the Android for Cars App Library and AAOS driver-distraction policies (AAOS prohibits live camera/video playback while in Drive).
- **Closed Testing Requirement (New Personal Accounts):**
  - New personal Play Developer accounts must run a **Closed Test** with at least **12 opted-in testers for 14 continuous days** before applying for Production release.

---

## 2. F-Droid & IzzyOnDroid

### 2.1 FOSS & Reproducible Build Notes

- 100% open-source Kotlin + Jetpack Compose + AndroidX dependencies (`app/build.gradle.kts`); zero Google Play Services, zero ads, zero proprietary native `.so` libraries.
- Fastlane metadata is ready at `fastlane/metadata/android/en-US/`.
- **Reproducible APK tip:** Before submitting to F-Droid with reproducible builds enabled, consider adding this block inside `android { ... }` in `app/build.gradle.kts` so AGP omits Google Play's encrypted `SigningBlock` dependency metadata:
  ```kotlin
  dependenciesInfo {
      includeInApk = false
      includeInBundle = false
  }
  ```
- **IzzyOnDroid fast track:** Push a signed GitHub Release tag (`v*`) via `.github/workflows/release.yml` and submit the repo + Fastlane metadata to IzzyOnDroid.

### 2.2 Example F-Droid Recipe (`metadata/io.github.rivasmario.opendashcam.yml`)

```yaml
Categories:
  - Multimedia
  - System
License: MIT
AuthorName: Mario Rivas
SourceCode: https://github.com/RivasMario/open-jl-dashcam
IssueTracker: https://github.com/RivasMario/open-jl-dashcam/issues
Changelog: https://github.com/RivasMario/open-jl-dashcam/releases

AutoName: Open Dashcam

RepoType: git
Repo: https://github.com/RivasMario/open-jl-dashcam.git

Builds:
  - versionName: 0.1.0
    versionCode: 1
    commit: v0.1.0
    subdir: app
    gradle:
      - yes

AutoUpdateMode: Version
UpdateCheckMode: Tags
CurrentVersion: 0.1.0
CurrentVersionCode: 1
```
