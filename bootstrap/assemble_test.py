#!/usr/bin/env python3
"""Assemble the minimal x86_64 test-only bootstrap archive from built debs.

This archive is used only by instrumented emulator tests, which stage it
under the production prefix /data/data/me.shadow.antimatter/files/usr before
starting the real Rust PTY and real bash. It is not shipped in production APKs.

It uses the same deterministic zip layout as assemble.py (payload files plus
SYMLINKS.txt, PERMISSIONS.txt, DIRECTORIES.txt) but contains no APT/dpkg
metadata, and it validates x86_64 ELF payloads and rejects any legacy
com.termux path or byte.
"""

from __future__ import annotations

import argparse
import hashlib
import posixpath
import stat
import struct
import sys
import zipfile
from pathlib import Path

import assemble

APP_PACKAGE = "me.shadow.antimatter"
PREFIX = assemble.DEFAULT_PREFIX
TEST_ARCH = "x86_64"
ELF_MACHINE_X86_64 = 62
FIXED_ZIP_TIME = (1980, 1, 1, 0, 0, 0)
METADATA_FILES = assemble.METADATA_FILES
REQUIRED_FILES = (
    "bin/bash",
    "etc/profile",
    "etc/bash.bashrc",
    "share/bash-completion/bash_completion",
    "bin/cat",
    "bin/ls",
    "bin/readlink",
)
REQUIRED_DIRECTORIES = ("tmp", "etc", "bin")


class TestAssembleError(Exception):
    pass


def check_elf(data: bytes, rel: str, package: str) -> bool:
    if not data.startswith(b"\x7fELF"):
        return False
    if len(data) < 20:
        raise TestAssembleError(f"{package}: truncated ELF header in {rel}")
    ei_class = data[4]
    ei_data = data[5]
    if ei_class != 2 or ei_data != 1:
        raise TestAssembleError(
            f"{package}: {rel} is not a 64-bit little-endian ELF (class={ei_class}, data={ei_data})"
        )
    e_machine = struct.unpack_from("<H", data, 18)[0]
    if e_machine != ELF_MACHINE_X86_64:
        raise TestAssembleError(
            f"{package}: {rel} has ELF machine {e_machine}, expected {ELF_MACHINE_X86_64} (x86_64)"
        )
    return True


def assemble_test(
    debs_dir: Path,
    expected_debs: list[str],
    out_dir: Path,
    arch: str = TEST_ARCH,
    archive_name: str = "",
) -> dict:
    prefix = PREFIX
    prefix_parts = tuple(p for p in prefix.strip("/").split("/") if p)
    if not expected_debs:
        raise TestAssembleError("expected deb list is empty")
    if len(set(expected_debs)) != len(expected_debs):
        raise TestAssembleError("duplicate package in expected deb list")
    if not archive_name:
        archive_name = f"bootstrap-test-{arch}.zip"
    expected = set(expected_debs)

    deb_paths = sorted(debs_dir.glob("*.deb"))
    if not deb_paths:
        raise TestAssembleError(f"no .deb files found in {debs_dir}")

    selected: dict[str, tuple[assemble.DebInfo, Path, object]] = {}
    for deb_path in deb_paths:
        info, data_tar = assemble.read_deb(deb_path)
        if info.package not in expected:
            data_tar.close()
            continue
        if info.architecture not in (arch, "all"):
            data_tar.close()
            raise TestAssembleError(
                f"{deb_path.name}: package {info.package} has wrong architecture "
                f"{info.architecture!r}, expected {arch!r} or 'all'"
            )
        if info.package in selected:
            data_tar.close()
            raise TestAssembleError(f"duplicate deb for {info.package}")
        selected[info.package] = (info, deb_path, data_tar)

    missing = sorted(expected - set(selected))
    if missing:
        raise TestAssembleError(f"missing expected debs: {missing}")

    files: dict[str, assemble.FileEntry] = {}
    symlinks: dict[str, assemble.SymlinkEntry] = {}
    directories: set[str] = set()
    elf_count = 0

    for package in sorted(selected):
        info, deb_path, data_tar = selected[package]
        with data_tar:
            for member in data_tar.getmembers():
                parts = assemble.normalize_member_name(member.name, deb_path.name)
                if not parts:
                    continue
                if parts == prefix_parts or prefix_parts[: len(parts)] == parts:
                    if not member.isdir():
                        raise TestAssembleError(
                            f"{deb_path.name}: non-directory entry outside prefix: {member.name!r}"
                        )
                    continue
                if parts[: len(prefix_parts)] != prefix_parts:
                    if member.isdir():
                        continue
                    raise TestAssembleError(
                        f"{deb_path.name}: entry outside prefix {prefix!r}: {member.name!r}"
                    )
                rel_parts = parts[len(prefix_parts) :]
                if not rel_parts:
                    continue
                rel = "/".join(rel_parts)
                assemble.validate_relative_path(rel, f"{deb_path.name} payload")
                if rel in METADATA_FILES:
                    raise TestAssembleError(
                        f"{deb_path.name}: payload file collides with metadata: {rel}"
                    )
                if member.isdir():
                    directories.add(rel)
                    assemble.add_with_parents(directories, rel)
                    continue
                if member.islnk():
                    raise TestAssembleError(
                        f"{deb_path.name}: hardlink not supported: {member.name!r}"
                    )
                if member.issym():
                    if rel in files or rel in symlinks:
                        raise TestAssembleError(f"{deb_path.name}: duplicate entry for {rel}")
                    assemble.validate_symlink_target(rel, member.linkname, deb_path.name)
                    symlinks[rel] = assemble.SymlinkEntry(
                        target=member.linkname, package=package
                    )
                    assemble.add_with_parents(directories, rel)
                    continue
                if not member.isfile():
                    raise TestAssembleError(
                        f"{deb_path.name}: unsupported tar entry type for {member.name!r}"
                    )
                if rel in files or rel in symlinks:
                    raise TestAssembleError(f"{deb_path.name}: duplicate entry for {rel}")
                extracted = data_tar.extractfile(member)
                if extracted is None:
                    raise TestAssembleError(f"{deb_path.name}: cannot read {member.name!r}")
                data = extracted.read()
                mode = member.mode & 0o7777
                if mode & 0o7000:
                    raise TestAssembleError(
                        f"{deb_path.name}: refusing special mode {mode:04o} on {rel}"
                    )
                if check_elf(data, rel, package):
                    elf_count += 1
                files[rel] = assemble.FileEntry(data=data, mode=mode, package=package)
                assemble.add_with_parents(directories, rel)

    if not files:
        raise TestAssembleError("no files extracted from debs")

    # Provide /bin/sh -> bash for any test script whose shebang calls sh.
    if "bin/sh" not in files and "bin/sh" not in symlinks:
        if "bin/bash" not in files:
            raise TestAssembleError("bash package did not install bin/bash")
        symlinks["bin/sh"] = assemble.SymlinkEntry(target="bash", package="test-bootstrap")
        assemble.add_with_parents(directories, "bin/sh")

    for required in REQUIRED_FILES:
        # Packages such as coreutils ship applets as symlinks to one binary.
        if required not in files and required not in symlinks:
            raise TestAssembleError(f"test bootstrap is missing required file: {required}")
    for required in REQUIRED_DIRECTORIES:
        directories.add(required)
        assemble.add_with_parents(directories, required)
    # Ensure /bin/sh parent exists and all symlink parents are directories.
    for rel in list(symlinks):
        assemble.add_with_parents(directories, rel)

    profile = files["etc/profile"].data
    bashrc = files["etc/bash.bashrc"].data
    if PREFIX.encode() not in profile:
        raise TestAssembleError(f"etc/profile is not rewritten for {PREFIX}")
    if PREFIX.encode() not in bashrc:
        raise TestAssembleError(f"etc/bash.bashrc is not rewritten for {PREFIX}")
    if b"share/bash-completion/bash_completion" not in bashrc:
        raise TestAssembleError("etc/bash.bashrc does not source bash-completion")

    for d in sorted(directories):
        assemble.validate_relative_path(d, "directory")
        if d in files or d in symlinks:
            raise TestAssembleError(f"directory collides with file/symlink: {d}")
        parent = posixpath.dirname(d)
        while parent:
            if parent in files or parent in symlinks:
                raise TestAssembleError(f"directory {d} is nested under non-directory {parent}")
            parent = posixpath.dirname(parent)

    dangling: list[str] = []
    for path, entry in sorted(symlinks.items()):
        if entry.target.startswith("/"):
            if not (
                entry.target.startswith(PREFIX + "/")
                or entry.target.startswith("/system/")
            ):
                raise TestAssembleError(
                    f"symlink {path} points outside allowed paths: {entry.target!r}"
                )
            continue
        normalized = posixpath.normpath(
            posixpath.join(posixpath.dirname(path), entry.target)
        )
        if normalized == ".." or normalized.startswith("../"):
            raise TestAssembleError(f"symlink {path} escapes prefix: {entry.target!r}")
        if normalized not in files and normalized not in directories:
            dangling.append(f"{path} -> {entry.target}")

    violations = assemble.check_no_legacy_marker(files, symlinks, directories)
    if violations:
        for line in violations[:100]:
            print(f"LEGACY_PATH_VIOLATION {line}", file=sys.stderr)
        raise TestAssembleError(
            f"found {len(violations)} legacy {assemble.LEGACY_MARKER_TEXT!r} violation(s)"
        )

    permissions_text = "".join(
        f"{files[p].mode:04o} {p}\n" for p in sorted(files)
    )
    symlinks_text = "".join(
        f"{symlinks[p].target}\u2190{p}\n" for p in sorted(symlinks)
    )
    directories_text = "".join(f"{d}\n" for d in sorted(directories))

    entries: dict[str, tuple[bytes, int]] = {
        path: (entry.data, entry.mode) for path, entry in files.items()
    }
    entries["PERMISSIONS.txt"] = (permissions_text.encode("utf-8"), 0o600)
    entries["SYMLINKS.txt"] = (symlinks_text.encode("utf-8"), 0o600)
    entries["DIRECTORIES.txt"] = (directories_text.encode("utf-8"), 0o600)

    out_dir.mkdir(parents=True, exist_ok=True)
    zip_path = out_dir / archive_name
    tmp_zip = out_dir / (archive_name + ".tmp")
    with zipfile.ZipFile(
        tmp_zip, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=9
    ) as zf:
        for name in sorted(entries):
            data, mode = entries[name]
            info = zipfile.ZipInfo(filename=name, date_time=FIXED_ZIP_TIME)
            info.create_system = 3
            info.compress_type = zipfile.ZIP_DEFLATED
            info.external_attr = ((stat.S_IFREG | mode) & 0xFFFF) << 16
            zf.writestr(info, data, compress_type=zipfile.ZIP_DEFLATED, compresslevel=9)
    tmp_zip.replace(zip_path)
    digest = hashlib.sha256(zip_path.read_bytes()).hexdigest()
    sidecar = out_dir / (archive_name + ".sha256")
    sidecar.write_text(f"{digest}  {archive_name}\n", encoding="utf-8")

    return {
        "archive": str(zip_path),
        "size": zip_path.stat().st_size,
        "sha256": digest,
        "files": len(files),
        "symlinks": len(symlinks),
        "directories": len(directories),
        "elf_files": elf_count,
        "dangling_symlinks": len(dangling),
        "packages": sorted(selected),
        "dangling_symlink_samples": dangling[:20],
    }


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--debs-dir", required=True)
    parser.add_argument("--expected-debs", required=True, help="space-separated deb package names")
    parser.add_argument("--arch", default=TEST_ARCH)
    parser.add_argument("--out-dir", default="dist-test")
    parser.add_argument("--archive-name", default="")
    args = parser.parse_args()
    try:
        summary = assemble_test(
            Path(args.debs_dir),
            args.expected_debs.split(),
            Path(args.out_dir),
            arch=args.arch,
            archive_name=args.archive_name,
        )
    except (TestAssembleError, assemble.AssembleError) as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1
    print(f"archive: {summary['archive']}")
    print(f"size: {summary['size']} bytes")
    print(f"sha256: {summary['sha256']}")
    print(
        f"payload: {summary['files']} files, {summary['symlinks']} symlinks, "
        f"{summary['directories']} dirs, {summary['elf_files']} x86_64 ELF files"
    )
    print(f"packages ({len(summary['packages'])}): {' '.join(summary['packages'])}")
    if summary["dangling_symlinks"]:
        print(
            f"WARNING: {summary['dangling_symlinks']} optional dangling symlinks",
            file=sys.stderr,
        )
        for sample in summary["dangling_symlink_samples"]:
            print(f"  {sample}", file=sys.stderr)
    return 0


if __name__ == "__main__":
    sys.exit(main())
