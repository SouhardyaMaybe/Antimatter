#!/usr/bin/env python3
"""Assemble the Antimatter bootstrap archive from built .deb files.

Selects the expected packages from the build output, extracts their data
trees (all files must live under the me.shadow.antimatter prefix), rejects
unsafe entries, strips Termux keyring payloads, injects the Antimatter APT
source/keyring and dpkg database metadata, scans every path and file for the
legacy com.termux package path, and emits a deterministic zip plus a
sha256sum-style sidecar.

Archive layout (extends the Termux bootstrap conventions):
  <prefix-relative files...>
  SYMLINKS.txt     lines: "<target>\u2190<path>" (path relative to prefix)
  PERMISSIONS.txt  lines: "<4-digit octal> <path>" (regular files only)
  DIRECTORIES.txt  lines: "<path>" (prefix-relative directories, created 0700)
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
from dataclasses import dataclass, field
from pathlib import Path

APP_PACKAGE = "me.shadow.antimatter"
DEFAULT_PREFIX = f"/data/data/{APP_PACKAGE}/files/usr"
ARCH = "aarch64"
ARCHIVE_NAME = "bootstrap-aarch64.zip"
METADATA_FILES = ("SYMLINKS.txt", "PERMISSIONS.txt", "DIRECTORIES.txt")
LEGACY_MARKER = b"com.termux"
LEGACY_MARKER_TEXT = "com.termux"
FIXED_ZIP_TIME = (1980, 1, 1, 0, 0, 0)
ALLOWED_SYMLINK_ABS_PREFIXES = (DEFAULT_PREFIX + "/", "/system/")

APT_REPO_URL = "https://souhardyamaybe.github.io/Antimatter/apt"
APT_SOURCES_REL = "etc/apt/sources.list"
APT_KEYRING_REL = "etc/apt/trusted.gpg.d/antimatter-archive-keyring.gpg"
DEFAULT_APT_KEYRING = Path(__file__).resolve().parent / "apt" / "antimatter-archive-keyring.gpg"

# The upstream termux-keyring package only installs Termux repository keys and
# symlinks into the prefix. We keep the package in dpkg's database (apt
# depends on it) but never ship any Termux key material.
PRUNED_PAYLOAD_PACKAGES = {"termux-keyring"}
PRUNED_PATH_PREFIXES = ("share/termux-keyring/", "share/pacman/keyrings/")
# termux-auth's installed header retains upstream fallback defaults pointing
# at the Termux app data directory even though compiled binaries receive our
# prefix via CPPFLAGS. It is compile-time only, so omit it from the archive.
PRUNED_PACKAGE_FILES = {
    "termux-auth": {"include/termux-auth.h"},
}
CONTROL_METADATA_NAMES = {
    "preinst",
    "postinst",
    "prerm",
    "postrm",
    "config",
    "templates",
    "triggers",
    "shlibs",
    "symbols",
    "clilibs",
}

# Directories required at runtime even when no package ships a file in them
# (builder debs strip empty directories during termux_step_massage).
REQUIRED_DIRECTORIES = (
    "etc/alternatives",
    "etc/apt",
    "etc/apt/apt.conf.d",
    "etc/apt/preferences.d",
    "etc/apt/sources.list.d",
    "etc/apt/trusted.gpg.d",
    "etc/ssh",
    "etc/tls/certs",
    "tmp",
    "var/cache/apt",
    "var/cache/apt/archives",
    "var/cache/apt/archives/partial",
    "var/empty",
    "var/lib/apt",
    "var/lib/apt/lists",
    "var/lib/apt/lists/partial",
    "var/lib/apt/mirrors",
    "var/lib/apt/mirrors/partial",
    "var/lib/apt/periodic",
    "var/lib/dpkg",
    "var/lib/dpkg/alternatives",
    "var/lib/dpkg/info",
    "var/lib/dpkg/triggers",
    "var/lib/dpkg/updates",
    "var/log",
    "var/log/apt",
    "var/run",
)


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
    fields: dict[str, str] = field(default_factory=dict)
    control_files: dict[str, tuple[bytes, int]] = field(default_factory=dict)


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


def normalize_control_name(raw: str) -> str:
    name = raw
    while name.startswith("./"):
        name = name[2:]
    name = name.lstrip("/")
    if not name or "/" in name or name in (".", ".."):
        raise AssembleError(f"invalid control tar entry name: {raw!r}")
    return name


def read_deb(path: Path) -> tuple[DebInfo, tarfile.TarFile]:
    members = read_ar_members(path)
    for required in ("debian-binary",):
        if required not in members:
            raise AssembleError(f"{path.name}: missing {required}")
    control_key = next((k for k in members if k.startswith("control.tar")), None)
    data_key = next((k for k in members if k.startswith("data.tar")), None)
    if control_key is None or data_key is None:
        raise AssembleError(f"{path.name}: missing control.tar.* or data.tar.*")
    control_files: dict[str, tuple[bytes, int]] = {}
    with tarfile.open(fileobj=io.BytesIO(members[control_key]), mode="r:*") as ctrl_tar:
        for ctrl_member in ctrl_tar.getmembers():
            if ctrl_member.isdir():
                continue
            if not ctrl_member.isfile():
                raise AssembleError(
                    f"{path.name}: unsupported control tar entry {ctrl_member.name!r}"
                )
            ctrl_name = normalize_control_name(ctrl_member.name)
            extracted = ctrl_tar.extractfile(ctrl_member)
            if extracted is None:
                raise AssembleError(f"{path.name}: cannot read control entry {ctrl_name}")
            ctrl_mode = ctrl_member.mode & 0o7777
            if ctrl_mode & 0o7000:
                raise AssembleError(
                    f"{path.name}: refusing special mode {ctrl_mode:04o} on control/{ctrl_name}"
                )
            control_files[ctrl_name] = (extracted.read(), ctrl_mode)
    if "control" not in control_files:
        raise AssembleError(f"{path.name}: control file missing from control tar")
    fields = parse_control(control_files["control"][0].decode("utf-8", errors="replace"))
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
        fields=fields,
        control_files=control_files,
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


def add_with_parents(paths: set[str], rel_path: str) -> None:
    parent = posixpath.dirname(rel_path)
    while parent:
        paths.add(parent)
        parent = posixpath.dirname(parent)


def validate_relative_path(path: str, what: str) -> None:
    if not path or path.startswith("/") or path.endswith("/"):
        raise AssembleError(f"{what}: invalid path {path!r}")
    if "\n" in path or "\x00" in path:
        raise AssembleError(f"{what}: control character in path {path!r}")
    for part in path.split("/"):
        if part in ("", ".", ".."):
            raise AssembleError(f"{what}: unsafe path {path!r}")


def resolve_symlink_target(
    path: str,
    target: str,
    files: dict[str, FileEntry],
    symlinks: dict[str, SymlinkEntry],
    directories: set[str],
    prefix: str,
) -> tuple[str | None, list[str]]:
    """Resolve a symlink within the archive. Returns (final path or None for /system, chain)."""
    chain: list[str] = []
    if LEGACY_MARKER_TEXT in path:
        raise AssembleError(f"symlink path contains legacy marker: {path}")
    # Absolute symlinks under the app prefix or /system are permitted even
    # when their optional target (e.g. termux-services wrappers) is not
    # installed, so only their syntax is validated.
    if target.startswith("/"):
        if target.startswith("/system/"):
            return None, chain
        if not target.startswith(prefix + "/"):
            raise AssembleError(
                f"symlink {path} points outside allowed absolute paths: {target!r}"
            )
        normalized_abs = posixpath.normpath(target)
        if not normalized_abs.startswith(prefix + "/"):
            raise AssembleError(
                f"symlink {path} absolute target escapes prefix: {target!r}"
            )
        resolved = normalized_abs[len(prefix) + 1 :]
        if resolved in ("", "..") or resolved.startswith("../"):
            raise AssembleError(
                f"symlink {path} absolute target escapes prefix: {target!r}"
            )
        return resolved, chain

    # Relative symlinks must resolve to an existing payload entry. Walk path
    # components one at a time so intermediate symlinked directories (for
    # example lib/icu/current -> 79.1) are followed like the kernel would.
    parts = [part for part in posixpath.dirname(path).split("/") if part]
    pending = list(reversed(target.split("/")))
    seen_links: set[str] = set()

    def push_pending(target_text: str) -> None:
        pending.extend(reversed(target_text.split("/")))

    while pending:
        component = pending.pop()
        if component in ("", "."):
            continue
        if component == "..":
            if not parts:
                raise AssembleError(f"symlink {path} escapes prefix: {target!r}")
            parts.pop()
            continue
        candidate = "/".join(parts + [component])
        if LEGACY_MARKER_TEXT in candidate:
            raise AssembleError(f"symlink path contains legacy marker: {candidate}")
        if candidate in symlinks:
            if candidate in seen_links or len(seen_links) >= 40:
                raise AssembleError(
                    f"symlink {path} resolution loop involving {candidate}"
                )
            seen_links.add(candidate)
            chain.append(candidate)
            link_target = symlinks[candidate].target
            if link_target.startswith("/"):
                if link_target.startswith("/system/"):
                    return None, chain
                if not link_target.startswith(prefix + "/"):
                    raise AssembleError(
                        f"symlink {path} points outside allowed absolute paths: {link_target!r}"
                    )
                normalized_abs = posixpath.normpath(link_target)
                if not normalized_abs.startswith(prefix + "/"):
                    raise AssembleError(
                        f"symlink {path} absolute target escapes prefix: {link_target!r}"
                    )
                resolved_abs = normalized_abs[len(prefix) + 1 :]
                if (
                    resolved_abs in ("", "..")
                    or resolved_abs.startswith("../")
                    or LEGACY_MARKER_TEXT in resolved_abs
                ):
                    raise AssembleError(
                        f"symlink {path} absolute target escapes prefix: {link_target!r}"
                    )
                parts = []
                push_pending(resolved_abs)
            else:
                push_pending(link_target)
            continue
        if candidate in files:
            if any(part not in ("", ".") for part in pending):
                raise AssembleError(
                    f"symlink {path} target passes through file {candidate!r}: {target!r}"
                )
            return candidate, chain
        if candidate in directories:
            parts.append(component)
            continue
        raise AssembleError(
            f"symlink {path} is dangling: {target!r} (resolved {candidate!r} does not exist)"
        )
    resolved = "/".join(parts)
    if resolved in files or resolved in directories:
        return resolved, chain
    raise AssembleError(
        f"symlink {path} is dangling: {target!r} (resolved {resolved!r} does not exist)"
    )


def check_no_legacy_marker(
    entries: dict[str, FileEntry],
    symlinks: dict[str, SymlinkEntry],
    directories: set[str],
) -> list[str]:
    violations: list[str] = []
    for path in sorted(entries):
        entry = entries[path]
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
    for path in sorted(directories):
        if LEGACY_MARKER_TEXT in path:
            violations.append(f"directory path contains {LEGACY_MARKER_TEXT!r}: {path}")
    return violations


def format_control_fields(fields: dict[str, str]) -> str:
    lines = []
    for key, value in fields.items():
        # A value starting with "\n" is a pure continuation block (for
        # example dpkg status Conffiles); avoid a trailing space after ':'.
        if value.startswith("\n"):
            lines.append(f"{key}:{value}")
        else:
            lines.append(f"{key}: {value}")
    return "\n".join(lines)


def assemble(
    debs_dir: Path,
    prefix: str,
    expected_debs: list[str],
    out_dir: Path,
    apt_keyring: Path = DEFAULT_APT_KEYRING,
    apt_repo_url: str = APT_REPO_URL,
) -> dict:
    prefix_parts = tuple(p for p in prefix.strip("/").split("/") if p)
    if not prefix_parts or prefix != "/" + "/".join(prefix_parts):
        raise AssembleError(f"invalid prefix: {prefix!r}")
    if not expected_debs:
        raise AssembleError("expected deb list is empty")
    if len(set(expected_debs)) != len(expected_debs):
        raise AssembleError("duplicate package in expected deb list")
    expected = set(expected_debs)
    if not apt_keyring.is_file() or apt_keyring.stat().st_size == 0:
        raise AssembleError(f"missing or empty APT public keyring: {apt_keyring}")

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
    directories: set[str] = set()
    pkg_files: dict[str, set[str]] = {pkg: set() for pkg in selected}
    pkg_symlinks: dict[str, set[str]] = {pkg: set() for pkg in selected}
    pkg_dirs: dict[str, set[str]] = {pkg: set() for pkg in selected}
    per_package_counts: dict[str, tuple[int, int]] = {}
    pruned_entries: list[str] = []
    pruned_files: list[str] = []

    for package in sorted(selected):
        info, deb_path, data_tar = selected[package]
        prune_payload = package in PRUNED_PAYLOAD_PACKAGES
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
                validate_relative_path(rel, f"{deb_path.name} payload")
                if rel in METADATA_FILES:
                    raise AssembleError(
                        f"{deb_path.name}: payload file collides with archive metadata: {rel}"
                    )
                if prune_payload:
                    pruned_entries.append(f"{package}:{rel}")
                    continue
                if rel in PRUNED_PACKAGE_FILES.get(package, set()):
                    print(
                        f"WARNING: pruning legacy-default header ({package}): {rel}",
                        file=sys.stderr,
                    )
                    pruned_files.append(f"{package}:{rel}")
                    continue
                if rel.startswith(PRUNED_PATH_PREFIXES):
                    raise AssembleError(
                        f"{deb_path.name}: unexpected Termux keyring path outside termux-keyring: {rel}"
                    )
                if member.isdir():
                    directories.add(rel)
                    add_with_parents(directories, rel)
                    pkg_dirs[package].add(rel)
                    add_with_parents(pkg_dirs[package], rel)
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
                    pkg_symlinks[package].add(rel)
                    add_with_parents(pkg_dirs[package], rel)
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
                pkg_files[package].add(rel)
                add_with_parents(pkg_dirs[package], rel)
                file_count += 1
            per_package_counts[package] = (file_count, link_count)

    if not files:
        raise AssembleError("no files extracted from debs")

    # Reject packages with unexpected duplicate ownership across packages.
    for path, entry in files.items():
        if path in symlinks:
            raise AssembleError(f"path is both regular file and symlink: {path}")

    # Inject the Antimatter-only APT source list (replacing apt's upstream one).
    sources_line = (
        f"deb [signed-by={prefix}/{APT_KEYRING_REL}] "
        f"{apt_repo_url} stable main\n"
    )
    sources_bytes = sources_line.encode("utf-8")
    if APT_SOURCES_REL in files:
        old = files[APT_SOURCES_REL]
        files[APT_SOURCES_REL] = FileEntry(data=sources_bytes, mode=old.mode, package=old.package)
    elif APT_SOURCES_REL in symlinks:
        old_link = symlinks.pop(APT_SOURCES_REL)
        pkg_symlinks[old_link.package].discard(APT_SOURCES_REL)
        if "apt" not in selected:
            raise AssembleError("apt package missing; cannot inject sources.list")
        files[APT_SOURCES_REL] = FileEntry(data=sources_bytes, mode=0o600, package="apt")
        pkg_files["apt"].add(APT_SOURCES_REL)
        add_with_parents(pkg_dirs["apt"], APT_SOURCES_REL)
    else:
        if "apt" not in selected:
            raise AssembleError("apt package missing; cannot inject sources.list")
        files[APT_SOURCES_REL] = FileEntry(data=sources_bytes, mode=0o600, package="apt")
        pkg_files["apt"].add(APT_SOURCES_REL)
        add_with_parents(pkg_dirs["apt"], APT_SOURCES_REL)

    # Ship only Antimatter's public APT keyring.
    if APT_KEYRING_REL in files or APT_KEYRING_REL in symlinks:
        raise AssembleError(f"payload collides with injected APT keyring: {APT_KEYRING_REL}")
    keyring_bytes = apt_keyring.read_bytes()
    files[APT_KEYRING_REL] = FileEntry(
        data=keyring_bytes,
        mode=0o644,
        package="antimatter-archive-keyring",
    )
    add_with_parents(directories, APT_KEYRING_REL)

    # Upstream tcl ships a few man-page symlinks pointing at Thread.3.gz even
    # though the real page is Tcl_Thread.3.gz. Drop non-resolving man-page
    # symlinks (documentation only) so every relative symlink in the archive
    # resolves; unexpected dangling runtime symlinks still fail the check.
    prune_dirs = set(directories)
    for pkg in selected:
        prune_dirs.update(pkg_dirs[pkg])
    for rel_dir in REQUIRED_DIRECTORIES:
        prune_dirs.add(rel_dir)
    for rel_dir in list(prune_dirs):
        add_with_parents(prune_dirs, rel_dir)
    pruned_manpage_symlinks: list[str] = []
    changed = True
    while changed:
        changed = False
        for path in sorted(symlinks):
            entry = symlinks[path]
            if entry.target.startswith("/") or not path.startswith("share/man/"):
                continue
            try:
                resolve_symlink_target(
                    path, entry.target, files, symlinks, prune_dirs, prefix
                )
            except AssembleError as exc:
                print(
                    f"WARNING: pruning dangling manpage symlink ({entry.package}): "
                    f"{path} -> {entry.target!r}: {exc}",
                    file=sys.stderr,
                )
                del symlinks[path]
                pkg_symlinks[entry.package].discard(path)
                pruned_manpage_symlinks.append(path)
                changed = True

    # Build dpkg status and info metadata for all selected packages.
    status_stanzas: list[str] = []
    info_entries: dict[str, tuple[bytes, int]] = {}
    for package in sorted(selected):
        info, deb_path, _ = selected[package]
        fields = dict(info.fields)
        fields.pop("Status", None)
        if "Package" not in fields:
            raise AssembleError(f"{deb_path.name}: control missing Package")
        status_fields = dict(fields)
        status_fields["Status"] = "install ok installed"
        if "conffiles" in info.control_files:
            conffile_bytes, _ = info.control_files["conffiles"]
            conffile_lines = []
            for raw in conffile_bytes.decode("utf-8").splitlines():
                path = raw.strip()
                if not path:
                    continue
                if not path.startswith(prefix + "/"):
                    raise AssembleError(
                        f"{deb_path.name}: conffile outside prefix: {path!r}"
                    )
                rel = path[len(prefix) + 1 :]
                entry = files.get(rel)
                if entry is None:
                    raise AssembleError(
                        f"{deb_path.name}: conffile is not a regular payload file: {path!r}"
                    )
                conffile_lines.append(f" {path} {hashlib.md5(entry.data).hexdigest()}")
            if conffile_lines:
                status_fields["Conffiles"] = "\n" + "\n".join(conffile_lines)
        status_stanzas.append(format_control_fields(status_fields))

        # dpkg file list: shared leading directories plus package entries.
        pkg_dirs[package].update(
            parent
            for rel in (pkg_files[package] | pkg_symlinks[package])
            for parent in _parent_dirs(rel)
        )
        listed: set[str] = {
            "/.",
            "/data/",
            "/data/data/",
            f"/data/data/{APP_PACKAGE}/",
            f"/data/data/{APP_PACKAGE}/files/",
            f"{prefix}/",
        }
        for rel_dir in pkg_dirs[package]:
            validate_relative_path(rel_dir, f"{package} directory")
            listed.add(f"{prefix}/{rel_dir}/")
        for rel_file in pkg_files[package] | pkg_symlinks[package]:
            listed.add(f"{prefix}/{rel_file}")
        list_text = "".join(line + "\n" for line in sorted(listed))
        info_entries[f"var/lib/dpkg/info/{package}.list"] = (list_text.encode("utf-8"), 0o644)

        md5_lines = []
        for rel_file in sorted(pkg_files[package]):
            data = files[rel_file].data
            md5 = hashlib.md5(data).hexdigest()
            root_relative = f"{prefix}/{rel_file}".lstrip("/")
            md5_lines.append(f"{md5}  {root_relative}\n")
        info_entries[f"var/lib/dpkg/info/{package}.md5sums"] = (
            "".join(md5_lines).encode("utf-8"),
            0o644,
        )

        if "conffiles" in info.control_files:
            conffiles_bytes, _mode = info.control_files["conffiles"]
            info_entries[f"var/lib/dpkg/info/{package}.conffiles"] = (
                conffiles_bytes,
                0o644,
            )
        for ctrl_name, (ctrl_data, ctrl_mode) in info.control_files.items():
            if ctrl_name in ("control", "conffiles", "md5sums"):
                continue
            if ctrl_name not in CONTROL_METADATA_NAMES:
                raise AssembleError(
                    f"{deb_path.name}: unsupported control metadata file {ctrl_name!r}"
                )
            info_entries[f"var/lib/dpkg/info/{package}.{ctrl_name}"] = (ctrl_data, ctrl_mode)

    status_text = "\n\n".join(status_stanzas) + "\n\n"
    injected_entries: dict[str, FileEntry] = {
        "var/lib/dpkg/status": FileEntry(status_text.encode("utf-8"), 0o644, "dpkg-metadata"),
        "var/lib/dpkg/available": FileEntry(b"", 0o644, "dpkg-metadata"),
    }
    for path, (data, mode) in info_entries.items():
        injected_entries[path] = FileEntry(data, mode, "dpkg-metadata")
    for path, entry in injected_entries.items():
        if path in files or path in symlinks:
            raise AssembleError(f"injected metadata collides with archive entry: {path}")
        files[path] = entry

    for pkg in selected:
        for rel_dir in pkg_dirs[pkg]:
            directories.add(rel_dir)
            add_with_parents(directories, rel_dir)
    for rel_dir in REQUIRED_DIRECTORIES:
        directories.add(rel_dir)
        add_with_parents(directories, rel_dir)
    for d in sorted(directories):
        validate_relative_path(d, "directory")
        if d in files or d in symlinks:
            raise AssembleError(f"directory collides with file/symlink: {d}")
        parent = posixpath.dirname(d)
        while parent:
            if parent in files or parent in symlinks:
                raise AssembleError(f"directory {d} is nested under non-directory {parent}")
            parent = posixpath.dirname(parent)

    for path, target in sorted(symlinks.items()):
        _, _ = resolve_symlink_target(
            path,
            target.target,
            files,
            symlinks,
            directories,
            prefix,
        )

    violations = check_no_legacy_marker(files, symlinks, directories)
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
    directories_text = "".join(f"{path}\n" for path in sorted(directories))

    entries: dict[str, tuple[bytes, int]] = {
        path: (entry.data, entry.mode) for path, entry in files.items()
    }
    entries["PERMISSIONS.txt"] = (permissions_text.encode("utf-8"), 0o600)
    entries["SYMLINKS.txt"] = (symlinks_text.encode("utf-8"), 0o600)
    entries["DIRECTORIES.txt"] = (directories_text.encode("utf-8"), 0o600)
    for required in METADATA_FILES:
        if required in files or required in symlinks:
            raise AssembleError(f"archive metadata path collides with payload: {required}")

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
        "files": len([p for p in files if p not in injected_entries]),
        "injected_metadata_files": len(injected_entries),
        "symlinks": len(symlinks),
        "directories": len(directories),
        "dpkg_status_packages": len(selected),
        "pruned_termux_keyring_entries": len(pruned_entries),
        "pruned_legacy_default_headers": len(pruned_files),
        "pruned_dangling_manpage_symlinks": len(pruned_manpage_symlinks),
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


def _parent_dirs(rel_path: str) -> list[str]:
    parents: list[str] = []
    parent = posixpath.dirname(rel_path)
    while parent:
        parents.append(parent)
        parent = posixpath.dirname(parent)
    return parents


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--debs-dir", required=True)
    parser.add_argument("--prefix", default=DEFAULT_PREFIX)
    parser.add_argument("--expected-debs", required=True, help="space-separated deb package names")
    parser.add_argument("--apt-keyring", default=str(DEFAULT_APT_KEYRING))
    parser.add_argument("--apt-repo-url", default=APT_REPO_URL)
    parser.add_argument("--out-dir", default="dist")
    args = parser.parse_args()

    expected = args.expected_debs.split()
    try:
        summary = assemble(
            debs_dir=Path(args.debs_dir),
            prefix=args.prefix,
            expected_debs=expected,
            out_dir=Path(args.out_dir),
            apt_keyring=Path(args.apt_keyring),
            apt_repo_url=args.apt_repo_url,
        )
    except AssembleError as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1

    print(f"archive: {summary['archive']} ({summary['size']} bytes)")
    print(f"sha256: {summary['sha256']}")
    print(
        f"regular files: {summary['files']}, injected metadata files: "
        f"{summary['injected_metadata_files']}, symlinks: {summary['symlinks']}, "
        f"directories: {summary['directories']}"
    )
    print(f"dpkg status packages: {summary['dpkg_status_packages']}")
    print(f"pruned Termux keyring payload entries: {summary['pruned_termux_keyring_entries']}")
    for pkg, meta in summary["packages"].items():
        print(
            f"  {pkg} {meta['version']} ({meta['architecture']}): "
            f"{meta['files']} files, {meta['symlinks']} symlinks"
        )
    if summary["ignored_debs"]:
        print("ignored debs (subpackages outside bootstrap closure):")
        for deb in summary["ignored_debs"]:
            print(f"  {deb.package} {deb.version} ({deb.architecture}) [{deb.filename}]")
    return 0


if __name__ == "__main__":
    sys.exit(main())
