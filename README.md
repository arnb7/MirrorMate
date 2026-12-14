# Mirror Mate

An open-source Android app for wired USB-to-HDMI screen mirroring with MiraScreen LD36 cables (Actions Micro AM8251).

I wrote this to replace the stock `Mirror` APK, which comes packed with 360 Jiagu, tracking SDKs (`libumeng-spy.so`, `libcrashsdk.so`), and unnecessary permissions like location and phone state.

## What works
- Screen mirroring over USB AOA (`MediaProjection` + hardware H.264 encoder + OpenGL ES aspect/rotation scaler)
- Aspect ratio and scaling controls for different phones and monitors (`16:9`, `16:10`, `21:9`, `4:3`, `Native`, `Fit`, `Fill`, `Stretch`, `0/90/180/270` rotation, Force Landscape)
- Built-in Stay Awake (Caffeine) mode + Quick Settings tile so the phone stays awake while casting
- Foreground service keepalive and battery-optimization shortcut so Android doesn't kill the USB session in the background
- Works on Android 7.0+ (`minSdk 24`) up to Android 16
- Optional Developer Mode tools: live AOA packet sniffer, raw frame prober, dongle shell (over RNDIS), and OTA firmware catalog browser

## Modules
- `app`: UI, Material 3 setup, main activity, settings, and service binding
- `core-protocol`: Wire framing, `protocol.json` loader, handshake/control packet builders, and TLV/text parsers
- `core-transport`: USB Accessory, ADB socket, RNDIS, and mock transports plus the `DongleSession` state machine
- `core-data`: Room database (device history, saved macros, firmware store, audit log) and DataStore preferences
- `feature-mirror`: Foreground mirroring service, GL scaler, H.264 encoder pipeline, audio capture, and Caffeine Quick Settings tile
- `feature-sniffer`: Packet capture ring buffer, export helper, raw packet prober, and telnet console
- `feature-ota`: Firmware catalog lookup, WorkManager downloader, image inspector, and local OTA pusher

## Building
```bash
./gradlew testDebugUnitTest assembleRelease
```

## Notes
- The wire protocol definitions live in `core-protocol/src/main/assets/protocol.json` and can be swapped at runtime under Settings.
- See [PROTOCOL.md](PROTOCOL.md) for the packet offsets and commands pulled from `libmirror.so` and live captures.
