#!/usr/bin/env python3
"""Independently verify a published Antimatter bootstrap archive.

This intentionally re-implements the checks instead of importing assemble.py:
it runs against the asset downloaded from the release URL and verifies
checksum, zip integrity, metadata consistency, required contents, AArch64
ELF headers, rewritten shebangs and absence of com.termux paths.
"""

from __future__ import annotations

import argparse
import hashlib
import posixpath
import re
import stat
import sys
import zipfile
from pathlib import Path

APP_PACKAGE = "me.shadow.antimatter"
DEFAULT_PREFIX = f"/data/data/{APP_PACKAGE}/files/usr"
ARCHIVE_NAME = "bootstrap-aarch64.zip"
METADATA_FILES = {"SYMLINKS.txt", "PERMISSIONS.txt"}
LEGACY_MARKER = b"com.termux"
LEGACY_MARKER_TEXT = "com.termux"
EM_AARCH64 = 183
ELF_MAGIC = b"\x7fELF"
ALLOWED_SYMLINK_ABS_PREFIXES = (DEFAULT_PREFIX + "/", "/system/")
REQUIRED_FILES = (
    "bin/bash",
    "bin/dash",
    "bin/git",
    "bin/curl",
    "bin/coreutils",
    "etc/tls/cert.pem",
    "share/LICENSES/GPL-3.0.txt",
)
REQUIRED_ELF_FILES = ("bin/bash", "bin/dash", "bin/git", "bin/curl", "bin/coreutils")
PERMISSIONS_RE = re.compile(r"^([0-7]{4}) (.+)$")


class VerifyError(Exception):
    pass


def validate_rel_path(path: str, what: str) -> None:
    if not path:
        raise VerifyError(f"{what}: empty path")
    if path.startswith("/") or path.endswith("/"):
        raise VerifyError(f"{what}: invalid path {path!r}")
    if "\x00" in path or "\n" in path:
        raise VerifyError(f"{what}: control character in path {path!r}")
    for part in path.split("/"):
        if part in ("", ".", ".."):
            raise VerifyError(f"{what}: unsafe path {path!r}")


def validate_symlink_target(path: str, target: str) -> None:
    if not target:
        raise VerifyError(f"symlink {path}: empty target")
    if "\n" in target or "\u2190" in target or "\x00" in target:
        raise VerifyError(f"symlink {path}: invalid target characters")
    if target.startswith("/"):
        if not target.startswith(ALLOWED_SYMLINK_ABS_PREFIXES):
            raise VerifyError(f"symlink {path}: absolute target outside allowed paths: {target!r}")
        return
    resolved = posixpath.normpath(posixpath.join(posixpath.dirname(path), target))
    if resolved == ".." or resolved.startswith("../"):
        raise VerifyError(f"symlink {path}: relative target escapes prefix: {target!r}")


def verify(zip_path: Path, sha_path: Path, expected_debs: list[str], prefix: str) -> dict:
    if not zip_path.is_file():
        raise VerifyError(f"archive not found: {zip_path}")
    if not sha_path.is_file():
        raise VerifyError(f"checksum file not found: {sha_path}")

    # 1. SHA-256 sidecar (sha256sum format: "<hex>  <filename>").
    sidecar_tokens = sha_path.read_text(encoding="utf-8").split()
    if len(sidecar_tokens) != 2:
        raise VerifyError(f"unexpected sha256 file format: {sha_path.read_text()!r}")
    expected_hex, sidecar_name = sidecar_tokens
    if not re.fullmatch(r"[0-9a-f]{64}", expected_hex):
        raise VerifyError(f"invalid sha256 digest: {expected_hex!r}")
    if sidecar_name != ARCHIVE_NAME:
        raise VerifyError(f"sha256 filename mismatch: {sidecar_name!r}")
    actual_hex = hashlib.sha256(zip_path.read_bytes()).hexdigest()
    if actual_hex != expected_hex:
        raise VerifyError(f"sha256 mismatch: expected {expected_hex}, got {actual_hex}")

    # 2. Zip structural integrity.
    try:
        zf = zipfile.ZipFile(zip_path, "r")
    except zipfile.BadZipFile as exc:
        raise VerifyError(f"invalid zip: {exc}") from exc
    with zf:
        bad = zf.testzip()
        if bad is not None:
            raise VerifyError(f"corrupt zip entry: {bad}")
        infos = zf.infolist()
        if len(infos) < 10:
            raise VerifyError(f"archive has suspiciously few entries: {len(infos)}")
        names = [info.filename for info in infos]
        if len(names) != len(set(names)):
            raise VerifyError("duplicate zip entries")
        for name in names:
            validate_rel_path(name, "zip entry")
        for info in infos:
            if info.is_dir():
                raise VerifyError(f"directory entry not expected in archive: {info.filename}")
            mode = info.external_attr >> 16
            file_type = stat.S_IFMT(mode)
            if file_type not in (0, stat.S_IFREG):
                raise VerifyError(
                    f"non-regular zip entry {info.filename}: type {file_type:o}"
                )
            if info.flag_bits & 0x1:
                raise VerifyError(f"encrypted zip entry: {info.filename}")
        for required in METADATA_FILES:
            if required not in names:
                raise VerifyError(f"missing metadata file: {required}")
        payload_names = [n for n in names if n not in METADATA_FILES]

        # 3. Permissions metadata consistency.
        permissions: dict[str, int] = {}
        perm_text = zf.read("PERMISSIONS.txt").decode("utf-8")
        for lineno, line in enumerate(perm_text.splitlines(), 1):
            match = PERMISSIONS_RE.match(line)
            if not match:
                raise VerifyError(f"PERMISSIONS.txt:{lineno}: malformed line")
            mode = int(match.group(1), 8)
            path = match.group(2)
            validate_rel_path(path, "PERMISSIONS.txt")
            if path in METADATA_FILES:
                raise VerifyError(f"PERMISSIONS.txt lists metadata file {path}")
            if path in permissions:
                raise VerifyError(f"PERMISSIONS.txt duplicates {path}")
            if mode & 0o7000:
                raise VerifyError(f"PERMISSIONS.txt: setuid/setgid/sticky mode on {path}")
            permissions[path] = mode
        if set(permissions) != set(payload_names):
            missing = sorted(set(payload_names) - set(permissions))[:10]
            extra = sorted(set(permissions) - set(payload_names))[:10]
            raise VerifyError(
                f"PERMISSIONS.txt does not match archive files (missing={missing}, extra={extra})"
            )
        for name in payload_names:
            zip_mode = (zf.getinfo(name).external_attr >> 16) & 0o7777
            if zip_mode != permissions[name]:
                raise VerifyError(
                    f"mode mismatch for {name}: zip={zip_mode:04o}, PERMISSIONS={permissions[name]:04o}"
                )

        # 4. Symlinks metadata consistency.
        symlinks: dict[str, str] = {}
        symlink_text = zf.read("SYMLINKS.txt").decode("utf-8")
        for lineno, line in enumerate(symlink_text.splitlines(), 1):
            if line.count("\u2190") != 1:
                raise VerifyError(f"SYMLINKS.txt:{lineno}: malformed line")
            target, path = line.split("\u2190", 1)
            validate_rel_path(path, "SYMLINKS.txt")
            if path in symlinks:
                raise VerifyError(f"SYMLINKS.txt duplicates {path}")
            if path in permissions:
                raise VerifyError(f"SYMLINKS.txt path conflicts with regular file: {path}")
            validate_symlink_target(path, target)
            symlinks[path] = target
        if not symlinks:
            raise VerifyError("SYMLINKS.txt is empty (expected at least bin/sh)")
        if "bin/sh" not in symlinks:
            raise VerifyError("missing required symlink bin/sh")
        if symlinks["bin/sh"] not in ("dash", f"{prefix}/bin/dash"):
            raise VerifyError(f"bin/sh points to unexpected target: {symlinks['bin/sh']!r}")
        all_paths = set(payload_names) | set(symlinks)
        for path in sorted(all_paths):
            parent = posixpath.dirname(path)
            while parent:
                if parent in permissions:
                    raise VerifyError(f"path {path} is nested under regular file {parent}")
                parent = posixpath.dirname(parent)

        # 5. Required contents.
        for name in REQUIRED_FILES:
            if name not in permissions:
                raise VerifyError(f"missing required file: {name}")
            data = zf.read(name)
            if not data:
                raise VerifyError(f"required file is empty: {name}")
        if "bin/ls" not in all_paths:
            raise VerifyError("missing required coreutils entry: bin/ls")
        cert_pem = zf.read("etc/tls/cert.pem")
        if b"-----BEGIN CERTIFICATE-----" not in cert_pem:
            raise VerifyError("etc/tls/cert.pem does not contain a PEM certificate")
        gpl_text = zf.read("share/LICENSES/GPL-3.0.txt")
        if b"GNU GENERAL PUBLIC LICENSE" not in gpl_text:
            raise VerifyError("share/LICENSES/GPL-3.0.txt is not the GPL text")
        for name in REQUIRED_ELF_FILES:
            if zf.read(name)[:4] != ELF_MAGIC:
                raise VerifyError(f"required executable is not an ELF: {name}")
            if not permissions[name] & 0o100:
                raise VerifyError(f"required executable is not owner-executable: {name}")

        # 6. Scan every payload entry: ELF architecture, shebangs, legacy paths.
        violations: list[str] = []
        elf_count = 0
        script_count = 0
        for name in sorted(all_paths):
            if LEGACY_MARKER_TEXT in name:
                violations.append(f"path contains {LEGACY_MARKER_TEXT!r}: {name}")
        for path, target in sorted(symlinks.items()):
            if LEGACY_MARKER_TEXT in target:
                violations.append(f"symlink {path} target contains {LEGACY_MARKER_TEXT!r}: {target}")
        for name in sorted(payload_names):
            data = zf.read(name)
            idx = data.find(LEGACY_MARKER)
            if idx != -1:
                start = max(0, idx - 32)
                snippet = data[start : idx + 48]
                safe = "".join(chr(b) if 32 <= b < 127 else "." for b in snippet)
                violations.append(
                    f"file {name} contains {LEGACY_MARKER_TEXT!r} at offset {idx} ({safe!r})"
                )
            if data[:4] == ELF_MAGIC:
                if len(data) < 64:
                    raise VerifyError(f"truncated ELF: {name}")
                if data[4] != 2:
                    raise VerifyError(f"ELF is not 64-bit: {name}")
                if data[5] != 1:
                    raise VerifyError(f"ELF is not little-endian: {name}")
                machine = int.from_bytes(data[18:20], "little")
                if machine != EM_AARCH64:
                    raise VerifyError(
                        f"ELF {name} has e_machine={machine}, expected EM_AARCH64 ({EM_AARCH64})"
                    )
                elf_count += 1
            elif data.startswith(b"#!"):
                header = data.split(b"\n", 1)[0].decode("utf-8", errors="replace")
                match = re.match(r"^#!\s*(\S+)", header)
                if not match:
                    raise VerifyError(f"malformed shebang in {name}: {header!r}")
                interpreter = match.group(1)
                if not (
                    interpreter.startswith(prefix + "/bin/")
                    or interpreter.startswith("/system/bin/")
                ):
                    raise VerifyError(
                        f"unrewritten shebang in {name}: {header!r} (prefix {prefix})"
                    )
                if not permissions[name] & 0o100:
                    raise VerifyError(f"script without owner-executable mode: {name}")
                script_count += 1
            elif name in REQUIRED_ELF_FILES:
                raise VerifyError(f"required executable has unexpected format: {name}")
            if permissions[name] & 0o7000:
                raise VerifyError(f"setuid/setgid/sticky mode on {name}")

        if violations:
            for line in violations[:200]:
                print(f"LEGACY_PATH_VIOLATION {line}", file=sys.stderr)
            if len(violations) > 200:
                print(f"... and {len(violations) - 200} more", file=sys.stderr)
            raise VerifyError(f"found {len(violations)} legacy {LEGACY_MARKER_TEXT!r} violations")
        if elf_count == 0:
            raise VerifyError("no ELF files found")
        if elf_count < len(REQUIRED_ELF_FILES):
            raise VerifyError(f"unexpectedly few ELF files: {elf_count}")
        if script_count == 0:
            raise VerifyError("no scripts with rewritten shebangs found")

        # 7. Cross-check core expected roots from the plan.
        required_roots = {"bash", "coreutils", "git", "ca-certificates", "curl", "dash", "termux-licenses"}
        if expected_debs and not required_roots.issubset(set(expected_debs)):
            missing = sorted(required_roots - set(expected_debs))
            raise VerifyError(f"expected deb list is missing required roots: {missing}")

        return {
            "sha256": actual_hex,
            "size": zip_path.stat().st_size,
            "payload_files": len(payload_names),
            "symlinks": len(symlinks),
            "elf_files": elf_count,
            "scripts": script_count,
            "expected_debs": len(expected_debs),
        }


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--zip", required=True)
    parser.add_argument("--sha256", required=True)
    parser.add_argument("--expected-debs", default="")
    parser.add_argument("--prefix", default=DEFAULT_PREFIX)
    args = parser.parse_args()
    try:
        summary = verify(
            zip_path=Path(args.zip),
            sha_path=Path(args.sha256),
            expected_debs=args.expected_debs.split(),
            prefix=args.prefix,
        )
    except VerifyError as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1
    print("bootstrap verification passed:")
    for key, value in summary.items():
        print(f"  {key}: {value}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
