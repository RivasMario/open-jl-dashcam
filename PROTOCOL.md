# Jieli USB dashcam protocol (VID 0x1902, PID 0x3241 / 0x3333)

Reverse engineered from the Android driver library that ships with the vendor app (Ghidra 12.2, ARMv7). This is my own description of the wire protocol; it contains no vendor code.

Status: **derived from static analysis, not yet confirmed on the wire.** Items marked (?) are inferences.

## Transport: a fake disk

The camera enumerates as **USB Mass Storage** (`Generic / GENERAL - AUDIO`). Everything goes over standard **SCSI Bulk-Only Transport** on two bulk endpoints:

| Endpoint | Direction |
|---|---|
| `0x01` | OUT (host to cam) |
| `0x81` | IN (cam to host) |

The host opens the device (the Android app uses `libusb_wrap_sys_device` on the `UsbDeviceConnection` fd) and clears halt on both endpoints. It does **not** use UVC.

Every operation is a plain `READ(10)` or `WRITE(10)` to a **magic LBA**. The camera firmware treats those sectors as mailboxes instead of storage.

### CBW (31 bytes, little-endian)

| Off | Size | Field | Value |
|---|---|---|---|
| 0 | 4 | dCBWSignature | `55 53 42 43` (`USBC`) |
| 4 | 4 | dCBWTag | `0x74B4EA50` (constant) |
| 8 | 4 | dCBWDataTransferLength | `nblocks * 512` |
| 12 | 1 | bmCBWFlags | `0x80` read / `0x00` write |
| 13 | 1 | bCBWLUN | `0` |
| 14 | 1 | bCBWCBLength | `10` |
| 15 | 10 | CBWCB | `READ(10)` = `28` or `WRITE(10)` = `2A`, see below |

CDB: `[op, 0x00, LBA(4 bytes, big-endian), X, nblocks(2 bytes, big-endian), 0x00]`. For `READ(10)`, `X` = `(nblocks >> 16) & 0xFF`. For `WRITE(10)`, `X` = `1 if nblocks > 16 else 0` (vendor flag (?)).

Sequence: CBW out, then the data phase (`nblocks*512` bytes), then a 13-byte CSW in (the app reads up to 16 bytes). Usable length = transfer length − `dCSWDataResidue`. Timeouts: 1 s for the CBW and writes, 10 s for reads.

## Probe and LBA map

1. `READ(10)` LBA `0`, 1 block. It's an MBR. Read the u32 at offset `0x1C6`, which is partition 1's start LBA.
2. Pick the sector map:

| Name | Partition 1 starts at 8 | Otherwise |
|---|---|---|
| `vsInfo` (state/frame header) | `0x380` | `0x300` |
| `asData` (audio chunk) | `0x381` | `0x301` |
| `vsData` (video frame) | `0x391` | `0x311` |
| `cmdWrite` | `0x340` | `0x2C0` |
| `cmdRead` | `0x341` | `0x2C1` |

3. `READ(10)` `vsInfo`, 1 block. If byte `0x34` == `0xE9`, then **board version 1** (16-bit command header), otherwise version 0 (8-bit header). Retry up to 10 times.

## Commands

Buffer = 512 bytes, zero-filled. If the payload is > 508 bytes, use `(len & ~0x1FF) + 0x400`.

- Board v0: `[op u8][len u8][payload...]`
- Board v1: `[op u16 LE][len u16 LE][payload...]`

`WRITE(10)` the buffer to `cmdWrite`. If **op > 22**, also `READ(10)` the same size from `cmdRead` and take the first `len` bytes as the reply.

| op | Name | Payload |
|---|---|---|
| 0 | SET_MODE | 1 byte (0 = live, 1 = playback) |
| 1 | SET_REC | 1 byte toggle |
| 2 | SET_LOCK | 1 byte toggle (protect current clip) |
| 3 | PLAY | |
| 4 | PLAY_CUR | |
| 5 | SET_WATERMARK | |
| 6 | SET_MUTE | 1 byte toggle |
| 7 | TAKE_PICTURE | |
| 8 / 9 | PLAY_NEXT / PREV | |
| 10 | SET_DURATION | |
| 11 | SET_TIME | `[year lo, year hi, month(1-12), day, hour, min, sec]` |
| 12 | PLAY_FILE | file index or name |
| 13 | SET_GPS | |
| 14 | SET_GSENSOR_LEVEL | |
| 15 | FORMAT_SD | |
| 16 | SET_MOTION_DETECT | |
| 17 | SET_PASSWORD | |
| 18 | DELETE_FILE | index or name bytes |
| 19 | SET_PLAYBACK_LOCK | name |
| 20 / 21 | FAST_FWD / FAST_BACK | |
| 22 / 23 | SET / GET ADAS code | |
| 24 / 25 | SET / GET ADAS UID | |
| 26 | GET_DVR_UID | reply 16 bytes |
| 27 / 28 | SET / GET vendor id | reply 4 bytes |
| 29 / 30 | SET / GET video duration | reply 4 bytes |
| 31 | GET_ADAS_TYPE | reply 1 byte |
| 33–46 | file list/read/write/upgrade family | still being mapped |
| 47 | SET_SPEED | |

The vendor app also gates some ops (33, 35–41, 43–46) as allowed while a file transfer is active.

## Streaming loop

Poll about every 20 ms:

1. `READ(10)` `vsInfo`, 1 block. This 512-byte **info block** is both the state report and the frame header.
2. Accept it only if `u32@0x14` is `0x2000` or `0`, `u32@0x0C` ≤ `0x4B000`, and `u16@0x00` and `u32@0x0C` are both non-zero.
3. **Audio:** if `u32@0x14` == `0x2000` and `u32@0x18` (audio seq) increased, `READ(10)` `asData`, 0x2000 bytes.
4. **Video:** if `u32@0x10` (frame seq) increased, `READ(10)` `vsData`, `(size & ~0x1FF) + 0x200` bytes, where size = `u32@0x0C`. The frame is a JPEG (MJPEG stream). Integrity check: `u32@0x2C` must equal the u32 at `(size − 8) & ~3` in the frame, unless bit 15 of `u16@0x00` is set.
5. Pass the info block to the state parser about every 20 polls, or when an event flag is pending.

### Info block / state fields

| Off | Type | Meaning |
|---|---|---|
| 0x00 | u16 LE | flags: bit15 mode (playback), 14 recording, 13 locked, 12 playing, 11 watermark, 10 muted, 9 SD present, 8 picture, 7 motion detect, 6 formatting, 5 playlist, 4 TF card OK (0 = OK) |
| 0x02 | u16 | total time (playback) |
| 0x04 | u16 | current time (playback) |
| 0x06 | u8 | g-sensor level / duration |
| 0x07 | u8 | (see `getDuration_gsensor`) |
| 0x08 | u16 | file index |
| 0x0C | u32 | video frame size |
| 0x10 | u32 | video frame sequence |
| 0x14 | u32 | audio chunk size flag (`0x2000`) |
| 0x18 | u32 | audio sequence |
| 0x26 | u16 | playback speed |
| 0x2C | u32 | frame tail check value |
| 0x30 | u16 | numeric flag (`isAnNum`) (?) |
| 0x32 | u8 | event byte (set by host before dispatch) |
| 0x34 | u8 | `0xE9` = board v1 (probe only) |

## Legacy file mode

When the cam is mounted as a filesystem, the same mailboxes appear as files (`VSFILE`, `HWC` under `Android/data/<pkg>/`). Commands are written at file offset 0 and replies read at offset `0x200`. A new client only needs the raw-USB mode above.

## Next steps

- [ ] Confirm on the wire with `usbmon` (cam plugged into a Linux host).
- [ ] Map ops 33–46 (file list, download, firmware upgrade) from `CmdManager` / `VideoDownloadManager`.
- [ ] `tools/jlcam.py`: pyusb proof of concept for probe, info block, one JPEG frame and the REC toggle.
