#!/usr/bin/env python3
"""L14 release package structural gate (WO-L14-DEVICE-RELEASE).

This script inspects the APK produced by ``:app:assembleRelease``. It is wired
from ``src/client-android/build.gradle.kts`` onto the success path of
``assembleRelease`` so the existing ``build-android`` workflow runs it without
any workflow change.

The gate is intentionally fail-closed:

* the synthetic self-test runs first and must prove that every structural
  regression makes the verifier red;
* a missing APK, missing SDK analysis tool, malformed ZIP, wrong package,
  wrong version, wrong component set, missing editor asset or missing DEX
  class is a hard failure;
* an unsigned APK is reported as ``NOT-VERIFIED``. It must never be presented
  as a formal release artifact. A signed APK is verified with ``apksigner``.
"""

from __future__ import annotations

import argparse
import base64
import hashlib
import os
import re
import shutil
import struct
import subprocess
import sys
import tempfile
import zipfile
from dataclasses import dataclass, field
from pathlib import Path


EXPECTED_PACKAGE = "com.pim.app"

REQUIRED_COMPONENTS = {
    "MainActivity": "com.pim.app.MainActivity",
    "NativeNotesActivity": "com.pim.app.notes.NativeNotesActivity",
    "RecordingService": "com.pim.app.recording.RecordingService",
}

FORBIDDEN_COMPONENTS = {
    "RecordingProbeActivity": "com.pim.app.recording.RecordingProbeActivity",
    "L11ExportTestProvider": "com.pim.app.notes.L11ExportTestProvider",
}

NOTE_EDITOR_ASSETS = (
    "index.html",
    "editor.js",
    "editor.css",
    "THIRD-PARTY-NOTICES.txt",
)

REQUIRED_DEX_CLASSES = (
    "Lcom/pim/app/MainActivity;",
    "Lcom/pim/app/notes/NativeNotesActivity;",
    "Lcom/pim/app/recording/RecordingService;",
)

FORBIDDEN_DEX_CLASSES = (
    "Lcom/pim/app/recording/RecordingProbeActivity;",
    "Lcom/pim/app/notes/L11ExportTestProvider;",
)

# A minimal DEX built with d8 from three empty Java classes:
# com.pim.app.MainActivity, com.pim.app.notes.NativeNotesActivity and
# com.pim.app.recording.RecordingService. It exists only for the synthetic
# self-test; the real APK is always parsed from its own classes*.dex files.
SYNTHETIC_DEX_B64 = (
    "ZGV4CjAzOAD8oP9jDSvVw22BTkAxhWjlZ9dIPQEZPsicAwAAcAAAAHhWNBIAAAAAAAAAABQDAAAKAAAAcAAAAAUAAACYAAAA"
    "AQAAAKwAAAAAAAAAAAAAAAQAAAC4AAAAAwAAANgAAABkAgAAOAEAAIQBAACMAQAAqAEAANEBAAD7AQAADwIAACICAAA8AgAA"
    "UwIAAFYCAAABAAAAAgAAAAMAAAAEAAAACAAAAAgAAAAEAAAAAAAAAAAAAAAAAAAAAQAAAAAAAAACAAAAAAAAAAMAAAAAAAAA"
    "AAAAAAEAAAADAAAAAAAAAAUAAAAAAAAA9QIAAAAAAAABAAAAAQAAAAMAAAAAAAAABgAAAAAAAAD/AgAAAAAAAAIAAAABAAAA"
    "AwAAAAAAAAAHAAAAAAAAAAkDAAAAAAAAAQABAAEAAACAAQAABAAAAHAQAwAAAA4AAQABAAEAAACAAQAABAAAAHAQAwAAAA4A"
    "AQABAAEAAACAAQAABAAAAHAQAwAAAA4AAQAOAAY8aW5pdD4AGkxjb20vcGltL2FwcC9NYWluQWN0aXZpdHk7ACdMY29t"
    "L3BpbS9hcHAvbm90ZXMvTmF0aXZlTm90ZXNBY3Rpdml0eTsAKExjb20vcGltL2FwcC9yZWNvcmRpbmcvUmVjb3JkaW5n"
    "U2VydmljZTsAEkxqYXZhL2xhbmcvT2JqZWN0OwARTWFpbkFjdGl2aXR5LmphdmEAGE5hdGl2ZU5vdGVzQWN0aXZpdHku"
    "amF2YQAVUmVjb3JkaW5nU2VydmljZS5qYXZhAAFWAJwBfn5EOHsiYmFja2VuZCI6ImRleCIsImNvbXBpbGF0aW9uLW1v"
    "ZGUiOiJkZWJ1ZyIsImhhcy1jaGVja3N1bXMiOmZhbHNlLCJtaW4tYXBpIjoyNiwic2hhLTEiOiJhYmFhYjQ2OWI1ZWJk"
    "NGRkMmJiOTFiYTBlZDZmNDUyNzdmYWFlNGNhIiwidmVyc2lvbiI6IjguNi4yLWRldiJ9AAAAAQAAgYAEuAIAAAEAAYGA"
    "BNACAAABAAKBgAToAgALAAAAAAAAAAEAAAAAAAAAAQAAAAoAAABwAAAAAgAAAAUAAACYAAAAAwAAAAEAAACsAAAABQAAAAQA"
    "AAC4AAAABgAAAAMAAADYAAAAASAAAAMAAAA4AQAAAyAAAAEAAACAAQAAAiAAAAoAAACEAQAAACAAAAMAAAD1AgAAABAA"
    "AAEAAAAUAwAA"
)

FIXTURE_VERSION_NAME = "26.11.9999"
FIXTURE_VERSION_CODE = "101999"


class GateError(RuntimeError):
    """A fail-closed condition that prevents any PASS verdict."""


@dataclass
class Tools:
    aapt2: Path | None
    apksigner: Path | None
    android_jar: Path | None


@dataclass
class Inspection:
    apk: Path
    failures: list[str] = field(default_factory=list)
    lines: list[str] = field(default_factory=list)
    signature_state: str = "UNSIGNED"
    signature_detail: str = ""

    def check(self, condition: bool, check_id: str, detail: str) -> None:
        if condition:
            self.lines.append(f"PASS {check_id}: {detail}")
            return
        message = f"{check_id}: {detail}"
        self.failures.append(message)
        self.lines.append(f"FAIL {message}")


def log(message: str) -> None:
    print(f"[l14-release-gate] {message}", flush=True)


def _dedupe_paths(paths: list[Path]) -> list[Path]:
    seen: set[str] = set()
    result: list[Path] = []
    for path in paths:
        try:
            key = str(path.resolve())
        except OSError:
            key = str(path)
        if key not in seen:
            seen.add(key)
            result.append(path)
    return result


def _sdk_roots() -> list[Path]:
    candidates: list[Path] = []
    for env_name in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        value = os.environ.get(env_name)
        if value:
            candidates.append(Path(value))
    for tool in ("aapt2", "apksigner"):
        found = shutil.which(tool)
        if not found:
            continue
        tool_path = Path(found).resolve()
        # <sdk>/build-tools/<version>/aapt2
        if tool_path.parent.parent.name == "build-tools":
            candidates.append(tool_path.parent.parent.parent)
    candidates.extend(
        [
            Path.home() / "Android/Sdk",
            Path("/home/coder/android-sdk"),
            Path("/usr/local/lib/android/sdk"),
            Path("/opt/android-sdk"),
        ]
    )
    return _dedupe_paths([path for path in candidates if path.is_dir()])


def _version_key(path: Path) -> tuple[tuple[int, object], ...]:
    parts: list[tuple[int, object]] = []
    for part in re.split(r"[.\-]", path.name):
        parts.append((0, int(part)) if part.isdigit() else (1, part))
    return tuple(parts)


def _find_build_tool(name: str) -> Path | None:
    found = shutil.which(name)
    if found:
        return Path(found)
    names = (name, f"{name}.exe") if os.name == "nt" else (name,)
    for root in _sdk_roots():
        build_tools = root / "build-tools"
        if not build_tools.is_dir():
            continue
        versions = sorted(
            (entry for entry in build_tools.iterdir() if entry.is_dir()),
            key=_version_key,
            reverse=True,
        )
        for version in versions:
            for candidate_name in names:
                candidate = version / candidate_name
                if candidate.is_file():
                    return candidate
    return None


def _find_android_jar() -> Path | None:
    for root in _sdk_roots():
        platforms = root / "platforms"
        if not platforms.is_dir():
            continue
        versions = sorted(
            (entry for entry in platforms.iterdir() if entry.is_dir()),
            key=_version_key,
            reverse=True,
        )
        for version in versions:
            candidate = version / "android.jar"
            if candidate.is_file():
                return candidate
    return None


def discover_tools() -> Tools:
    return Tools(
        aapt2=_find_build_tool("aapt2"),
        apksigner=_find_build_tool("apksigner"),
        android_jar=_find_android_jar(),
    )


def _run(command: list[str], timeout: int = 180) -> subprocess.CompletedProcess[str]:
    try:
        return subprocess.run(
            command,
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=timeout,
        )
    except (OSError, subprocess.TimeoutExpired) as exc:
        raise GateError(f"could not run {command[0]}: {exc}") from exc


def _tail(text: str, limit: int = 12) -> str:
    lines = [line for line in text.splitlines() if line.strip()]
    return " | ".join(lines[-limit:]) if lines else "<no output>"


def _u32(data: bytes, offset: int) -> int:
    if offset < 0 or offset + 4 > len(data):
        raise GateError(f"truncated DEX while reading u32 at 0x{offset:x}")
    return struct.unpack_from("<I", data, offset)[0]


def _uleb128(data: bytes, offset: int) -> tuple[int, int]:
    value = 0
    shift = 0
    while True:
        if offset >= len(data):
            raise GateError("truncated DEX while reading uleb128")
        byte = data[offset]
        offset += 1
        value |= (byte & 0x7F) << shift
        if byte < 0x80:
            return value, offset
        shift += 7
        if shift > 35:
            raise GateError("invalid DEX uleb128")


def parse_dex_classes(data: bytes) -> set[str]:
    """Return every class descriptor defined by one DEX file."""
    if len(data) < 0x70:
        raise GateError("DEX header is truncated")
    if data[:4] != b"dex\n" or data[7] != 0:
        raise GateError("missing DEX magic")
    if _u32(data, 0x28) != 0x12345678:
        raise GateError("unsupported DEX endian tag")

    string_ids_size = _u32(data, 0x38)
    string_ids_off = _u32(data, 0x3C)
    type_ids_size = _u32(data, 0x40)
    type_ids_off = _u32(data, 0x44)
    class_defs_size = _u32(data, 0x60)
    class_defs_off = _u32(data, 0x64)

    strings: list[str] = []
    for index in range(string_ids_size):
        string_off = _u32(data, string_ids_off + index * 4)
        _utf16_size, cursor = _uleb128(data, string_off)
        end = data.find(b"\x00", cursor)
        if end < 0:
            raise GateError(f"DEX string {index} is not NUL terminated")
        strings.append(data[cursor:end].decode("utf-8", "replace"))

    types: list[str] = []
    for index in range(type_ids_size):
        string_index = _u32(data, type_ids_off + index * 4)
        if string_index >= len(strings):
            raise GateError(f"DEX type {index} points outside the string table")
        types.append(strings[string_index])

    classes: set[str] = set()
    for index in range(class_defs_size):
        class_index = _u32(data, class_defs_off + index * 32)
        if class_index >= len(types):
            raise GateError(f"DEX class_def {index} points outside the type table")
        classes.add(types[class_index])
    return classes


def _descriptor_to_fqcn(descriptor: str) -> str:
    if descriptor.startswith("L") and descriptor.endswith(";"):
        return descriptor[1:-1].replace("/", ".")
    return descriptor


def _resolve_component(name: str, package: str) -> str:
    if name.startswith("."):
        return package + name
    if "." not in name:
        return package + "." + name
    return name


def parse_xmltree(text: str) -> dict[str, object]:
    info: dict[str, object] = {
        "package": None,
        "versionCode": None,
        "versionName": None,
        "debuggable": None,
        "components": set(),
    }
    current_tag: str | None = None
    components: set[tuple[str, str]] = set()
    for raw_line in text.splitlines():
        line = raw_line.strip()
        element = re.match(r"E: ([\w.-]+)", line)
        if element:
            current_tag = element.group(1)
            continue
        package_match = re.match(r'A: package="([^"]*)"', line)
        if package_match:
            info["package"] = package_match.group(1)
            continue
        version_code = re.search(r":versionCode\([^)]*\)=(\S+)", line)
        if version_code:
            info["versionCode"] = version_code.group(1)
            continue
        version_name = re.search(r':versionName\([^)]*\)="([^"]*)"', line)
        if version_name:
            info["versionName"] = version_name.group(1)
            continue
        debuggable = re.search(r":debuggable\([^)]*\)=(\S+)", line)
        if debuggable:
            info["debuggable"] = debuggable.group(1)
            continue
        name_match = re.search(r':name\([^)]*\)="([^"]*)"', line)
        if name_match and current_tag in {"activity", "service", "provider"}:
            components.add((current_tag, name_match.group(1)))
    info["components"] = components
    return info


def _normalise_int(value: str) -> str:
    if value.lower().startswith("0x"):
        return str(int(value, 16))
    return value


def _is_debuggable(value: object) -> bool:
    if value is None:
        return False
    return str(value).strip().lower() in {"true", "1", "0x1"}


def _has_apk_signing_block(apk: Path) -> bool:
    size = apk.stat().st_size
    with apk.open("rb") as handle:
        handle.seek(max(0, size - 1024 * 1024))
        return b"APK Sig Block 42" in handle.read()


def _has_v1_signature(names: list[str]) -> bool:
    return any(
        re.fullmatch(r"META-INF/[^/]+\.(?:RSA|DSA|EC)", name, re.IGNORECASE)
        for name in names
    )


def _signature_present(apk: Path, names: list[str]) -> bool:
    return _has_v1_signature(names) or _has_apk_signing_block(apk)


def inspect_apk(
    apk: Path,
    expected_version_name: str,
    expected_version_code: str,
    tools: Tools,
) -> Inspection:
    result = Inspection(apk=apk)
    if not apk.is_file():
        result.check(False, "apk:file", f"release APK does not exist: {apk}")
        return result
    if apk.stat().st_size <= 0:
        result.check(False, "apk:file", f"release APK is empty: {apk}")
        return result

    digest = hashlib.sha256(apk.read_bytes()).hexdigest()
    result.lines.append(f"APK {apk} ({apk.stat().st_size} bytes, sha256 {digest})")

    try:
        archive = zipfile.ZipFile(apk)
    except (OSError, zipfile.BadZipFile) as exc:
        result.check(False, "zip:integrity", f"cannot open APK as ZIP: {exc}")
        return result

    with archive:
        try:
            bad_entry = archive.testzip()
        except (OSError, zipfile.BadZipFile, RuntimeError, NotImplementedError) as exc:
            result.check(False, "zip:integrity", f"cannot read ZIP entries: {exc}")
            return result
        result.check(
            bad_entry is None,
            "zip:integrity",
            "ZIP entries and CRCs are intact"
            if bad_entry is None
            else f"corrupt ZIP entry: {bad_entry}",
        )
        names = archive.namelist()
        result.check(
            len(names) == len(set(names)),
            "zip:duplicates",
            f"{len(names)} entries, no duplicate names"
            if len(names) == len(set(names))
            else "APK contains duplicate ZIP entry names",
        )
        result.check(
            "AndroidManifest.xml" in names,
            "manifest:present",
            "AndroidManifest.xml is present"
            if "AndroidManifest.xml" in names
            else "AndroidManifest.xml is missing",
        )

        for asset in NOTE_EDITOR_ASSETS:
            entry = f"assets/note-editor/{asset}"
            if entry not in names:
                result.check(False, f"asset:{entry}", "asset is missing")
                continue
            try:
                payload = archive.read(entry)
            except (
                OSError,
                zipfile.BadZipFile,
                RuntimeError,
                NotImplementedError,
            ) as exc:
                result.check(False, f"asset:{entry}", f"asset cannot be read: {exc}")
                continue
            result.check(
                len(payload) > 0,
                f"asset:{entry}",
                f"{len(payload)} bytes",
            )

        dex_entries = sorted(
            name for name in names if re.fullmatch(r"classes\d*\.dex", name)
        )
        result.check(
            bool(dex_entries),
            "dex:entry",
            f"found {', '.join(dex_entries)}"
            if dex_entries
            else "no classes*.dex entry found",
        )
        dex_classes: set[str] = set()
        for entry in dex_entries:
            try:
                dex_classes |= parse_dex_classes(archive.read(entry))
            except (
                OSError,
                zipfile.BadZipFile,
                RuntimeError,
                NotImplementedError,
                GateError,
            ) as exc:
                result.check(False, f"dex:parse:{entry}", str(exc))
        for descriptor in REQUIRED_DEX_CLASSES:
            fqcn = _descriptor_to_fqcn(descriptor)
            result.check(
                descriptor in dex_classes,
                f"dex:class:{fqcn}",
                "class is defined in classes*.dex"
                if descriptor in dex_classes
                else "class is missing from classes*.dex",
            )
        for descriptor in FORBIDDEN_DEX_CLASSES:
            fqcn = _descriptor_to_fqcn(descriptor)
            result.check(
                descriptor not in dex_classes,
                f"dex:forbidden:{fqcn}",
                "debug-only class is absent from classes*.dex"
                if descriptor not in dex_classes
                else "debug-only class leaked into classes*.dex",
            )

        if tools.aapt2 is None:
            result.check(
                False,
                "sdk-tool:aapt2",
                "aapt2 was not found; compiled manifest cannot be analyzed",
            )
        elif "AndroidManifest.xml" in names:
            dump = _run(
                [
                    str(tools.aapt2),
                    "dump",
                    "xmltree",
                    "--file",
                    "AndroidManifest.xml",
                    str(apk),
                ]
            )
            if dump.returncode != 0:
                result.check(
                    False,
                    "manifest:parse",
                    f"aapt2 dump xmltree exited {dump.returncode}: {_tail(dump.stderr or dump.stdout)}",
                )
            else:
                manifest = parse_xmltree(dump.stdout)
                package = manifest["package"]
                result.check(
                    package == EXPECTED_PACKAGE,
                    "package",
                    f"compiled package is {package!r}",
                )
                version_name = manifest["versionName"]
                result.check(
                    version_name == expected_version_name,
                    "version-name",
                    f"compiled versionName is {version_name!r}, expected {expected_version_name!r}",
                )
                version_code = manifest["versionCode"]
                actual_code = (
                    _normalise_int(str(version_code)) if version_code is not None else None
                )
                result.check(
                    actual_code == expected_version_code,
                    "version-code",
                    f"compiled versionCode is {version_code!r}, expected {expected_version_code!r}",
                )
                result.check(
                    not _is_debuggable(manifest["debuggable"]),
                    "debuggable",
                    f"compiled debuggable value is {manifest['debuggable']!r}",
                )

                package_for_names = (
                    str(package) if isinstance(package, str) and package else EXPECTED_PACKAGE
                )
                component_names = {
                    _resolve_component(str(name), package_for_names)
                    for _kind, name in manifest["components"]
                }
                for label, fqcn in REQUIRED_COMPONENTS.items():
                    result.check(
                        fqcn in component_names,
                        f"component:present:{fqcn}",
                        f"{label} is declared in the compiled manifest"
                        if fqcn in component_names
                        else f"{label} is missing from the compiled manifest",
                    )
                for label, fqcn in FORBIDDEN_COMPONENTS.items():
                    result.check(
                        fqcn not in component_names,
                        f"component:absent:{fqcn}",
                        f"{label} is absent from the compiled manifest"
                        if fqcn not in component_names
                        else f"{label} leaked into the release compiled manifest",
                    )

        signed = _signature_present(apk, names)

    if not signed:
        result.signature_state = "UNSIGNED"
        result.signature_detail = (
            "no APK Signing Block and no META-INF v1 signature were found"
        )
        result.lines.append(
            "NOT-VERIFIED signature: unsigned APK; it must not be presented as a "
            "formal release artifact"
        )
        return result

    if tools.apksigner is None:
        result.signature_state = "MISSING-TOOL"
        result.check(
            False,
            "sdk-tool:apksigner",
            "APK is signed but apksigner was not found",
        )
        return result

    verified = _run(
        [
            str(tools.apksigner),
            "verify",
            "--verbose",
            "--print-certs",
            str(apk),
        ]
    )
    if verified.returncode != 0:
        result.signature_state = "INVALID"
        result.signature_detail = _tail(verified.stderr or verified.stdout)
        result.check(
            False,
            "signature:apksigner",
            f"apksigner verify exited {verified.returncode}: {result.signature_detail}",
        )
        return result

    result.signature_state = "VERIFIED"
    evidence = [
        line.strip()
        for line in verified.stdout.splitlines()
        if "Verified using" in line or "certificate SHA-256 digest" in line
    ]
    result.signature_detail = (
        " | ".join(evidence) if evidence else "apksigner verify exited 0"
    )
    result.lines.append(f"PASS signature: {result.signature_detail}")
    return result


def _synthetic_manifest(
    *,
    version_name: str,
    version_code: str,
    activities: list[str],
    services: list[str],
    providers: list[tuple[str, str]],
    debuggable: bool,
) -> str:
    application_debuggable = ' android:debuggable="true"' if debuggable else ""
    lines = [
        '<?xml version="1.0" encoding="utf-8"?>',
        '<manifest xmlns:android="http://schemas.android.com/apk/res/android"',
        f'    package="{EXPECTED_PACKAGE}" android:versionCode="{version_code}" '
        f'android:versionName="{version_name}">',
        f'  <application android:label="PIM"{application_debuggable}>',
    ]
    for activity in activities:
        lines.append(
            f'    <activity android:name="{activity}" android:exported="false" />'
        )
    for service in services:
        lines.append(
            f'    <service android:name="{service}" android:exported="false" />'
        )
    for provider, authority in providers:
        lines.append(
            f'    <provider android:name="{provider}" '
            f'android:authorities="{authority}" android:exported="false" />'
        )
    lines.extend(["  </application>", "</manifest>", ""])
    return "\n".join(lines)


def build_fixture(
    workdir: Path,
    *,
    case_name: str,
    version_name: str,
    version_code: str,
    activities: list[str],
    services: list[str],
    providers: list[tuple[str, str]],
    debuggable: bool,
    assets: dict[str, bytes],
    dex: bytes | None,
    tools: Tools,
) -> Path:
    if tools.aapt2 is None:
        raise GateError("self-test requires aapt2, but it was not found")
    if tools.android_jar is None:
        raise GateError("self-test requires an Android platform android.jar, but none was found")

    case_dir = workdir / case_name
    assets_root = case_dir / "assets"
    editor_dir = assets_root / "note-editor"
    editor_dir.mkdir(parents=True, exist_ok=True)
    for name, payload in assets.items():
        (editor_dir / name).write_bytes(payload)

    manifest = case_dir / "AndroidManifest.xml"
    manifest.write_text(
        _synthetic_manifest(
            version_name=version_name,
            version_code=version_code,
            activities=activities,
            services=services,
            providers=providers,
            debuggable=debuggable,
        ),
        encoding="utf-8",
    )

    apk = case_dir / "fixture.apk"
    link = _run(
        [
            str(tools.aapt2),
            "link",
            "-o",
            str(apk),
            "--manifest",
            str(manifest),
            "-I",
            str(tools.android_jar),
            "-A",
            str(assets_root),
            "--min-sdk-version",
            "26",
            "--target-sdk-version",
            "34",
        ]
    )
    if link.returncode != 0:
        raise GateError(
            f"could not build {case_name} fixture: {_tail(link.stderr or link.stdout)}"
        )
    if not apk.is_file():
        raise GateError(f"aapt2 did not produce {case_name} fixture APK")
    if dex is not None:
        with zipfile.ZipFile(apk, "a", compression=zipfile.ZIP_DEFLATED) as archive:
            archive.writestr("classes.dex", dex)
    return apk


def _drop_dex_class(dex: bytes, descriptor: str) -> bytes:
    needle = descriptor.encode("ascii")
    index = dex.find(needle)
    if index < 0:
        raise GateError(f"self-test DEX does not contain {descriptor}")
    replacement = needle[:-1] + b"X"
    mutated = dex[:index] + replacement + dex[index + len(needle) :]
    if mutated == dex:
        raise GateError(f"self-test could not mutate {descriptor}")
    return mutated


def _fixture_central_directory(data: bytes) -> tuple[int, int]:
    """Return (eocd_offset, central_directory_offset) for a small fixture."""
    window = min(len(data), 22 + 65535)
    start = len(data) - window
    for pos in range(len(data) - 22, start - 1, -1):
        if data[pos : pos + 4] != b"PK\x05\x06":
            continue
        comment_len = struct.unpack_from("<H", data, pos + 20)[0]
        if pos + 22 + comment_len != len(data):
            continue
        cd_offset = struct.unpack_from("<I", data, pos + 16)[0]
        if cd_offset == 0xFFFFFFFF:
            raise GateError("fixture uses a ZIP64 central directory offset")
        return pos, cd_offset
    raise GateError("fixture EOCD not found")


def _append_fixture_entries(apk: Path, entries: dict[str, bytes]) -> None:
    with zipfile.ZipFile(apk, "a", compression=zipfile.ZIP_DEFLATED) as archive:
        for name, payload in entries.items():
            archive.writestr(name, payload)


def _fixture_keystore(workdir: Path) -> Path:
    keytool = shutil.which("keytool")
    if not keytool:
        raise GateError("self-test requires keytool to build signed fixtures")
    keystore = workdir / "fixture-signing.jks"
    if keystore.is_file():
        return keystore
    result = _run(
        [
            keytool,
            "-genkeypair",
            "-keystore",
            str(keystore),
            "-storetype",
            "PKCS12",
            "-alias",
            "l14fixture",
            "-keyalg",
            "RSA",
            "-keysize",
            "2048",
            "-validity",
            "3650",
            "-storepass",
            "l14fixturepass",
            "-keypass",
            "l14fixturepass",
            "-dname",
            "CN=PIM L14 Fixture,O=Fixture,C=US",
        ]
    )
    if result.returncode != 0:
        raise GateError(
            f"could not create fixture keystore: {_tail(result.stderr or result.stdout)}"
        )
    return keystore


def _sign_fixture(apk: Path, tools: Tools, keystore: Path) -> Path:
    if tools.apksigner is None:
        raise GateError("self-test requires apksigner to build signed fixtures")
    signed = apk.with_name("signed.apk")
    if signed.is_file():
        signed.unlink()
    source = apk
    zipalign = _find_build_tool("zipalign")
    if zipalign is not None:
        aligned = apk.with_name("aligned.apk")
        if aligned.is_file():
            aligned.unlink()
        result = _run([str(zipalign), "-f", "4", str(apk), str(aligned)])
        if result.returncode != 0:
            raise GateError(
                f"could not zipalign fixture: {_tail(result.stderr or result.stdout)}"
            )
        source = aligned
    result = _run(
        [
            str(tools.apksigner),
            "sign",
            "--ks",
            str(keystore),
            "--ks-pass",
            "pass:l14fixturepass",
            "--key-pass",
            "pass:l14fixturepass",
            "--out",
            str(signed),
            str(source),
        ]
    )
    if result.returncode != 0:
        raise GateError(
            f"could not sign fixture: {_tail(result.stderr or result.stdout)}"
        )
    return signed


def _insert_fixture_block_before_cd(apk: Path, block: bytes) -> Path:
    data = apk.read_bytes()
    eocd_pos, cd_offset = _fixture_central_directory(data)
    mutated = bytearray(data[:cd_offset] + block + data[cd_offset:])
    struct.pack_into(
        "<I", mutated, eocd_pos + len(block) + 16, cd_offset + len(block)
    )
    dest = apk.with_name("malformed.apk")
    dest.write_bytes(bytes(mutated))
    return dest


def _tamper_fixture_signing_block(apk: Path) -> Path:
    data = bytearray(apk.read_bytes())
    _eocd_pos, cd_offset = _fixture_central_directory(bytes(data))
    if cd_offset < 32:
        raise GateError("signed fixture central directory is too small to tamper")
    trailing_size = struct.unpack_from("<Q", data, cd_offset - 24)[0]
    block_start = cd_offset - (trailing_size + 8)
    if block_start < 0 or block_start + 24 > cd_offset:
        raise GateError("signed fixture signing block could not be located")
    data[block_start + 24] ^= 0xFF
    dest = apk.with_name("tampered.apk")
    dest.write_bytes(bytes(data))
    return dest


def run_self_test(tools: Tools) -> None:
    if tools.aapt2 is None:
        raise GateError(
            "missing SDK analysis tool: aapt2; refusing to skip the compiled-manifest checks"
        )
    if tools.android_jar is None:
        raise GateError(
            "missing SDK platform android.jar; refusing to synthesize the self-test fixtures"
        )
    if tools.apksigner is None:
        raise GateError(
            "missing SDK analysis tool: apksigner; refusing to skip signature verification"
        )

    dex = base64.b64decode(SYNTHETIC_DEX_B64)
    base_activities = [".MainActivity", ".notes.NativeNotesActivity"]
    base_services = [".recording.RecordingService"]
    base_assets = {
        "index.html": b"<!doctype html><title>PIM</title>",
        "editor.js": b"console.log('editor');",
        "editor.css": b".editor{}",
        "THIRD-PARTY-NOTICES.txt": b"notices",
    }

    with tempfile.TemporaryDirectory(prefix="pim-l14-selftest-") as tmp:
        workdir = Path(tmp)

        def fixture(case_name: str, **overrides: object) -> Path:
            params: dict[str, object] = {
                "version_name": FIXTURE_VERSION_NAME,
                "version_code": FIXTURE_VERSION_CODE,
                "activities": list(base_activities),
                "services": list(base_services),
                "providers": [],
                "debuggable": False,
                "assets": dict(base_assets),
                "dex": dex,
            }
            params.update(overrides)
            return build_fixture(
                workdir,
                case_name=case_name,
                tools=tools,
                **params,
            )

        baseline = fixture("baseline")
        baseline_result = inspect_apk(
            baseline,
            FIXTURE_VERSION_NAME,
            FIXTURE_VERSION_CODE,
            tools,
        )
        if baseline_result.failures:
            raise GateError(
                "self-test baseline unexpectedly failed: "
                + " ; ".join(baseline_result.failures)
            )
        if baseline_result.signature_state != "UNSIGNED":
            raise GateError(
                "self-test baseline must be unsigned, got "
                f"{baseline_result.signature_state}"
            )
        log("self-test baseline: PASS (unsigned fixture reports NOT-VERIFIED)")

        missing_index_assets = dict(base_assets)
        missing_index_assets.pop("index.html")
        empty_editor_assets = dict(base_assets)
        empty_editor_assets["editor.js"] = b""

        corrupt_zip = fixture("corrupt-zip")
        corrupt_zip.write_bytes(corrupt_zip.read_bytes()[:-8])

        # Important 1 (review 6319380025): component names are preserved but
        # declared under the wrong element type. The class still exists in
        # DEX, so only a (kind, name) assertion can catch these fixtures.
        recording_service_as_activity = fixture(
            "recording-service-wrong-kind",
            activities=[
                ".MainActivity",
                ".notes.NativeNotesActivity",
                ".recording.RecordingService",
            ],
            services=[],
        )
        native_notes_as_service = fixture(
            "native-notes-wrong-kind",
            activities=[".MainActivity"],
            services=[".notes.NativeNotesActivity", ".recording.RecordingService"],
        )
        main_activity_as_provider = fixture(
            "main-activity-wrong-kind",
            activities=[".notes.NativeNotesActivity"],
            services=[".recording.RecordingService"],
            providers=[(".MainActivity", "com.pim.app.fixture-main")],
        )
        probe_with_wrong_kind = fixture(
            "probe-wrong-kind",
            services=[
                ".recording.RecordingService",
                ".recording.RecordingProbeActivity",
            ],
        )

        # Important 2: signature fixtures. The baseline fixture stays unsigned.
        # A v1-only fixture is signed with the same keystore generated above.
        keystore = _fixture_keystore(workdir)
        signed_base = fixture("signed-baseline")
        signed_fixture = _sign_fixture(signed_base, tools, keystore)
        signed_with_large_cd = fixture("signed-large-cd")
        _append_fixture_entries(
            signed_with_large_cd,
            {
                "assets/pim-l14-padding.bin": b"P" * (2 * 1024 * 1024),
            },
        )
        signed_large_cd = _sign_fixture(signed_with_large_cd, tools, keystore)
        if tools.apksigner is not None:
            (workdir / "v1-only").mkdir(parents=True, exist_ok=True)
            v1_only = _run(
                [
                    str(tools.apksigner),
                    "sign",
                    "--ks",
                    str(keystore),
                    "--ks-pass",
                    "pass:l14fixturepass",
                    "--key-pass",
                    "pass:l14fixturepass",
                    "--v1-signing-enabled",
                    "true",
                    "--v2-signing-enabled",
                    "false",
                    "--v3-signing-enabled",
                    "false",
                    "--out",
                    str(workdir / "v1-only" / "signed.apk"),
                    str(signed_base),
                ]
            )
            if v1_only.returncode != 0:
                raise GateError(
                    "could not build v1-only fixture: "
                    + _tail(v1_only.stderr or v1_only.stdout)
                )
            v1_only_apk = workdir / "v1-only" / "signed.apk"
        else:
            v1_only_apk = signed_fixture
        fake_block_payload = fixture("fake-block-strings")
        _append_fixture_entries(
            fake_block_payload,
            {"assets/pim-l14-fake-block.bin": b"APK Sig Block 42" * 8},
        )
        fake_block_structure = _insert_fixture_block_before_cd(
            signed_base,
            b"APK Sig Block 42" + b"not-a-valid-signing-block",
        )
        invalid_signature = _tamper_fixture_signing_block(signed_fixture)

        cases: list[tuple[str, dict[str, object], str]] = [
            (
                "missing-main-activity",
                {"activities": [".notes.NativeNotesActivity"]},
                "component:present:com.pim.app.MainActivity",
            ),
            (
                "missing-native-notes-activity",
                {"activities": [".MainActivity"]},
                "component:present:com.pim.app.notes.NativeNotesActivity",
            ),
            (
                "missing-recording-service",
                {"services": []},
                "component:present:com.pim.app.recording.RecordingService",
            ),
            (
                "injected-recording-probe",
                {
                    "activities": [
                        ".MainActivity",
                        ".notes.NativeNotesActivity",
                        ".recording.RecordingProbeActivity",
                    ]
                },
                "component:absent:com.pim.app.recording.RecordingProbeActivity",
            ),
            (
                "injected-l11-provider",
                {
                    "providers": [
                        (
                            ".notes.L11ExportTestProvider",
                            "com.pim.app.l11-export",
                        )
                    ]
                },
                "component:absent:com.pim.app.notes.L11ExportTestProvider",
            ),
            (
                "missing-editor-asset",
                {"assets": missing_index_assets},
                "asset:assets/note-editor/index.html",
            ),
            (
                "empty-editor-asset",
                {"assets": empty_editor_assets},
                "asset:assets/note-editor/editor.js",
            ),
            (
                "version-name-mismatch",
                {"version_name": "26.11.9998"},
                "version-name",
            ),
            (
                "version-code-mismatch",
                {"version_code": "101998"},
                "version-code",
            ),
            (
                "debuggable-true",
                {"debuggable": True},
                "debuggable",
            ),
            (
                "missing-classes-dex",
                {"dex": None},
                "dex:entry",
            ),
            (
                "missing-dex-class",
                {
                    "dex": _drop_dex_class(
                        dex, "Lcom/pim/app/recording/RecordingService;"
                    )
                },
                "dex:class:com.pim.app.recording.RecordingService",
            ),
            (
                "corrupt-zip",
                {"prebuilt_apk": corrupt_zip},
                "zip:integrity",
            ),
            (
                "recording-service-wrong-kind",
                {"prebuilt_apk": recording_service_as_activity},
                "component:present:service:com.pim.app.recording.RecordingService",
            ),
            (
                "native-notes-wrong-kind",
                {"prebuilt_apk": native_notes_as_service},
                "component:present:activity:com.pim.app.notes.NativeNotesActivity",
            ),
            (
                "main-activity-wrong-kind",
                {"prebuilt_apk": main_activity_as_provider},
                "component:present:activity:com.pim.app.MainActivity",
            ),
            (
                "probe-wrong-kind",
                {"prebuilt_apk": probe_with_wrong_kind},
                "component:forbidden:activity:com.pim.app.recording.RecordingProbeActivity",
            ),
            (
                "signature-string-only",
                {"prebuilt_apk": fake_block_payload},
                "signature:structure",
            ),
            (
                "signature-block-malformed",
                {"prebuilt_apk": fake_block_structure},
                "signature:structure",
            ),
            (
                "signature-invalid",
                {"prebuilt_apk": invalid_signature},
                "signature:apksigner",
            ),
        ]

        for case_name, overrides, expected in cases:
            prebuilt = overrides.pop("prebuilt_apk", None)
            apk = Path(prebuilt) if prebuilt is not None else fixture(case_name, **overrides)
            result = inspect_apk(
                apk,
                FIXTURE_VERSION_NAME,
                FIXTURE_VERSION_CODE,
                tools,
            )
            matched = [
                failure
                for failure in result.failures
                if failure == expected or failure.startswith(expected + ":")
            ]
            if not matched:
                raise GateError(
                    f"self-test {case_name}: expected red {expected}, "
                    f"got {result.failures or ['no failure']}"
                )
            log(f"self-test {case_name}: RED as expected -> {matched[0]}")

        for signed_case, signed_path in (
            ("signed-baseline", signed_fixture),
            ("signed-large-cd", signed_large_cd),
            ("v1-only", v1_only_apk),
        ):
            signed_result = inspect_apk(
                signed_path, FIXTURE_VERSION_NAME, FIXTURE_VERSION_CODE, tools
            )
            if signed_result.failures or signed_result.signature_state != "VERIFIED":
                raise GateError(
                    f"self-test {signed_case}: expected signed fixture to verify, "
                    f"got state={signed_result.signature_state} "
                    f"failures={signed_result.failures}"
                )
            log(f"self-test {signed_case}: PASS (signed fixture verified)")

    log(
        f"SELF-TEST: PASS (baseline + 3 signed fixtures + {len(cases)} mutation fixtures)"
    )


def _default_apk_dir() -> Path:
    repo_root = Path(__file__).resolve().parents[2]
    return repo_root / "src/client-android/app/build/outputs/apk/release"


def locate_apk(apk: str | None, apk_dir: str | None) -> Path | None:
    if apk:
        return Path(apk)
    directory = Path(apk_dir) if apk_dir else _default_apk_dir()
    for name in ("app-release.apk", "app-release-unsigned.apk"):
        candidate = directory / name
        if candidate.is_file():
            return candidate
    return None


def _expected_values(args: argparse.Namespace) -> tuple[str, str]:
    version_name = (
        args.expected_version_name
        if args.expected_version_name is not None
        else os.environ.get("CI_APP_VERSION")
    )
    version_code = (
        args.expected_version_code
        if args.expected_version_code is not None
        else os.environ.get("CI_VERSION_CODE")
    )
    version_name = (version_name or "").strip()
    version_code = (version_code or "").strip()
    if not version_name:
        raise GateError(
            "CI_APP_VERSION is not set and --expected-version-name was not provided"
        )
    if not re.fullmatch(r"\d+", version_code):
        raise GateError(
            "CI_VERSION_CODE is not a positive integer and "
            "--expected-version-code was not provided"
        )
    return version_name, version_code


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apk", help="explicit release APK path")
    parser.add_argument(
        "--apk-dir",
        help="release output directory; defaults to app/build/outputs/apk/release",
    )
    parser.add_argument(
        "--expected-version-name",
        help="expected compiled versionName (defaults to CI_APP_VERSION)",
    )
    parser.add_argument(
        "--expected-version-code",
        help="expected compiled versionCode (defaults to CI_VERSION_CODE)",
    )
    args = parser.parse_args(argv)

    try:
        tools = discover_tools()
        log(
            "SDK tools: "
            f"aapt2={tools.aapt2 or '<missing>'}, "
            f"apksigner={tools.apksigner or '<missing>'}, "
            f"android.jar={tools.android_jar or '<missing>'}"
        )
        log("running synthetic self-test before inspecting the release APK")
        run_self_test(tools)

        apk = locate_apk(args.apk, args.apk_dir)
        if apk is None:
            raise GateError(
                "release APK not found; expected app-release.apk or "
                "app-release-unsigned.apk in "
                f"{Path(args.apk_dir) if args.apk_dir else _default_apk_dir()}"
            )
        version_name, version_code = _expected_values(args)
        log(
            f"inspecting actual release APK {apk} "
            f"(expected versionName={version_name!r}, versionCode={version_code!r})"
        )
        result = inspect_apk(apk, version_name, version_code, tools)
        for line in result.lines:
            print(line)
        if result.failures:
            print(
                f"RESULT: FAIL - {len(result.failures)} release package "
                "structural check(s) failed"
            )
            return 1
        if result.signature_state == "UNSIGNED":
            print(
                "RESULT: NOT-VERIFIED - release APK structure passed, but the APK "
                "is unsigned; formal release readiness is not claimed"
            )
            return 0
        print(
            "RESULT: PASS - this head's release APK structure and signature "
            "were verified"
        )
        return 0
    except GateError as exc:
        print(f"FAIL l14-release-gate: {exc}")
        print(f"RESULT: FAIL - {exc}")
        return 1


if __name__ == "__main__":
    sys.exit(main())
