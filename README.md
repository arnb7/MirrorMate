# MirrorLink Clean

Clean-room, open-source, zero-bloat Android replacement for `Mirror-release-v1.1.15497.apk` targeting **MiraScreen LD36** wired USB-to-HDMI cables built on Actions Micro **AM8251** (`am_8268L_ezwire-ios_mirawire` / `EZ.BOX` / Linux `2.6.27.29` MIPS32r2 / Hantro `hx170dec.ko`).

- **Zero Packers & Telemetry:** No 360 Jiagu (`StubApp`), no `libumeng-spy.so`, no `libcrashsdk.so`, no ads, no native `.so` blobs.
- **Strict Permission Allow-List:** `FOREGROUND_SERVICE*`, `POST_NOTIFICATIONS`, `WAKE_LOCK`, lazy `RECORD_AUDIO`, `INTERNET`/`ACCESS_NETWORK_STATE` (gated by Offline-Only Mode). Zero location, phone-state, or `MANAGE_EXTERNAL_STORAGE`.
- **Material 3 Expressive (`1.5.0`):** `MaterialExpressiveTheme`, `MotionScheme.expressive()`, `NavigationSuiteScaffold`, `MaterialShapes` morphing status badge, `FloatingActionButtonMenu`, `SplitButtonLayout`, `HorizontalFloatingToolbar`, `ButtonGroup`/`ToggleButton`, `LoadingIndicator`, `LinearWavyProgressIndicator`, plus optional `#000000` AMOLED mode.

## 7-Module Architecture
- `:core-protocol` — `assets/protocol.json` schema loader/validator, 16-byte BE `message_send` & 4-byte `00 00 00 00` keepalive codec, PolarSSL-compatible `AES`/`ARC4` + `otaInfo` ASN.1/Base64 decoder.
- `:core-transport` — `MirrorTransport` abstraction (`UsbAccessoryTransport` pure `openAccessory()`, `AdbSocketTransport` `127.0.0.1:55555`, `RndisTransport` `192.168.119.1`, `MockLd36Transport`), exclusive `DongleSession` with 1.00s keepalive watchdog & pre-sync guard.
- `:core-data` — Room DB (device history, firmware rollback store, OTA audit log, probe macros via Java `annotationProcessor` — zero KSP/Hilt) & DataStore Preferences.
- `:feature-mirror` — `MirrorForegroundService` (`MediaProjection` + `MediaCodec` H.264 Hantro-tuned CBR + dual `AudioPlaybackCapture` / UAC bypass + live `libmirror.so` tunables).
- `:feature-sniffer` — Developer Mode 50,000-frame ring buffer, hex/ASCII/JSON + live decrypt view, 5 MB rotating `MediaStore.Downloads`/SAF export, Raw Prober (with `request-ota*` F5 lock), and Telnet NVT / Dropbear diagnostic console.
- `:feature-ota` — Decimal/hex `vid:pid` catalog matcher (`dev-update.json` + `dev-history.json`), WorkManager resumable AliyunOSS downloader with MD5 quarantine, `otaInfo` & `ActionsFirmware` inspector, 6-gate Local OTA Pusher, Dry-Run mode, and offline CH341A SPI recovery guide.
- `:app` — Manual DI (`AppContainer`), M3 Expressive UI, `NavigationSuiteScaffold`.

## Build & Verify
```bash
./gradlew testDebugUnitTest assembleDebug assembleRelease
```

## Live Capture & RE Checklist
1. **AOA Capture (Real Android):** Connect LD36 to phone USB-C, select MirrorLink Clean on the `onebit` / `sagetech.onebit.onlymirror` prompt, open **Settings → Developer Mode → Sniffer** to record TX/RX handshake and `LOG_` frames to `Downloads/MirrorLinkClean/sniffer/` (`.jsonl`/`.hex`/`.log`).
2. **ADB Mode (`eth_usb.sh`):** Enable USB Debugging on phone, attach LD36 to trigger `adb forward tcp:55555 tcp:<port>`, and switch MirrorLink Clean transport to `ADB`.
3. **RNDIS / Shell (`192.168.119.1`):** On patched firmware running `busybox telnetd`, switch transport to `RNDIS` or open **Sniffer → Shell** against `192.168.119.1:23`.
4. **Remaining `TODO_RE` Hooks:** See [`PROTOCOL.md`](PROTOCOL.md) for unverified payload byte layouts and PolarSSL keys that can be overridden live via `Settings → Import JSON`.
