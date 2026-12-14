#!/usr/bin/env python3
"""Clean-room PC/laptop USB prototype CLI for Jieli USB dashcams.

Implements the SCSI Bulk-Only Transport (BOT) mailbox protocol documented in
PROTOCOL.md for Jieli-based USB dashcams (VID 0x1902, PID 0x3241 / 0x3333).

Protocol encoding, decoding, and offline inspection (`demo-parse`) have ZERO
external dependencies (Python 3.12+ standard library only). Live USB commands
require `pyusb` (`pip install pyusb`) and a libusb backend.
"""

from __future__ import annotations

import argparse
from dataclasses import asdict, dataclass
from datetime import datetime
from enum import Enum, IntEnum
import json
from pathlib import Path
import struct
import sys
import time
from typing import Callable, Protocol, Sequence

# Optional pyusb import so offline protocol logic and unit tests need no deps.
try:  # pragma: no cover - exercised on live hardware or mocked in tests
    import usb.core as _usb_core
    import usb.util as _usb_util
except ImportError:  # pragma: no cover
    _usb_core = None
    _usb_util = None

# ---------------------------------------------------------------------------
# Protocol constants (matched to PROTOCOL.md and Protocol.kt)
# ---------------------------------------------------------------------------

VID = 0x1902
PIDS = (0x3241, 0x3333)

SECTOR = 512
CBW_LEN = 31
CSW_LEN = 13
CSW_READ_LEN = 16
CBW_SIGNATURE = 0x43425355  # "USBC" little-endian (bytes: 55 53 42 43)
CSW_SIGNATURE = 0x53425355  # "USBS" little-endian (bytes: 55 53 42 53)
CBW_TAG = 0x74B4EA50

MAX_FRAME = 0x4B000  # 307,200 bytes
CHUNK = 0x10000  # 64 KiB per READ(10) chunk for frame data
MAX_XFER = 0x4000  # 16 KiB per USB bulk transfer
AUDIO_CHUNK = 0x2000
FILE_ENTRY_SIZE = 6  # packed 6-byte directory record from GET_FILE_LIST (op 42)
MAX_FILE_LIST_ENTRIES = 4096
FILE_CHUNK_SIZE = 8192  # standard chunk size for op 40 / op 45 file reads (8 KiB)
MAX_DOWNLOAD_BYTES = 512 * 1024 * 1024  # 512 MiB sanity cap
MAX_FILENAME_LEN = 64
REPLY_THRESHOLD = 22  # ops > 22 return a reply in cmd_read

SCSI_READ_10 = 0x28
SCSI_WRITE_10 = 0x2A
CBW_FLAG_IN = 0x80
CBW_FLAG_OUT = 0x00

EP_OUT_DEFAULT = 0x01
EP_IN_DEFAULT = 0x81
READ_TIMEOUT_MS = 10_000
WRITE_TIMEOUT_MS = 1_000

MBR_PART1_LBA_OFFSET = 0x1C6
BOARD_V1_MARKER_OFFSET = 0x34
BOARD_V1_MARKER = 0xE9


class ProtocolError(Exception):
    """Raised on malformed SCSI BOT frames, bad CSW status, or USB I/O failure."""


class Op(IntEnum):
    """Jieli dashcam command opcodes from PROTOCOL.md."""

    SET_MODE = 0
    SET_REC = 1
    SET_LOCK = 2
    PLAY = 3
    PLAY_CUR = 4
    SET_WATERMARK = 5
    SET_MUTE = 6
    TAKE_PICTURE = 7
    PLAY_NEXT = 8
    PLAY_PREV = 9
    SET_DURATION = 10
    SET_TIME = 11
    PLAY_FILE = 12
    SET_GPS = 13
    SET_GSENSOR_LEVEL = 14
    FORMAT_SD = 15
    SET_MOTION_DETECT = 16
    SET_PASSWORD = 17
    DELETE_FILE = 18
    SET_PLAYBACK_LOCK = 19
    FAST_FWD = 20
    FAST_BACK = 21
    SET_ADAS_CODE = 22
    GET_ADAS_CODE = 23
    SET_ADAS_UID = 24
    GET_ADAS_UID = 25
    GET_DVR_UID = 26
    SET_VENDOR = 27
    GET_VENDOR = 28
    SET_VIDEO_DURATION = 29
    GET_VIDEO_DURATION = 30
    GET_ADAS_TYPE = 31
    OPEN_UPGRADE_WRITE = 33
    WRITE_UPGRADE_DATA = 35
    CLOSE_UPGRADE_WRITE = 36
    CHECK_UPGRADE_FILE = 37
    START_UPGRADE = 38
    OPEN_FILE_READ = 39
    READ_FILE_CHUNK = 40
    CLOSE_FILE_READ = 41
    GET_FILE_LIST = 42
    OPEN_VIDEO_FRAME = 43
    SEEK_VIDEO_FRAME = 44
    READ_VIDEO_FRAME_CHUNK = 45
    CLOSE_VIDEO_FRAME = 46
    SET_SPEED = 47
    GET_CARD_SIZE = 48


# ---------------------------------------------------------------------------
# Sector LBA maps
# ---------------------------------------------------------------------------


@dataclass(frozen=True)
class SectorMap:
    """Magic LBA mailbox layout selected from MBR offset 0x1C6."""

    name: str
    vs_info: int
    as_data: int
    vs_data: int
    cmd_write: int
    cmd_read: int

    @classmethod
    def from_mbr(cls, mbr: bytes | bytearray) -> "SectorMap":
        """Select sector map A (p1_start == 8) or B (otherwise) from a 512-byte MBR."""
        if len(mbr) < SECTOR:
            raise ProtocolError(f"MBR too short: {len(mbr)} bytes (need >= {SECTOR})")
        (p1_start,) = struct.unpack_from("<I", mbr, MBR_PART1_LBA_OFFSET)
        return MAP_A if p1_start == 8 else MAP_B


MAP_A = SectorMap(
    name="A",
    vs_info=0x380,
    as_data=0x381,
    vs_data=0x391,
    cmd_write=0x340,
    cmd_read=0x341,
)

MAP_B = SectorMap(
    name="B",
    vs_info=0x300,
    as_data=0x301,
    vs_data=0x311,
    cmd_write=0x2C0,
    cmd_read=0x2C1,
)


# ---------------------------------------------------------------------------
# SCSI Bulk-Only Transport CBW / CSW encoding & decoding
# ---------------------------------------------------------------------------


@dataclass(frozen=True)
class CbwInfo:
    """Decoded SCSI BOT Command Block Wrapper."""

    tag: int
    data_transfer_length: int
    flags: int
    lun: int
    cb_length: int
    opcode: int
    lba: int
    vendor_byte: int
    blocks: int

    @property
    def is_read(self) -> bool:
        return bool(self.flags & CBW_FLAG_IN)


@dataclass(frozen=True)
class CswInfo:
    """Decoded SCSI BOT Command Status Wrapper."""

    tag: int
    data_residue: int
    status: int


def build_cbw(read: bool, lba: int, byte_len: int, tag: int = CBW_TAG) -> bytes:
    """Build a 31-byte SCSI BOT CBW for READ(10) or WRITE(10).

    Matches Protocol.kt::cbw byte-for-byte.
    """
    if byte_len <= 0:
        raise ValueError(f"byte_len must be positive, got {byte_len}")
    if not (0 <= lba <= 0xFFFFFFFF):
        raise ValueError(f"lba out of u32 range: {lba}")
    blocks = (byte_len + SECTOR - 1) // SECTOR
    if blocks > 0xFFFF:
        raise ValueError(f"too many blocks: {blocks} (max 65535)")

    transfer_len = blocks * SECTOR
    flags = CBW_FLAG_IN if read else CBW_FLAG_OUT
    opcode = SCSI_READ_10 if read else SCSI_WRITE_10
    vendor_byte = ((blocks >> 16) & 0xFF) if read else (1 if blocks > 16 else 0)

    header = struct.pack(
        "<IIIBBB",
        CBW_SIGNATURE,
        tag & 0xFFFFFFFF,
        transfer_len,
        flags,
        0,  # bCBWLUN
        10,  # bCBWCBLength
    )
    cdb = struct.pack(
        ">BBIBHB",
        opcode,
        0,
        lba,
        vendor_byte,
        blocks,
        0,
    )
    # CBWCB is 16 bytes; 10-byte CDB is padded with 6 trailing zeros -> 31 bytes total.
    return header + cdb + (b"\x00" * 6)


def parse_cbw(data: bytes | bytearray) -> CbwInfo:
    """Parse a 31-byte SCSI BOT CBW."""
    if len(data) < CBW_LEN:
        raise ProtocolError(f"CBW too short: {len(data)} bytes (need {CBW_LEN})")
    sig, tag, xfer_len, flags, lun, cb_len = struct.unpack_from("<IIIBBB", data, 0)
    if sig != CBW_SIGNATURE:
        raise ProtocolError(f"bad CBW signature: 0x{sig:08X}")
    opcode, _rsv0, lba, vendor_byte, blocks, _ctrl = struct.unpack_from(
        ">BBIBHB", data, 15
    )
    return CbwInfo(
        tag=tag,
        data_transfer_length=xfer_len,
        flags=flags,
        lun=lun,
        cb_length=cb_len,
        opcode=opcode,
        lba=lba,
        vendor_byte=vendor_byte,
        blocks=blocks,
    )


def parse_csw(
    csw: bytes | bytearray,
    length: int | None = None,
    expected_tag: int | None = None,
) -> CswInfo:
    """Validate and parse a 13-byte SCSI BOT CSW."""
    effective_len = len(csw) if length is None else min(length, len(csw))
    if effective_len < CSW_LEN:
        raise ProtocolError(f"CSW too short: {effective_len} bytes (need {CSW_LEN})")
    sig, tag, residue, status = struct.unpack_from("<IIIB", csw, 0)
    if sig != CSW_SIGNATURE:
        raise ProtocolError(f"bad CSW signature: 0x{sig:08X}")
    if expected_tag is not None and tag != (expected_tag & 0xFFFFFFFF):
        raise ProtocolError(
            f"CSW tag mismatch: got 0x{tag:08X}, expected 0x{expected_tag:08X}"
        )
    if status != 0:
        raise ProtocolError(f"command failed, CSW status={status}")
    return CswInfo(tag=tag, data_residue=residue, status=status)


def csw_residue(csw: bytes | bytearray, length: int | None = None) -> int:
    """Validate CSW and return dCSWDataResidue."""
    return parse_csw(csw, length=length).data_residue


# ---------------------------------------------------------------------------
# Command buffer packing & helpers
# ---------------------------------------------------------------------------


def is_board_v1(info: bytes | bytearray) -> bool:
    """Return True if byte 0x34 of vsInfo is 0xE9 (board version 1)."""
    return len(info) > BOARD_V1_MARKER_OFFSET and info[BOARD_V1_MARKER_OFFSET] == BOARD_V1_MARKER


def pack_command(op: int, payload: bytes | bytearray = b"", board_v1: bool = False) -> bytes:
    """Pack a command into a zero-padded mailbox buffer (512 bytes or larger).

    Board v0: [op u8][len u8][payload...]
    Board v1: [op u16 LE][len u16 LE][payload...]
    """
    max_op = 0xFFFF if board_v1 else 0xFF
    max_payload = 0xFFFF if board_v1 else 0xFF
    if not (0 <= op <= max_op):
        raise ValueError(f"op {op} out of range 0..{max_op} for board_v1={board_v1}")
    payload_len = len(payload)
    if payload_len > max_payload:
        raise ValueError(
            f"payload too large: {payload_len} bytes (max {max_payload} for board_v1={board_v1})"
        )

    size = ((payload_len & ~0x1FF) + 0x400) if payload_len > 0x1FC else SECTOR
    buf = bytearray(size)
    if board_v1:
        struct.pack_into("<HH", buf, 0, op, payload_len)
        header_len = 4
    else:
        struct.pack_into("<BB", buf, 0, op, payload_len)
        header_len = 2
    buf[header_len : header_len + payload_len] = payload
    return bytes(buf)


def unpack_command(buf: bytes | bytearray, board_v1: bool = False) -> tuple[int, bytes]:
    """Decode (op, payload) from a command mailbox buffer."""
    header_len = 4 if board_v1 else 2
    if len(buf) < header_len:
        raise ProtocolError(f"command buffer too short: {len(buf)} bytes")
    if board_v1:
        op, length = struct.unpack_from("<HH", buf, 0)
    else:
        op, length = struct.unpack_from("<BB", buf, 0)
    if header_len + length > len(buf):
        raise ProtocolError(
            f"command payload length {length} exceeds buffer size {len(buf) - header_len}"
        )
    return op, bytes(buf[header_len : header_len + length])


def pack_time_payload(
    year: int, month: int, day: int, hour: int, minute: int, second: int
) -> bytes:
    """Build SET_TIME payload: [year lo, year hi, month(1-12), day, hour, min, sec]."""
    if not (1970 <= year <= 65535):
        raise ValueError(f"invalid year: {year}")
    if not (1 <= month <= 12):
        raise ValueError(f"invalid month: {month}")
    if not (1 <= day <= 31):
        raise ValueError(f"invalid day: {day}")
    if not (0 <= hour <= 23):
        raise ValueError(f"invalid hour: {hour}")
    if not (0 <= minute <= 59):
        raise ValueError(f"invalid minute: {minute}")
    if not (0 <= second <= 59):
        raise ValueError(f"invalid second: {second}")
    return struct.pack("<HBBBBB", year, month, day, hour, minute, second)


def frame_read_len(size: int) -> int:
    """Compute READ(10) byte length for a video frame of `size` bytes."""
    if size < 0:
        raise ValueError(f"frame size must be non-negative, got {size}")
    return (size & ~0x1FF) + 0x200


def is_jpeg(frame: bytes | bytearray) -> bool:
    """Return True if frame begins with a JPEG SOI marker (0xFF 0xD8)."""
    return len(frame) > 4 and frame[0] == 0xFF and frame[1] == 0xD8


# ---------------------------------------------------------------------------
# SD card directory records & filename validation (matched to Protocol.kt)
# ---------------------------------------------------------------------------


class ClipKind(str, Enum):
    """Clip classification from bits 12-15 of typeAndSeq in 6-byte directory records."""

    VIDEO = "VIDEO"
    LOCKED_VIDEO = "LOCKED_VIDEO"
    PHOTO = "PHOTO"
    OTHER = "OTHER"


@dataclass(frozen=True)
class CameraClip:
    """One clip or photo listed in the camera's SD card directory."""

    index: int
    name: str
    kind: ClipKind
    rear_channel: bool
    year: int
    month: int
    day: int
    hour: int
    minute: int
    second: int

    @property
    def is_locked(self) -> bool:
        return self.kind == ClipKind.LOCKED_VIDEO

    @property
    def is_photo(self) -> bool:
        return self.kind == ClipKind.PHOTO

    def formatted_timestamp(self) -> str:
        return (
            f"{self.year:04d}-{self.month:02d}-{self.day:02d} "
            f"{self.hour:02d}:{self.minute:02d}:{self.second:02d}"
        )

    def sortable_key(self) -> int:
        """Packed calendar key YYYYMMDDHHmmss for locale/timezone-independent sorting."""
        return (
            ((((self.year * 100 + self.month) * 100 + self.day) * 100 + self.hour) * 100 + self.minute)
            * 100
            + self.second
        )

    def to_dict(self) -> dict[str, object]:
        return {
            "index": self.index,
            "name": self.name,
            "kind": self.kind.value,
            "rear_channel": self.rear_channel,
            "is_locked": self.is_locked,
            "is_photo": self.is_photo,
            "timestamp": self.formatted_timestamp(),
            "year": self.year,
            "month": self.month,
            "day": self.day,
            "hour": self.hour,
            "minute": self.minute,
            "second": self.second,
        }


def validate_filename(name: str) -> bytes:
    """Validate a camera filename before placing it on the wire or saving locally.

    Rejects empty names, names > 64 chars, path separators, parent traversal (`..`),
    whitespace/control characters, and non-ASCII characters. Matches Protocol.kt.
    """
    if not name or len(name) > MAX_FILENAME_LEN:
        raise ValueError(f"invalid filename length: {len(name)}")
    if ".." in name:
        raise ValueError("invalid filename: path traversal")
    for ch in name:
        code = ord(ch)
        if not (0x21 <= code <= 0x7E) or ch in ("/", "\\"):
            raise ValueError(f"invalid character in filename: {ch!r}")
    return name.encode("ascii")


def parse_file_entry(
    buf: bytes | bytearray, off: int, index: int
) -> CameraClip | None:
    """Parse a single 6-byte packed directory record at `off` in `buf`.

    Returns None for empty slots (year <= 1980) or out-of-range FAT date/time fields.
    Matches Protocol.kt::parseFileEntry byte-for-byte.
    """
    if index < 1 or off < 0 or off + FILE_ENTRY_SIZE > len(buf):
        return None
    type_and_seq, dos_date, dos_time = struct.unpack_from("<HHH", buf, off)

    year = ((dos_date >> 9) & 0x7F) + 1980
    month = (dos_date >> 5) & 0x0F
    day = dos_date & 0x1F
    hour = (dos_time >> 11) & 0x1F
    minute = (dos_time >> 5) & 0x3F
    second = (dos_time & 0x1F) * 2

    if year <= 1980 or not (1 <= month <= 12) or not (1 <= day <= 31):
        return None
    if not (0 <= hour <= 23) or not (0 <= minute <= 59) or not (0 <= second <= 59):
        return None

    seq = type_and_seq & 0x0FFF
    is_photo_flag = (type_and_seq & 0x4000) != 0
    if (type_and_seq & 0x1000) != 0:
        if (type_and_seq & 0x2000) != 0:
            prefix, kind, rear_channel = "LOB", ClipKind.LOCKED_VIDEO, True
        else:
            prefix, kind, rear_channel = "LOK", ClipKind.LOCKED_VIDEO, False
    elif (type_and_seq & 0x8000) != 0:
        prefix, kind, rear_channel = "MOV", ClipKind.VIDEO, False
    elif (type_and_seq & 0x2000) != 0:
        prefix, kind, rear_channel = "MOB", ClipKind.VIDEO, True
    elif is_photo_flag:
        prefix, kind, rear_channel = "PHO", ClipKind.PHOTO, False
    else:
        prefix, kind, rear_channel = "OTHER", ClipKind.OTHER, False

    ext = ".jpg" if (is_photo_flag and kind == ClipKind.PHOTO) else ".AVI"
    file_name = f"{prefix}{seq:05d}{ext}"
    return CameraClip(
        index=index,
        name=file_name,
        kind=kind,
        rear_channel=rear_channel,
        year=year,
        month=month,
        day=day,
        hour=hour,
        minute=minute,
        second=second,
    )


def parse_file_list(
    buf: bytes | bytearray, max_entries: int = MAX_FILE_LIST_ENTRIES
) -> list[CameraClip]:
    """Parse a packed directory buffer into clips sorted newest-first, skipping invalid/empty slots."""
    clamped_max = max(0, min(max_entries, MAX_FILE_LIST_ENTRIES))
    cap = min(len(buf) // FILE_ENTRY_SIZE, clamped_max)
    if cap <= 0:
        return []
    result: list[CameraClip] = []
    for i in range(cap):
        clip = parse_file_entry(buf, i * FILE_ENTRY_SIZE, index=i + 1)
        if clip is not None:
            result.append(clip)
    result.sort(key=lambda c: (c.sortable_key(), c.index), reverse=True)
    return result


def parse_file_size_reply(reply: bytes | bytearray) -> int | None:
    """Parse 4-byte little-endian signed size reply from OPEN_FILE_READ (op 39)."""
    if len(reply) < 4:
        return None
    (size,) = struct.unpack_from("<i", reply, 0)
    return size if 1 <= size <= MAX_DOWNLOAD_BYTES else None


# ---------------------------------------------------------------------------
# vsInfo state block parser
# ---------------------------------------------------------------------------


@dataclass(frozen=True)
class CamState:
    """Parsed 512-byte vsInfo block (camera state + current frame header)."""

    raw_flags: int
    playback: bool
    recording: bool
    locked: bool
    playing: bool
    watermark: bool
    muted: bool
    sd_present: bool
    picture: bool
    motion_detect: bool
    formatting: bool
    plist_ready: bool
    tf_ok: bool
    clip_total_sec: int
    clip_pos_sec: int
    gsensor_level: int
    duration_byte: int
    file_count: int
    frame_size: int
    frame_seq: int
    audio_flag: int
    audio_seq: int
    firmware_version: str | None
    playback_speed: int
    tail_check: int
    is_an_num: int
    event_byte: int
    board_marker: int

    @property
    def playlist(self) -> bool:
        return self.plist_ready

    @property
    def total_time(self) -> int:
        return self.clip_total_sec

    @property
    def current_time(self) -> int:
        return self.clip_pos_sec

    @property
    def file_index(self) -> int:
        return self.file_count

    @property
    def no_tail_check(self) -> bool:
        return self.playback

    @property
    def board_v1(self) -> bool:
        return self.board_marker == BOARD_V1_MARKER

    @property
    def is_valid(self) -> bool:
        if self.raw_flags == 0:
            return False
        if not (0 <= self.frame_size <= MAX_FRAME):
            return False
        # In playback (0x8000), u32@0x14 carries clip audio and frame_size may be 0
        # between clips. Keep strict audio_flag/frame_size checks for live mode only.
        if self.playback:
            return True
        return self.audio_flag in (0, AUDIO_CHUNK) and self.frame_size > 0

    @classmethod
    def parse(cls, data: bytes | bytearray, *, strict: bool = True) -> "CamState | None":
        """Parse a 512-byte vsInfo block.

        When strict=True (default, matching Protocol.kt):
        - Live mode (flags & 0x8000 == 0): requires flags != 0, audio_flag in
          {0, 0x2000}, and 1 <= frame_size <= MAX_FRAME.
        - Playback mode (flags & 0x8000 != 0): accepts any audio_flag (carries
          clip audio) and allows frame_size == 0 (between clips), while still
          requiring 0 <= frame_size <= MAX_FRAME.
        """
        if len(data) < SECTOR:
            return None

        flags = struct.unpack_from("<H", data, 0x00)[0]
        clip_total_sec, clip_pos_sec = struct.unpack_from("<HH", data, 0x02)
        gsensor_level, duration_byte = struct.unpack_from("<BB", data, 0x06)
        (file_count,) = struct.unpack_from("<H", data, 0x08)
        frame_size, frame_seq, audio_flag, audio_seq = struct.unpack_from(
            "<IIII", data, 0x0C
        )
        fw_chars: list[str] = []
        for b in data[0x1C:0x28]:
            if b == 0:
                break
            if 0x20 <= b <= 0x7E:
                fw_chars.append(chr(b))
        fw_str = "".join(fw_chars).strip()
        firmware_version: str | None = fw_str or None

        (playback_speed,) = struct.unpack_from("<H", data, 0x26)
        (tail_check,) = struct.unpack_from("<I", data, 0x2C)
        (is_an_num,) = struct.unpack_from("<H", data, 0x30)
        event_byte = data[0x32]
        board_marker = data[0x34]

        state = cls(
            raw_flags=flags,
            playback=bool(flags & 0x8000),
            recording=bool(flags & 0x4000),
            locked=bool(flags & 0x2000),
            playing=bool(flags & 0x1000),
            watermark=bool(flags & 0x0800),
            muted=bool(flags & 0x0400),
            sd_present=bool(flags & 0x0200),
            picture=bool(flags & 0x0100),
            motion_detect=bool(flags & 0x0080),
            formatting=bool(flags & 0x0040),
            plist_ready=bool(flags & 0x0020),
            tf_ok=(flags & 0x0010) == 0,
            clip_total_sec=clip_total_sec,
            clip_pos_sec=clip_pos_sec,
            gsensor_level=gsensor_level,
            duration_byte=duration_byte,
            file_count=file_count,
            frame_size=frame_size,
            frame_seq=frame_seq,
            audio_flag=audio_flag,
            audio_seq=audio_seq,
            firmware_version=firmware_version,
            playback_speed=playback_speed,
            tail_check=tail_check,
            is_an_num=is_an_num,
            event_byte=event_byte,
            board_marker=board_marker,
        )
        if strict and not state.is_valid:
            return None
        return state

    def frame_looks_complete(self, frame: bytes | bytearray) -> bool:
        """Verify the vendor frame tail check: u32 LE at (frame_size - 8) & ~3 == tail_check."""
        if self.no_tail_check:
            return True
        off = (self.frame_size - 8) & ~3
        if off < 0 or off + 4 > len(frame):
            return False
        (actual,) = struct.unpack_from("<I", frame, off)
        return actual == self.tail_check

    def to_dict(self) -> dict[str, object]:
        d = asdict(self)
        d["board_v1"] = self.board_v1
        d["is_valid"] = self.is_valid
        d["raw_flags_hex"] = f"0x{self.raw_flags:04X}"
        d["tail_check_hex"] = f"0x{self.tail_check:08X}"
        return d


# ---------------------------------------------------------------------------
# Sector I/O transport abstraction & pyusb BOT implementation
# ---------------------------------------------------------------------------


class SectorIO(Protocol):
    """Raw sector access to the camera (SCSI BOT over USB, or a test fake)."""

    def read(self, lba: int, length: int) -> bytes: ...
    def write(self, lba: int, data: bytes) -> int: ...
    def close(self) -> None: ...


class PyUsbBotIO:
    """SCSI Bulk-Only Transport implementation on top of pyusb."""

    def __init__(
        self,
        dev: object,
        intf_num: int,
        ep_out: object,
        ep_in: object,
        reattach_kernel: bool = False,
    ) -> None:
        self._dev = dev
        self._intf_num = intf_num
        self._ep_out = ep_out
        self._ep_in = ep_in
        self._reattach_kernel = reattach_kernel

    @classmethod
    def open(
        cls,
        vid: int = VID,
        pids: Sequence[int] = PIDS,
    ) -> "PyUsbBotIO":  # pragma: no cover - requires live USB hardware
        if _usb_core is None or _usb_util is None:
            raise RuntimeError(
                "pyusb is required for live USB operations. Install it with:\n"
                "  pip install pyusb\n"
                "(On Windows, bind the camera interface with Zadig/WinUSB or install libusb.)"
            )

        dev = None
        for pid in pids:
            dev = _usb_core.find(idVendor=vid, idProduct=pid)
            if dev is not None:
                break
        if dev is None:
            pid_list = ", ".join(f"0x{p:04X}" for p in pids)
            raise ProtocolError(
                f"No Jieli dashcam found (VID 0x{vid:04X}, PIDs {pid_list}). "
                "Check USB cable/permissions."
            )

        reattach = False
        try:
            cfg = dev.get_active_configuration()
        except Exception:
            dev.set_configuration()
            cfg = dev.get_active_configuration()

        # Prefer Mass Storage interface (class 0x08), else interface 0.
        intf = None
        for candidate in cfg:
            if candidate.bInterfaceClass == 0x08:
                intf = candidate
                break
        if intf is None:
            intf = cfg[(0, 0)]

        intf_num = intf.bInterfaceNumber
        try:
            if dev.is_kernel_driver_active(intf_num):
                dev.detach_kernel_driver(intf_num)
                reattach = True
        except (NotImplementedError, AttributeError):
            pass

        _usb_util.claim_interface(dev, intf_num)

        ep_out = None
        ep_in = None
        for ep in intf:
            if _usb_util.endpoint_type(ep.bmAttributes) != _usb_util.ENDPOINT_TYPE_BULK:
                continue
            direction = _usb_util.endpoint_direction(ep.bEndpointAddress)
            if direction == _usb_util.ENDPOINT_IN and ep_in is None:
                ep_in = ep
            elif direction == _usb_util.ENDPOINT_OUT and ep_out is None:
                ep_out = ep

        if ep_in is None or ep_out is None:
            _usb_util.release_interface(dev, intf_num)
            raise ProtocolError("Mass storage interface lacks bulk IN/OUT endpoints")

        # Match vendor behavior: clear halt on both bulk endpoints before starting.
        for ep in (ep_out, ep_in):
            try:
                dev.clear_halt(ep.bEndpointAddress)
            except Exception:
                pass

        return cls(dev, intf_num, ep_out, ep_in, reattach_kernel=reattach)

    def _send_cbw(self, cbw: bytes) -> None:
        written = self._dev.write(
            self._ep_out.bEndpointAddress, cbw, timeout=WRITE_TIMEOUT_MS
        )
        if written != len(cbw):
            raise ProtocolError(f"CBW short write: {written}/{len(cbw)}")

    def _read_csw(self) -> int:
        raw = bytes(
            self._dev.read(
                self._ep_in.bEndpointAddress, CSW_READ_LEN, timeout=READ_TIMEOUT_MS
            )
        )
        return csw_residue(raw)

    def read(self, lba: int, length: int) -> bytes:
        cbw = build_cbw(read=True, lba=lba, byte_len=length)
        total = ((length + SECTOR - 1) // SECTOR) * SECTOR
        self._send_cbw(cbw)

        buf = bytearray()
        while len(buf) < total:
            want = min(MAX_XFER, total - len(buf))
            chunk = bytes(
                self._dev.read(
                    self._ep_in.bEndpointAddress, want, timeout=READ_TIMEOUT_MS
                )
            )
            if not chunk:
                raise ProtocolError(f"bulk IN stalled at {len(buf)}/{total}")
            buf.extend(chunk)

        residue = self._read_csw()
        usable = max(0, min(length, total - residue))
        return bytes(buf[:usable])

    def write(self, lba: int, data: bytes) -> int:
        cbw = build_cbw(read=False, lba=lba, byte_len=len(data))
        total = ((len(data) + SECTOR - 1) // SECTOR) * SECTOR
        padded = data if len(data) == total else data + b"\x00" * (total - len(data))
        self._send_cbw(cbw)

        sent = 0
        while sent < total:
            end = min(total, sent + MAX_XFER)
            n = self._dev.write(
                self._ep_out.bEndpointAddress, padded[sent:end], timeout=WRITE_TIMEOUT_MS
            )
            if n <= 0:
                raise ProtocolError(f"bulk OUT failed at {sent}/{total}")
            sent += n

        residue = self._read_csw()
        return max(0, min(len(data), total - residue))

    def close(self) -> None:
        if _usb_util is not None:
            try:
                _usb_util.release_interface(self._dev, self._intf_num)
            except Exception:
                pass
        if self._reattach_kernel:
            try:
                self._dev.attach_kernel_driver(self._intf_num)
            except Exception:
                pass


# ---------------------------------------------------------------------------
# High-level JlCamera session
# ---------------------------------------------------------------------------


@dataclass(frozen=True)
class ProbeResult:
    """Summary returned by JlCamera.probe()."""

    sector_map: SectorMap
    p1_start_lba: int
    board_v1: bool
    uid: str | None = None
    vendor_id: int | None = None
    card_size: tuple[int, int] | None = None

    def to_dict(self) -> dict[str, object]:
        return {
            "sector_map": self.sector_map.name,
            "p1_start_lba": self.p1_start_lba,
            "lbas": {
                "vs_info": f"0x{self.sector_map.vs_info:X}",
                "as_data": f"0x{self.sector_map.as_data:X}",
                "vs_data": f"0x{self.sector_map.vs_data:X}",
                "cmd_write": f"0x{self.sector_map.cmd_write:X}",
                "cmd_read": f"0x{self.sector_map.cmd_read:X}",
            },
            "board_version": 1 if self.board_v1 else 0,
            "uid": self.uid,
            "vendor_id": f"0x{self.vendor_id:08X}" if self.vendor_id is not None else None,
            "card_size": (
                {"capacity": self.card_size[0], "free": self.card_size[1]}
                if self.card_size is not None
                else None
            ),
        }


@dataclass(frozen=True)
class PollResult:
    state: CamState
    jpeg: bytes | None


class JlCamera:
    """Jieli dashcam session over SectorIO: probe, commands, status, and MJPEG frames."""

    STALL_KICK_POLLS = 20
    _DEFAULT_STALL_KICK_LEN = 0x4000

    def __init__(self, io: SectorIO) -> None:
        self._io = io
        self.sector_map: SectorMap | None = None
        self.board_v1: bool = False
        self._last_frame_seq: int | None = None
        self._last_audio_seq: int | None = None
        self._last_frame_read_len: int = self._DEFAULT_STALL_KICK_LEN
        self._stalled_polls: int = 0

    def _require_probed(self) -> SectorMap:
        if self.sector_map is None:
            raise ProtocolError("Camera not probed yet; call probe() first")
        return self.sector_map

    def _read_sector_with_retry(self, lba: int, retries: int = 10) -> bytes:
        last_err: Exception | None = None
        for _ in range(retries):
            try:
                data = self._io.read(lba, SECTOR)
                if len(data) == SECTOR:
                    return data
            except Exception as exc:
                last_err = exc
        msg = f"camera did not answer sector read at LBA 0x{lba:X}"
        if last_err is not None:
            raise ProtocolError(f"{msg}: {last_err}") from last_err
        raise ProtocolError(msg)

    def probe(self, *, query_ids: bool = True) -> ProbeResult:
        """Read MBR (LBA 0) -> select LBA map -> read vsInfo -> detect board version."""
        mbr = self._read_sector_with_retry(0)
        (p1_start,) = struct.unpack_from("<I", mbr, MBR_PART1_LBA_OFFSET)
        self.sector_map = SectorMap.from_mbr(mbr)

        info = self._read_sector_with_retry(self.sector_map.vs_info)
        self.board_v1 = is_board_v1(info)

        uid: str | None = None
        vendor_id: int | None = None
        card_size: tuple[int, int] | None = None
        if query_ids:
            try:
                uid = self.read_uid()
            except Exception:
                uid = None
            try:
                vendor_id = self.read_vendor_id()
            except Exception:
                vendor_id = None
            try:
                card_size = self.read_card_size()
            except Exception:
                card_size = None

        return ProbeResult(
            sector_map=self.sector_map,
            p1_start_lba=p1_start,
            board_v1=self.board_v1,
            uid=uid,
            vendor_id=vendor_id,
            card_size=card_size,
        )

    def command(
        self, op: int, payload: bytes = b"\x00", reply_len: int = 0
    ) -> bytes | None:
        """Send a command to cmd_write; if op > 22, read reply from cmd_read."""
        smap = self._require_probed()
        buf = pack_command(op, payload, board_v1=self.board_v1)
        written = self._io.write(smap.cmd_write, buf)
        if written <= 0:
            raise ProtocolError(f"command op={op} not accepted")
        if op <= REPLY_THRESHOLD:
            return None
        reply = self._io.read(smap.cmd_read, len(buf))
        if not reply:
            return None
        want = max(reply_len, len(payload))
        return reply[: min(want, len(reply))]

    def read_status(self, *, strict: bool = True) -> CamState | None:
        smap = self._require_probed()
        info = self._io.read(smap.vs_info, SECTOR)
        if len(info) < SECTOR:
            return None
        return CamState.parse(info, strict=strict)

    def set_mode(self, playback: bool) -> None:
        self.command(Op.SET_MODE, bytes([1 if playback else 0]))

    def set_recording(self, on: bool) -> None:
        self.command(Op.SET_REC, bytes([1 if on else 0]))

    def set_locked(self, on: bool) -> None:
        self.command(Op.SET_LOCK, bytes([1 if on else 0]))

    def set_muted(self, on: bool) -> None:
        self.command(Op.SET_MUTE, bytes([1 if on else 0]))

    def set_watermark(self, on: bool) -> None:
        self.command(Op.SET_WATERMARK, bytes([1 if on else 0]))

    def select_playback_file(self, filename: str) -> None:
        self.command(Op.PLAY_FILE, validate_filename(filename))

    def set_playing(self, on: bool) -> None:
        self.command(Op.PLAY, bytes([1 if on else 0]))

    def take_picture(self) -> None:
        self.command(Op.TAKE_PICTURE)

    def format_sd(self) -> None:
        self.command(Op.FORMAT_SD, b"\x01")

    def delete_clip(self, filename: str) -> None:
        """Delete a clip or photo on the SD card via DELETE_FILE (op 18)."""
        self.command(Op.DELETE_FILE, validate_filename(filename))

    def lock_clip(self, filename: str) -> None:
        """Lock/protect a clip on the SD card via SET_PLAYBACK_LOCK (op 19)."""
        self.command(Op.SET_PLAYBACK_LOCK, validate_filename(filename))

    def list_clips(self, file_count: int | None = None) -> list[CameraClip]:
        """Fetch and parse the SD card clip directory via GET_FILE_LIST (op 42).

        If `file_count` is None, reads vsInfo to obtain the reported `file_count`.
        On board v0 with > 42 entries (> 255 bytes), falls back to reading cmd_read directly.
        """
        smap = self._require_probed()
        if file_count is None:
            state = self.read_status(strict=False)
            if state is None:
                raise ProtocolError("failed to read vsInfo for file_count")
            file_count = state.file_count
        if file_count <= 0:
            return []

        count = min(file_count, MAX_FILE_LIST_ENTRIES)
        byte_len = count * FILE_ENTRY_SIZE
        if self.board_v1 or byte_len <= 0xFF:
            raw = self.command(Op.GET_FILE_LIST, bytes(byte_len), reply_len=byte_len)
            if not raw:
                raise ProtocolError("empty file list reply")
        else:
            read_len = frame_read_len(byte_len)
            buf = self._io.read(smap.cmd_read, read_len)
            if not buf:
                raise ProtocolError("empty playback file list read")
            raw = buf[:byte_len]
        return parse_file_list(raw, max_entries=count)

    def download_clip(
        self,
        filename: str,
        out_path: Path | str,
        *,
        on_progress: Callable[[int, int], None] | None = None,
    ) -> int:
        """Download a clip from the SD card via ops 39 (open), 40 (read), and 41 (close).

        On any read error or stall mid-transfer, aborts the camera file handle with
        op 36 (CLOSE_UPGRADE_WRITE) before re-raising.
        """
        name_bytes = validate_filename(filename)
        open_reply = self.command(Op.OPEN_FILE_READ, name_bytes, reply_len=4)
        if not open_reply:
            raise ProtocolError(f"could not open {filename} on camera")
        total_size = parse_file_size_reply(open_reply)
        if total_size is None:
            raise ProtocolError(f"camera rejected open for {filename}")

        dest = Path(out_path)
        dest.parent.mkdir(parents=True, exist_ok=True)
        chunk_size = FILE_CHUNK_SIZE if self.board_v1 else 240
        downloaded = 0
        if on_progress is not None:
            on_progress(0, total_size)

        with dest.open("wb") as fh:
            while downloaded < total_size:
                want = min(chunk_size, total_size - downloaded)
                try:
                    chunk = self.command(Op.READ_FILE_CHUNK, bytes(want), reply_len=want)
                except Exception:
                    try:
                        self.command(Op.CLOSE_UPGRADE_WRITE, b"\x00")
                    except Exception:
                        pass
                    raise
                if not chunk:
                    try:
                        self.command(Op.CLOSE_UPGRADE_WRITE, b"\x00")
                    except Exception:
                        pass
                    raise ProtocolError(
                        f"file transfer stalled at {downloaded}/{total_size}"
                    )
                take = min(want, len(chunk))
                fh.write(chunk[:take])
                downloaded += take
                if on_progress is not None:
                    on_progress(downloaded, total_size)

        try:
            self.command(Op.CLOSE_FILE_READ, b"\x00")
        except Exception:
            pass
        return downloaded

    def sync_time(self, dt: datetime | None = None) -> None:
        now = dt or datetime.now()
        payload = pack_time_payload(
            now.year, now.month, now.day, now.hour, now.minute, now.second
        )
        self.command(Op.SET_TIME, payload)

    def set_speed_kmh(self, kmh: int) -> None:
        clamped = max(0, min(255, kmh))
        self.command(Op.SET_SPEED, bytes([clamped]))

    def read_uid(self) -> str | None:
        reply = self.command(Op.GET_DVR_UID, bytes(16), reply_len=16)
        if not reply:
            return None
        return reply[:16].hex()

    def read_vendor_id(self) -> int | None:
        reply = self.command(Op.GET_VENDOR, bytes(4), reply_len=4)
        if not reply or len(reply) < 4:
            return None
        return struct.unpack_from("<I", reply, 0)[0]

    def read_card_size(self) -> tuple[int, int] | None:
        reply = self.command(Op.GET_CARD_SIZE, bytes(8), reply_len=8)
        if not reply or len(reply) < 8:
            return None
        cap, free = struct.unpack_from("<II", reply, 0)
        return cap, free

    def kick_live_stream(self) -> int:
        """Read vs_data in <=64 KiB transfers to wake a stalled live preview stream."""
        smap = self._require_probed()
        total = max(SECTOR, min(self._last_frame_read_len, frame_read_len(MAX_FRAME)))
        got = 0
        while got < total:
            step = min(CHUNK, total - got)
            try:
                chunk = self._io.read(smap.vs_data, step)
            except Exception:
                break
            if not chunk:
                break
            got += len(chunk)
        return got

    def poll(self) -> PollResult | None:
        """Poll vsInfo once; drains pending audio mailbox and reads any new JPEG frame."""
        smap = self._require_probed()
        info = self._io.read(smap.vs_info, SECTOR)
        if len(info) < SECTOR:
            return None
        state = CamState.parse(info, strict=True)
        if state is None:
            return None

        # Drain the live audio mailbox whenever audio_seq advances so the camera's
        # preview buffer cannot fill up and stall video frames.
        if (
            not state.playback
            and state.audio_flag == AUDIO_CHUNK
            and state.audio_seq != self._last_audio_seq
        ):
            try:
                audio = self._io.read(smap.as_data, AUDIO_CHUNK)
            except Exception:
                audio = b""
            if audio:
                self._last_audio_seq = state.audio_seq

        if state.frame_seq == self._last_frame_seq:
            if not state.playback:
                self._stalled_polls += 1
                if self._stalled_polls > self.STALL_KICK_POLLS:
                    self._stalled_polls = 0
                    self.kick_live_stream()
            return PollResult(state=state, jpeg=None)
        self._stalled_polls = 0
        self._last_frame_seq = state.frame_seq
        if state.frame_size == 0:
            return PollResult(state=state, jpeg=None)

        want = frame_read_len(state.frame_size)
        self._last_frame_read_len = want
        raw = self._io.read(smap.vs_data, want)
        if len(raw) < state.frame_size:
            return PollResult(state=state, jpeg=None)

        frame = bytes(raw[: state.frame_size])
        if state.frame_looks_complete(frame) and is_jpeg(frame):
            return PollResult(state=state, jpeg=frame)
        return PollResult(state=state, jpeg=None)

    def grab_frame(
        self, *, timeout_s: float = 5.0, poll_interval_s: float = 0.02
    ) -> tuple[CamState, bytes]:
        """Poll until one complete, validated MJPEG frame is captured."""
        deadline = time.monotonic() + timeout_s
        while True:
            result = self.poll()
            if result is not None and result.jpeg is not None:
                return result.state, result.jpeg
            if time.monotonic() >= deadline:
                raise ProtocolError(
                    f"Timed out after {timeout_s:.1f}s waiting for a valid JPEG frame"
                )
            if poll_interval_s > 0:
                time.sleep(poll_interval_s)

    def stream_frames(
        self,
        out_dir: Path,
        count: int,
        *,
        timeout_s: float = 30.0,
        poll_interval_s: float = 0.02,
    ) -> list[Path]:
        """Capture `count` validated MJPEG frames into `out_dir`."""
        if count <= 0:
            raise ValueError("count must be positive")
        out_dir.mkdir(parents=True, exist_ok=True)
        saved: list[Path] = []
        deadline = time.monotonic() + timeout_s
        while len(saved) < count:
            remaining = max(0.0, deadline - time.monotonic())
            if remaining <= 0 and saved:
                break
            state, jpeg = self.grab_frame(
                timeout_s=max(remaining, 0.01), poll_interval_s=poll_interval_s
            )
            path = out_dir / f"frame_{len(saved) + 1:05d}_seq{state.frame_seq}.jpg"
            path.write_bytes(jpeg)
            saved.append(path)
        return saved

    def close(self) -> None:
        self._io.close()


# ---------------------------------------------------------------------------
# Offline packet/state parser (`demo-parse`)
# ---------------------------------------------------------------------------


def load_hex_or_file(source: str) -> bytes:
    """Load bytes from a file path (raw binary or ASCII hex) or an inline hex string."""
    candidate = Path(source)
    try:
        is_file = candidate.is_file()
    except OSError:
        is_file = False
    if is_file:
        raw = candidate.read_bytes()
        # If the file looks like ASCII hex text, decode it as hex; otherwise treat as raw binary.
        try:
            text = raw.decode("ascii").strip()
        except UnicodeDecodeError:
            return raw
        cleaned = "".join(text.split())
        if cleaned.startswith(("0x", "0X")):
            cleaned = cleaned[2:]
        if cleaned and len(cleaned) % 2 == 0 and all(
            c in "0123456789abcdefABCDEF" for c in cleaned
        ):
            return bytes.fromhex(cleaned)
        return raw

    cleaned = "".join(source.split())
    if cleaned.startswith(("0x", "0X")):
        cleaned = cleaned[2:]
    try:
        return bytes.fromhex(cleaned)
    except ValueError as exc:
        raise ValueError(
            f"Input is neither an existing file nor valid hex: {source!r}"
        ) from exc


def inspect_bytes(
    data: bytes, kind: str = "auto", *, board_v1: bool = False
) -> dict[str, object]:
    """Decode a CBW, CSW, MBR, vsInfo block, or command buffer for offline analysis."""
    detected = kind
    if detected == "auto":
        if len(data) >= 4 and data[:4] == b"USBC":
            detected = "cbw"
        elif len(data) >= 4 and data[:4] == b"USBS":
            detected = "csw"
        elif len(data) >= SECTOR and data[510:512] == b"\x55\xAA":
            detected = "mbr"
        elif len(data) >= SECTOR:
            state = CamState.parse(data, strict=True)
            detected = "vsinfo" if state is not None else "cmd"
        else:
            detected = "cmd"

    if detected == "cbw":
        info = parse_cbw(data)
        return {
            "type": "cbw",
            "tag": f"0x{info.tag:08X}",
            "direction": "IN (READ)" if info.is_read else "OUT (WRITE)",
            "opcode": f"0x{info.opcode:02X}",
            "lba": f"0x{info.lba:X}",
            "blocks": info.blocks,
            "transfer_length": info.data_transfer_length,
            "vendor_byte": info.vendor_byte,
            "lun": info.lun,
        }

    if detected == "csw":
        sig, tag, residue, status = struct.unpack_from("<IIIB", data, 0)
        return {
            "type": "csw",
            "signature_ok": sig == CSW_SIGNATURE,
            "tag": f"0x{tag:08X}",
            "data_residue": residue,
            "status": status,
            "status_ok": status == 0,
        }

    if detected == "mbr":
        smap = SectorMap.from_mbr(data)
        (p1_start,) = struct.unpack_from("<I", data, MBR_PART1_LBA_OFFSET)
        return {
            "type": "mbr",
            "p1_start_lba": p1_start,
            "sector_map": smap.name,
            "lbas": {
                "vs_info": f"0x{smap.vs_info:X}",
                "as_data": f"0x{smap.as_data:X}",
                "vs_data": f"0x{smap.vs_data:X}",
                "cmd_write": f"0x{smap.cmd_write:X}",
                "cmd_read": f"0x{smap.cmd_read:X}",
            },
        }

    if detected == "vsinfo":
        state = CamState.parse(data, strict=False)
        if state is None:
            raise ProtocolError(f"vsInfo requires at least {SECTOR} bytes, got {len(data)}")
        return {"type": "vsinfo", **state.to_dict()}

    if detected == "cmd":
        op, payload = unpack_command(data, board_v1=board_v1)
        try:
            op_name = Op(op).name
        except ValueError:
            op_name = f"UNKNOWN_{op}"
        return {
            "type": "cmd",
            "board_version": 1 if board_v1 else 0,
            "op": op,
            "op_name": op_name,
            "payload_len": len(payload),
            "payload_hex": payload.hex(),
            "expects_reply": op > REPLY_THRESHOLD,
        }

    raise ValueError(f"Unsupported packet type: {detected}")


# ---------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------


def _format_status(state: CamState) -> str:
    flags = [
        f"recording={state.recording}",
        f"locked={state.locked}",
        f"playing={state.playing}",
        f"muted={state.muted}",
        f"sd_present={state.sd_present}",
        f"tf_ok={state.tf_ok}",
        f"playback={state.playback}",
        f"plist_ready={state.plist_ready}",
        f"formatting={state.formatting}",
        f"watermark={state.watermark}",
        f"motion_detect={state.motion_detect}",
    ]
    lines = [
        f"Flags (0x{state.raw_flags:04X}): " + ", ".join(flags),
        f"Files: count={state.file_count}"
        + (
            f", playback={state.clip_pos_sec}s/{state.clip_total_sec}s"
            if state.playback
            else ""
        ),
        f"Frame: seq={state.frame_seq}, size={state.frame_size} B, "
        f"read_len={frame_read_len(state.frame_size)} B, tail_check=0x{state.tail_check:08X}",
        f"Audio: flag=0x{state.audio_flag:X}, seq={state.audio_seq}",
        f"Firmware: {state.firmware_version or 'unknown'} | "
        f"Board marker: 0x{state.board_marker:02X} (board_v1={state.board_v1})",
        f"Valid block: {state.is_valid}",
    ]
    return "\n".join(lines)


def _open_camera(vid: int, pids: Sequence[int]) -> JlCamera:
    io = PyUsbBotIO.open(vid=vid, pids=pids)
    return JlCamera(io)


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="jlcam.py",
        description="Clean-room USB prototype CLI for Jieli dashcams (0x1902:0x3241 / 0x3333).",
    )
    parser.add_argument(
        "--vid",
        type=lambda x: int(x, 0),
        default=VID,
        help=f"USB vendor ID (default: 0x{VID:04X})",
    )
    parser.add_argument(
        "--pid",
        type=lambda x: int(x, 0),
        default=None,
        help="USB product ID override (default: tries 0x3241 then 0x3333)",
    )
    parser.add_argument(
        "--json",
        action="store_true",
        dest="as_json",
        help="Emit machine-readable JSON output where supported",
    )

    sub = parser.add_subparsers(dest="subcommand", required=True)

    sub.add_parser(
        "probe",
        help="Detect camera, MBR LBA map, board version, UID, and vendor ID",
    )

    sub.add_parser(
        "status",
        help="Read and decode vsInfo flags (recording, locked, muted, SD card, etc.)",
    )

    p_cmd = sub.add_parser("cmd", help="Send a control command to the camera")
    p_cmd.add_argument(
        "action",
        choices=["rec", "lock", "mute", "snapshot", "sync-time", "format-sd"],
        help="Command action to send",
    )
    toggle = p_cmd.add_mutually_exclusive_group()
    toggle.add_argument(
        "--on",
        action="store_true",
        help="Enable state (for rec, lock, mute; default if neither --on/--off given)",
    )
    toggle.add_argument(
        "--off",
        action="store_true",
        help="Disable state (for rec, lock, mute)",
    )
    p_cmd.add_argument(
        "--time",
        default=None,
        help="ISO timestamp YYYY-MM-DDTHH:MM:SS for sync-time (default: host local time)",
    )
    p_cmd.add_argument(
        "--yes",
        action="store_true",
        help="Required confirmation flag for destructive commands (format-sd)",
    )

    p_grab = sub.add_parser("grab", help="Capture one validated MJPEG frame")
    p_grab.add_argument("--out", required=True, type=Path, help="Output JPEG path")
    p_grab.add_argument(
        "--timeout", type=float, default=5.0, help="Capture timeout in seconds"
    )

    p_stream = sub.add_parser("stream", help="Capture a sequence of validated MJPEG frames")
    p_stream.add_argument(
        "--out-dir", required=True, type=Path, help="Directory for captured JPEG frames"
    )
    p_stream.add_argument(
        "--count", required=True, type=int, help="Number of frames to capture"
    )
    p_stream.add_argument(
        "--timeout", type=float, default=30.0, help="Total capture timeout in seconds"
    )
    p_stream.add_argument(
        "--interval", type=float, default=0.02, help="Poll interval in seconds (default 0.02)"
    )

    sub.add_parser(
        "list-clips",
        help="List video clips and photos on the camera SD card (op 42)",
    )

    p_dl = sub.add_parser(
        "download",
        help="Download a clip or photo from the camera SD card (ops 39-41)",
    )
    p_dl.add_argument("filename", help="Camera filename (e.g. MOV00001.AVI or PHO00001.jpg)")
    p_dl.add_argument("--out", required=True, type=Path, help="Local destination file path")

    p_del = sub.add_parser(
        "delete",
        help="Delete a clip or photo on the camera SD card (op 18)",
    )
    p_del.add_argument("filename", help="Camera filename to delete (e.g. MOV00001.AVI)")
    p_del.add_argument(
        "--yes",
        action="store_true",
        help="Required confirmation flag to delete a clip",
    )

    p_lock = sub.add_parser(
        "lock-clip",
        help="Lock/protect a clip on the camera SD card (op 19)",
    )
    p_lock.add_argument("filename", help="Camera filename to lock (e.g. MOV00001.AVI)")

    p_demo = sub.add_parser(
        "demo-parse",
        help="Offline inspection of hex strings or binary files (CBW/CSW/MBR/vsInfo/cmd)",
    )
    p_demo.add_argument(
        "source",
        help="Hex string or path to a binary/hex dump file",
    )
    p_demo.add_argument(
        "--type",
        dest="kind",
        choices=["auto", "cbw", "csw", "mbr", "vsinfo", "cmd"],
        default="auto",
        help="Structure type to parse (default: auto)",
    )
    p_demo.add_argument(
        "--board-v1",
        action="store_true",
        help="Interpret command buffer using board v1 (16-bit) header",
    )

    return parser


def main(argv: Sequence[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)

    if args.subcommand == "demo-parse":
        try:
            raw = load_hex_or_file(args.source)
            result = inspect_bytes(raw, kind=args.kind, board_v1=args.board_v1)
        except (ValueError, ProtocolError) as exc:
            print(f"error: {exc}", file=sys.stderr)
            return 2

        if args.as_json:
            print(json.dumps(result, indent=2))
        else:
            for k, v in result.items():
                print(f"{k}: {v}")
        return 0

    pids = (args.pid,) if args.pid is not None else PIDS

    if args.subcommand == "cmd" and args.action == "format-sd" and not args.yes:
        print(
            "Refusing to format SD card without --yes confirmation.",
            file=sys.stderr,
        )
        return 2

    if args.subcommand == "delete" and not args.yes:
        print(
            "Refusing to delete clip without --yes confirmation.",
            file=sys.stderr,
        )
        return 2

    try:
        cam = _open_camera(args.vid, pids)
    except (RuntimeError, ProtocolError) as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 1

    try:
        probe = cam.probe(query_ids=(args.subcommand == "probe"))

        if args.subcommand == "probe":
            if args.as_json:
                print(json.dumps(probe.to_dict(), indent=2))
            else:
                print(f"Sector map:    {probe.sector_map.name} (MBR p1_start={probe.p1_start_lba})")
                print(
                    f"LBAs:          vsInfo=0x{probe.sector_map.vs_info:X}, "
                    f"asData=0x{probe.sector_map.as_data:X}, "
                    f"vsData=0x{probe.sector_map.vs_data:X}, "
                    f"cmdWrite=0x{probe.sector_map.cmd_write:X}, "
                    f"cmdRead=0x{probe.sector_map.cmd_read:X}"
                )
                print(f"Board version: {'v1 (16-bit cmd header)' if probe.board_v1 else 'v0 (8-bit cmd header)'}")
                print(f"DVR UID:       {probe.uid or 'unavailable'}")
                print(
                    f"Vendor ID:     "
                    f"{f'0x{probe.vendor_id:08X}' if probe.vendor_id is not None else 'unavailable'}"
                )
                if probe.card_size is not None:
                    print(f"Card size:     capacity={probe.card_size[0]}, free={probe.card_size[1]}")
            return 0

        if args.subcommand == "status":
            state = cam.read_status(strict=False)
            if state is None:
                print("error: failed to read vsInfo sector", file=sys.stderr)
                return 1
            if args.as_json:
                print(json.dumps(state.to_dict(), indent=2))
            else:
                print(_format_status(state))
            return 0

        if args.subcommand == "cmd":
            enable = not args.off
            if args.action == "rec":
                cam.set_recording(enable)
                print(f"Sent SET_REC ({'on' if enable else 'off'})")
            elif args.action == "lock":
                cam.set_locked(enable)
                print(f"Sent SET_LOCK ({'on' if enable else 'off'})")
            elif args.action == "mute":
                cam.set_muted(enable)
                print(f"Sent SET_MUTE ({'on' if enable else 'off'})")
            elif args.action == "snapshot":
                cam.take_picture()
                print("Sent TAKE_PICTURE")
            elif args.action == "sync-time":
                dt = datetime.fromisoformat(args.time) if args.time else datetime.now()
                cam.sync_time(dt)
                print(f"Sent SET_TIME ({dt.isoformat(timespec='seconds')})")
            elif args.action == "format-sd":
                cam.format_sd()
                print("Sent FORMAT_SD")
            return 0

        if args.subcommand == "grab":
            state, jpeg = cam.grab_frame(timeout_s=args.timeout)
            args.out.parent.mkdir(parents=True, exist_ok=True)
            args.out.write_bytes(jpeg)
            print(
                f"Saved {len(jpeg)} bytes (seq={state.frame_seq}) to {args.out}"
            )
            return 0

        if args.subcommand == "stream":
            paths = cam.stream_frames(
                args.out_dir,
                args.count,
                timeout_s=args.timeout,
                poll_interval_s=args.interval,
            )
            print(f"Captured {len(paths)} frame(s) into {args.out_dir}")
            return 0

        if args.subcommand == "list-clips":
            clips = cam.list_clips()
            if args.as_json:
                print(json.dumps([c.to_dict() for c in clips], indent=2))
            elif not clips:
                print("No clips found.")
            else:
                for c in clips:
                    ch = " [rear]" if c.rear_channel else ""
                    print(
                        f"{c.index:4d}  {c.name:<14s}  {c.kind.value:<12s}  "
                        f"{c.formatted_timestamp()}{ch}"
                    )
            return 0

        if args.subcommand == "download":
            nbytes = cam.download_clip(args.filename, args.out)
            if args.as_json:
                print(
                    json.dumps(
                        {
                            "filename": args.filename,
                            "out": str(args.out),
                            "bytes": nbytes,
                        },
                        indent=2,
                    )
                )
            else:
                print(f"Downloaded {args.filename} ({nbytes} bytes) to {args.out}")
            return 0

        if args.subcommand == "delete":
            cam.delete_clip(args.filename)
            if args.as_json:
                print(json.dumps({"action": "delete", "filename": args.filename}, indent=2))
            else:
                print(f"Sent DELETE_FILE ({args.filename})")
            return 0

        if args.subcommand == "lock-clip":
            cam.lock_clip(args.filename)
            if args.as_json:
                print(json.dumps({"action": "lock-clip", "filename": args.filename}, indent=2))
            else:
                print(f"Sent SET_PLAYBACK_LOCK ({args.filename})")
            return 0

    except (ProtocolError, ValueError) as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 1
    finally:
        cam.close()

    return 0


if __name__ == "__main__":  # pragma: no cover
    raise SystemExit(main())
