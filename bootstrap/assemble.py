#!/usr/bin/env python3
"""Assemble the Antimatter minimal bootstrap archive from built .deb files.

Selects the expected packages from the build output, extracts their data
trees (all files must live under the me.shadow.antimatter prefix), rejects
unsafe entries, scans every path and file for the legacy com.termux package
path, and emits a deterministic zip plus a sha256sum-style sidecar.

Archive layout (matches the Termux bootstrap conventions):
  <prefix-relative files...>
  SYMLINKS.txt     lines: "<target>\u2190<path>" (path relative to prefix)
  PERMISSIONS.txt  lines: "<4-digit octal> <path>" (regular files only)
"""

from __future__ import annotations

import argparse
import hashlib
import io
import posixpath
import re
import stat
import sys
import tarfile
import zipfile
from dataclasses import dataclass
from pathlib import Path

APP_PACKAGE = "me.shadow.antimatter"
DEFAULT_PREFIX = f"/data/data/{APP_PACKAGE}/files/usr"
ARCH = "aarch64"
ARCHIVE_NAME = "bootstrap-aarch64.zip"
METADATA_FILES = ("SYMLINKS.txt", "PERMISSIONS.txt")
LEGACY_MARKER = b"com.termux"
LEGACY_MARKER_TEXT = "com.termux"
FIXED_ZIP_TIME = (1980, 1, 1, 0, 0, 0)
ALLOWED_SYMLINK_ABS_PREFIXES = (DEFAULT_PREFIX + "/", "/system/")


class AssembleError(Exception):
    pass


@dataclass
class FileEntry:
    data: bytes
    mode: int
    package: str


@dataclass
class SymlinkEntry:
    target: str
    package: str


@dataclass
class DebInfo:
    filename: str
    package: str
    version: str
    architecture: str


def read_ar_members(path: Path) -> dict[str, bytes]:
    data = path.read_bytes()
    if not data.startswith(b"!<arch>\n"):
        raise AssembleError(f"{path.name}: not an ar archive")
    offset = 8
    members: dict[str, bytes] = {}
    while offset < len(data):
        header = data[offset : offset + 60]
        if len(header) < 60:
            raise AssembleError(f"{path.name}: truncated ar header at offset {offset}")
        raw_name = header[:16].decode("ascii", errors="replace").strip()
        size_field = header[48:58].decode("ascii", errors="replace").strip()
        if not size_field.isdigit():
            raise AssembleError(f"{path.name}: invalid ar member size {size_field!r}")
        size = int(size_field)
        offset += 60
        body = data[offset : offset + size]
        if len(body) != size:
            raise AssembleError(f"{path.name}: truncated ar member {raw_name!r}")
        offset += size + (size & 1)
        if raw_name.startswith("#1/"):
            name_len = int(raw_name[3:])
            name = body[:name_len].decode("utf-8").rstrip("\0")
            body = body[name_len:]
        else:
            name = raw_name.rstrip("/")
        if not name:
            raise AssembleError(f"{path.name}: empty ar member name")
        members[name] = body
    if not members:
        raise AssembleError(f"{path.name}: empty ar archive")
    return members


def parse_control(text: str) -> dict[str, str]:
    fields: dict[str, str] = {}
    current: str | None = None
    for line in text.splitlines():
        if line.startswith((" ", "\t")) and current is not None:
            fields[current] += "\n" + line
        elif ":" in line:
            key, value = line.split(":", 1)
            current = key.strip()
            fields[current] = value.strip()
    return fields


def read_deb(path: Path) -> tuple[DebInfo, tarfile.TarFile]:
    members = read_ar_members(path)
    for required in ("debian-binary",):
        if required not in members:
            raise AssembleError(f"{path.name}: missing {required}")
    control_key = next((k for k in members if k.startswith("control.tar")), None)
    data_key = next((k for k in members if k.startswith("data.tar")), None)
    if control_key is None or data_key is None:
        raise AssembleError(f"{path.name}: missing control.tar.* or data.tar.*")
    with tarfile.open(fileobj=io.BytesIO(members[control_key]), mode="r:*") as ctrl_tar:
        names = ctrl_tar.getnames()
        control_name = "./control" if "./control" in names else "control"
        if control_name not in names:
            raise AssembleError(f"{path.name}: control file missing from control tar")
        ctrl_file = ctrl_tar.extractfile(control_name)
        if ctrl_file is None:
            raise AssembleError(f"{path.name}: cannot read control file")
        fields = parse_control(ctrl_file.read().decode("utf-8", errors="replace"))
    package = fields.get("Package")
    version = fields.get("Version")
    architecture = fields.get("Architecture")
    if not package or not version or not architecture:
        raise AssembleError(f"{path.name}: incomplete control fields {fields}")
    info = DebInfo(
        filename=path.name,
        package=package,
        version=version,
        architecture=architecture,
    )
    return info, tarfile.open(fileobj=io.BytesIO(members[data_key]), mode="r:*")


def normalize_member_name(raw: str, deb: str) -> tuple[str, ...]:
    if "\x00" in raw:
        raise AssembleError(f"{deb}: NUL byte in tar entry name")
    name = raw
    while name.startswith("./"):
        name = name[2:]
    name = name.rstrip("/")
    if not name or name == ".":
        return ()
    if name.startswith("/"):
        raise AssembleError(f"{deb}: absolute path in data tar: {raw!r}")
    parts = tuple(name.split("/"))
    for part in parts:
        if part in ("", ".", ".."):
            raise AssembleError(f"{deb}: unsafe path in data tar: {raw!r}")
    return parts


def validate_symlink_target(rel_path: str, target: str, deb: str) -> None:
    if not target:
        raise AssembleError(f"{deb}: empty symlink target for {rel_path}")
    if "\n" in target or "\u2190" in target or "\x00" in target:
        raise AssembleError(f"{deb}: invalid characters in symlink target for {rel_path}")
    if target.startswith("/"):
        if not target.startswith(ALLOWED_SYMLINK_ABS_PREFIXES):
            raise AssembleError(
                f"{deb}: symlink {rel_path} points outside allowed absolute paths: {target!r}"
            )
        if LEGACY_MARKER_TEXT in target:
            return  # reported by the legacy scan with full context
        return
    normalized = posixpath.normpath(posixpath.join(posixpath.dirname(rel_path), target))
    if normalized == ".." or normalized.startswith("../"):
        raise AssembleError(f"{deb}: symlink {rel_path} escapes prefix: {target!r}")


def check_no_legacy_marker(
    files: dict[str, FileEntry], symlinks: dict[str, SymlinkEntry]
) -> list[str]:
    violations: list[str] = []
    for path in sorted(files):
        entry = files[path]
        if LEGACY_MARKER_TEXT in path:
            violations.append(f"{entry.package}: path contains {LEGACY_MARKER_TEXT!r}: {path}")
        idx = entry.data.find(LEGACY_MARKER)
        if idx != -1:
            start = max(0, idx - 32)
            snippet = entry.data[start : idx + 48]
            safe = "".join(chr(b) if 32 <= b < 127 else "." for b in snippet)
            violations.append(
                f"{entry.package}: file {path} contains {LEGACY_MARKER_TEXT!r} "
                f"at offset {idx} ({safe!r})"
            )
    for path in sorted(symlinks):
        entry = symlinks[path]
        if LEGACY_MARKER_TEXT in path:
            violations.append(f"{entry.package}: symlink path contains {LEGACY_MARKER_TEXT!r}: {path}")
        if LEGACY_MARKER_TEXT in entry.target:
            violations.append(
                f"{entry.package}: symlink {path} target contains {LEGACY_MARKER_TEXT!r}: {entry.target}"
            )
    return violations


def assemble(debs_dir: Path, prefix: str, expected_debs: list[str], out_dir: Path) -> dict:
    prefix_parts = tuple(p for p in prefix.strip("/").split("/") if p)
    if not prefix_parts or prefix != "/" + "/".join(prefix_parts):
        raise AssembleError(f"invalid prefix: {prefix!r}")
    if not expected_debs:
        raise AssembleError("expected deb list is empty")
    if len(set(expected_debs)) != len(expected_debs):
        raise AssembleError("duplicate package in expected deb list")
    expected = set(expected_debs)

    deb_paths = sorted(debs_dir.glob("*.deb"))
    if not deb_paths:
        raise AssembleError(f"no .deb files found in {debs_dir}")

    selected: dict[str, tuple[DebInfo, Path, tarfile.TarFile]] = {}
    ignored: list[DebInfo] = []
    for deb_path in deb_paths:
        info, data_tar = read_deb(deb_path)
        if info.package not in expected:
            data_tar.close()
            ignored.append(info)
            continue
        if info.architecture not in (ARCH, "all"):
            data_tar.close()
            raise AssembleError(
                f"{deb_path.name}: package {info.package} has wrong architecture {info.architecture!r}"
            )
        if info.package in selected:
            data_tar.close()
            raise AssembleError(
                f"duplicate deb for {info.package}: {selected[info.package][1].name} and {deb_path.name}"
            )
        selected[info.package] = (info, deb_path, data_tar)

    missing = sorted(expected - set(selected))
    if missing:
        extra = sorted(set(selected) - expected)
        raise AssembleError(
            f"missing expected debs: {missing}"
            + (f"; unexpected selected: {extra}" if extra else "")
        )

    files: dict[str, FileEntry] = {}
    symlinks: dict[str, SymlinkEntry] = {}
    per_package_counts: dict[str, tuple[int, int]] = {}

    for package in sorted(selected):
        info, deb_path, data_tar = selected[package]
        with data_tar:
            file_count = 0
            link_count = 0
            for member in data_tar.getmembers():
                parts = normalize_member_name(member.name, deb_path.name)
                if not parts:
                    continue
                if parts == prefix_parts or prefix_parts[: len(parts)] == parts:
                    if not member.isdir():
                        raise AssembleError(
                            f"{deb_path.name}: non-directory entry outside prefix: {member.name!r}"
                        )
                    continue
                if parts[: len(prefix_parts)] != prefix_parts:
                    if member.isdir():
                        continue
                    raise AssembleError(
                        f"{deb_path.name}: entry outside prefix {prefix!r}: {member.name!r}"
                    )
                rel_parts = parts[len(prefix_parts) :]
                if not rel_parts:
                    continue
                rel = "/".join(rel_parts)
                if rel in METADATA_FILES:
                    raise AssembleError(
                        f"{deb_path.name}: payload file collides with archive metadata: {rel}"
                    )
                if member.isdir():
                    continue
                if member.islnk():
                    raise AssembleError(
                        f"{deb_path.name}: hardlink not supported: {member.name!r} -> {member.linkname!r}"
                    )
                if member.issym():
                    if rel in files or rel in symlinks:
                        raise AssembleError(f"{deb_path.name}: duplicate entry for {rel}")
                    validate_symlink_target(rel, member.linkname, deb_path.name)
                    symlinks[rel] = SymlinkEntry(target=member.linkname, package=package)
                    link_count += 1
                    continue
                if not member.isfile():
                    raise AssembleError(
                        f"{deb_path.name}: unsupported tar entry type for {member.name!r}"
                    )
                if rel in files or rel in symlinks:
                    raise AssembleError(f"{deb_path.name}: duplicate entry for {rel}")
                extracted = data_tar.extractfile(member)
                if extracted is None:
                    raise AssembleError(f"{deb_path.name}: cannot read {member.name!r}")
                data = extracted.read()
                mode = member.mode & 0o7777
                if mode & 0o7000:
                    raise AssembleError(
                        f"{deb_path.name}: refusing setuid/setgid/sticky mode {mode:04o} on {rel}"
                    )
                files[rel] = FileEntry(data=data, mode=mode, package=package)
                file_count += 1
            per_package_counts[package] = (file_count, link_count)

    if not files:
        raise AssembleError("no files extracted from debs")

    violations = check_no_legacy_marker(files, symlinks)
    if violations:
        for line in violations[:200]:
            print(f"LEGACY_PATH_VIOLATION {line}", file=sys.stderr)
        if len(violations) > 200:
            print(f"... and {len(violations) - 200} more violations", file=sys.stderr)
        raise AssembleError(
            f"found {len(violations)} legacy {LEGACY_MARKER_TEXT!r} path violation(s)"
        )

    permissions_text = "".join(
        f"{files[path].mode:04o} {path}\n" for path in sorted(files)
    )
    symlinks_text = "".join(
        f"{symlinks[path].target}\u2190{path}\n" for path in sorted(symlinks)
    )

    entries: dict[str, tuple[bytes, int]] = {
        path: (files[path].data, files[path].mode) for path in files
    }
    entries["PERMISSIONS.txt"] = (permissions_text.encode("utf-8"), 0o600)
    entries["SYMLINKS.txt"] = (symlinks_text.encode("utf-8"), 0o600)

    out_dir.mkdir(parents=True, exist_ok=True)
    zip_path = out_dir / ARCHIVE_NAME
    tmp_zip = out_dir / (ARCHIVE_NAME + ".tmp")
    with zipfile.ZipFile(
        tmp_zip, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=9
    ) as zf:
        for name in sorted(entries):
            data, mode = entries[name]
            info = zipfile.ZipInfo(filename=name, date_time=FIXED_ZIP_TIME)
            info.create_system = 3  # unix
            info.compress_type = zipfile.ZIP_DEFLATED
            info.external_attr = ((stat.S_IFREG | mode) & 0xFFFF) << 16
            zf.writestr(info, data, compress_type=zipfile.ZIP_DEFLATED, compresslevel=9)
    tmp_zip.replace(zip_path)

    digest = hashlib.sha256(zip_path.read_bytes()).hexdigest()
    sidecar = out_dir / (ARCHIVE_NAME + ".sha256")
    sidecar.write_text(f"{digest}  {ARCHIVE_NAME}\n", encoding="utf-8")

    return {
        "archive": str(zip_path),
        "size": zip_path.stat().st_size,
        "sha256": digest,
        "files": len(files),
        "symlinks": len(symlinks),
        "packages": {
            pkg: {
                "version": selected[pkg][0].version,
                "architecture": selected[pkg][0].architecture,
                "deb": selected[pkg][0].filename,
                "files": per_package_counts[pkg][0],
                "symlinks": per_package_counts[pkg][1],
            }
            for pkg in sorted(selected)
        },
        "ignored_debs": sorted(ignored, key=lambda d: d.package),
    }


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--debs-dir", required=True)
    parser.add_argument("--prefix", default=DEFAULT_PREFIX)
    parser.add_argument("--expected-debs", required=True, help="space-separated deb package names")
    parser.add_argument("--out-dir", default="dist")
    args = parser.parse_args()

    expected = args.expected_debs.split()
    try:
        summary = assemble(
            debs_dir=Path(args.debs_dir),
            prefix=args.prefix,
            expected_debs=expected,
            out_dir=Path(args.out_dir),
        )
    except AssembleError as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1

    print(f"archive: {summary['archive']} ({summary['size']} bytes)")
    print(f"sha256: {summary['sha256']}")
    print(f"regular files: {summary['files']}, symlinks: {summary['symlinks']}")
    for pkg, meta in summary["packages"].items():
        print(
            f"  {pkg} {meta['version']} ({meta['architecture']}): "
            f"{meta['files']} files, {meta['symlinks']} symlinks"
        )
    if summary["ignored_debs"]:
        print("ignored debs (subpackages outside minimal bootstrap):")
        for deb in summary["ignored_debs"]:
            print(f"  {deb.package} {deb.version} ({deb.architecture}) [{deb.filename}]")
    return 0


if __name__ == "__main__":
    sys.exit(main())
