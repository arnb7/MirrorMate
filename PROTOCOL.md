# MirrorLink Clean — Protocol Specification (`assets/protocol.json`)

Every wire framing constant, opcode, cipher hook, control template, and OTA verb is externalized in `core-protocol/src/main/assets/protocol.json` and can be hot-reloaded via **Settings → Import JSON** without recompiling the APK.

## 1. Verified Anchors (Observed in `DM01_1.392.14012.gz` `libmirror.so` & Live AOA Capture)

| Section | Field | Verified Value | Evidence Source |
|---|---|---|---|
| `accessory` | `manufacturer`, `model`, `version`, `uri` | `onebit`, `sagetech.onebit.onlymirror`, `1.0`, `http://app2.mirror.sageres.com` | `usr/bin/res/sage/firmware.conf`, `Mirror-release-v1.1.15497.apk`, live Android AOA capture (`Serial: 1234567899`) |
| `framing` | `headerSizeBytes`, `endianness` | `16` bytes, `LITTLE_ENDIAN` | MIPS32r2 LSB `libmirror.so` `message_send` (`0x00f5e0`) & `message_processer` (`0x00fdf4`) `swl`/`swr` + `lwl`/`lwr`: `[0..3]=LE32(total_len)`, `[4..7]=LE32(fourcc)`, `[8..11]=LE32(ssid)`, `[12..15]=LE32(magic)` |
| `framing` | `keepaliveHex`, `keepaliveExpectedIntervalMs` | `00000000` (4 bytes), `1000` ms | Live Android AOA capture (~1004ms) + `usb_recv_thread` (`0x011b98` `beq a1, s5, 0x11bdc` requires 4B packet to call `message_add_session()`) |
| `fourCcOpcodes` | Outer tags (`message_processer`) | `LIVE`, `SYNC`, `APP_`, `CUST`, `FACT`, `LOG_`, `TCP_`, `ADB_`, `MIRR`, `FILE` | `libmirror.so` `message_processer` (`0x00fe2c`–`0x010284`) |
| `handshake` | `SYNC` + `APP_` type=1 + DevInfo type=36 | 25B `SYNC` (`030001000100000000`), `APP_` `[LE32(len+2)][u8 len][u8 (rsp<<7)\|type]`, TLV tags `1/5/4/2/6` | `send_sync` (`0x00f938`), `handle_app_message` (`0x01d434`), `handle_dev_info_req` (`0x01c714`) |
| `controls.videoInit` | Outer `MIRR` / Inner `STAR` (40B) | `[16..19]=LE32("STAR")`, `[20..21]=LE16 w`, `[22..23]=LE16 h`, `[24..27]=LE32 br`, `[28..29]=LE16 sw`, `[30..31]=LE16 sh`, `[32..35]=LE32 phoneType`, `[36..39]=LE32 flags` | `mirror_process` (`0x012d98`–`0x013040`) calls `media_video_init(handle, sw, sh, 0)` |
| `controls.videoData` | Outer `MIRR` / Inner `VDAT` (`32+N` B) | `[16..19]=LE32("VDAT")`, `[20..23]=LE32 flags`, `[24..27]=LE32 rot`, `[28..31]=LE32 h264Len`, `[32..]=Annex-B H.264` | `feed_async_task` (`0x013328`–`0x013468`) calls `media_video_feed(handle, pkt+32, h264Len, w, h, rot)` |
| `controls.templates` | Binary `APP_` controls (`handle_message`) | `14=setResolution(U8)`, `16=forceLandscape(U8)`, `42=setMirrorMode(U8,U8)`, `44=setFullScreen(U8)` | `handle_message` jump table `0x0c4ec4` (`0x01c968`–`0x01d200`) |
| `controls.resolutionIds` | `720p60`, `1080p60`, `auto` | `0`, `2`, `4` | `usr/bin/res/sage/resolution_list.conf` (`1280,720,60,0`, `1920,1080,60,2`, `0,0,0,4`) |
| `audio` | USB Audio Class (`/dev/usb_accessory`) | 48kHz stereo 16-bit PCM via USB UAC interface (`0x012194`), not bulk `MIRR` | `aaudio_task` (`0x012180`–`0x012330`) |
| `ota.verbs` | `request-ota`, `request-ota-data`, `notify-ota-*` | Exact strings | `am7x/lib/libusbsocket.so` |

## 2. Remaining Unverified Fields Marked `TODO_RE`
1. **`cipher` (`algorithm`, `keyHex`, `ivHex`, `applyToOpcodes`):** `libmirror.so` embeds PolarSSL `aes_crypt_*` and `arc4_crypt`; `SYNC`, `APP_`, and `MIRR` are plaintext, while `CUST`/`FILE` key schedule remains `TODO_RE`.
2. **`ota.otaSubtypes`:** Exact `FILE` subtype integer IDs for `request-ota*` / `notify-ota-*` are marked `TODO_RE`.

