# Privacy Policy for SolStream Studio

**Effective Date:** November 17, 2026  
**Last Updated:** December 31, 2026  
**Application Name:** SolStream Studio (`com.solgaming.solstreamstudio`)  
**Developer / Studio:** Sol Studio (Pranshu Veer Singh / @Sol_CODM)  
**Primary Support Email:** pranshuveersingh@gmail.com  
**Creator & Channel Contact:** pranshu123451234@gmail.com  
**Official Releases & Documentation:** https://github.com/PppP01/SolStream-Studio-Releases  

---

## 1. Overview & Zero Developer Data Collection Architecture
**SolStream Studio** ("the App") is an ultra-lightweight, hardware-accelerated live-streaming and screen-broadcasting studio for Android developed by **Sol Studio**.

We built SolStream Studio on a strict **Zero Developer Data Collection** architecture:
- **No Personal Data Collected by Sol Studio:** SolStream Studio does **not** collect, store, log, sell, rent, or transmit any personal information, user identities, contact lists, location data, photos, microphone recordings, screenshots, integrity checks, or screen broadcasts to developer servers or third-party data brokers.
- **No Developer Servers or Cloud Accounts:** The App does not require user registration, login credentials, or cloud accounts. Sol Studio operates zero backend collection servers.
- **Zero Advertising & Zero Analytics SDKs:** The App is 100% free of third-party advertising networks, behavioral trackers, and analytics SDKs.
- **Voluntary User-Initiated External Connections:** The App only contacts external networks when you explicitly start a live stream to your own chosen RTMP/RTMPS platform or manually tap optional tools (such as the voluntary Cloudflare Speed Test or opening the Google Play Store listing described in Section 6).

---

## 2. How Permissions, Audio, Video, Security & Stream Keys Are Processed

### A. Screen Capture, Audio Recording, Call Shield & `SolBench™` (`RECORD_AUDIO`, `FOREGROUND_SERVICE_MEDIA_PROJECTION`, `FOREGROUND_SERVICE_MICROPHONE`, `POST_NOTIFICATIONS`)
- **100% Real-Time On-Device Processing:** Screen video (`MediaProjection`) and microphone/internal game audio (`AudioRecord` / `AudioPlaybackCapture`) are captured and processed in real time inside your device's memory (RAM) **only** when you explicitly tap **"GO LIVE — START STREAM"**, run the optional **"10s Studio Voice Test"**, or start an optional **`SolBench™`** session.
- **Per-Game Internal Audio Policy:** Internal game audio capture uses Android's `AudioPlaybackCapture` API for eligible `GAME`, `MEDIA`, and `UNKNOWN` audio usages only when permitted by the individual game's Android capture policy (`USAGE_VOICE_COMMUNICATION` streams are excluded by Android). If a game restricts internal capture, the App falls back cleanly to microphone audio.
- **Call Privacy Auto-Mute (`[CALL_SHIELD]`):** To protect your privacy if a phone or VoIP call begins while live, the App checks Android's standard `AudioManager` audio mode to automatically mute your stream microphone. SolStream Studio never requests `READ_PHONE_STATE` and never accesses phone numbers, contacts, or call logs.
- **Optional `SolBench™` Pro FPS Mode:** When you manually choose *Pro FPS Profiler* inside `SolBench™` and approve Android's screen capture prompt, the App reads frame arrival timestamps from a tiny `64×64` local buffer strictly in RAM to compute local FPS, 1% Low FPS, and frame-time jank. Zero image frames from `SolBench™` are saved, encoded, or transmitted anywhere.
- **Direct User-Configured Transmission (`INTERNET`, `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE`):** During a live broadcast, encoded video (HEVC / H.264 / AV1) and audio (AAC-LC) packets are streamed directly from your phone to the RTMP/RTMPS ingest server URL that **you** explicitly configure (such as YouTube Live, Twitch, Kick, or a custom RTMP server). Your broadcast streams never pass through any server owned or operated by Sol Studio.
- **Local 10-Second Voice Calibration File:** When you run the optional 10-second microphone calibration test, a temporary PCM audio sample (`sol_mic_test_48k.pcm`) is written strictly to your device's private app cache directory (`context.cacheDir`) so you can listen to your microphone settings. It is never uploaded anywhere, stops automatically if the App moves to the background, and can be deleted in one tap at any time.
- **Notifications (`POST_NOTIFICATIONS`):** Used solely on Android 13+ to display the mandatory live broadcast/benchmark foreground-service notification (with quick mute, scene, clip/pill-unlock controls) and optional local reconnect prompts if the OS interrupts a broadcast. The App sends zero promotional or push notifications.

### B. Stream Key Security, Optional Biometric Vault Lock, Tapjacking & TLS Hardening (`AndroidKeyStore`, `USE_BIOMETRIC`, `HIDE_OVERLAY_WINDOWS`)
- **Hardware-Backed Encryption & Ephemeral Memory Zeroing:** Your RTMP/RTMPS stream keys (Primary, YouTube Shorts Slot #2, Twitch, and Kick/Custom Simulcast) are encrypted locally on your device using the **Android Hardware Keystore (`AES-256-GCM` backed by StrongBox or Trusted Execution Environment)** before being stored in private device preferences, with ephemeral key byte buffers zeroed immediately after use.
- **Optional On-Device Biometric / Device Credential Vault Lock (`USE_BIOMETRIC`):** If you choose to enable **Biometric Vault Lock** in Card 2, viewing or editing your saved Stream Keys requires device authentication via Android's system `BiometricPrompt` (Fingerprint, Face, or Screen PIN/Pattern). All biometric verification is performed 100% by the Android operating system—SolStream Studio never accesses, reads, stores, or transmits biometric data or device PINs, and automatically masks and re-locks the Vault whenever the App moves to the background.
- **Tapjacking, Screen-Preview & Network Transport Hardening:** On Android 12+, the App uses `HIDE_OVERLAY_WINDOWS` and `filterTouchesWhenObscured` to help protect sensitive Key Vault controls from overlay tapjacking, dynamically enables Android's `FLAG_SECURE` whenever plaintext Stream Keys are visibly revealed on screen, and enforces strict system-CA-only TLS verification via `network_security_config.xml`.
- **Backup & Transfer Exclusions:** SolStream Studio explicitly sets `android:allowBackup="false"` and includes an explicit Android `data_extraction_rules.xml` configuration excluding private preferences, encrypted keys, cached images, and diagnostic logs/reports from cloud backups and device-to-device transfers.
- **Zero Key Leakage in Presets or Logs:** Stream keys are **never** included in the 4 saved **Studio Profiles** or when you use the *"Copy Preset"* feature, and any stream key or token appearing in a network error string is automatically scrubbed and replaced with `[REDACTED_KEY]` in local diagnostic reports.

### C. Custom Scene Graphics, PNGTuber Avatars, Offline QR & Clean Screenshots
- **Custom Images (Zero Broad Storage Permissions & Zero Camera Permission):** When you select a custom *Starting Soon*, *BRB*, *9:16 Poster*, *.PNG Corner Logo*, or *2-PNG PNGTuber Avatar (Idle / Talking)* image using Android's privacy-sandboxed system **Photo Picker (`ActivityResultContracts.PickVisualMedia`)**, the App receives access only to the single image you choose, resizes it, and caches it locally inside your device's private internal app storage (`context.filesDir`). SolStream Studio never requests `CAMERA`, `READ_EXTERNAL_STORAGE`, `WRITE_EXTERNAL_STORAGE`, or `READ_MEDIA_IMAGES`.
- **100% Offline Corner QR Code Generation:** Any optional text or link (such as a YouTube channel URL, Discord invite, or creator link) entered for the Corner QR overlay is converted into a QR image completely offline on your device in local code. It is never sent to any external QR API or developer server.
- **1-Tap Clean Thumbnails (`MediaStore`):** Only when you manually tap **"📸 Shot"** during a live broadcast does SolStream capture a single clean OpenGL frame and save it locally as a JPEG file in your device's `Pictures/SolStream/` folder via Android's scoped `MediaStore` API (requiring zero broad storage permissions). Screenshots remain strictly on your device and are never uploaded by SolStream Studio.

### D. Optional `SolShield™` Local Self-Integrity Monitor (Self-Process Only)
- SolStream Studio includes an optional, user-toggleable **`SolShield™`** security monitor designed to protect streamers from tampering or network interception during broadcasts.
- **Strictly Self-Process Only (No Scanning of Other Apps):** `SolShield™` inspects **only** SolStream Studio's own runtime environment—specifically its own process memory map (`/proc/self/maps`), debugger attach status (`/proc/self/status` `TracerPid`), its own APK signing certificate SHA-256, active system HTTP proxy configuration, user-installed CA certificate count, and Android's `AudioManager` count of concurrent active recording sessions.
- **No App Inventory & Zero External Transmission:** SolStream Studio never declares `QUERY_ALL_PACKAGES`, never enumerates or scans other installed applications, never reads data from other apps, and never transmits any `SolShield™` check results off your device. All status readouts remain strictly inside the local on-device Tactical Console.

---

## 3. Prominent Disclosure: Android AccessibilityService API

SolStream Studio **optionally** uses the Android `AccessibilityService` API (`com.solgaming.solstreamstudio.SolStreamService`) solely to display an **assistive floating in-game broadcast control dock (`TYPE_ACCESSIBILITY_OVERLAY`)** over full-screen games. This compact, draggable pill allows users to mute/unmute their microphone, enable 1-tap Ghost Touch-Through (`FLAG_NOT_TOUCHABLE`), toggle the keyboard/minimap privacy blur shield, switch scenes, toggle HUD/QR/Avatar/Loupe overlays, capture clean thumbnails, or mark highlight clip timestamps without leaving their game.

**Separate Audio & Call Shield Note:** Microphone capture is performed separately via Android's standard `RECORD_AUDIO` permission (`AudioRecord`), internal game audio uses Android's `MediaProjection` playback capture when permitted by the game, and `[CALL_SHIELD]` auto-mute checks Android's standard `AudioManager` call mode (not Accessibility).

### Strict Accessibility Privacy & Security Guarantees:
- **Not a Disability Accessibility Tool (`android:isAccessibilityTool="false"`):** The App accurately declares `isAccessibilityTool="false"` in its Accessibility XML configuration.
- **Zero Event Subscriptions & Cannot Read Screen Content (`android:canRetrieveWindowContent="false"`):** SolStream Studio is strictly configured in its XML manifest with `canRetrieveWindowContent="false"` and subscribes to zero accessibility event types. The App **cannot** inspect, read, scrape, or capture UI hierarchies, screen text, notifications, passwords, banking details, or private messages from any app.
- **Cannot Perform Automated Gestures (`android:canPerformGestures="false"`):** The App **cannot** simulate taps, swipes, clicks, or automated gameplay actions.
- **Zero Data Access, Collection, or Sharing:** No information from the `AccessibilityService` is ever accessed, collected, used, logged, stored, or shared off your device.
- **100% Optional & User-Controlled:** Before navigating to Android Accessibility Settings, SolStream Studio displays a prominent in-app disclosure dialog allowing you to **Accept** or **Decline**. You may decline or turn off the Accessibility Service at any time in Android Settings and continue broadcasting without the floating dock.

---

## 4. Local Session Reports, 20-Session Archive, Optional `.txt` Export & Storage Health
- SolStream Studio generates local, plain-English **Session Reports** containing date/time, duration, average FPS and 1% Low FPS, bitrate, real-time battery power draw (Watts) or power source state, battery temperature, Android thermal status/headroom (current and peak), local GL render and audio DSP frame compute timings, mic HAL sample-rate shift counts, process CPU/RAM telemetry, numeric free/total internal storage percentage (`StatFs` via `SolStorageGuard™` — numeric capacity counters only; the App never browses or reads your personal files), active overlay labels, saved highlight timestamps, and—on Android 11+—Android's `ApplicationExitInfo` reason for SolStream Studio's own process (such as `LMKD` or `REASON_MEMORY_LIMITER`) if unexpectedly closed by the OS.
- Up to **20 past session reports** and a single atomic **60-second recovery checkpoint** are stored strictly locally inside the App's private internal storage directory (`context.filesDir`, such as `sol_session_reports_v2.json`), excluded from cloud backups via `data_extraction_rules.xml`.
- Diagnostic reports, `SolShield™` console text, and checkpoints are **never** sent automatically to Sol Studio. They are only copied to your device clipboard if you manually tap **"Copy Report"**, **"Copy Single"**, **"Copy All"**, or **"Copy Console"**, or exported locally as a plain-text `.txt` file into your device's `Downloads/SolStream/` folder via Android's zero-permission scoped `MediaStore.Downloads` API if you manually tap **"Export ... (.txt)"**.

---

## 5. Data Retention, Account-Free Design & User Deletion Controls
Because Sol Studio creates **no user accounts** and collects **zero** user data on any external server, there is no remote account or server-side personal data to delete. All settings, encrypted keys, cached graphics, and diagnostic history exist strictly on your own device and remain under your full control until you delete them:
- **Stream Keys:** Delete immediately inside Card 2 via **"Clear Key"** (or by clearing secondary key fields and tapping **"Save Vault"**).
- **Custom Scenes, Logos & PNGTuber Avatars:** Delete immediately inside Card 3 via **"Clear Saved Graphics"**.
- **10-Second Voice Calibration Sample:** Delete immediately inside Card 4 via **"Delete"**.
- **Saved Clip Markers & 20-Session Report History:** Delete immediately inside Card 5 via **"Clear Clips"** and **"Delete All"** inside *Past Session Reports* (or **"Clear 60s"** for a recovered checkpoint).
- **Saved Thumbnails (`Pictures/SolStream/`) & Exported Report `.txt` Files (`Downloads/SolStream/`):** Delete anytime from your phone's Gallery or Files / Downloads app.
- **Complete Erasure:** Clearing App Storage in Android Settings or uninstalling SolStream Studio permanently removes 100% of locally stored settings, encrypted keys, cached images, and internal reports. Because we store zero personal data off-device, your rights under applicable privacy frameworks (including GDPR, CCPA/CPRA, and India's DPDP Act) to access, control, and permanently erase your data are exercised directly on your device at any time.

---

## 6. Third-Party Services & Open-Source Software
- **Streaming Platforms:** When you stream to YouTube Live, Twitch, Kick, or another RTMP/RTMPS provider, your broadcast stream is governed by the privacy policy and terms of service of that respective platform.
- **Optional User-Initiated Network Tools & Store Links (Ordinary Request Metadata Notice):**
  - **Internet Speed & Bufferbloat Test:** Only when you manually tap *"Test Internet"* does the App exchange synthetic test bytes with **Cloudflare Speed** (`speed.cloudflare.com`) to measure download/upload speed and router bufferbloat. No personal account data or stream keys are sent, though Cloudflare naturally receives ordinary network request metadata (such as your IP address and standard HTTP headers) governed by Cloudflare's privacy policy.
  - **Google Play Store Updates:** Only when you manually tap *"Check Play Store Update"* does the App open the official Google Play Store listing for `com.solgaming.solstreamstudio` (`market://details?id=com.solgaming.solstreamstudio` or `https://play.google.com/store/apps/details?id=com.solgaming.solstreamstudio`). The App performs zero background update API requests and never downloads APKs outside Google Play. Any interaction with Google Play is governed by Google's Privacy Policy.
- **Open-Source Libraries:** SolStream Studio incorporates open-source components that run 100% locally on your device and collect zero user data:
  - **RootEncoder** (`com.github.pedroSG94.RootEncoder` `2.8.2`) — Copyright (c) Pedro Sánchez (`pedroSG94`), licensed under the Apache License, Version 2.0.
  - **Xiph RNNoise** (`xiph/rnnoise` `v0.1.1`) — Copyright (c) Xiph.Org Foundation and Jean-Marc Valin, licensed under the BSD 3-Clause License.
  - **AndroidX (`Core`, `AppCompat`, `Biometric 1.4.0`, `ExifInterface`), Material Components & Kotlin Coroutines** — Apache License, Version 2.0.
  - Full copyright and license notices are also published in [**`THIRD_PARTY_NOTICES.md`**](https://github.com/PppP01/SolStream-Studio-Releases/blob/main/THIRD_PARTY_NOTICES.md).

---

## 7. Target Audience & Children's Privacy
SolStream Studio is intended for general audiences aged **13 and older** (live-streaming creators and gamers). The App is not directed at children under the age of 13, and we do not knowingly collect any personal information from children under 13 (or under the applicable age of digital consent in your jurisdiction).

---

## 8. Changes to This Privacy Policy & Contact Us
We may update this Privacy Policy from time to time to reflect new app features or regulatory requirements. Any updates will be published at this URL with an updated "Last Updated" date.

If you have any questions or concerns regarding this Privacy Policy or SolStream Studio's privacy practices, please contact us:
- **Developer / Studio:** Sol Studio (Pranshu Veer Singh / @Sol_CODM)
- **Support Email:** pranshuveersingh@gmail.com / pranshu123451234@gmail.com
- **Official Releases & Policies:** https://github.com/PppP01/SolStream-Studio-Releases
