#!/usr/bin/env python3
"""Verify the published Antimatter APT repository independently.

Checks:
- InRelease and Release.gpg signatures with gpgv against the committed public
  keyring (never trusting a key fetched from the repository);
- Release metadata hashes/sizes for Packages and Packages.gz (MD5/SHA1/SHA256/SHA512);
- Packages list completeness against the expected closure and consistency with
  Packages.gz;
- every listed .deb is downloadable, matches its declared size and all four
  hashes, and its control fields match the Packages stanza;
- locally (--repo-dir), no stray files exist in the pool.

Usage:
  verify_apt_repo.py --repo-dir dist/pages/apt --expected-debs "..."
  verify_apt_repo.py --base-url https://.../apt --expected-debs "..."
"""

from __future__ import annotations

import argparse
import gzip
import hashlib
import io
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

ARCH = "aarch64"
SUITE = "stable"
CODENAME = "stable"
ORIGIN = "Antimatter"
LABEL = "Antimatter"
APT_KEYRING_REL = "etc/apt/trusted.gpg.d/antimatter-archive-keyring.gpg"
DEFAULT_KEYRING = Path(__file__).resolve().parent / "apt" / "antimatter-archive-keyring.gpg"
DEB_RELEASE_PATHS = (
    f"main/binary-{ARCH}/Packages",
    f"main/binary-{ARCH}/Packages.gz",
)
HASH_FIELDS = {
    "MD5sum": ("MD5Sum", hashlib.md5, 32),
    "SHA1": ("SHA1", hashlib.sha1, 40),
    "SHA256": ("SHA256", hashlib.sha256, 64),
    "SHA512": ("SHA512", hashlib.sha512, 128),
}
FILENAME_RE = re.compile(r"^pool/main/([a-z0-9][a-z0-9.+-]*)/([A-Za-z0-9][A-Za-z0-9._+~-]*\.deb)$")
PACKAGE_RE = re.compile(r"^[a-z0-9][a-z0-9.+-]*$")


class VerifyError(Exception):
    pass


def parse_control_text(text: str, what: str) -> dict[str, str]:
    fields: dict[str, str] = {}
    current: str | None = None
    for line in text.splitlines():
        if line.startswith((" ", "\t")):
            if current is None:
                raise VerifyError(f"{what}: continuation line without field")
            fields[current] += "\n" + line
        elif ":" in line:
            key, value = line.split(":", 1)
            key = key.strip()
            if not key or key in fields:
                raise VerifyError(f"{what}: invalid or duplicate field {key!r}")
            current = key
            fields[current] = value.strip()
        elif line.strip():
            raise VerifyError(f"{what}: malformed line {line!r}")
    return fields


def read_ar_members(data: bytes, what: str) -> dict[str, bytes]:
    if not data.startswith(b"!<arch>\n"):
        raise VerifyError(f"{what}: not an ar archive")
    offset = 8
    members: dict[str, bytes] = {}
    while offset < len(data):
        header = data[offset : offset + 60]
        if len(header) < 60:
            raise VerifyError(f"{what}: truncated ar header")
        raw_name = header[:16].decode("ascii", errors="replace").strip()
        size_field = header[48:58].decode("ascii", errors="replace").strip()
        if not size_field.isdigit():
            raise VerifyError(f"{what}: invalid ar member size {size_field!r}")
        size = int(size_field)
        offset += 60
        body = data[offset : offset + size]
        if len(body) != size:
            raise VerifyError(f"{what}: truncated ar member {raw_name!r}")
        offset += size + (size & 1)
        if raw_name.startswith("#1/"):
            name_len = int(raw_name[3:])
            name = body[:name_len].decode("utf-8").rstrip("\0")
            body = body[name_len:]
        else:
            name = raw_name.rstrip("/")
        if not name:
            raise VerifyError(f"{what}: empty ar member name")
        members[name] = body
    if not members:
        raise VerifyError(f"{what}: empty ar archive")
    return members


def read_deb_control(data: bytes, what: str) -> dict[str, str]:
    members = read_ar_members(data, what)
    if "debian-binary" not in members:
        raise VerifyError(f"{what}: missing debian-binary")
    control_key = next((k for k in members if k.startswith("control.tar")), None)
    if control_key is None:
        raise VerifyError(f"{what}: missing control.tar")
    try:
        ctrl_tar = tarfile.open(fileobj=io.BytesIO(members[control_key]), mode="r:*")
    except tarfile.TarError as exc:
        raise VerifyError(f"{what}: cannot read control tar: {exc}") from exc
    with ctrl_tar:
        for member in ctrl_tar.getmembers():
            name = member.name
            while name.startswith("./"):
                name = name[2:]
            name = name.lstrip("/")
            if name != "control":
                continue
            if not member.isfile():
                raise VerifyError(f"{what}: control is not a regular file")
            extracted = ctrl_tar.extractfile(member)
            if extracted is None:
                raise VerifyError(f"{what}: cannot read control")
            return parse_control_text(
                extracted.read().decode("utf-8", errors="replace"), f"{what}:control"
            )
    raise VerifyError(f"{what}: control missing from control tar")


def parse_packages(text: str) -> list[dict[str, str]]:
    stanzas: list[dict[str, str]] = []
    current: dict[str, str] | None = None
    last_key: str | None = None
    for lineno, line in enumerate(text.splitlines(), 1):
        if line.strip() == "":
            if current is not None:
                stanzas.append(current)
                current = None
                last_key = None
            continue
        if line.startswith((" ", "\t")):
            if current is None or last_key is None:
                raise VerifyError(f"Packages:{lineno}: stray continuation line")
            current[last_key] += "\n" + line
            continue
        if ":" not in line:
            raise VerifyError(f"Packages:{lineno}: malformed line")
        key, value = line.split(":", 1)
        key = key.strip()
        if not key:
            raise VerifyError(f"Packages:{lineno}: empty field name")
        if current is None:
            current = {}
            last_key = None
        if key in current:
            raise VerifyError(f"Packages:{lineno}: duplicate field {key!r}")
        current[key] = value.strip()
        last_key = key
    if current is not None:
        stanzas.append(current)
    return stanzas


def parse_release(text: str) -> tuple[dict[str, str], dict[str, dict[str, tuple[str, int]]]]:
    fields: dict[str, str] = {}
    sections: dict[str, dict[str, tuple[str, int]]] = {}
    current_section: str | None = None
    for lineno, line in enumerate(text.splitlines(), 1):
        if not line.strip():
            continue
        if line.startswith((" ", "\t")):
            if current_section is None:
                raise VerifyError(f"Release:{lineno}: unexpected continuation")
            parts = line.split()
            if len(parts) != 3:
                raise VerifyError(f"Release:{lineno}: malformed hash entry")
            hexdigest, size_text, rel_path = parts
            if not size_text.isdigit():
                raise VerifyError(f"Release:{lineno}: invalid size {size_text!r}")
            if (
                not rel_path
                or rel_path.startswith("/")
                or ".." in rel_path.split("/")
                or "\\" in rel_path
            ):
                raise VerifyError(f"Release:{lineno}: unsafe hash path {rel_path!r}")
            entries = sections[current_section]
            if rel_path in entries:
                raise VerifyError(f"Release:{lineno}: duplicate hash path {rel_path}")
            entries[rel_path] = (hexdigest.lower(), int(size_text))
            continue
        if ":" not in line:
            raise VerifyError(f"Release:{lineno}: malformed line")
        key, value = line.split(":", 1)
        key = key.strip()
        value = value.strip()
        if key in ("MD5Sum", "SHA1", "SHA256", "SHA512"):
            if key in sections:
                raise VerifyError(f"Release:{lineno}: duplicate hash section {key}")
            current_section = key
            sections[key] = {}
            if value:
                raise VerifyError(f"Release:{lineno}: unexpected inline value for {key}")
            continue
        current_section = None
        if key in fields:
            raise VerifyError(f"Release:{lineno}: duplicate field {key}")
        fields[key] = value
    return fields, sections


class Fetcher:
    def __init__(
        self,
        repo_dir: Path | None,
        base_url: str | None,
        cache_bust: str,
    ) -> None:
        self.repo_dir = repo_dir
        self.base_url = base_url.rstrip("/") if base_url else None
        self.cache_bust = cache_bust

    def describe(self, rel_path: str) -> str:
        if self.repo_dir is not None:
            return str(self.repo_dir / rel_path)
        return f"{self.base_url}/{rel_path}"

    def fetch_bytes(
        self,
        rel_path: str,
        *,
        metadata: bool = False,
    ) -> bytes:
        if self.repo_dir is not None:
            path = self.repo_dir / rel_path
            if not path.is_file():
                raise VerifyError(f"missing repository file: {path}")
            return path.read_bytes()
        assert self.base_url is not None
        url = f"{self.base_url}/{urllib.parse.quote(rel_path, safe='/._+~-')}"
        if self.cache_bust:
            url += f"?v={urllib.parse.quote(self.cache_bust)}"
        attempts = 60 if metadata else 30
        delay = 4.0 if metadata else 3.0
        last_error: Exception | None = None
        for attempt in range(1, attempts + 1):
            request = urllib.request.Request(
                url,
                headers={
                    "User-Agent": "antimatter-apt-verify/1.0",
                    "Cache-Control": "no-cache",
                    "Pragma": "no-cache",
                },
            )
            try:
                with urllib.request.urlopen(request, timeout=90) as response:
                    return response.read()
            except (urllib.error.URLError, TimeoutError, OSError) as exc:
                last_error = exc
                if attempt < attempts:
                    if metadata and attempt in (1, 5, 10, 15, 20, 25):
                        print(
                            f"waiting for {rel_path} (attempt {attempt}/{attempts}): {exc}",
                            file=sys.stderr,
                        )
                    time.sleep(delay)
        raise VerifyError(f"failed to fetch {url}: {last_error}")


def run_gpgv(keyring: Path, args: list[str], what: str) -> str:
    try:
        result = subprocess.run(
            ["gpgv", "--keyring", str(keyring), *args],
            capture_output=True,
            text=True,
            check=False,
        )
    except FileNotFoundError as exc:
        raise VerifyError("gpgv is not installed") from exc
    if result.returncode != 0:
        details = (result.stderr or result.stdout).strip()
        raise VerifyError(f"gpgv verification failed for {what}: {details}")
    return (result.stderr or result.stdout).strip()


def verify(
    expected_debs: list[str],
    keyring: Path,
    repo_dir: Path | None,
    base_url: str | None,
    work_dir: Path,
) -> dict:
    if not expected_debs:
        raise VerifyError("expected deb list is empty")
    if len(set(expected_debs)) != len(expected_debs):
        raise VerifyError("duplicate package in expected deb list")
    expected = set(expected_debs)
    for package in expected:
        if not PACKAGE_RE.match(package):
            raise VerifyError(f"invalid expected package name: {package!r}")
    if not keyring.is_file() or keyring.stat().st_size == 0:
        raise VerifyError(f"public keyring missing or empty: {keyring}")
    if (repo_dir is None) == (base_url is None):
        raise VerifyError("exactly one of --repo-dir or --base-url is required")

    work_dir.mkdir(parents=True, exist_ok=True)
    fetcher = Fetcher(repo_dir, base_url, cache_bust=str(int(time.time())))

    inrelease = fetcher.fetch_bytes("dists/stable/InRelease", metadata=True)
    release_gpg = fetcher.fetch_bytes("dists/stable/Release.gpg", metadata=True)
    release = fetcher.fetch_bytes("dists/stable/Release", metadata=True)
    if not inrelease or not release_gpg or not release:
        raise VerifyError("empty Release metadata")

    inrelease_path = work_dir / "InRelease"
    release_path = work_dir / "Release"
    release_gpg_path = work_dir / "Release.gpg"
    decoded_path = work_dir / "InRelease.decoded"
    inrelease_path.write_bytes(inrelease)
    release_path.write_bytes(release)
    release_gpg_path.write_bytes(release_gpg)

    run_gpgv(keyring, [str(inrelease_path)], "InRelease")
    run_gpgv(keyring, [str(release_gpg_path), str(release_path)], "Release.gpg")
    if decoded_path.exists():
        decoded_path.unlink()
    run_gpgv(
        keyring,
        ["--output", str(decoded_path), str(inrelease_path)],
        "InRelease payload",
    )
    if not decoded_path.is_file():
        raise VerifyError("gpgv did not extract the InRelease payload")
    decoded = decoded_path.read_bytes().replace(b"\r\n", b"\n")
    if decoded != release.replace(b"\r\n", b"\n"):
        raise VerifyError("InRelease payload differs from Release")

    release_fields, release_sections = parse_release(release.decode("utf-8"))
    expected_fields = {
        "Origin": ORIGIN,
        "Label": LABEL,
        "Suite": SUITE,
        "Codename": CODENAME,
    }
    for key, value in expected_fields.items():
        if release_fields.get(key) != value:
            raise VerifyError(
                f"Release field {key} is {release_fields.get(key)!r}, expected {value!r}"
            )
    if ARCH not in release_fields.get("Architectures", "").split():
        raise VerifyError(f"Release Architectures missing {ARCH}: {release_fields.get('Architectures')!r}")
    if "main" not in release_fields.get("Components", "").split():
        raise VerifyError(f"Release Components missing main: {release_fields.get('Components')!r}")
    if not release_fields.get("Date"):
        raise VerifyError("Release missing Date")

    for section_name in ("MD5Sum", "SHA1", "SHA256", "SHA512"):
        if section_name not in release_sections:
            raise VerifyError(f"Release missing {section_name} section")
        entries = release_sections[section_name]
        if set(entries) != set(DEB_RELEASE_PATHS):
            raise VerifyError(
                f"Release {section_name} paths mismatch: {sorted(entries)} vs {sorted(DEB_RELEASE_PATHS)}"
            )

    package_files = {
        rel_path: fetcher.fetch_bytes(f"dists/stable/{rel_path}", metadata=True)
        for rel_path in DEB_RELEASE_PATHS
    }
    for rel_path, content in package_files.items():
        for field_name, (section_name, hash_fn, hex_len) in HASH_FIELDS.items():
            digest, size = release_sections[section_name][rel_path]
            if len(digest) != hex_len or not re.fullmatch(r"[0-9a-f]+", digest):
                raise VerifyError(f"Release {section_name} has malformed digest for {rel_path}")
            if size != len(content):
                raise VerifyError(f"Release {section_name} size mismatch for {rel_path}")
            actual = hash_fn(content).hexdigest()
            if actual != digest:
                raise VerifyError(
                    f"Release {section_name} hash mismatch for {rel_path}: {digest} vs {actual}"
                )
    packages_bytes = package_files[DEB_RELEASE_PATHS[0]]
    try:
        unpacked = gzip.decompress(package_files[DEB_RELEASE_PATHS[1]])
    except OSError as exc:
        raise VerifyError(f"Packages.gz does not decompress: {exc}") from exc
    if unpacked != packages_bytes:
        raise VerifyError("Packages.gz contents do not match Packages")

    stanzas = parse_packages(packages_bytes.decode("utf-8"))
    listed: dict[str, tuple[dict[str, str], tuple[str, str]]] = {}
    for stanza in stanzas:
        package = stanza.get("Package")
        if not package:
            raise VerifyError("Packages stanza missing Package")
        if package in listed:
            raise VerifyError(f"duplicate Packages stanza for {package}")
        if package not in expected:
            raise VerifyError(f"unexpected package in Packages: {package}")
        for required in (
            "Package",
            "Version",
            "Architecture",
            "Filename",
            "Size",
            "MD5sum",
            "SHA1",
            "SHA256",
            "SHA512",
        ):
            if not stanza.get(required):
                raise VerifyError(f"Packages stanza {package} missing {required}")
        if stanza["Architecture"] not in (ARCH, "all"):
            raise VerifyError(
                f"Packages stanza {package} has architecture {stanza['Architecture']!r}"
            )
        filename = stanza["Filename"]
        match = FILENAME_RE.match(filename)
        if not match or match.group(1) != package:
            raise VerifyError(f"Packages stanza {package} has invalid Filename {filename!r}")
        if not stanza["Size"].isdigit():
            raise VerifyError(f"Packages stanza {package} has invalid Size")
        for field_name, (section_name, _hash_fn, hex_len) in HASH_FIELDS.items():
            digest = stanza[field_name].lower()
            if not re.fullmatch(rf"[0-9a-f]{{{hex_len}}}", digest):
                raise VerifyError(f"Packages stanza {package} has malformed {field_name}")
        listed[package] = (stanza, (filename, stanza["Size"]))

    missing = sorted(expected - set(listed))
    if missing:
        raise VerifyError(f"Packages missing expected packages: {missing}")

    if repo_dir is not None:
        pool_files = {
            str(path.relative_to(repo_dir))
            for path in (repo_dir / "pool").rglob("*")
            if path.is_file()
        }
        listed_files = {stanza["Filename"] for stanza, _ in listed.values()}
        extra = sorted(pool_files - listed_files)
        absent = sorted(listed_files - pool_files)
        if extra or absent:
            raise VerifyError(
                f"local pool mismatch (unlisted={extra[:10]}, missing={absent[:10]})"
            )

    total_deb_bytes = 0
    for package in sorted(listed):
        stanza = listed[package][0]
        filename = stanza["Filename"]
        deb = fetcher.fetch_bytes(filename)
        expected_size = int(stanza["Size"])
        if len(deb) != expected_size:
            raise VerifyError(
                f"{package}: deb size mismatch ({len(deb)} vs {expected_size})"
            )
        for field_name, (_section_name, hash_fn, _hex_len) in HASH_FIELDS.items():
            actual = hash_fn(deb).hexdigest()
            if actual != stanza[field_name].lower():
                raise VerifyError(
                    f"{package}: {field_name} mismatch ({actual} vs {stanza[field_name]})"
                )
        control = read_deb_control(deb, filename)
        if control.get("Package") != package:
            raise VerifyError(f"{package}: deb control Package mismatch")
        if control.get("Version") != stanza.get("Version"):
            raise VerifyError(f"{package}: deb control Version mismatch")
        if control.get("Architecture") != stanza.get("Architecture"):
            raise VerifyError(f"{package}: deb control Architecture mismatch")
        repo_fields = {"Filename", "Size", "MD5sum", "SHA1", "SHA256", "SHA512"}
        stanza_control = {
            key: value for key, value in stanza.items() if key not in repo_fields
        }
        if stanza_control != control:
            raise VerifyError(f"{package}: Packages control fields differ from deb control")
        total_deb_bytes += len(deb)

    return {
        "mode": "local" if repo_dir is not None else "live",
        "source": str(repo_dir) if repo_dir is not None else base_url.rstrip("/"),
        "packages": len(listed),
        "total_deb_bytes": total_deb_bytes,
        "release_date": release_fields.get("Date", ""),
    }


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    source = parser.add_mutually_exclusive_group(required=True)
    source.add_argument("--repo-dir", help="local apt repository directory")
    source.add_argument("--base-url", help="live apt repository base URL")
    parser.add_argument("--expected-debs", required=True, help="space-separated package names")
    parser.add_argument("--keyring", default=str(DEFAULT_KEYRING))
    parser.add_argument("--work-dir", help="directory for downloaded signature metadata")
    args = parser.parse_args()

    created_work_dir = args.work_dir is None
    work_dir = Path(args.work_dir) if args.work_dir else Path(tempfile.mkdtemp(prefix="antimatter-apt-verify-"))
    try:
        summary = verify(
            expected_debs=args.expected_debs.split(),
            keyring=Path(args.keyring),
            repo_dir=Path(args.repo_dir) if args.repo_dir else None,
            base_url=args.base_url,
            work_dir=work_dir,
        )
    except VerifyError as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1
    finally:
        if created_work_dir:
            shutil.rmtree(work_dir, ignore_errors=True)

    print("APT repository verification passed:")
    for key, value in summary.items():
        print(f"  {key}: {value}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
