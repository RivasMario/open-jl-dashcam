#!/usr/bin/env python3
"""Offline APK auditor and reversible ADB debloat toolkit for ATOTO head units.

Supports both major ATOTO Android head-unit firmware families:
  - NWD / ASR8662 ("lark", Android 15, e.g., S9-series)
  - FYT / UIS7862 / 8581 (S8 / Joying / Dasaita, Android 10)

Zero third-party dependencies (Python 3.12+ standard library only).
All debloat actions default to --dry-run and are reversible via `pm enable`.
"""

from __future__ import annotations

import argparse
from dataclasses import asdict, dataclass, field
from datetime import datetime, timezone
import ipaddress
import json
from pathlib import Path
import re
import shlex
import struct
import subprocess
import sys
from typing import Callable, Sequence
import zipfile

# ---------------------------------------------------------------------------
# Platform profiles & package intelligence (publicly documented only)
# ---------------------------------------------------------------------------


@dataclass(frozen=True)
class PackageRule:
    package: str
    category: str  # "telemetry", "fota", "bloat", "caution", "protected"
    severity: str  # "HIGH", "MEDIUM", "LOW", "INFO"
    reason: str
    action: str  # "disable", "audit", "keep"


@dataclass(frozen=True)
class PlatformProfile:
    id: str
    name: str
    description: str
    primary_disable: tuple[PackageRule, ...]
    optional_bloat: tuple[PackageRule, ...]
    caution_audit: tuple[PackageRule, ...]
    protected_keep: tuple[PackageRule, ...]
    notes: tuple[str, ...]

    def disable_targets(self, *, include_bloat: bool = False) -> list[PackageRule]:
        targets = list(self.primary_disable)
        if include_bloat:
            targets.extend(self.optional_bloat)
        return targets

    def all_known_packages(self) -> list[PackageRule]:
        return [
            *self.primary_disable,
            *self.optional_bloat,
            *self.caution_audit,
            *self.protected_keep,
        ]


NWD_PROFILE = PlatformProfile(
    id="nwd",
    name="NWD / ASR8662 ('lark', Android 15)",
    description="NWD Carkit firmware on ASR ASR8662 SoC (e.g. Yaris / ATOTO S9-series).",
    primary_disable=(
        PackageRule(
            "org.atoto.gps",
            "telemetry",
            "MEDIUM",
            "TrackHu remote vehicle tracking (preinstalled system app)",
            "disable",
        ),
        PackageRule(
            "com.fvision.camera",
            "telemetry",
            "HIGH",
            "Bundled USB dashcam app: plaintext HTTP to huiying616.com, remote blackout sanction switch, unsigned HTTP update, screen hijack",
            "disable",
        ),
        PackageRule(
            "com.abupdate.fota_demo_iot",
            "fota",
            "MEDIUM",
            "Third-party Android FOTA updater with system privileges (re-enable only for official updates)",
            "disable",
        ),
        PackageRule(
            "com.abupdate.fota_demo_iot_can",
            "fota",
            "MEDIUM",
            "Third-party CAN-box FOTA updater with system privileges",
            "disable",
        ),
        PackageRule(
            "com.abupdate.fota_demo_iot_mcu",
            "fota",
            "MEDIUM",
            "Third-party MCU FOTA updater with system privileges",
            "disable",
        ),
        PackageRule(
            "com.aidl.atoto.store",
            "telemetry",
            "LOW",
            "Vendor app store (redundant with Play Store / sideloading)",
            "disable",
        ),
        PackageRule(
            "net.esimx.lpaui",
            "telemetry",
            "LOW",
            "eSIM LPA management UI (unused unless using built-in eSIM)",
            "disable",
        ),
        PackageRule(
            "com.atoto.speechtotext",
            "telemetry",
            "LOW",
            "Vendor cloud speech-to-text service",
            "disable",
        ),
        PackageRule(
            "com.nwd.ysvoiceadapter",
            "telemetry",
            "LOW",
            "NWD cloud voice adapter",
            "disable",
        ),
    ),
    optional_bloat=(
        PackageRule(
            "com.android.egg",
            "bloat",
            "LOW",
            "Android Easter egg demo",
            "disable",
        ),
        PackageRule(
            "com.nwd.tv",
            "bloat",
            "LOW",
            "Bundled NWD TV app",
            "disable",
        ),
        PackageRule(
            "com.nwd.pdfmanual",
            "bloat",
            "LOW",
            "Bundled PDF manual viewer",
            "disable",
        ),
        PackageRule(
            "com.google.android.inputmethod.japanese",
            "bloat",
            "LOW",
            "Preinstalled Japanese IME",
            "disable",
        ),
        PackageRule(
            "com.google.android.inputmethod.pinyin",
            "bloat",
            "LOW",
            "Preinstalled Pinyin IME",
            "disable",
        ),
        PackageRule(
            "com.android.inputmethod.pinyin",
            "bloat",
            "LOW",
            "Preinstalled AOSP Pinyin IME",
            "disable",
        ),
    ),
    caution_audit=(
        PackageRule(
            "com.txznet.txz",
            "caution",
            "INFO",
            "TXZ cloud voice stack (often disabled out of box; verify state)",
            "audit",
        ),
    ),
    protected_keep=(
        PackageRule(
            "com.zjinnova.zlink",
            "protected",
            "INFO",
            "DO NOT DISABLE: Wireless CarPlay / Android Auto (note: starts tethered hotspot which drops STA Wi-Fi)",
            "keep",
        ),
        PackageRule(
            "com.nwd.can*",
            "protected",
            "INFO",
            "DO NOT DISABLE: CAN bus / steering wheel control integration",
            "keep",
        ),
        PackageRule(
            "com.nwd.dsp*",
            "protected",
            "INFO",
            "DO NOT DISABLE: Audio DSP / equalizer hardware control",
            "keep",
        ),
        PackageRule(
            "com.atoto.keepalive*",
            "protected",
            "INFO",
            "DO NOT DISABLE: ATOTO keepalive / vendor / hub core vehicle services",
            "keep",
        ),
        PackageRule(
            "com.nwd.camera*",
            "protected",
            "INFO",
            "DO NOT DISABLE: Reverse / backup camera service (distinct from USB DVR com.fvision.camera)",
            "keep",
        ),
    ),
    notes=(
        "Network ADB caveat: NWD firmware exposes legacy unencrypted _adb._tcp on port 6688 (service.adb.tcp.port=6688) without a pairing code when Wireless Debugging is enabled. Disable debugging after maintenance.",
        "China-region defaults: check persist.sys.timezone (often Asia/Shanghai) and captive_portal_*_url (often *.gstatic.cn / google.cn).",
        "Replace com.fvision.camera with Open Dashcam (zero network permissions, no remote sanction blackout, no screen hijack).",
    ),
)

FYT_PROFILE = PlatformProfile(
    id="fyt",
    name="FYT / UIS7862 / 8581 (ATOTO S8 / Joying / Dasaita, Android 10)",
    description="FYT Sofia/Spreadtrum UIS7862/8581 platform running Android 10.",
    primary_disable=(
        PackageRule(
            "com.syu.ss",
            "telemetry",
            "HIGH",
            "FYT GPS/telemetry reporter documented sending periodic location beacons to 39.108.148.86:8211",
            "disable",
        ),
        PackageRule(
            "com.envo.monoauth",
            "telemetry",
            "HIGH",
            "Envo native DRM/auth service documented contacting 120.79.53.92:8080",
            "disable",
        ),
        PackageRule(
            "com.fvision.camera",
            "telemetry",
            "HIGH",
            "Bundled USB dashcam app (if installed): plaintext HTTP to huiying616.com, remote blackout switch, unsigned update",
            "disable",
        ),
    ),
    optional_bloat=(
        PackageRule(
            "com.syu.voice",
            "bloat",
            "LOW",
            "FYT vendor voice assistant",
            "disable",
        ),
        PackageRule(
            "com.android.egg",
            "bloat",
            "LOW",
            "Android Easter egg demo",
            "disable",
        ),
    ),
    caution_audit=(
        PackageRule(
            "com.syu.us",
            "caution",
            "MEDIUM",
            "DO NOT BLINDLY DISABLE: May handle FYT licensing/activation or head-unit services — audit traffic and firewall endpoints instead",
            "audit",
        ),
        PackageRule(
            "com.syu.ms",
            "caution",
            "MEDIUM",
            "DO NOT DISABLE: Core FYT MCU/ToolkitService (controls buttons, radio, CAN, audio). NOTE: exposes Wi-Fi ADB enablement (atoto-adb-via-wifi -> TCP 5555), so keep ADB closed/firewalled.",
            "audit",
        ),
    ),
    protected_keep=(
        PackageRule(
            "com.syu.ms",
            "protected",
            "INFO",
            "DO NOT DISABLE: FYT core MCU bridge (bricking risk for hardware controls/audio)",
            "keep",
        ),
        PackageRule(
            "com.syu.canbus",
            "protected",
            "INFO",
            "DO NOT DISABLE: FYT CAN bus integration",
            "keep",
        ),
        PackageRule(
            "com.syu.eq",
            "protected",
            "INFO",
            "DO NOT DISABLE: FYT DSP / equalizer",
            "keep",
        ),
        PackageRule(
            "com.zjinnova.zlink",
            "protected",
            "INFO",
            "DO NOT DISABLE: CarPlay / Android Auto",
            "keep",
        ),
    ),
    notes=(
        "Wi-Fi ADB bootstrap caveat: on FYT S8 units, any local app can ask com.syu.ms ToolkitService to open ADB over TCP 5555 (see public atoto-adb-via-wifi research). Always disable TCP ADB (`adb usb` / reboot) when finished.",
        "AFWall+ UID 1000 caveat: many com.syu.* apps run as shared UID 1000 (android.uid.system). Per-app UID firewall rules cannot isolate a single UID 1000 package without blocking all system UID traffic; use destination IP/port iptables rules, DNS sinkholing, or hotspot-side firewalling.",
        "Audit com.syu.us before touching it — it may participate in licensing/activation checks.",
    ),
)

PROFILES: dict[str, PlatformProfile] = {
    "nwd": NWD_PROFILE,
    "fyt": FYT_PROFILE,
}

DEFAULT_VENDOR_PREFIXES = (
    "com.nwd.",
    "com.atoto.",
    "org.atoto.",
    "com.syu.",
    "com.envo.",
    "com.fvision.",
    "com.abupdate.",
    "com.txznet.",
    "com.aidl.atoto.",
)

# ---------------------------------------------------------------------------
# Offline APK scanner signatures & patterns
# ---------------------------------------------------------------------------

KNOWN_TRACKING_DOMAINS: dict[str, tuple[str, str]] = {
    "huiying616.com": ("HIGH", "fvision/Jieli dashcam phone-home & remote sanction blackout server"),
    "gs-car.com.cn": ("HIGH", "Car head-unit telematics / vendor cloud endpoint"),
    "carsql.com": ("HIGH", "Vehicle telemetry / tracking backend"),
    "mob.com": ("MEDIUM", "MobTech analytics / phone-number geolocation SDK"),
    "igexin.com": ("MEDIUM", "GeTui / Igexin push & device-fingerprinting SDK"),
    "getui.com": ("MEDIUM", "GeTui push & tracking SDK"),
    "gepush.com": ("MEDIUM", "GeTui push & tracking SDK"),
    "dcloud.io": ("MEDIUM", "DCloud SDK / telemetry endpoint"),
    "dcloud.net.cn": ("MEDIUM", "DCloud SDK / telemetry endpoint"),
    "bytedance.com": ("MEDIUM", "ByteDance / ad SDK endpoint"),
    "snssdk.com": ("MEDIUM", "ByteDance analytics/ad SDK endpoint"),
    "pangle.io": ("MEDIUM", "ByteDance Pangle ad SDK"),
    "aliyuncs.com": ("LOW", "Alibaba Cloud endpoint (verify whether OTA or telemetry)"),
    "aliyun.com": ("LOW", "Alibaba Cloud endpoint"),
    "gstatic.cn": ("LOW", "China-region Google connectivity/asset host"),
    "google.cn": ("LOW", "China-region Google host"),
    "googleapis.cn": ("LOW", "China-region Google API host"),
    "umeng.com": ("MEDIUM", "Umeng mobile analytics SDK"),
    "umengcloud.com": ("MEDIUM", "Umeng analytics SDK"),
    "txznet.com": ("MEDIUM", "TXZ cloud voice recognition backend"),
    "abupdate.com": ("MEDIUM", "ABUpdate / Adups FOTA server"),
    "adups.com": ("HIGH", "Adups FOTA backend"),
    "jpush.cn": ("MEDIUM", "JPush / Aurora Mobile SDK"),
    "jiguang.cn": ("MEDIUM", "Jiguang / Aurora Mobile SDK"),
    "baidu.com": ("LOW", "Baidu service / SDK endpoint"),
    "qq.com": ("LOW", "Tencent service / SDK endpoint"),
}

KNOWN_PUBLIC_IPS: dict[str, tuple[str, str]] = {
    "39.108.148.86": ("HIGH", "Documented FYT com.syu.ss GPS telemetry collector (port 8211)"),
    "120.79.53.92": ("HIGH", "Documented FYT com.envo.monoauth DRM/auth endpoint (port 8080)"),
}

SUSPICIOUS_PERMISSIONS: dict[str, tuple[str, str]] = {
    "android.permission.REQUEST_INSTALL_PACKAGES": (
        "HIGH",
        "Can trigger APK installation (dangerous when paired with plaintext HTTP updates)",
    ),
    "android.permission.SYSTEM_ALERT_WINDOW": (
        "HIGH",
        "Can draw overlays over navigation/CarPlay or black out the screen",
    ),
    "android.permission.READ_PHONE_STATE": (
        "MEDIUM",
        "Reads device/SIM identifiers (IMEI/IMSI/serial on older targets)",
    ),
    "android.permission.RECORD_AUDIO": (
        "MEDIUM",
        "Accesses in-cabin microphone",
    ),
    "android.permission.ACCESS_FINE_LOCATION": (
        "MEDIUM",
        "Precise GPS location access",
    ),
    "android.permission.ACCESS_COARSE_LOCATION": (
        "LOW",
        "Approximate location access",
    ),
    "android.permission.ACCESS_BACKGROUND_LOCATION": (
        "HIGH",
        "Continuous background GPS tracking",
    ),
    "android.permission.RECEIVE_BOOT_COMPLETED": (
        "LOW",
        "Starts automatically on head-unit boot/ignition",
    ),
    "android.permission.GET_TASKS": (
        "LOW",
        "Legacy permission to inspect running foreground apps",
    ),
    "android.permission.READ_CONTACTS": (
        "HIGH",
        "Reads synced phonebook contacts",
    ),
    "android.permission.READ_SMS": (
        "HIGH",
        "Reads SMS messages",
    ),
    "android.permission.READ_CALL_LOG": (
        "HIGH",
        "Reads call history",
    ),
}

BENIGN_HTTP_HOSTS = (
    "schemas.android.com",
    "www.w3.org",
    "w3.org",
    "ns.adobe.com",
    "xml.org",
    "xmlpull.org",
    "www.apache.org",
    "apache.org",
    "purl.org",
    "localhost",
    "127.0.0.1",
    "example.com",
    "example.org",
)

URL_RE = re.compile(r"https?://[A-Za-z0-9._~:/?#\[\]@!$&'()*+,;=%-]{4,240}")
IPV4_RE = re.compile(r"(?<![0-9A-Za-z._-])(\d{1,3}(?:\.\d{1,3}){3})(?::(\d{1,5}))?(?![0-9A-Za-z._-])")
DOMAIN_RE = re.compile(r"\b(?:[a-zA-Z0-9-]{1,63}\.)+(?:com\.cn|net\.cn|org\.cn|gov\.cn|com|cn|io|net|org)\b")
ASCII_RUN_RE = re.compile(rb"[\x20-\x7e]{5,}")
UTF16LE_RUN_RE = re.compile(rb"(?:[\x20-\x7e]\x00){5,}")
PKG_NAME_RE = re.compile(r"^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*){1,8}$")

# ---------------------------------------------------------------------------
# Minimal binary Android XML (AXML) string pool decoder (stdlib only)
# ---------------------------------------------------------------------------


def extract_axml_strings(data: bytes) -> list[str]:
    """Extract strings from an Android binary XML (AXML) string pool chunk.

    Returns an empty list if `data` is not a valid binary AXML buffer.
    """
    if len(data) < 16:
        return []
    res_type, header_size, _file_size = struct.unpack_from("<HHI", data, 0)
    # RES_XML_TYPE = 0x0003
    if res_type != 0x0003 or header_size < 8 or header_size >= len(data):
        return []

    offset = header_size
    if offset + 28 > len(data):
        return []
    sp_type, sp_hdr_size, sp_size = struct.unpack_from("<HHI", data, offset)
    # RES_STRING_POOL_TYPE = 0x0001
    if sp_type != 0x0001 or sp_hdr_size < 28:
        return []

    str_count, _style_count, flags, strings_start, _styles_start = struct.unpack_from(
        "<IIIII", data, offset + 8
    )
    is_utf8 = bool(flags & (1 << 8))
    offsets_base = offset + sp_hdr_size
    pool_base = offset + strings_start

    strings: list[str] = []
    max_count = min(str_count, 50_000)
    for i in range(max_count):
        off_pos = offsets_base + i * 4
        if off_pos + 4 > len(data):
            break
        (rel_off,) = struct.unpack_from("<I", data, off_pos)
        pos = pool_base + rel_off
        if pos >= len(data):
            continue
        try:
            if is_utf8:
                # UTF-16 char length (1 or 2 bytes) then UTF-8 byte length (1 or 2 bytes)
                first = data[pos]
                pos += 2 if (first & 0x80) else 1
                if pos >= len(data):
                    continue
                b_len = data[pos]
                if b_len & 0x80:
                    if pos + 1 >= len(data):
                        continue
                    b_len = ((b_len & 0x7F) << 8) | data[pos + 1]
                    pos += 2
                else:
                    pos += 1
                raw = data[pos : pos + b_len]
                strings.append(raw.decode("utf-8", errors="ignore"))
            else:
                if pos + 2 > len(data):
                    continue
                (u16_len,) = struct.unpack_from("<H", data, pos)
                if u16_len & 0x8000:
                    if pos + 4 > len(data):
                        continue
                    (low,) = struct.unpack_from("<H", data, pos + 2)
                    u16_len = ((u16_len & 0x7FFF) << 16) | low
                    pos += 4
                else:
                    pos += 2
                raw = data[pos : pos + u16_len * 2]
                strings.append(raw.decode("utf-16-le", errors="ignore"))
        except Exception:
            continue
    return strings


def _extract_printable_strings(data: bytes) -> list[str]:
    """Extract ASCII and UTF-16LE printable string runs from binary blobs (DEX/.so/res)."""
    found: list[str] = []
    for m in ASCII_RUN_RE.finditer(data):
        found.append(m.group(0).decode("ascii", errors="ignore"))
    for m in UTF16LE_RUN_RE.finditer(data):
        found.append(m.group(0).decode("utf-16-le", errors="ignore"))
    return found


def _is_public_ipv4(ip_str: str) -> bool:
    try:
        addr = ipaddress.IPv4Address(ip_str)
    except ValueError:
        return False
    if (
        addr.is_private
        or addr.is_loopback
        or addr.is_link_local
        or addr.is_multicast
        or addr.is_reserved
        or addr.is_unspecified
        or ip_str == "255.255.255.255"
    ):
        return False
    # Filter common version-number false positives like 1.0.0.1 / 0.x / 2.x.x.x
    # unless explicitly known.
    first_octet = int(ip_str.split(".")[0])
    if first_octet in (0, 1, 2) and ip_str not in KNOWN_PUBLIC_IPS:
        return False
    return True


def _url_host(url: str) -> str:
    after_scheme = url.split("://", 1)[1]
    host_port = after_scheme.split("/", 1)[0].split("?", 1)[0]
    host = host_port.split("@")[-1].split(":", 1)[0]
    return host.lower()


@dataclass
class ApkScanReport:
    path: str
    filename: str
    size_bytes: int
    package_hint: str | None = None
    entries_scanned: int = 0
    native_libs: list[str] = field(default_factory=list)
    plaintext_http_urls: list[dict[str, str]] = field(default_factory=list)
    public_ips: list[dict[str, str]] = field(default_factory=list)
    flagged_domains: list[dict[str, str]] = field(default_factory=list)
    suspicious_permissions: list[dict[str, str]] = field(default_factory=list)
    errors: list[str] = field(default_factory=list)

    @property
    def highest_severity(self) -> str:
        order = {"HIGH": 3, "MEDIUM": 2, "LOW": 1, "INFO": 0}
        best = "INFO"
        for bucket in (
            self.public_ips,
            self.flagged_domains,
            self.suspicious_permissions,
        ):
            for item in bucket:
                sev = item.get("severity", "INFO")
                if order.get(sev, 0) > order[best]:
                    best = sev
        if self.plaintext_http_urls and order["MEDIUM"] > order[best]:
            best = "MEDIUM"
        # Plaintext HTTP + REQUEST_INSTALL_PACKAGES is HIGH
        perms = {p["permission"] for p in self.suspicious_permissions}
        if self.plaintext_http_urls and "android.permission.REQUEST_INSTALL_PACKAGES" in perms:
            best = "HIGH"
        return best

    def to_dict(self) -> dict[str, object]:
        d = asdict(self)
        d["highest_severity"] = self.highest_severity
        return d


def _should_scan_entry(name: str) -> bool:
    lower = name.lower()
    if lower == "androidmanifest.xml" or lower == "resources.arsc":
        return True
    if lower.endswith((".dex", ".so", ".xml", ".json", ".properties", ".txt", ".js", ".cfg", ".ini", ".url")):
        return True
    if lower.startswith("assets/") and not lower.endswith(
        (".png", ".jpg", ".jpeg", ".webp", ".mp3", ".wav", ".ogg", ".ttf", ".otf", ".mp4")
    ):
        return True
    return False


def scan_apk(apk_path: Path, *, max_entry_bytes: int = 32 * 1024 * 1024) -> ApkScanReport:
    """Inspect an APK offline (ZIP/AXML/DEX/resources/.so) for telemetry and risk indicators."""
    report = ApkScanReport(
        path=str(apk_path),
        filename=apk_path.name,
        size_bytes=apk_path.stat().st_size if apk_path.is_file() else 0,
    )

    if not zipfile.is_zipfile(apk_path):
        report.errors.append("Not a valid ZIP/APK archive")
        return report

    seen_http: dict[str, str] = {}
    seen_ips: dict[str, tuple[str, str, str]] = {}  # ip -> (severity, reason, source)
    seen_domains: dict[str, tuple[str, str, str]] = {}  # domain -> (severity, reason, source)
    seen_perms: dict[str, tuple[str, str]] = {}

    with zipfile.ZipFile(apk_path, "r") as zf:
        for info in zf.infolist():
            name = info.filename
            if name.endswith(".so"):
                report.native_libs.append(name)
            if info.is_dir() or not _should_scan_entry(name):
                continue
            if info.file_size > max_entry_bytes:
                report.errors.append(f"Skipped oversized entry {name} ({info.file_size} bytes)")
                continue

            try:
                data = zf.read(name)
            except Exception as exc:
                report.errors.append(f"Failed reading {name}: {exc}")
                continue

            report.entries_scanned += 1
            strings: list[str] = []
            if name == "AndroidManifest.xml":
                axml_strs = extract_axml_strings(data)
                if axml_strs:
                    strings.extend(axml_strs)
                    # Best-effort package name hint from manifest string pool
                    if report.package_hint is None:
                        for s in axml_strs:
                            if (
                                PKG_NAME_RE.match(s)
                                and s == s.lower()
                                and not s.startswith(("android.", "androidx.", "com.android.internal"))
                                and "permission" not in s
                                and ".intent." not in s
                                and ".action." not in s
                            ):
                                report.package_hint = s
                                break
                strings.extend(_extract_printable_strings(data))
            else:
                strings.extend(_extract_printable_strings(data))

            for text in strings:
                # 1. Suspicious permissions (from manifest or string pool)
                if name == "AndroidManifest.xml":
                    for perm, (sev, reason) in SUSPICIOUS_PERMISSIONS.items():
                        if perm in text and perm not in seen_perms:
                            seen_perms[perm] = (sev, reason)
                    if report.package_hint is None and 'package="' in text:
                        m_pkg = re.search(r'package="([a-zA-Z0-9_.]+)"', text)
                        if m_pkg:
                            report.package_hint = m_pkg.group(1)

                # 2. Plaintext HTTP URLs
                if "http://" in text:
                    for m in URL_RE.finditer(text):
                        url = m.group(0).rstrip(".,;\"')>]")
                        if not url.lower().startswith("http://"):
                            continue
                        host = _url_host(url)
                        if not host or any(
                            host == benign or host.endswith("." + benign)
                            for benign in BENIGN_HTTP_HOSTS
                        ):
                            continue
                        seen_http.setdefault(url, name)

                # 3. Hardcoded public IPv4 addresses
                for m in IPV4_RE.finditer(text):
                    ip_str = m.group(1)
                    port = m.group(2)
                    if not _is_public_ipv4(ip_str):
                        continue
                    key = f"{ip_str}:{port}" if port else ip_str
                    if ip_str in KNOWN_PUBLIC_IPS:
                        sev, reason = KNOWN_PUBLIC_IPS[ip_str]
                    else:
                        sev, reason = ("MEDIUM", "Hardcoded public IPv4 endpoint")
                    seen_ips.setdefault(key, (sev, reason, name))

                # 4. Known tracking / Chinese / ad / FOTA domains
                lower_text = text.lower()
                if "." in lower_text:
                    for m in DOMAIN_RE.finditer(lower_text):
                        dom = m.group(0)
                        for known, (sev, reason) in KNOWN_TRACKING_DOMAINS.items():
                            if dom == known or dom.endswith("." + known):
                                seen_domains.setdefault(dom, (sev, reason, name))
                                break

    report.plaintext_http_urls = [
        {"url": u, "source": src} for u, src in sorted(seen_http.items())
    ]
    report.public_ips = [
        {"endpoint": ep, "severity": sev, "reason": reason, "source": src}
        for ep, (sev, reason, src) in sorted(seen_ips.items())
    ]
    report.flagged_domains = [
        {"domain": dom, "severity": sev, "reason": reason, "source": src}
        for dom, (sev, reason, src) in sorted(seen_domains.items())
    ]
    report.suspicious_permissions = [
        {"permission": perm, "severity": sev, "reason": reason}
        for perm, (sev, reason) in sorted(seen_perms.items())
    ]
    return report


def scan_target(target: Path) -> list[ApkScanReport]:
    """Scan a single APK file or every *.apk recursively in a directory."""
    if target.is_file():
        return [scan_apk(target)]
    if target.is_dir():
        apks = sorted(target.rglob("*.apk"))
        return [scan_apk(p) for p in apks]
    raise FileNotFoundError(f"Path not found: {target}")


def format_scan_markdown(reports: Sequence[ApkScanReport]) -> str:
    """Render offline APK scan results as a concise Markdown security report."""
    lines = [
        "# ATOTO Offline APK Security Audit Report",
        "",
        f"Scanned **{len(reports)}** APK(s).",
        "",
        "| APK | Package Hint | Severity | Plaintext HTTP | Public IPs | Flagged Domains | Suspicious Perms |",
        "|---|---|---|---:|---:|---:|---:|",
    ]
    for r in reports:
        lines.append(
            f"| `{r.filename}` | `{r.package_hint or 'unknown'}` | **{r.highest_severity}** "
            f"| {len(r.plaintext_http_urls)} | {len(r.public_ips)} "
            f"| {len(r.flagged_domains)} | {len(r.suspicious_permissions)} |"
        )
    lines.append("")

    for r in reports:
        lines.append(f"## `{r.filename}` ({r.highest_severity})")
        lines.append(
            f"- Path: `{r.path}` ({r.size_bytes:,} bytes, {r.entries_scanned} entries scanned, "
            f"{len(r.native_libs)} native `.so` libs)"
        )
        if r.package_hint:
            lines.append(f"- Package hint: `{r.package_hint}`")
        if r.errors:
            lines.append("- Errors: " + "; ".join(r.errors))

        if r.flagged_domains:
            lines.append("")
            lines.append("### Flagged Domains")
            for d in r.flagged_domains:
                lines.append(
                    f"- **[{d['severity']}]** `{d['domain']}` — {d['reason']} (`{d['source']}`)"
                )

        if r.public_ips:
            lines.append("")
            lines.append("### Hardcoded Public IPv4 Endpoints")
            for ip in r.public_ips:
                lines.append(
                    f"- **[{ip['severity']}]** `{ip['endpoint']}` — {ip['reason']} (`{ip['source']}`)"
                )

        if r.plaintext_http_urls:
            lines.append("")
            lines.append("### Plaintext `http://` URLs")
            for u in r.plaintext_http_urls:
                lines.append(f"- `{u['url']}` (`{u['source']}`)")

        if r.suspicious_permissions:
            lines.append("")
            lines.append("### Suspicious Permissions")
            for p in r.suspicious_permissions:
                lines.append(f"- **[{p['severity']}]** `{p['permission']}` — {p['reason']}")

        if not (
            r.flagged_domains
            or r.public_ips
            or r.plaintext_http_urls
            or r.suspicious_permissions
        ):
            lines.append("- No telemetry indicators or suspicious permissions matched.")
        lines.append("")

    return "\n".join(lines).rstrip() + "\n"


# ---------------------------------------------------------------------------
# ADB helper & platform auto-detection
# ---------------------------------------------------------------------------


class AdbError(Exception):
    """Raised when an adb invocation fails."""


class AdbRunner:
    """Thin wrapper around the `adb` CLI, injectable for unit tests."""

    def __init__(
        self,
        *,
        serial: str | None = None,
        adb_bin: str = "adb",
        exec_fn: Callable[[list[str]], subprocess.CompletedProcess[str]] | None = None,
    ) -> None:
        self.serial = serial
        self.adb_bin = adb_bin
        self._exec_fn = exec_fn or self._default_exec

    @staticmethod
    def _default_exec(cmd: list[str]) -> subprocess.CompletedProcess[str]:
        return subprocess.run(cmd, capture_output=True, text=True, check=False)

    def build_cmd(self, *args: str) -> list[str]:
        cmd = [self.adb_bin]
        if self.serial:
            cmd.extend(["-s", self.serial])
        cmd.extend(args)
        return cmd

    def run(self, *args: str, check: bool = True) -> str:
        cmd = self.build_cmd(*args)
        try:
            proc = self._exec_fn(cmd)
        except FileNotFoundError as exc:
            raise AdbError(
                f"'{self.adb_bin}' not found in PATH. Install Android platform-tools."
            ) from exc
        if check and proc.returncode != 0:
            err = (proc.stderr or proc.stdout or "").strip()
            raise AdbError(f"Command failed ({proc.returncode}): {' '.join(cmd)}\n{err}")
        return proc.stdout.strip()

    def shell(self, *args: str, check: bool = True) -> str:
        return self.run("shell", *args, check=check)

    def getprop(self, prop: str) -> str:
        return self.shell("getprop", prop, check=False).strip()

    def list_packages(self, flag: str = "") -> set[str]:
        cmd = ["pm", "list", "packages"]
        if flag:
            cmd.append(flag)
        out = self.shell(*cmd, check=False)
        pkgs: set[str] = set()
        for line in out.splitlines():
            line = line.strip()
            if line.startswith("package:"):
                pkgs.add(line.split("package:", 1)[1].strip())
        return pkgs


def detect_platform(
    *,
    props: dict[str, str],
    packages: set[str],
) -> tuple[str, list[str]]:
    """Classify an ATOTO head unit as 'nwd', 'fyt', or 'unknown' with evidence reasons."""
    reasons: list[str] = []
    nwd_score = 0
    fyt_score = 0

    model = props.get("ro.product.model", "")
    platform = props.get("ro.board.platform", "")
    display = props.get("ro.build.display.id", "")
    fingerprint = props.get("ro.build.fingerprint", "")
    combined = f"{model} {platform} {display} {fingerprint}".lower()

    if any(tok in combined for tok in ("lark", "asr8662", "nwd", "sl32_ys")):
        nwd_score += 3
        reasons.append(f"Build props match NWD/ASR8662 ({model or platform or display})")
    if any(tok in combined for tok in ("uis7862", "uis8581", "ums512", "sp9863", "fyt", "syu")):
        fyt_score += 3
        reasons.append(f"Build props match FYT/UIS7862 ({model or platform or display})")

    nwd_pkgs = [p for p in packages if p.startswith(("com.nwd.", "org.atoto.", "com.aidl.atoto."))]
    fyt_pkgs = [p for p in packages if p.startswith(("com.syu.", "com.envo."))]

    if nwd_pkgs:
        nwd_score += 2
        reasons.append(f"Found {len(nwd_pkgs)} NWD/ATOTO packages (e.g. {sorted(nwd_pkgs)[0]})")
    if fyt_pkgs:
        fyt_score += 2
        reasons.append(f"Found {len(fyt_pkgs)} FYT/SYU packages (e.g. {sorted(fyt_pkgs)[0]})")

    if nwd_score > fyt_score and nwd_score > 0:
        return "nwd", reasons
    if fyt_score > nwd_score and fyt_score > 0:
        return "fyt", reasons
    return "unknown", reasons or ["No NWD or FYT signatures found"]


@dataclass
class InspectReport:
    platform: str
    platform_reasons: list[str]
    props: dict[str, str]
    captive_portal: dict[str, str]
    su_paths: list[str]
    adb_tcp_warning: str | None
    timezone_warning: str | None
    captive_portal_warning: str | None
    enabled_flagged: list[dict[str, str]]
    disabled_flagged: list[dict[str, str]]
    protected_present: list[str]
    notes: list[str]

    def to_dict(self) -> dict[str, object]:
        return asdict(self)


def inspect_device(adb: AdbRunner) -> InspectReport:
    """Run read-only security & platform checks over ADB."""
    prop_keys = (
        "ro.product.model",
        "ro.board.platform",
        "ro.build.display.id",
        "ro.build.version.release",
        "ro.build.version.security_patch",
        "service.adb.tcp.port",
        "persist.sys.timezone",
    )
    props = {k: adb.getprop(k) for k in prop_keys}

    enabled_pkgs = adb.list_packages("-e")
    disabled_pkgs = adb.list_packages("-d")
    all_pkgs = enabled_pkgs | disabled_pkgs

    platform, reasons = detect_platform(props=props, packages=all_pkgs)

    captive_portal = {
        "http_url": adb.shell("settings", "get", "global", "captive_portal_http_url", check=False),
        "https_url": adb.shell("settings", "get", "global", "captive_portal_https_url", check=False),
        "mode": adb.shell("settings", "get", "global", "captive_portal_mode", check=False),
    }

    # Check if su binary exists (read-only existence check; never invokes su)
    su_probe = adb.shell(
        "for p in /system/xbin/su /system/bin/su /sbin/su /vendor/bin/su; do [ -e \"$p\" ] && echo \"$p\"; done; which su 2>/dev/null || true",
        check=False,
    )
    su_paths = sorted({line.strip() for line in su_probe.splitlines() if line.strip().startswith("/")})

    adb_port = props.get("service.adb.tcp.port", "")
    adb_tcp_warning: str | None = None
    if adb_port and adb_port not in ("-1", "0"):
        adb_tcp_warning = (
            f"HIGH: service.adb.tcp.port={adb_port} — network ADB is listening on TCP {adb_port}. "
            "Disable Wireless Debugging or run `adb usb` after maintenance."
        )

    tz = props.get("persist.sys.timezone", "")
    timezone_warning = (
        f"INFO: persist.sys.timezone={tz} (China-region default)"
        if tz in ("Asia/Shanghai", "Asia/Chongqing", "PRC")
        else None
    )

    cp_joined = " ".join(captive_portal.values()).lower()
    captive_portal_warning = (
        "INFO: Captive portal points to China-region host (.cn)"
        if ".cn" in cp_joined
        else None
    )

    profile = PROFILES.get(platform)
    rules_to_check = (
        [*profile.primary_disable, *profile.optional_bloat, *profile.caution_audit]
        if profile
        else [
            *NWD_PROFILE.primary_disable,
            *FYT_PROFILE.primary_disable,
            *FYT_PROFILE.caution_audit,
        ]
    )

    seen_rule_pkgs: set[str] = set()
    enabled_flagged: list[dict[str, str]] = []
    disabled_flagged: list[dict[str, str]] = []
    for rule in rules_to_check:
        if rule.package in seen_rule_pkgs:
            continue
        seen_rule_pkgs.add(rule.package)
        entry = {
            "package": rule.package,
            "category": rule.category,
            "severity": rule.severity,
            "action": rule.action,
            "reason": rule.reason,
        }
        if rule.package in enabled_pkgs:
            enabled_flagged.append(entry)
        elif rule.package in disabled_pkgs:
            disabled_flagged.append(entry)

    protected_present: list[str] = []
    if profile:
        for rule in profile.protected_keep:
            prefix = rule.package.rstrip("*")
            matched = sorted(p for p in all_pkgs if p.startswith(prefix))
            protected_present.extend(matched)

    notes = list(profile.notes) if profile else [
        "Platform not positively identified as NWD or FYT; inspect pulled APKs offline with `scan-apk` before disabling anything."
    ]

    return InspectReport(
        platform=platform,
        platform_reasons=reasons,
        props=props,
        captive_portal=captive_portal,
        su_paths=su_paths,
        adb_tcp_warning=adb_tcp_warning,
        timezone_warning=timezone_warning,
        captive_portal_warning=captive_portal_warning,
        enabled_flagged=enabled_flagged,
        disabled_flagged=disabled_flagged,
        protected_present=sorted(set(protected_present)),
        notes=notes,
    )


def format_inspect_text(rep: InspectReport) -> str:
    lines = [
        f"Platform:       {rep.platform.upper()} ({'; '.join(rep.platform_reasons)})",
        f"Model / Build:  {rep.props.get('ro.product.model') or '?'} / {rep.props.get('ro.build.display.id') or '?'}",
        f"Android / Patch:{rep.props.get('ro.build.version.release') or '?'} / {rep.props.get('ro.build.version.security_patch') or '?'}",
        f"ADB TCP port:   {rep.props.get('service.adb.tcp.port') or 'unset'}",
        f"Timezone:       {rep.props.get('persist.sys.timezone') or 'unset'}",
        f"Captive portal: http={rep.captive_portal['http_url'] or 'null'} | https={rep.captive_portal['https_url'] or 'null'} | mode={rep.captive_portal['mode'] or 'null'}",
        f"su binary:      {', '.join(rep.su_paths) if rep.su_paths else 'not detected'}",
    ]
    for warn in (rep.adb_tcp_warning, rep.timezone_warning, rep.captive_portal_warning):
        if warn:
            lines.append(f"  [!] {warn}")

    lines.append("")
    lines.append(f"Flagged packages currently ENABLED ({len(rep.enabled_flagged)}):")
    if rep.enabled_flagged:
        for item in rep.enabled_flagged:
            lines.append(
                f"  - [{item['severity']}] {item['package']} ({item['action']}): {item['reason']}"
            )
    else:
        lines.append("  (none)")

    lines.append(f"Flagged packages already DISABLED ({len(rep.disabled_flagged)}):")
    if rep.disabled_flagged:
        for item in rep.disabled_flagged:
            lines.append(f"  - {item['package']}")
    else:
        lines.append("  (none)")

    if rep.protected_present:
        lines.append(
            "Protected core packages detected (DO NOT DISABLE): "
            + ", ".join(rep.protected_present)
        )

    lines.append("")
    lines.append("Platform notes:")
    for note in rep.notes:
        lines.append(f"  * {note}")
    return "\n".join(lines)


# ---------------------------------------------------------------------------
# Debloat, rollback script generation & restore
# ---------------------------------------------------------------------------


def build_debloat_commands(
    profile: PlatformProfile,
    *,
    include_bloat: bool = False,
    installed_packages: set[str] | None = None,
    serial: str | None = None,
) -> list[tuple[PackageRule, list[str]]]:
    """Build reversible `adb shell pm disable-user --user 0 <pkg>` commands."""
    targets = profile.disable_targets(include_bloat=include_bloat)
    base = ["adb"] + (["-s", serial] if serial else [])
    result: list[tuple[PackageRule, list[str]]] = []
    for rule in targets:
        if installed_packages is not None and rule.package not in installed_packages:
            continue
        cmd = [*base, "shell", "pm", "disable-user", "--user", "0", rule.package]
        result.append((rule, cmd))
    return result


def build_restore_commands(
    profile: PlatformProfile,
    *,
    include_bloat: bool = True,
    serial: str | None = None,
) -> list[tuple[PackageRule, list[str]]]:
    """Build `adb shell pm enable <pkg>` commands to undo debloat."""
    targets = profile.disable_targets(include_bloat=include_bloat)
    base = ["adb"] + (["-s", serial] if serial else [])
    return [(rule, [*base, "shell", "pm", "enable", rule.package]) for rule in targets]


def generate_rollback_script(
    profile: PlatformProfile,
    packages: Sequence[str],
    *,
    serial: str | None = None,
) -> str:
    """Return a portable POSIX shell script that re-enables every disabled package."""
    stamp = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    adb_prefix = f"adb -s {shlex.quote(serial)}" if serial else "adb"
    lines = [
        "#!/usr/bin/env sh",
        f"# Rollback script for ATOTO {profile.id.upper()} debloat (generated {stamp})",
        "# Re-enables every package disabled via `pm disable-user --user 0`.",
        "set -u",
        "",
    ]
    for pkg in packages:
        lines.append(f"{adb_prefix} shell pm enable {shlex.quote(pkg)}")
    lines.append("")
    return "\n".join(lines)


def pull_vendor_apks(
    adb: AdbRunner,
    out_dir: Path,
    prefixes: Sequence[str] = DEFAULT_VENDOR_PREFIXES,
) -> list[Path]:
    """Pull vendor/telemetry APKs over ADB into `out_dir` for offline `scan-apk` analysis."""
    out_dir.mkdir(parents=True, exist_ok=True)
    all_pkgs = sorted(adb.list_packages())
    matched = [p for p in all_pkgs if any(p.startswith(pref) for pref in prefixes)]

    pulled: list[Path] = []
    for pkg in matched:
        path_out = adb.shell("pm", "path", pkg, check=False)
        apk_paths = [
            line.split("package:", 1)[1].strip()
            for line in path_out.splitlines()
            if line.strip().startswith("package:")
        ]
        for idx, remote_path in enumerate(apk_paths):
            suffix = "" if idx == 0 else f"_split{idx}"
            local_path = out_dir / f"{pkg}{suffix}.apk"
            adb.run("pull", remote_path, str(local_path))
            pulled.append(local_path)
    return pulled


# ---------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="atoto_audit.py",
        description="Offline APK spyware auditor & reversible ADB debloat toolkit for ATOTO head units (NWD ASR8662 & FYT UIS7862).",
    )
    parser.add_argument(
        "--serial",
        default=None,
        help="Optional ADB device serial (`adb -s <serial>`)",
    )
    sub = parser.add_subparsers(dest="subcommand", required=True)

    # scan-apk
    p_scan = sub.add_parser(
        "scan-apk",
        help="Offline scan of an APK file or directory for plaintext HTTP, public IPs, tracking domains, and suspicious permissions",
    )
    p_scan.add_argument("target", type=Path, help="APK file or directory containing APKs")
    p_scan.add_argument(
        "--format",
        choices=["markdown", "json"],
        default="markdown",
        help="Report format (default: markdown)",
    )
    p_scan.add_argument(
        "--out",
        type=Path,
        default=None,
        help="Optional output file path (prints to stdout if omitted)",
    )

    # inspect
    p_insp = sub.add_parser(
        "inspect",
        help="Read-only ADB security audit: detect NWD vs FYT, ADB TCP port, timezone, captive portal, su, and telemetry packages",
    )
    p_insp.add_argument("--json", action="store_true", dest="as_json", help="Output JSON")

    # debloat
    p_deb = sub.add_parser(
        "debloat",
        help="Reversible debloat using `pm disable-user --user 0` (defaults to --dry-run unless --apply is passed)",
    )
    p_deb.add_argument(
        "--profile",
        choices=["nwd", "fyt", "auto"],
        required=True,
        help="Target ATOTO platform family (auto queries ADB to detect)",
    )
    mode = p_deb.add_mutually_exclusive_group()
    mode.add_argument(
        "--dry-run",
        action="store_true",
        help="Preview commands without modifying the device (default)",
    )
    mode.add_argument(
        "--apply",
        action="store_true",
        help="Execute `pm disable-user --user 0` commands via ADB and save a rollback script",
    )
    p_deb.add_argument(
        "--include-bloat",
        action="store_true",
        help="Also include optional safe bloat (IMEs, Easter egg, PDF manual, vendor TV/voice)",
    )
    p_deb.add_argument(
        "--rollback-script",
        type=Path,
        default=None,
        help="Path to write reversible `pm enable` rollback script (auto-written on --apply)",
    )

    # restore
    p_res = sub.add_parser(
        "restore",
        help="Reverse debloat using `pm enable` (defaults to --dry-run unless --apply is passed)",
    )
    p_res.add_argument(
        "--profile",
        choices=["nwd", "fyt"],
        required=True,
        help="Target ATOTO platform family to restore",
    )
    rmode = p_res.add_mutually_exclusive_group()
    rmode.add_argument(
        "--dry-run",
        action="store_true",
        help="Preview restore commands without modifying the device (default)",
    )
    rmode.add_argument(
        "--apply",
        action="store_true",
        help="Execute `pm enable` commands via ADB",
    )
    p_res.add_argument(
        "--include-bloat",
        action="store_true",
        default=True,
        help="Include optional bloat packages when restoring (default: true)",
    )
    p_res.add_argument(
        "--primary-only",
        action="store_true",
        help="Restore only primary telemetry/FOTA packages (skip optional bloat)",
    )

    # pull-vendor
    p_pull = sub.add_parser(
        "pull-vendor",
        help="Pull vendor/ATOTO/NWD/FYT/dashcam APKs over ADB for offline `scan-apk` inspection",
    )
    p_pull.add_argument(
        "--out-dir",
        type=Path,
        default=Path("./pulled_apks"),
        help="Destination directory for pulled APKs (default: ./pulled_apks)",
    )
    p_pull.add_argument(
        "--prefix",
        action="append",
        dest="prefixes",
        default=None,
        help="Package prefix filter (repeatable; defaults to ATOTO/NWD/FYT/fvision/abupdate prefixes)",
    )

    return parser


def _print_profile_warnings(profile: PlatformProfile) -> None:
    print(f"Profile: {profile.name}")
    if profile.caution_audit:
        print("\n[CAUTION - Audit / Firewall instead of blind disable]:")
        for r in profile.caution_audit:
            print(f"  - {r.package}: {r.reason}")
    if profile.protected_keep:
        print("\n[PROTECTED - Do NOT disable]:")
        for r in profile.protected_keep:
            print(f"  - {r.package}: {r.reason}")
    if profile.notes:
        print("\n[Platform Notes]:")
        for note in profile.notes:
            print(f"  * {note}")


def main(
    argv: Sequence[str] | None = None,
    *,
    adb_factory: Callable[[str | None], AdbRunner] | None = None,
) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    make_adb = adb_factory or (lambda s: AdbRunner(serial=s))

    if args.subcommand == "scan-apk":
        try:
            reports = scan_target(args.target)
        except FileNotFoundError as exc:
            print(f"error: {exc}", file=sys.stderr)
            return 2

        if args.format == "json":
            output = json.dumps([r.to_dict() for r in reports], indent=2)
        else:
            output = format_scan_markdown(reports)

        if args.out:
            args.out.parent.mkdir(parents=True, exist_ok=True)
            args.out.write_text(output, encoding="utf-8")
            print(f"Wrote {args.format} report for {len(reports)} APK(s) to {args.out}")
        else:
            print(output)
        return 0

    if args.subcommand == "inspect":
        adb = make_adb(args.serial)
        try:
            report = inspect_device(adb)
        except AdbError as exc:
            print(f"error: {exc}", file=sys.stderr)
            return 1
        if args.as_json:
            print(json.dumps(report.to_dict(), indent=2))
        else:
            print(format_inspect_text(report))
        return 0

    if args.subcommand == "debloat":
        adb = make_adb(args.serial)
        installed: set[str] | None = None
        profile_id = args.profile

        if profile_id == "auto":
            try:
                rep = inspect_device(adb)
            except AdbError as exc:
                print(f"error: {exc}", file=sys.stderr)
                return 1
            if rep.platform not in PROFILES:
                print(
                    "error: could not auto-detect NWD or FYT platform; "
                    "re-run with explicit --profile nwd or --profile fyt.",
                    file=sys.stderr,
                )
                return 2
            profile_id = rep.platform
            installed = adb.list_packages("-e")
        elif args.apply:
            try:
                installed = adb.list_packages("-e")
            except AdbError as exc:
                print(f"error: {exc}", file=sys.stderr)
                return 1

        profile = PROFILES[profile_id]
        _print_profile_warnings(profile)

        cmds = build_debloat_commands(
            profile,
            include_bloat=args.include_bloat,
            installed_packages=installed,
            serial=args.serial,
        )

        mode_label = "APPLY" if args.apply else "DRY-RUN"
        print(f"\n[{mode_label}] Planned reversible disable commands ({len(cmds)}):")
        for rule, cmd in cmds:
            print(f"  # [{rule.severity}] {rule.reason}")
            print(f"  {' '.join(cmd)}")

        rollback_path = args.rollback_script
        if args.apply and rollback_path is None:
            rollback_path = Path(f"atoto_rollback_{profile.id}.sh")

        if rollback_path is not None and cmds:
            script = generate_rollback_script(
                profile, [r.package for r, _ in cmds], serial=args.serial
            )
            rollback_path.parent.mkdir(parents=True, exist_ok=True)
            rollback_path.write_text(script, encoding="utf-8")
            print(f"\nSaved rollback script: {rollback_path}")

        if args.apply:
            failures = 0
            for rule, _cmd in cmds:
                try:
                    out = adb.shell("pm", "disable-user", "--user", "0", rule.package)
                    print(f"  OK  {rule.package}: {out}")
                except AdbError as exc:
                    print(f"  ERR {rule.package}: {exc}", file=sys.stderr)
                    failures += 1
            return 1 if failures else 0

        print("\nDry-run only. Re-run with --apply to execute.")
        return 0

    if args.subcommand == "restore":
        profile = PROFILES[args.profile]
        include_bloat = not args.primary_only
        cmds = build_restore_commands(
            profile, include_bloat=include_bloat, serial=args.serial
        )
        mode_label = "APPLY" if args.apply else "DRY-RUN"
        print(f"[{mode_label}] Restore commands for {profile.name} ({len(cmds)}):")
        for _rule, cmd in cmds:
            print(f"  {' '.join(cmd)}")

        if args.apply:
            adb = make_adb(args.serial)
            failures = 0
            for rule, _cmd in cmds:
                try:
                    out = adb.shell("pm", "enable", rule.package)
                    print(f"  OK  {rule.package}: {out}")
                except AdbError as exc:
                    print(f"  ERR {rule.package}: {exc}", file=sys.stderr)
                    failures += 1
            return 1 if failures else 0

        print("\nDry-run only. Re-run with --apply to execute.")
        return 0

    if args.subcommand == "pull-vendor":
        adb = make_adb(args.serial)
        prefixes = tuple(args.prefixes) if args.prefixes else DEFAULT_VENDOR_PREFIXES
        try:
            pulled = pull_vendor_apks(adb, args.out_dir, prefixes=prefixes)
        except AdbError as exc:
            print(f"error: {exc}", file=sys.stderr)
            return 1
        print(f"Pulled {len(pulled)} APK(s) into {args.out_dir}")
        if pulled:
            print(f"Next step (offline scan):\n  python tools/atoto_audit.py scan-apk {args.out_dir}")
        return 0

    return 0


if __name__ == "__main__":  # pragma: no cover
    raise SystemExit(main())
