"""Unit tests for tools/jlcam.py (zero external hardware/pyusb dependencies)."""

from __future__ import annotations

from datetime import datetime
import json
from pathlib import Path
import struct
import sys

import pytest

sys.path.insert(0, str(Path(__file__).resolve().parent))
import jlcam


def _make_jpeg(size: int = 5000, seed: int = 31) -> bytes:
    buf = bytearray((i * seed) & 0xFF for i in range(size))
    buf[0] = 0xFF
    buf[1] = 0xD8
    buf[-2] = 0xFF
    buf[-1] = 0xD9
    return bytes(buf)


def _make_vsinfo(
    *,
    flags: int = 0x4200,  # recording | sd_present
    frame_size: int = 5000,
    frame_seq: int = 1,
    audio_flag: int = 0,
    audio_seq: int = 0,
    tail_check: int = 0,
    board_v1: bool = False,
) -> bytes:
    buf = bytearray(jlcam.SECTOR)
    struct.pack_into("<H", buf, 0x00, flags)
    struct.pack_into("<IIII", buf, 0x0C, frame_size, frame_seq, audio_flag, audio_seq)
    struct.pack_into("<I", buf, 0x2C, tail_check)
    if board_v1:
        buf[0x34] = jlcam.BOARD_V1_MARKER
    return bytes(buf)


class FakeSectorIO:
    """In-memory fake Jieli dashcam implementing the mailbox sector protocol."""

    def __init__(self, *, map_a: bool = True, board_v1: bool = False) -> None:
        self.map_a = map_a
        self.board_v1 = board_v1
        self.smap = jlcam.MAP_A if map_a else jlcam.MAP_B
        self.uid_bytes = bytes.fromhex("0123456789abcdef0011223344556677")
        self.vendor_id = 0x11223344
        self.card_cap = 32_000_000
        self.card_free = 12_345_678
        self.frames: list[bytes] = [_make_jpeg(5000, 31), _make_jpeg(4200, 17)]
        self.frame_seq = 1
        self.auto_advance = False
        self._latched_frame: bytes | None = None
        self.last_cmd_buf: bytes | None = None
        self.cmd_history: list[tuple[int, bytes]] = []
        self.closed = False
        self._pending_reply = b""

    def _current_frame(self) -> bytes:
        idx = (self.frame_seq - 1) % len(self.frames)
        return self.frames[idx]

    def read(self, lba: int, length: int) -> bytes:
        if lba == 0:
            mbr = bytearray(jlcam.SECTOR)
            struct.pack_into("<I", mbr, jlcam.MBR_PART1_LBA_OFFSET, 8 if self.map_a else 0x3F)
            mbr[510:512] = b"\x55\xAA"
            return bytes(mbr[:length])

        if lba == self.smap.vs_info:
            frame = self._current_frame()
            self._latched_frame = frame
            tail_off = (len(frame) - 8) & ~3
            (tail_val,) = struct.unpack_from("<I", frame, tail_off)
            info = _make_vsinfo(
                flags=0x4600,  # recording | muted | sd_present
                frame_size=len(frame),
                frame_seq=self.frame_seq,
                tail_check=tail_val,
                board_v1=self.board_v1,
            )
            if self.auto_advance:
                self.frame_seq += 1
            return info[:length]

        if lba == self.smap.vs_data:
            frame = self._latched_frame or self._current_frame()
            padded = frame + b"\x00" * (jlcam.frame_read_len(len(frame)) - len(frame))
            return padded[:length]

        if lba == self.smap.cmd_read:
            padded = self._pending_reply + b"\x00" * max(0, length - len(self._pending_reply))
            return padded[:length]

        return bytes(length)

    def write(self, lba: int, data: bytes) -> int:
        if lba == self.smap.cmd_write:
            self.last_cmd_buf = data
            op, payload = jlcam.unpack_command(data, board_v1=self.board_v1)
            self.cmd_history.append((op, payload))
            if op == jlcam.Op.GET_DVR_UID:
                self._pending_reply = self.uid_bytes
            elif op == jlcam.Op.GET_VENDOR:
                self._pending_reply = struct.pack("<I", self.vendor_id)
            elif op == jlcam.Op.GET_CARD_SIZE:
                self._pending_reply = struct.pack("<II", self.card_cap, self.card_free)
            else:
                self._pending_reply = b""
        return len(data)

    def close(self) -> None:
        self.closed = True


# ---------------------------------------------------------------------------
# CBW / CSW tests
# ---------------------------------------------------------------------------


def test_read_cbw_matches_vendor_layout() -> None:
    # Exact golden vector from ProtocolTest.kt
    expected = bytes.fromhex(
        "55534243 50EAB474 00020000 80 00 0A 28 00 00000380 00 0001 00 000000000000"
    )
    actual = jlcam.build_cbw(read=True, lba=0x380, byte_len=512)
    assert len(actual) == 31
    assert actual == expected

    parsed = jlcam.parse_cbw(actual)
    assert parsed.is_read is True
    assert parsed.tag == jlcam.CBW_TAG
    assert parsed.lba == 0x380
    assert parsed.blocks == 1
    assert parsed.data_transfer_length == 512
    assert parsed.opcode == jlcam.SCSI_READ_10


def test_write_cbw_sets_vendor_flag_above_16_blocks() -> None:
    small = jlcam.build_cbw(read=False, lba=0x340, byte_len=512)
    assert small[15] == jlcam.SCSI_WRITE_10
    assert small[21] == 0

    boundary = jlcam.build_cbw(read=False, lba=0x340, byte_len=16 * 512)
    assert boundary[21] == 0

    big = jlcam.build_cbw(read=False, lba=0x340, byte_len=17 * 512)
    assert big[21] == 1
    assert jlcam.parse_cbw(big).blocks == 17


def test_build_cbw_validation() -> None:
    with pytest.raises(ValueError):
        jlcam.build_cbw(read=True, lba=0, byte_len=0)
    with pytest.raises(ValueError):
        jlcam.build_cbw(read=True, lba=0, byte_len=0x10000 * 512)


def test_csw_parsing_and_errors() -> None:
    good = bytes.fromhex("55534253 50EAB474 10000000 00")
    assert jlcam.csw_residue(good) == 16
    info = jlcam.parse_csw(good, expected_tag=jlcam.CBW_TAG)
    assert info.status == 0 and info.data_residue == 16

    with pytest.raises(jlcam.ProtocolError, match="short"):
        jlcam.parse_csw(good[:12])

    bad_sig = b"\x00" * 13
    with pytest.raises(jlcam.ProtocolError, match="signature"):
        jlcam.parse_csw(bad_sig)

    bad_status = bytes.fromhex("55534253 50EAB474 00000000 01")
    with pytest.raises(jlcam.ProtocolError, match="status=1"):
        jlcam.parse_csw(bad_status)

    with pytest.raises(jlcam.ProtocolError, match="tag mismatch"):
        jlcam.parse_csw(good, expected_tag=0xDEADBEEF)


# ---------------------------------------------------------------------------
# MBR LBA map & command buffer tests
# ---------------------------------------------------------------------------


def test_sector_map_from_mbr() -> None:
    mbr = bytearray(512)
    mbr[0x1C6] = 8
    assert jlcam.SectorMap.from_mbr(mbr) == jlcam.MAP_A

    mbr[0x1C6] = 0x3F
    assert jlcam.SectorMap.from_mbr(mbr) == jlcam.MAP_B

    with pytest.raises(jlcam.ProtocolError):
        jlcam.SectorMap.from_mbr(b"\x00" * 100)


def test_pack_and_unpack_command_v0_and_v1() -> None:
    v0 = jlcam.pack_command(jlcam.Op.SET_REC, b"\x01", board_v1=False)
    assert len(v0) == 512
    assert v0[:3] == b"\x01\x01\x01"
    assert jlcam.unpack_command(v0, board_v1=False) == (jlcam.Op.SET_REC, b"\x01")

    v1 = jlcam.pack_command(jlcam.Op.GET_DVR_UID, bytes(16), board_v1=True)
    assert len(v1) == 512
    assert v1[:4] == bytes([26, 0, 16, 0])
    assert jlcam.unpack_command(v1, board_v1=True) == (jlcam.Op.GET_DVR_UID, bytes(16))


def test_big_payload_rounds_like_vendor() -> None:
    big = jlcam.pack_command(1, bytes(600), board_v1=True)
    assert len(big) == (600 & ~0x1FF) + 0x400


def test_pack_command_bounds() -> None:
    with pytest.raises(ValueError):
        jlcam.pack_command(1, bytes(300), board_v1=False)
    with pytest.raises(ValueError):
        jlcam.pack_command(300, b"", board_v1=False)


def test_time_payload_matches_golden_bytes() -> None:
    assert jlcam.pack_time_payload(2026, 12, 10, 8, 30, 5) == bytes(
        [0xEA, 0x07, 12, 10, 8, 30, 5]
    )


def test_frame_read_len() -> None:
    assert jlcam.frame_read_len(0x4000) == 0x4200
    assert jlcam.frame_read_len(0x41FF) == 0x4200
    assert jlcam.frame_read_len(1) == 0x200


# ---------------------------------------------------------------------------
# vsInfo state block & frame tail check tests
# ---------------------------------------------------------------------------


def test_cam_state_parse_flags_and_fields() -> None:
    # recording(14) | muted(10) | sd_present(9) | tf_err(4)=0 => 0x4600
    raw = _make_vsinfo(
        flags=0x4600,
        frame_size=0x4000,
        frame_seq=7,
        audio_flag=0x2000,
        audio_seq=3,
        tail_check=0xAABBCCDD,
        board_v1=True,
    )
    state = jlcam.CamState.parse(raw)
    assert state is not None
    assert state.recording is True
    assert state.muted is True
    assert state.sd_present is True
    assert state.tf_ok is True
    assert state.locked is False
    assert state.playback is False
    assert state.board_v1 is True
    assert state.frame_size == 0x4000
    assert state.frame_seq == 7
    assert state.audio_flag == 0x2000
    assert state.audio_seq == 3
    assert state.tail_check == 0xAABBCCDD

    # Bit 4 set means TF card NOT ok
    bad_tf = _make_vsinfo(flags=0x4010, frame_size=1024)
    state_tf = jlcam.CamState.parse(bad_tf)
    assert state_tf is not None and state_tf.tf_ok is False


def test_cam_state_rejects_invalid_blocks_in_strict_mode() -> None:
    assert jlcam.CamState.parse(b"\x00" * 100) is None
    assert jlcam.CamState.parse(_make_vsinfo(flags=0, frame_size=100)) is None
    assert jlcam.CamState.parse(_make_vsinfo(flags=0x4000, frame_size=0)) is None
    assert jlcam.CamState.parse(_make_vsinfo(flags=0x4000, frame_size=0x100000)) is None
    assert jlcam.CamState.parse(_make_vsinfo(flags=0x4000, frame_size=100, audio_flag=5)) is None

    # Non-strict mode still decodes for offline inspection
    loose = jlcam.CamState.parse(_make_vsinfo(flags=0x4000, frame_size=0), strict=False)
    assert loose is not None and loose.is_valid is False


def test_frame_tail_integrity_check() -> None:
    frame = _make_jpeg(5000)
    tail_off = (5000 - 8) & ~3
    (tail_val,) = struct.unpack_from("<I", frame, tail_off)

    state = jlcam.CamState.parse(_make_vsinfo(flags=0x4200, frame_size=5000, tail_check=tail_val))
    assert state is not None
    assert state.frame_looks_complete(frame) is True

    corrupted = bytearray(frame)
    corrupted[tail_off] ^= 0xFF
    assert state.frame_looks_complete(bytes(corrupted)) is False
    assert state.frame_looks_complete(frame[:100]) is False

    # Playback bit (bit 15) disables tail check
    pb_state = jlcam.CamState.parse(
        _make_vsinfo(flags=0x8200, frame_size=5000, tail_check=0xDEADBEEF)
    )
    assert pb_state is not None
    assert pb_state.no_tail_check is True
    assert pb_state.frame_looks_complete(bytes(corrupted)) is True


# ---------------------------------------------------------------------------
# End-to-end JlCamera session tests against FakeSectorIO
# ---------------------------------------------------------------------------


@pytest.mark.parametrize("map_a,board_v1", [(True, False), (False, True)])
def test_camera_session_probe_commands_and_capture(
    tmp_path: Path, map_a: bool, board_v1: bool
) -> None:
    fake = FakeSectorIO(map_a=map_a, board_v1=board_v1)
    cam = jlcam.JlCamera(fake)

    probe = cam.probe()
    assert probe.sector_map == (jlcam.MAP_A if map_a else jlcam.MAP_B)
    assert probe.board_v1 is board_v1
    assert probe.uid == fake.uid_bytes.hex()
    assert probe.vendor_id == fake.vendor_id
    assert probe.card_size == (fake.card_cap, fake.card_free)

    # First poll gets frame seq 1; second poll with same seq returns jpeg=None
    p1 = cam.poll()
    assert p1 is not None and p1.jpeg == fake.frames[0]
    p2 = cam.poll()
    assert p2 is not None and p2.jpeg is None

    # Commands
    cam.set_recording(True)
    cam.set_locked(False)
    cam.set_muted(True)
    cam.take_picture()
    cam.sync_time(datetime(2026, 12, 10, 8, 30, 5))
    cam.set_speed_kmh(300)  # clamped to 255
    cam.format_sd()

    ops = [op for op, _ in fake.cmd_history]
    assert jlcam.Op.SET_REC in ops
    assert jlcam.Op.SET_LOCK in ops
    assert jlcam.Op.SET_MUTE in ops
    assert jlcam.Op.TAKE_PICTURE in ops
    assert jlcam.Op.SET_TIME in ops
    assert jlcam.Op.SET_SPEED in ops
    assert jlcam.Op.FORMAT_SD in ops
    # Verify clamped speed payload
    speed_payload = [p for op, p in fake.cmd_history if op == jlcam.Op.SET_SPEED][-1]
    assert speed_payload == bytes([255])

    # Stream 2 frames
    fake.auto_advance = True
    fake.frame_seq = 10
    saved = cam.stream_frames(tmp_path / "frames", count=2, timeout_s=2.0, poll_interval_s=0)
    assert len(saved) == 2
    assert all(p.is_file() and p.read_bytes()[:2] == b"\xFF\xD8" for p in saved)

    cam.close()
    assert fake.closed is True


# ---------------------------------------------------------------------------
# CLI & demo-parse tests
# ---------------------------------------------------------------------------


def test_cli_demo_parse_hex_and_files(tmp_path: Path, capsys: pytest.CaptureFixture[str]) -> None:
    cbw_hex = "5553424350EAB4740002000080000A28000000038000000100000000000000"
    rc = jlcam.main(["--json", "demo-parse", cbw_hex])
    assert rc == 0
    parsed = json.loads(capsys.readouterr().out)
    assert parsed["type"] == "cbw"
    assert parsed["lba"] == "0x380"
    assert parsed["direction"] == "IN (READ)"

    # Binary vsInfo file
    vs_file = tmp_path / "vsinfo.bin"
    vs_file.write_bytes(_make_vsinfo(flags=0x4600, frame_size=4096, frame_seq=42, board_v1=True))
    rc = jlcam.main(["--json", "demo-parse", str(vs_file)])
    assert rc == 0
    vs_parsed = json.loads(capsys.readouterr().out)
    assert vs_parsed["type"] == "vsinfo"
    assert vs_parsed["recording"] is True
    assert vs_parsed["frame_seq"] == 42
    assert vs_parsed["board_v1"] is True

    # ASCII hex MBR file
    mbr = bytearray(512)
    mbr[0x1C6] = 8
    mbr[510:512] = b"\x55\xAA"
    mbr_hex_file = tmp_path / "mbr.hex"
    mbr_hex_file.write_text(mbr.hex())
    rc = jlcam.main(["--json", "demo-parse", str(mbr_hex_file)])
    assert rc == 0
    mbr_parsed = json.loads(capsys.readouterr().out)
    assert mbr_parsed["type"] == "mbr"
    assert mbr_parsed["sector_map"] == "A"

    # Command buffer (board v1)
    cmd_hex = jlcam.pack_command(jlcam.Op.GET_DVR_UID, bytes(16), board_v1=True).hex()
    rc = jlcam.main(["--json", "demo-parse", cmd_hex, "--type", "cmd", "--board-v1"])
    assert rc == 0
    cmd_parsed = json.loads(capsys.readouterr().out)
    assert cmd_parsed["op_name"] == "GET_DVR_UID"
    assert cmd_parsed["expects_reply"] is True


def test_cli_format_sd_requires_yes(capsys: pytest.CaptureFixture[str]) -> None:
    rc = jlcam.main(["cmd", "format-sd"])
    assert rc == 2
    assert "--yes" in capsys.readouterr().err


def test_cli_live_commands_with_mocked_camera(
    monkeypatch: pytest.MonkeyPatch, tmp_path: Path, capsys: pytest.CaptureFixture[str]
) -> None:
    fake = FakeSectorIO(map_a=True, board_v1=True)
    fake.auto_advance = True
    monkeypatch.setattr(jlcam, "_open_camera", lambda vid, pids: jlcam.JlCamera(fake))

    assert jlcam.main(["--json", "probe"]) == 0
    probe_out = json.loads(capsys.readouterr().out)
    assert probe_out["sector_map"] == "A"
    assert probe_out["board_version"] == 1
    assert probe_out["uid"] == fake.uid_bytes.hex()

    assert jlcam.main(["status"]) == 0
    assert "recording=True" in capsys.readouterr().out

    out_jpg = tmp_path / "shot.jpg"
    assert jlcam.main(["grab", "--out", str(out_jpg)]) == 0
    assert out_jpg.is_file() and out_jpg.read_bytes()[:2] == b"\xFF\xD8"
