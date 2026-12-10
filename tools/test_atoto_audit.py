"""Unit tests for tools/atoto_audit.py (offline synthetic APKs + mocked ADB)."""

from __future__ import annotations

import json
from pathlib import Path
import struct
import subprocess
import sys
import zipfile

import pytest

sys.path.insert(0, str(Path(__file__).resolve().parent))
import atoto_audit


def _build_binary_axml(strings: list[str], *, utf8: bool = False) -> bytes:
    """Build a minimal valid Android binary XML (AXML) header + string pool chunk."""
    encoded_entries: list[bytes] = []
    offsets: list[int] = []
    cursor = 0
    for s in strings:
        offsets.append(cursor)
        if utf8:
            b = s.encode("utf-8")
            entry = bytes([len(s), len(b)]) + b + b"\x00"
        else:
            b = s.encode("utf-16-le")
            entry = struct.pack("<H", len(s)) + b + b"\x00\x00"
        encoded_entries.append(entry)
        cursor += len(entry)

    pool_bytes = b"".join(encoded_entries)
    while len(pool_bytes) % 4:
        pool_bytes += b"\x00"

    sp_hdr_size = 28
    offsets_blob = b"".join(struct.pack("<I", o) for o in offsets)
    strings_start = sp_hdr_size + len(offsets_blob)
    sp_total_size = strings_start + len(pool_bytes)
    flags = (1 << 8) if utf8 else 0

    sp_chunk = (
        struct.pack(
            "<HHIIIIII",
            0x0001,  # RES_STRING_POOL_TYPE
            sp_hdr_size,
            sp_total_size,
            len(strings),
            0,  # styleCount
            flags,
            strings_start,
            0,  # stylesStart
        )
        + offsets_blob
        + pool_bytes
    )

    xml_hdr_size = 8
    total_size = xml_hdr_size + len(sp_chunk)
    return struct.pack("<HHI", 0x0003, xml_hdr_size, total_size) + sp_chunk


def _write_synthetic_apk(path: Path, entries: dict[str, bytes]) -> Path:
    with zipfile.ZipFile(path, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        for name, content in entries.items():
            zf.writestr(name, content)
    return path


class FakeAdbExec:
    """Deterministic fake `adb` command executor for unit tests."""

    def __init__(
        self,
        *,
        props: dict[str, str] | None = None,
        enabled_pkgs: list[str] | None = None,
        disabled_pkgs: list[str] | None = None,
        settings: dict[str, str] | None = None,
        su_output: str = "",
        pkg_paths: dict[str, list[str]] | None = None,
    ) -> None:
        self.props = props or {}
        self.enabled_pkgs = enabled_pkgs or []
        self.disabled_pkgs = disabled_pkgs or []
        self.settings = settings or {}
        self.su_output = su_output
        self.pkg_paths = pkg_paths or {}
        self.calls: list[list[str]] = []

    def __call__(self, cmd: list[str]) -> subprocess.CompletedProcess[str]:
        self.calls.append(cmd)
        # Strip leading `adb [-s serial]`
        args = cmd[1:]
        if len(args) >= 2 and args[0] == "-s":
            args = args[2:]

        if args[:2] == ["shell", "getprop"] and len(args) == 3:
            return subprocess.CompletedProcess(cmd, 0, self.props.get(args[2], ""), "")

        if args[:4] == ["shell", "pm", "list", "packages"]:
            flag = args[4] if len(args) > 4 else ""
            if flag == "-e":
                pkgs = self.enabled_pkgs
            elif flag == "-d":
                pkgs = self.disabled_pkgs
            else:
                pkgs = [*self.enabled_pkgs, *self.disabled_pkgs]
            out = "\n".join(f"package:{p}" for p in pkgs)
            return subprocess.CompletedProcess(cmd, 0, out, "")

        if args[:4] == ["shell", "settings", "get", "global"] and len(args) == 5:
            return subprocess.CompletedProcess(cmd, 0, self.settings.get(args[4], "null"), "")

        if args[:1] == ["shell"] and len(args) == 2 and "which su" in args[1]:
            return subprocess.CompletedProcess(cmd, 0, self.su_output, "")

        if args[:3] == ["shell", "pm", "path"] and len(args) == 4:
            paths = self.pkg_paths.get(args[3], [])
            out = "\n".join(f"package:{p}" for p in paths)
            return subprocess.CompletedProcess(cmd, 0, out, "")

        if args[:1] == ["pull"] and len(args) == 3:
            Path(args[2]).write_bytes(b"PK\x05\x06" + b"\x00" * 18)
            return subprocess.CompletedProcess(cmd, 0, "1 file pulled", "")

        if args[:3] == ["shell", "pm", "disable-user"]:
            pkg = args[-1]
            return subprocess.CompletedProcess(
                cmd, 0, f"Package {pkg} new state: disabled-user", ""
            )

        if args[:3] == ["shell", "pm", "enable"]:
            pkg = args[-1]
            return subprocess.CompletedProcess(cmd, 0, f"Package {pkg} new state: enabled", "")

        return subprocess.CompletedProcess(cmd, 0, "", "")


# ---------------------------------------------------------------------------
# Offline APK scanner tests
# ---------------------------------------------------------------------------


@pytest.mark.parametrize("utf8", [False, True])
def test_extract_axml_strings(utf8: bool) -> None:
    sample = [
        "com.fvision.camera",
        "android.permission.REQUEST_INSTALL_PACKAGES",
        "android.permission.SYSTEM_ALERT_WINDOW",
    ]
    raw = _build_binary_axml(sample, utf8=utf8)
    assert atoto_audit.extract_axml_strings(raw) == sample


def test_scan_apk_detects_telemetry_ips_http_domains_and_perms(tmp_path: Path) -> None:
    manifest = _build_binary_axml(
        [
            "com.fvision.camera",
            "android.permission.REQUEST_INSTALL_PACKAGES",
            "android.permission.SYSTEM_ALERT_WINDOW",
            "android.permission.RECORD_AUDIO",
            "android.permission.ACCESS_FINE_LOCATION",
            "android.permission.READ_PHONE_STATE",
            "android.permission.RECEIVE_BOOT_COMPLETED",
        ]
    )
    dex_blob = (
        b"\x00http://www.huiying616.com/watch/index.php?r=api/package/get-sanction\x00"
        b"http://apicloud.mob.com/v1/mobile/address/query?\x00"
        b"http://schemas.android.com/apk/res/android\x00"  # benign schema, must ignore
        b"http://127.0.0.1:8080/local\x00"  # loopback, must ignore
        b"192.168.1.50\x00"  # RFC1918, must ignore
        b"https://api.gs-car.com.cn/v1/ping\x00"
        b"sdk.igexin.com\x00"
    )
    native_so = (
        b"\x7fELF\x00\x00"
        b"39.108.148.86:8211\x00"
        b"120.79.53.92:8080\x00"
        b"service.dcloud.io\x00"
    )

    apk = _write_synthetic_apk(
        tmp_path / "vendor_cam.apk",
        {
            "AndroidManifest.xml": manifest,
            "classes.dex": dex_blob,
            "lib/armeabi-v7a/libtelemetry.so": native_so,
        },
    )

    report = atoto_audit.scan_apk(apk)
    assert report.package_hint == "com.fvision.camera"
    assert report.highest_severity == "HIGH"
    assert "lib/armeabi-v7a/libtelemetry.so" in report.native_libs

    urls = {u["url"] for u in report.plaintext_http_urls}
    assert any("huiying616.com" in u for u in urls)
    assert any("apicloud.mob.com" in u for u in urls)
    assert not any("schemas.android.com" in u for u in urls)
    assert not any("127.0.0.1" in u for u in urls)

    ips = {ip["endpoint"] for ip in report.public_ips}
    assert "39.108.148.86:8211" in ips
    assert "120.79.53.92:8080" in ips
    assert not any(ip.startswith("192.168.") for ip in ips)

    doms = {d["domain"] for d in report.flagged_domains}
    assert "www.huiying616.com" in doms
    assert "apicloud.mob.com" in doms
    assert "api.gs-car.com.cn" in doms
    assert "sdk.igexin.com" in doms
    assert "service.dcloud.io" in doms

    perms = {p["permission"] for p in report.suspicious_permissions}
    assert "android.permission.REQUEST_INSTALL_PACKAGES" in perms
    assert "android.permission.SYSTEM_ALERT_WINDOW" in perms
    assert "android.permission.RECORD_AUDIO" in perms
    assert "android.permission.ACCESS_FINE_LOCATION" in perms
    assert "android.permission.READ_PHONE_STATE" in perms
    assert "android.permission.RECEIVE_BOOT_COMPLETED" in perms


def test_scan_clean_apk_and_cli_outputs(
    tmp_path: Path, capsys: pytest.CaptureFixture[str]
) -> None:
    clean_apk = _write_synthetic_apk(
        tmp_path / "open_dashcam.apk",
        {
            "AndroidManifest.xml": _build_binary_axml(["io.github.rivasmario.opendashcam"]),
            "classes.dex": b"OpenDashcam local USB only 10.0.0.1",
        },
    )

    rc = atoto_audit.main(["scan-apk", str(tmp_path), "--format", "json"])
    assert rc == 0
    data = json.loads(capsys.readouterr().out)
    assert len(data) == 1
    assert data[0]["filename"] == clean_apk.name
    assert data[0]["highest_severity"] == "INFO"
    assert data[0]["plaintext_http_urls"] == []
    assert data[0]["public_ips"] == []
    assert data[0]["flagged_domains"] == []

    md_out = tmp_path / "report.md"
    rc = atoto_audit.main(["scan-apk", str(clean_apk), "--out", str(md_out)])
    assert rc == 0
    assert md_out.is_file()
    md_text = md_out.read_text(encoding="utf-8")
    assert "open_dashcam.apk" in md_text
    assert "No telemetry indicators" in md_text


# ---------------------------------------------------------------------------
# Platform detection & inspect tests
# ---------------------------------------------------------------------------


def test_detect_platform_nwd_fyt_unknown() -> None:
    plat, _ = atoto_audit.detect_platform(
        props={"ro.product.model": "LarkEVB", "ro.build.display.id": "SL32_YS_S217101"},
        packages={"org.atoto.gps", "com.nwd.tv", "com.zjinnova.zlink"},
    )
    assert plat == "nwd"

    plat, _ = atoto_audit.detect_platform(
        props={"ro.board.platform": "uis7862", "ro.product.model": "S8"},
        packages={"com.syu.ms", "com.syu.ss", "com.envo.monoauth"},
    )
    assert plat == "fyt"

    plat, _ = atoto_audit.detect_platform(
        props={"ro.product.model": "Pixel 9"},
        packages={"com.android.settings"},
    )
    assert plat == "unknown"


def test_inspect_nwd_flags_adb_port_timezone_captive_and_su(
    capsys: pytest.CaptureFixture[str],
) -> None:
    fake = FakeAdbExec(
        props={
            "ro.product.model": "LarkEVB",
            "ro.board.platform": "asr8662",
            "ro.build.display.id": "SL32_YS_S217101-20260929",
            "ro.build.version.release": "15",
            "ro.build.version.security_patch": "2025-02-05",
            "service.adb.tcp.port": "6688",
            "persist.sys.timezone": "Asia/Shanghai",
        },
        enabled_pkgs=[
            "org.atoto.gps",
            "com.fvision.camera",
            "com.abupdate.fota_demo_iot",
            "com.zjinnova.zlink",
        ],
        disabled_pkgs=["com.nwd.tv"],
        settings={
            "captive_portal_http_url": "http://connectivitycheck.gstatic.cn/generate_204",
            "captive_portal_https_url": "https://connectivitycheck.gstatic.cn/generate_204",
            "captive_portal_mode": "1",
        },
        su_output="/system/xbin/su\n",
    )

    rc = atoto_audit.main(
        ["inspect", "--json"],
        adb_factory=lambda s: atoto_audit.AdbRunner(serial=s, exec_fn=fake),
    )
    assert rc == 0
    rep = json.loads(capsys.readouterr().out)
    assert rep["platform"] == "nwd"
    assert "6688" in rep["adb_tcp_warning"]
    assert "Asia/Shanghai" in rep["timezone_warning"]
    assert rep["captive_portal_warning"] is not None
    assert rep["su_paths"] == ["/system/xbin/su"]
    enabled_names = {p["package"] for p in rep["enabled_flagged"]}
    assert {"org.atoto.gps", "com.fvision.camera", "com.abupdate.fota_demo_iot"} <= enabled_names
    assert "com.zjinnova.zlink" in rep["protected_present"]


# ---------------------------------------------------------------------------
# Debloat, rollback script & restore tests
# ---------------------------------------------------------------------------


def test_debloat_defaults_to_dry_run_and_protects_core_packages(
    capsys: pytest.CaptureFixture[str],
) -> None:
    fake = FakeAdbExec()
    rc = atoto_audit.main(
        ["debloat", "--profile", "nwd"],
        adb_factory=lambda s: atoto_audit.AdbRunner(serial=s, exec_fn=fake),
    )
    assert rc == 0
    out = capsys.readouterr().out
    assert "[DRY-RUN]" in out
    assert "pm disable-user --user 0 org.atoto.gps" in out
    assert "pm disable-user --user 0 com.fvision.camera" in out
    assert "pm disable-user --user 0 com.abupdate.fota_demo_iot_mcu" in out
    assert "pm disable-user --user 0 com.zjinnova.zlink" not in out
    assert "pm disable-user --user 0 com.nwd.tv" not in out  # requires --include-bloat
    assert fake.calls == []  # zero ADB calls on offline dry-run!


def test_debloat_fyt_warns_about_syu_us_and_ms_and_afwall(
    capsys: pytest.CaptureFixture[str],
) -> None:
    rc = atoto_audit.main(["debloat", "--profile", "fyt"])
    assert rc == 0
    out = capsys.readouterr().out
    assert "pm disable-user --user 0 com.syu.ss" in out
    assert "pm disable-user --user 0 com.envo.monoauth" in out
    assert "pm disable-user --user 0 com.syu.us" not in out
    assert "pm disable-user --user 0 com.syu.ms" not in out
    assert "com.syu.us" in out
    assert "UID 1000" in out
    assert "atoto-adb-via-wifi" in out


def test_debloat_apply_auto_and_rollback_script(
    tmp_path: Path, capsys: pytest.CaptureFixture[str]
) -> None:
    fake = FakeAdbExec(
        props={"ro.product.model": "LarkEVB", "ro.board.platform": "asr8662"},
        enabled_pkgs=["org.atoto.gps", "com.fvision.camera", "com.nwd.tv"],
    )
    rollback = tmp_path / "undo.sh"
    rc = atoto_audit.main(
        [
            "debloat",
            "--profile",
            "auto",
            "--include-bloat",
            "--apply",
            "--rollback-script",
            str(rollback),
        ],
        adb_factory=lambda s: atoto_audit.AdbRunner(serial=s, exec_fn=fake),
    )
    assert rc == 0
    disable_calls = [c for c in fake.calls if "disable-user" in c]
    disabled_pkgs = {c[-1] for c in disable_calls}
    assert disabled_pkgs == {"org.atoto.gps", "com.fvision.camera", "com.nwd.tv"}

    assert rollback.is_file()
    script_text = rollback.read_text(encoding="utf-8")
    assert "adb shell pm enable org.atoto.gps" in script_text
    assert "adb shell pm enable com.fvision.camera" in script_text
    assert "adb shell pm enable com.nwd.tv" in script_text


def test_restore_dry_run_and_apply(capsys: pytest.CaptureFixture[str]) -> None:
    fake = FakeAdbExec()
    rc = atoto_audit.main(
        ["restore", "--profile", "fyt"],
        adb_factory=lambda s: atoto_audit.AdbRunner(serial=s, exec_fn=fake),
    )
    assert rc == 0
    out = capsys.readouterr().out
    assert "adb shell pm enable com.syu.ss" in out
    assert fake.calls == []

    rc = atoto_audit.main(
        ["restore", "--profile", "fyt", "--primary-only", "--apply"],
        adb_factory=lambda s: atoto_audit.AdbRunner(serial=s, exec_fn=fake),
    )
    assert rc == 0
    enabled = {c[-1] for c in fake.calls if "enable" in c}
    assert enabled == {"com.syu.ss", "com.envo.monoauth", "com.fvision.camera"}


def test_pull_vendor_apks(tmp_path: Path, capsys: pytest.CaptureFixture[str]) -> None:
    fake = FakeAdbExec(
        enabled_pkgs=[
            "com.android.settings",
            "org.atoto.gps",
            "com.fvision.camera",
        ],
        pkg_paths={
            "org.atoto.gps": ["/system/app/TrackHu/TrackHu.apk"],
            "com.fvision.camera": [
                "/data/app/com.fvision.camera/base.apk",
                "/data/app/com.fvision.camera/split_config.arm64.apk",
            ],
        },
    )
    out_dir = tmp_path / "pulled"
    rc = atoto_audit.main(
        ["pull-vendor", "--out-dir", str(out_dir)],
        adb_factory=lambda s: atoto_audit.AdbRunner(serial=s, exec_fn=fake),
    )
    assert rc == 0
    out = capsys.readouterr().out
    assert "Pulled 3 APK(s)" in out
    assert "scan-apk" in out
    assert (out_dir / "org.atoto.gps.apk").is_file()
    assert (out_dir / "com.fvision.camera.apk").is_file()
    assert (out_dir / "com.fvision.camera_split1.apk").is_file()
