#!/usr/bin/env python3
"""Independently verify a published Antimatter bootstrap archive.

This intentionally re-implements the checks instead of importing assemble.py:
it runs against the asset downloaded from the release URL and verifies
checksum, zip integrity, metadata consistency, required contents, directories
and non-dangling relative symlinks, dpkg/apt configuration, AArch64 ELF
headers, rewritten shebangs and absence of com.termux paths anywhere.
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
METADATA_FILES = {"SYMLINKS.txt", "PERMISSIONS.txt", "DIRECTORIES.txt"}
LEGACY_MARKER = b"com.termux"
LEGACY_MARKER_TEXT = "com.termux"
EM_AARCH64 = 183
ELF_MAGIC = b"\x7fELF"
ALLOWED_SYMLINK_ABS_PREFIXES = (DEFAULT_PREFIX + "/", "/system/")
DEFAULT_APT_KEYRING = Path(__file__).resolve().parent / "apt" / "antimatter-archive-keyring.gpg"
APT_REPO_URL = "https://souhardyamaybe.github.io/Antimatter/apt"
APT_KEYRING_REL = "etc/apt/trusted.gpg.d/antimatter-archive-keyring.gpg"
APT_SOURCES_REL = "etc/apt/sources.list"
PERMISSIONS_RE = re.compile(r"^([0-7]{4}) (.+)$")
REQUIRED_FILES = (
    "bin/bash",
    "bin/dash",
    "bin/git",
    "bin/curl",
    "bin/coreutils",
    "bin/node",
    "bin/python",
    "bin/python3",
    "bin/ssh",
    "bin/rg",
    "bin/make",
    "bin/tar",
    "bin/unzip",
    "bin/grep",
    "bin/sed",
    "bin/gawk",
    "bin/find",
    "bin/apt",
    "bin/apt-get",
    "bin/dpkg",
    "bin/dpkg-deb",
    "etc/profile",
    "etc/bash.bashrc",
    "etc/profile.d/bash_completion.sh",
    "etc/tls/cert.pem",
    "share/bash-completion/bash_completion",
    "share/LICENSES/GPL-3.0.txt",
    APT_SOURCES_REL,
    APT_KEYRING_REL,
    "var/lib/dpkg/status",
    "var/lib/dpkg/available",
    "var/lib/dpkg/info/apt.list",
    "var/lib/dpkg/info/dpkg.list",
)
REQUIRED_TOOLS = (
    "bin/bash",
    "bin/coreutils",
    "bin/curl",
    "bin/dash",
    "bin/git",
    "bin/node",
    "bin/python",
    "bin/python3",
    "bin/ssh",
    "bin/rg",
    "bin/make",
    "bin/tar",
    "bin/unzip",
    "bin/grep",
    "bin/sed",
    "bin/gawk",
    "bin/find",
    "bin/apt",
    "bin/apt-get",
    "bin/dpkg",
    "bin/dpkg-deb",
)
REQUIRED_ELF_TOOLS = (
    "bin/bash",
    "bin/dash",
    "bin/git",
    "bin/curl",
    "bin/coreutils",
    "bin/node",
    "bin/python",
    "bin/python3",
    "bin/ssh",
    "bin/rg",
    "bin/make",
    "bin/tar",
    "bin/unzip",
    "bin/grep",
    "bin/sed",
    "bin/gawk",
    "bin/find",
    "bin/apt",
    "bin/apt-get",
    "bin/dpkg",
    "bin/dpkg-deb",
)
REQUIRED_DIRECTORIES = {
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
}
PRUNED_PREFIXES = ("share/termux-keyring/", "share/pacman/keyrings/")
REQUIRED_FILES_ALLOW_EMPTY = {"var/lib/dpkg/available"}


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


def validate_absolute_target(path: str, target: str, prefix: str) -> str | None:
    """Validate an absolute symlink target; returns prefix-relative path or None for /system."""
    if not target:
        raise VerifyError(f"symlink {path}: empty target")
    if "\n" in target or "\u2190" in target or "\x00" in target:
        raise VerifyError(f"symlink {path}: invalid target characters")
    if target.startswith("/"):
        normalized = posixpath.normpath(target)
        if normalized.startswith("/system/"):
            return None
        if normalized.startswith(prefix + "/"):
            rel = normalized[len(prefix) + 1 :]
            validate_rel_path(rel, f"symlink {path} target")
            return rel
        raise VerifyError(
            f"symlink {path}: absolute target outside allowed paths: {target!r}"
        )
    return None


def resolve_relative_symlink(
    path: str,
    target: str,
    files: dict[str, int],
    symlinks: dict[str, str],
    directories: set[str],
    prefix: str,
) -> str | None:
    # Walk components one at a time so intermediate symlinked directories
    # (for example lib/icu/current -> 79.1) are followed like the kernel would.
    parts = [part for part in posixpath.dirname(path).split("/") if part]
    pending = list(reversed(target.split("/")))
    seen: set[str] = set()

    def push_pending(target_text: str) -> None:
        pending.extend(reversed(target_text.split("/")))

    while pending:
        component = pending.pop()
        if component in ("", "."):
            continue
        if component == "..":
            if not parts:
                raise VerifyError(f"symlink {path} escapes prefix: {target!r}")
            parts.pop()
            continue
        candidate = "/".join(parts + [component])
        if candidate in symlinks:
            if candidate in seen:
                raise VerifyError(f"symlink loop involving {candidate}")
            seen.add(candidate)
            if len(seen) > 40:
                raise VerifyError(f"symlink {path}: too many levels of symbolic links")
            link_target = symlinks[candidate]
            if link_target.startswith("/"):
                resolved_abs = validate_absolute_target(candidate, link_target, prefix)
                if resolved_abs is None:
                    return None
                parts = []
                push_pending(resolved_abs)
            else:
                push_pending(link_target)
            continue
        if candidate in files:
            if any(part not in ("", ".") for part in pending):
                raise VerifyError(
                    f"symlink {path} target passes through regular file {candidate!r}: {target!r}"
                )
            return candidate
        if candidate in directories:
            parts.append(component)
            continue
        raise VerifyError(
            f"symlink {path} is dangling: {target!r} "
            f"(resolved {candidate!r} does not exist)"
        )
    resolved = "/".join(parts)
    if resolved in files or resolved in directories:
        return resolved
    raise VerifyError(
        f"symlink {path} is dangling: {target!r} "
        f"(resolved {resolved!r} does not exist)"
    )


def validate_symlink_target(
    path: str,
    target: str,
    files: dict[str, int],
    symlinks: dict[str, str],
    directories: set[str],
    prefix: str,
) -> None:
    if not target:
        raise VerifyError(f"symlink {path}: empty target")
    if "\n" in target or "\u2190" in target or "\x00" in target:
        raise VerifyError(f"symlink {path}: invalid target characters")
    if target.startswith("/"):
        validate_absolute_target(path, target, prefix)
        return
    resolve_relative_symlink(path, target, files, symlinks, directories, prefix)


def resolve_tool_path(
    path: str,
    files: dict[str, int],
    symlinks: dict[str, str],
    directories: set[str],
    prefix: str,
) -> str:
    current = path
    for _ in range(40):
        if current in files:
            return current
        if current in symlinks:
            target = symlinks[current]
            if target.startswith("/"):
                resolved = validate_absolute_target(path, target, prefix)
                if resolved is None:
                    raise VerifyError(f"required tool {path} resolves to /system")
                current = resolved
            else:
                current = posixpath.normpath(
                    posixpath.join(posixpath.dirname(current), target)
                ).lstrip("/")
                if current in ("", "..") or current.startswith("../"):
                    raise VerifyError(f"required tool {path} symlink escapes prefix")
            continue
        if current in directories:
            raise VerifyError(f"required tool {path} resolves to a directory")
        raise VerifyError(f"required tool {path} is dangling")
    raise VerifyError(f"required tool {path} has too many symlink levels")


def verify(
    zip_path: Path,
    sha_path: Path,
    expected_debs: list[str],
    prefix: str,
    apt_keyring: Path = DEFAULT_APT_KEYRING,
) -> dict:
    if not zip_path.is_file():
        raise VerifyError(f"archive not found: {zip_path}")
    if not sha_path.is_file():
        raise VerifyError(f"checksum file not found: {sha_path}")
    if not apt_keyring.is_file() or apt_keyring.stat().st_size == 0:
        raise VerifyError(f"APT public keyring not found or empty: {apt_keyring}")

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

        # 4. Directories metadata consistency.
        directories: set[str] = set()
        dir_text = zf.read("DIRECTORIES.txt").decode("utf-8")
        for lineno, line in enumerate(dir_text.splitlines(), 1):
            if not line:
                raise VerifyError(f"DIRECTORIES.txt:{lineno}: empty line")
            validate_rel_path(line, "DIRECTORIES.txt")
            if line in METADATA_FILES:
                raise VerifyError(f"DIRECTORIES.txt lists metadata file {line}")
            if line in directories:
                raise VerifyError(f"DIRECTORIES.txt duplicates {line}")
            if line in permissions:
                raise VerifyError(f"DIRECTORIES.txt conflicts with regular file: {line}")
            directories.add(line)
        missing_dirs = sorted(REQUIRED_DIRECTORIES - directories)
        if missing_dirs:
            raise VerifyError(f"DIRECTORIES.txt missing required directories: {missing_dirs}")
        for directory in sorted(directories):
            parent = posixpath.dirname(directory)
            while parent:
                if parent in permissions:
                    raise VerifyError(f"directory {directory} nested under file {parent}")
                parent = posixpath.dirname(parent)
        for directory in sorted(directories):
            if not all(
                p in directories for p in _parents(directory)
            ):
                raise VerifyError(f"DIRECTORIES.txt missing parent directory for {directory}")

        # 5. Symlinks metadata consistency.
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
            if path in directories:
                raise VerifyError(f"SYMLINKS.txt path conflicts with directory: {path}")
            if not target:
                raise VerifyError(f"symlink {path}: empty target")
            symlinks[path] = target
        if not symlinks:
            raise VerifyError("SYMLINKS.txt is empty (expected at least bin/sh)")
        if "bin/sh" not in symlinks:
            raise VerifyError("missing required symlink bin/sh")
        if symlinks["bin/sh"] not in ("dash", f"{prefix}/bin/dash"):
            raise VerifyError(f"bin/sh points to unexpected target: {symlinks['bin/sh']!r}")
        all_paths = set(payload_names) | set(symlinks) | directories
        for path in sorted(symlinks):
            validate_symlink_target(
                path, symlinks[path], permissions, symlinks, directories, prefix
            )
        for path in sorted(all_paths):
            parent = posixpath.dirname(path)
            while parent:
                if parent in permissions:
                    raise VerifyError(f"path {path} is nested under regular file {parent}")
                parent = posixpath.dirname(parent)
        if "etc/tls/certs" in directories:
            # The previously dangling etc/tls-3/certs symlink must resolve.
            if "etc/tls-3/certs" in symlinks:
                resolved = resolve_relative_symlink(
                    "etc/tls-3/certs",
                    symlinks["etc/tls-3/certs"],
                    permissions,
                    symlinks,
                    directories,
                    prefix,
                )
                if resolved != "etc/tls/certs":
                    raise VerifyError(
                        f"etc/tls-3/certs resolves to unexpected {resolved!r}"
                    )

        # 6. Required contents.
        for name in REQUIRED_FILES:
            if name not in permissions:
                if name in symlinks:
                    continue
                raise VerifyError(f"missing required file: {name}")
            data = zf.read(name)
            if not data and name not in REQUIRED_FILES_ALLOW_EMPTY:
                raise VerifyError(f"required file is empty: {name}")
        for tool in REQUIRED_TOOLS:
            final = resolve_tool_path(tool, permissions, symlinks, directories, prefix)
            if not permissions[final] & 0o100:
                raise VerifyError(f"required tool is not owner-executable: {tool}")
        for tool in REQUIRED_ELF_TOOLS:
            final = resolve_tool_path(tool, permissions, symlinks, directories, prefix)
            if zf.read(final)[:4] != ELF_MAGIC:
                raise VerifyError(f"required executable is not an ELF: {tool} (-> {final})")
        if "bin/ls" not in permissions and "bin/ls" not in symlinks:
            raise VerifyError("missing required coreutils entry: bin/ls")
        cert_pem = zf.read("etc/tls/cert.pem")
        if b"-----BEGIN CERTIFICATE-----" not in cert_pem:
            raise VerifyError("etc/tls/cert.pem does not contain a PEM certificate")
        gpl_text = zf.read("share/LICENSES/GPL-3.0.txt")
        if b"GNU GENERAL PUBLIC LICENSE" not in gpl_text:
            raise VerifyError("share/LICENSES/GPL-3.0.txt is not the GPL text")

        # Interactive bash must come up with completion enabled: etc/profile
        # loads etc/profile.d/*.sh and etc/bash.bashrc, and both completion
        # entry points source the prefix-rewritten bash_completion script.
        profile_text = zf.read("etc/profile").decode("utf-8")
        if f"{prefix}/etc/profile.d" not in profile_text:
            raise VerifyError("etc/profile does not reference the prefix profile.d directory")
        if not re.search(
            r'(?:^|[;&|]|\s)(?:\.|source)\s+["\']?\$i["\']?(?:\s|;|$)',
            profile_text,
            re.M,
        ):
            raise VerifyError("etc/profile does not source etc/profile.d/*.sh")

        def require_source(text: str, target: str, label: str) -> None:
            pattern = re.compile(
                r'(?m)^\s*(?:\.|source)\s+["\']?'
                + re.escape(target)
                + r'["\']?\s*(?:$|[;&|])'
            )
            if not pattern.search(text):
                raise VerifyError(f"{label} does not source {target}")

        bash_completion_target = f"{prefix}/share/bash-completion/bash_completion"
        require_source(profile_text, f"{prefix}/etc/bash.bashrc", "etc/profile")
        require_source(
            zf.read("etc/profile.d/bash_completion.sh").decode("utf-8"),
            bash_completion_target,
            "etc/profile.d/bash_completion.sh",
        )
        require_source(
            zf.read("etc/bash.bashrc").decode("utf-8"),
            bash_completion_target,
            "etc/bash.bashrc",
        )
        for name in REQUIRED_ELF_TOOLS:
            if name not in permissions:
                continue
            if not permissions[name] & 0o100:
                raise VerifyError(f"required executable is not owner-executable: {name}")

        # 7. APT configuration and keyring checks.
        sources_text = zf.read(APT_SOURCES_REL).decode("utf-8")
        active_sources = [
            line.strip()
            for line in sources_text.splitlines()
            if line.strip() and not line.strip().startswith("#")
        ]
        if len(active_sources) != 1:
            raise VerifyError(
                f"{APT_SOURCES_REL} must contain exactly one active deb line: {active_sources!r}"
            )
        source_line = active_sources[0]
        if not source_line.startswith("deb "):
            raise VerifyError(f"invalid APT source line: {source_line!r}")
        if "termux" in sources_text.lower():
            raise VerifyError(f"{APT_SOURCES_REL} references Termux: {source_line!r}")
        expected_source = (
            f"deb [signed-by={prefix}/{APT_KEYRING_REL}] "
            f"{APT_REPO_URL} stable main"
        )
        if source_line != expected_source:
            raise VerifyError(
                f"APT source line mismatch: expected {expected_source!r}, got {source_line!r}"
            )
        key_bytes = zf.read(APT_KEYRING_REL)
        if key_bytes != apt_keyring.read_bytes():
            raise VerifyError(f"{APT_KEYRING_REL} does not match the committed public keyring")
        for path in payload_names + list(symlinks) + list(directories):
            if path.startswith(PRUNED_PREFIXES):
                raise VerifyError(f"Termux keyring material present in archive: {path}")
            if path.startswith("etc/apt/trusted.gpg.d/") and path != APT_KEYRING_REL:
                raise VerifyError(f"unexpected extra APT trusted keyring file: {path}")

        # 8. dpkg status/info checks.
        status_text = zf.read("var/lib/dpkg/status").decode("utf-8")
        stanzas = [s for s in status_text.split("\n\n") if s.strip()]
        status_packages: dict[str, str] = {}
        status_fields: dict[str, dict[str, str]] = {}
        for stanza in stanzas:
            fields: dict[str, str] = {}
            current = None
            for line in stanza.splitlines():
                if line.startswith((" ", "\t")) and current is not None:
                    fields[current] += "\n" + line
                elif ":" in line:
                    key, value = line.split(":", 1)
                    current = key.strip()
                    if current in fields:
                        raise VerifyError(f"duplicate dpkg status field {current}")
                    fields[current] = value.strip()
            package = fields.get("Package")
            if not package:
                raise VerifyError("dpkg status stanza missing Package")
            if package in status_packages:
                raise VerifyError(f"duplicate dpkg status package: {package}")
            if fields.get("Status") != "install ok installed":
                raise VerifyError(f"dpkg status package {package} is not installed")
            for required_field in ("Version", "Architecture"):
                if not fields.get(required_field):
                    raise VerifyError(f"dpkg status package {package} missing {required_field}")
            status_packages[package] = fields.get("Version", "")
            status_fields[package] = fields
            # The standalone bootstrap does not ship Termux's app-specific
            # termux-tools package, so no installed package may require it.
            for dep_field in ("Depends", "Pre-Depends"):
                for clause in fields.get(dep_field, "").split(","):
                    dep_name = (
                        clause.strip()
                        .split("(", 1)[0]
                        .split("|", 1)[0]
                        .split(":", 1)[0]
                        .strip()
                    )
                    if dep_name == "termux-tools":
                        raise VerifyError(
                            f"dpkg status package {package} depends on excluded termux-tools"
                        )
        expected_set = set(expected_debs)
        if not expected_set:
            raise VerifyError("expected deb list is empty")
        if set(status_packages) != expected_set:
            missing = sorted(expected_set - set(status_packages))[:10]
            extra = sorted(set(status_packages) - expected_set)[:10]
            raise VerifyError(
                f"dpkg status packages mismatch (missing={missing}, extra={extra})"
            )
        if "termux-tools" in status_packages:
            raise VerifyError("termux-tools must not be in dpkg status")
        if "bash-completion" not in status_packages:
            raise VerifyError("bash-completion is not installed in dpkg status")
        for package in sorted(expected_set):
            for suffix in ("list", "md5sums"):
                info_path = f"var/lib/dpkg/info/{package}.{suffix}"
                if info_path not in permissions:
                    raise VerifyError(f"missing dpkg info file: {info_path}")
        # Every listed conffile must have a status hash matching the archive.
        for package in sorted(status_fields):
            fields = status_fields[package]
            conffiles = fields.get("Conffiles", "")
            seen_conffiles: set[str] = set()
            for raw in conffiles.splitlines():
                if not raw.strip():
                    continue
                parts = raw.split()
                if len(parts) != 2:
                    raise VerifyError(f"{package}: malformed status Conffiles line {raw!r}")
                conf_path, conf_md5 = parts
                if not re.fullmatch(r"[0-9a-f]{32}", conf_md5):
                    raise VerifyError(f"{package}: malformed conffile md5 for {conf_path}")
                if not conf_path.startswith(prefix + "/"):
                    raise VerifyError(f"{package}: conffile outside prefix: {conf_path}")
                rel = conf_path[len(prefix) + 1 :]
                if rel not in permissions:
                    raise VerifyError(f"{package}: conffile is not an archive file: {conf_path}")
                actual_md5 = hashlib.md5(zf.read(rel)).hexdigest()
                if actual_md5 != conf_md5:
                    raise VerifyError(
                        f"{package}: conffile hash mismatch for {conf_path}: "
                        f"{actual_md5} != {conf_md5}"
                    )
                if conf_path in seen_conffiles:
                    raise VerifyError(f"{package}: duplicate status conffile {conf_path}")
                seen_conffiles.add(conf_path)
            ctrl_conffiles = f"var/lib/dpkg/info/{package}.conffiles"
            if ctrl_conffiles in permissions:
                declared = {
                    line.strip()
                    for line in zf.read(ctrl_conffiles).decode("utf-8").splitlines()
                    if line.strip()
                }
                if declared != seen_conffiles:
                    raise VerifyError(
                        f"{package}: status Conffiles mismatch for {sorted(declared)} "
                        f"vs {sorted(seen_conffiles)}"
                    )
        if zf.read("var/lib/dpkg/available") != b"":
            raise VerifyError("var/lib/dpkg/available must be empty")

        # 9. Scan every entry: ELF architecture, shebangs, legacy paths.
        violations: list[str] = []
        elf_count = 0
        script_count = 0
        for name in sorted(names):
            if LEGACY_MARKER_TEXT in name:
                violations.append(f"path contains {LEGACY_MARKER_TEXT!r}: {name}")
        for path, target in sorted(symlinks.items()):
            if LEGACY_MARKER_TEXT in target:
                violations.append(f"symlink {path} target contains {LEGACY_MARKER_TEXT!r}: {target}")
        for directory in sorted(directories):
            if LEGACY_MARKER_TEXT in directory:
                violations.append(f"directory contains {LEGACY_MARKER_TEXT!r}: {directory}")
        for name in sorted(names):
            data = zf.read(name)
            idx = data.find(LEGACY_MARKER)
            if idx != -1:
                start = max(0, idx - 32)
                snippet = data[start : idx + 48]
                safe = "".join(chr(b) if 32 <= b < 127 else "." for b in snippet)
                violations.append(
                    f"file {name} contains {LEGACY_MARKER_TEXT!r} at offset {idx} ({safe!r})"
                )
            if name in METADATA_FILES:
                continue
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
                if (
                    name.startswith(("bin/", "sbin/", "libexec/"))
                    and not permissions[name] & 0o100
                ):
                    raise VerifyError(
                        f"command script without owner-executable mode: {name}"
                    )
                script_count += 1
            elif name in REQUIRED_TOOLS and name in permissions:
                raise VerifyError(f"required tool has unexpected format: {name}")
            if name in permissions and permissions[name] & 0o7000:
                raise VerifyError(f"setuid/setgid/sticky mode on {name}")

        if violations:
            for line in violations[:200]:
                print(f"LEGACY_PATH_VIOLATION {line}", file=sys.stderr)
            if len(violations) > 200:
                print(f"... and {len(violations) - 200} more", file=sys.stderr)
            raise VerifyError(f"found {len(violations)} legacy {LEGACY_MARKER_TEXT!r} violations")
        if elf_count == 0:
            raise VerifyError("no ELF files found")
        if elf_count < len(REQUIRED_ELF_TOOLS):
            raise VerifyError(f"unexpectedly few ELF files: {elf_count}")
        if script_count == 0:
            raise VerifyError("no scripts with rewritten shebangs found")

        # 10. Cross-check core expected roots from the plan.
        required_roots = {
            "bash",
            "bash-completion",
            "coreutils",
            "git",
            "ca-certificates",
            "curl",
            "dash",
            "termux-licenses",
            "nodejs-lts",
            "python",
            "openssh",
            "ripgrep",
            "make",
            "tar",
            "unzip",
            "grep",
            "sed",
            "gawk",
            "findutils",
            "apt",
            "dpkg",
        }
        if expected_debs and not required_roots.issubset(expected_set):
            missing = sorted(required_roots - expected_set)
            raise VerifyError(f"expected deb list is missing required roots: {missing}")

        return {
            "sha256": actual_hex,
            "size": zip_path.stat().st_size,
            "payload_files": len(payload_names),
            "directories": len(directories),
            "symlinks": len(symlinks),
            "elf_files": elf_count,
            "scripts": script_count,
            "dpkg_packages": len(status_packages),
            "expected_debs": len(expected_debs),
        }


def _parents(path: str) -> list[str]:
    result: list[str] = []
    parent = posixpath.dirname(path)
    while parent:
        result.append(parent)
        parent = posixpath.dirname(parent)
    return result


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--zip", required=True)
    parser.add_argument("--sha256", required=True)
    parser.add_argument("--expected-debs", default="")
    parser.add_argument("--prefix", default=DEFAULT_PREFIX)
    parser.add_argument("--apt-keyring", default=str(DEFAULT_APT_KEYRING))
    args = parser.parse_args()
    try:
        summary = verify(
            zip_path=Path(args.zip),
            sha_path=Path(args.sha256),
            expected_debs=args.expected_debs.split(),
            prefix=args.prefix,
            apt_keyring=Path(args.apt_keyring),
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
