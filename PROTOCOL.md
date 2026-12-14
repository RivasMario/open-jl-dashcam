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
| 15 | FORMAT_SD | 1 byte (`[1]`); info block `formatting` bit (`0x0040`) tracks progress |
| 16 | SET_MOTION_DETECT | |
| 17 | SET_PASSWORD | |
| 18 | DELETE_FILE | ASCII filename bytes (e.g. `MOV00001.AVI`) or 1-byte file index on older firmware |
| 19 | SET_PLAYBACK_LOCK | ASCII filename bytes (moves/locks clip from `MOV` to `LOK`; unlock toggle on `LOK` unconfirmed (?)) |
| 20 / 21 | FAST_FWD / FAST_BACK | 1 byte (`[1]`) |
| 22 / 23 | SET / GET ADAS code | 64 bytes |
| 24 / 25 | SET / GET ADAS UID | 16 bytes |
| 26 | GET_DVR_UID | reply 16 bytes |
| 27 / 28 | SET / GET vendor id | 4 bytes, u32 LE |
| 29 / 30 | SET / GET video duration | 4 bytes, u32 LE (clip length in minutes: 1, 2, or 3) |
| 31 | GET_ADAS_TYPE | reply 1 byte |
| 33 | OPEN_UPGRADE_WRITE | 1 byte (`[0]`); opens firmware upload target on SD card |
| 34 | *(unobserved)* | not referenced in vendor client (?) |
| 35 | WRITE_UPGRADE_DATA | up to 8192 bytes of firmware data per call; error status `0xAA` (170) (?) |
| 36 | CLOSE_UPGRADE_WRITE | 1 byte (`[0]`); closes firmware write handle, also used to abort an active file download |
| 37 | CHECK_UPGRADE_FILE | 1 byte (`[0]`); reply 1 byte (`244` = OK, `233` = check failed, `222` = no SD card) |
| 38 | START_UPGRADE | 1 byte (`[0]`); reply u32 LE (low byte `255` = upgrade started; stop streaming and close USB) |
| 39 | OPEN_FILE_READ | ASCII filename bytes; reply u32 LE file size in bytes (`<= 0` on error) |
| 40 | READ_FILE_CHUNK | zeroed buffer of requested chunk length (up to 8192 bytes); reply is the next sequential chunk of file data |
| 41 | CLOSE_FILE_READ | 1 byte (`[0]`); closes the file opened by op 39 |
| 42 | GET_FILE_LIST | zeroed buffer of `fileCount * 6` bytes; reply is `fileCount` packed 6-byte directory records |
| 43 | OPEN_VIDEO_FRAME | ASCII filename bytes (uppercase); reply u32 LE video duration in ms and selects clip for frame extraction |
| 44 | SEEK_VIDEO_FRAME | u32 LE 0-based frame index; reply u32 LE extracted JPEG size in bytes (`<= 0` on error) |
| 45 | READ_VIDEO_FRAME_CHUNK | zeroed buffer of requested chunk length (up to 8192 bytes); reply is sequential JPEG frame data |
| 46 | CLOSE_VIDEO_FRAME | 1 byte (`[0]`); closes the frame-extraction handle opened by op 43/44 |
| 47 | SET_SPEED | 1 byte, km/h (0–255); `[0]` is also used as a link check |
| 48 | GET_CARD_SIZE | 8 zero bytes; reply two u32 LE values (`capacity`, `free`), units unconfirmed (?) |

All multi-byte integers in command payloads and replies are **little-endian**. (Only the SCSI CDB inside the CBW is big-endian, per the SCSI spec.)

Ops 33, 35–41, and 43–46 are permitted while a file transfer is active; other commands are blocked on the host side during transfers.

## File listing and clip download

### Directory listing (op 42 and playback fallback)

The info block reports the total number of directory entries at offset `0x08` (`u16 LE`, `fileCount`). Two ways exist to read the packed `fileCount * 6`-byte directory table:

1. **Command op 42 (`GET_FILE_LIST`):** Stop recording first (`SET_REC = 0`), then send op `42` with a zeroed payload of `fileCount * 6` bytes to `cmdWrite` and read `fileCount * 6` bytes from `cmdRead`. Resume recording afterwards if desired. Because the length header is `u8` on board v0, op 42 with more than 42 entries (`> 255` bytes) requires board v1 (`u16` length header).
2. **Playback-mode direct read (?):** Stop recording, switch to playback mode (`SET_MODE = 1`), wait for info-block `flags` bit 15 (and optionally bit 5, playlist ready), then issue a raw `READ(10)` of `(fileCount * 6 & ~0x1FF) + 0x200` bytes from `cmdRead` (`0x341` / `0x2C1`; LBA inferred from legacy file offset `0x200`, not yet confirmed on the wire (?)).

### Packed 6-byte directory record

Each file entry is three little-endian `u16` words:

| Off | Type | Field | Layout |
|---|---|---|---|
| 0 | u16 LE | `typeAndSeq` | bits 0–11: sequence number (`0..4095`, formatted as 5 zero-padded digits); bits 12–15: type flags (see below) |
| 2 | u16 LE | `dosDate` | FAT/MS-DOS date: bits 9–15 = `year - 1980`, bits 5–8 = `month (1..12)`, bits 0–4 = `day (1..31)` |
| 4 | u16 LE | `dosTime` | FAT/MS-DOS time: bits 11–15 = `hour (0..23)`, bits 5–10 = `minute (0..59)`, bits 0–4 = `second / 2` |

Entries whose decoded year is `<= 1980` (or whose month/day is out of range) are empty slots and are skipped. Entries are 1-indexed in directory order.

Type flags in bits 12–15 of `typeAndSeq` reconstruct the FAT 8.3 filename (`<PREFIX><5-digit seq>.<EXT>`):

| Bits tested | Prefix | Extension | Meaning |
|---|---|---|---|
| bit 12 (`0x1000`) & bit 13 (`0x2000`) | `LOB` | `.AVI` | Locked/protected video, secondary/rear channel (?) |
| bit 12 (`0x1000`) only | `LOK` | `.AVI` | Locked/protected video |
| bit 15 (`0x8000`) | `MOV` | `.AVI` | Normal loop video |
| bit 13 (`0x2000`) | `MOB` | `.AVI` | Normal video, secondary/rear channel (?) |
| bit 14 (`0x4000`) | `PHO` | `.jpg` | Still photo |
| none of the above | `OTHER` | `.AVI` | Unknown entry type |

### Downloading a clip (ops 39–41)

Pause live preview polling (and recording if active) while downloading so nothing interleaves SCSI transfers:

1. **Open:** Send op `39` (`OPEN_FILE_READ`) with the ASCII filename (e.g. `MOV00001.AVI` or `PHO00001.jpg`). Read the 4-byte little-endian `i32` reply — this is the total file size in bytes (`<= 0` means open failed).
2. **Read chunks:** Loop until `totalSize` bytes have been read. Request `chunkLen = min(8192, remaining)` bytes per op `40` (`READ_FILE_CHUNK`) using a zeroed payload of `chunkLen` bytes. Since `8192 > 508`, the mailbox transfer size follows the standard formula `(chunkLen & ~0x1FF) + 0x400` (`9216` bytes = 18 sectors for an 8192-byte chunk) and requires board v1's 16-bit length field. Copy the first `chunkLen` bytes of the `cmdRead` reply into the output file.
3. **Close:** After the final chunk, send op `41` (`CLOSE_FILE_READ`, payload `[0]`). If a read error or user cancellation occurs mid-transfer, send op `36` (`CLOSE_UPGRADE_WRITE`, payload `[0]`) to abort/close the handle.
4. Resume preview polling (and recording if it was active).

### Extracting a single JPEG frame from a video (ops 43–46)

1. Send op `43` (`OPEN_VIDEO_FRAME`) with the uppercase ASCII filename; reply is u32 LE video duration in milliseconds.
2. Send op `44` (`SEEK_VIDEO_FRAME`) with a 4-byte u32 LE 0-based frame index; reply is u32 LE JPEG byte length (`<= 0` on error).
3. Loop op `45` (`READ_VIDEO_FRAME_CHUNK`) in chunks up to 8192 bytes until all JPEG bytes are received.
4. Send op `46` (`CLOSE_VIDEO_FRAME`, payload `[0]`) when finished (note: vendor client sometimes omits op 46 after download; sending it is safer (?)).

## Streaming loop

Poll about every 20 ms:

1. `READ(10)` `vsInfo`, 1 block. This 512-byte **info block** is both the state report and the frame header.
2. Accept it only if `u32@0x14` is `0x2000` or `0`, `u32@0x0C` ≤ `0x4B000`, and `u16@0x00` and `u32@0x0C` are both non-zero.
3. **Audio (required in live mode):** if bit 15 (playback) is clear, `u32@0x14` == `0x2000`, and `u32@0x18` (audio seq) changed, `READ(10)` `asData`, `0x2000` bytes — even if the host discards the audio. Skipping `asData` lets the camera's internal live-preview ring buffer fill up after a few seconds and stalls `frameSeq` while SD recording keeps running.
4. **Video:** if `u32@0x10` (frame seq) increased, issue a single `READ(10)` on `vsData` for `(size & ~0x1FF) + 0x200` bytes, where size = `u32@0x0C` (the host USB transport splits the data phase into 16 KiB bulk-IN reads within that single CBW). The frame is a JPEG (MJPEG stream). Integrity check: `u32@0x2C` must equal the u32 at `(size − 8) & ~3` in the frame, unless bit 15 of `u16@0x00` is set.
5. **Stall recovery:** if live `u32@0x10` (frame seq) stays unchanged for more than 20 consecutive polls (~400 ms), perform a dummy `READ(10)` on `vsData` (matching the last frame read length) to kick the camera's preview producer.
6. Pass the info block to the state parser about every 20 polls, or when an event flag is pending.

### Info block / state fields

| Off | Type | Meaning |
|---|---|---|
| 0x00 | u16 LE | flags: bit15 mode (playback), 14 recording, 13 locked, 12 playing, 11 watermark, 10 muted, 9 SD present, 8 picture, 7 motion detect, 6 formatting, 5 playlist, 4 TF card OK (0 = OK) |
| 0x02 | u16 | total time (playback) |
| 0x04 | u16 | current time (playback) |
| 0x06 | u8 | g-sensor level / duration |
| 0x07 | u8 | (see `getDuration_gsensor`) |
| 0x08 | u16 LE | `fileCount` (number of directory entries in the playlist) |
| 0x0C | u32 LE | video frame size |
| 0x10 | u32 LE | video frame sequence |
| 0x14 | u32 LE | audio chunk size flag (`0x2000`) |
| 0x18 | u32 LE | audio sequence |
| 0x1C | 12 B | ASCII firmware version string |
| 0x26 | u16 LE | playback speed |
| 0x2C | u32 LE | frame tail check value |
| 0x30 | u16 LE | numeric flag (`isAnNum`) (?) |
| 0x32 | u8 | event byte (set by host before dispatch) |
| 0x34 | u8 | `0xE9` = board v1 (probe only) |
| 0x38 | u32 LE | firmware version code (?) |
| 0x3C | 64 B | ASCII vendor package identifier |

## Legacy file mode

When the cam is mounted as a filesystem, the same mailboxes appear as files (`VSFILE`, `HWC` under `Android/data/<pkg>/`). Commands are written at file offset 0 and replies read at offset `0x200`. A new client only needs the raw-USB mode above.

## Next steps

- [ ] Confirm on the wire with `usbmon` (cam plugged into a Linux host):
  - [ ] Sector map and board v1 probe byte (`0x34 == 0xE9`).
  - [ ] Op 42 (`GET_FILE_LIST`) vs playback-mode raw `cmdRead` LBA, and op 39–41 chunk download on live hardware.
  - [ ] Op 19 (`SET_PLAYBACK_LOCK`) behavior on an already-locked `LOK` clip (unlock toggle vs lock-only).
  - [ ] Op 48 (`GET_CARD_SIZE`) units (MB vs KB vs sectors).
- [x] Map ops 33–46 (file list, download, frame extraction, firmware upgrade) from static analysis.
- [ ] `tools/jlcam.py`: pyusb proof of concept for probe, info block, one JPEG frame and the REC toggle.


## Playback (field notes, 2026-12-10)

Vendor sequence (`MainActivity` then `VideoPlayActivity`): stop recording (op 1) if the status shows recording; `SET_MODE 1` if status bit `0x8000` is clear; `PLAY_FILE` with the bare ASCII filename (no terminator); `PLAY 1`. If the status still shows bit `0x1000` (playing) clear and `save_1 == 3`, it sends `PLAY 1` again. Frames arrive through the same reader as live video.

Status bits (16-bit little-endian at offset 0): `0x8000` playback mode, `0x4000` recording, `0x2000` locked, `0x1000` playing, `0x0800` watermark, `0x0400` muted, `0x0200` SD present, `0x0100` taking picture, `0x0080` motion detect, `0x0040` formatting, `0x0020` playlist ready.

On an ATOTO head unit with firmware `0416_v4.8P`, our first attempt left `frameSeq` frozen with flags `0x0A10` (no playback, no recording). `SET_MODE 0`, `PLAY 0` and `SET_REC 1` restored recording but not the preview. A camera power cycle is the likely fix. (?)

### Playback status block (field notes, 2026-12-10)

- In playback (flag `0x8000`) the u32 at `0x14` no longer holds `0x2000`/`0`: it carries clip audio. Parsers that reject the block on that value never see playback mode and the picture appears frozen.
- Frame size at `0x0C` can be `0` between clips.
- u16 at `0x02` = clip length in seconds, u16 at `0x04` = position in seconds (playback only).
- Enter order: recording off, `SET_MODE 1`, wait for playback + not recording + plist ready (`0x0020`), then `PLAY_FILE <name>`, then `PLAY 1`; re-send `PLAY 1` until `0x1000` shows.
- The app returns to live + recording when the clip ends or no picture arrives for 8 s.

## Live-stream stability notes (2026-12-14)

Testing on firmware `0416_v4.8P` over an Android head unit uncovered four quirks that each cause `frameSeq` to freeze after 1.5–5 seconds while SD recording and control commands keep working:

1. **Clear endpoint halts on open:** Send USB `CLEAR_FEATURE(ENDPOINT_HALT)` (`bmRequestType=0x02`, `bRequest=0x01`, `wValue=0`) to both bulk OUT (`0x01`) and bulk IN (`0x81`) immediately after claiming interface 0. On Linux/Android, `usb-storage` probes the mass-storage interface on attach before userspace detaches it, which can leave endpoint halts or data toggles dirty.
2. **Always drain `asData` in live mode:** Whenever `!playback && audioFlag == 0x2000 && audioSeq != lastAudioSeq`, read `0x2000` bytes from `asData` (`0x381`/`0x301`). Ignoring `asData` fills the firmware's preview buffer within a few seconds and halts new video frames.
3. **Kick `vsData` after >20 unchanged live polls:** If `frameSeq` stays unchanged for >20 polls (~400 ms) in live mode, issue a `vsData` read (in `<= 64 KiB` SCSI chunks up to the last frame read length) to wake the stream.
4. **Never send `PLAY 0` (`op 8`) in live mode:** On `0416_v4.8P`, sending `PLAY 0` when bit 15 (playback) is clear freezes live preview after ~2 frames. Only send `PLAY 0` when `playback == true`. Sending `SET_SPEED` keepalives does not prevent or clear a stall.
