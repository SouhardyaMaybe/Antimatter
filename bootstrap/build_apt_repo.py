#!/usr/bin/env python3
"""Build the Antimatter APT repository tree from built .deb files.

Output layout under --out-dir (the root served by GitHub Pages, mapped to
https://souhardyamaybe.github.io/Antimatter/):

  .nojekyll
  index.html
  apt/pool/main/<package>/<safe-deb-name>
  apt/dists/stable/main/binary-aarch64/Packages
  apt/dists/stable/main/binary-aarch64/Packages.gz
  apt/dists/stable/Release

The Release file is signed separately by sign_apt_repo.sh with the private
key stored only in GitHub Secrets; the public keyring is committed at
bootstrap/apt/antimatter-archive-keyring.gpg.
"""

from __future__ import annotations

import argparse
import gzip
import hashlib
import io
import re
import shutil
import sys
import tarfile
from datetime import datetime, timezone
from pathlib import Path

ARCH = "aarch64"
SUITE = "stable"
CODENAME = "stable"
ORIGIN = "Antimatter"
LABEL = "Antimatter"
DESCRIPTION = "Antimatter bootstrap APT repository"
APT_KEYRING_REL = "etc/apt/trusted.gpg.d/antimatter-archive-keyring.gpg"
APT_REPO_URL = "https://souhardyamaybe.github.io/Antimatter/apt"

SAFE_DEB_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._+~-]*\.deb$")
PACKAGE_RE = re.compile(r"^[a-z0-9][a-z0-9.+-]*$")
REPO_FIELDS = ("Filename", "Size", "MD5sum", "SHA1", "SHA256", "SHA512")
WEEKDAYS = ("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
MONTHS = (
    "Jan",
    "Feb",
    "Mar",
    "Apr",
    "May",
    "Jun",
    "Jul",
    "Aug",
    "Sep",
    "Oct",
    "Nov",
    "Dec",
)


class RepoError(Exception):
    pass


def read_ar_members(path: Path) -> dict[str, bytes]:
    data = path.read_bytes()
    if not data.startswith(b"!<arch>\n"):
        raise RepoError(f"{path.name}: not an ar archive")
    offset = 8
    members: dict[str, bytes] = {}
    while offset < len(data):
        header = data[offset : offset + 60]
        if len(header) < 60:
            raise RepoError(f"{path.name}: truncated ar header at offset {offset}")
        raw_name = header[:16].decode("ascii", errors="replace").strip()
        size_field = header[48:58].decode("ascii", errors="replace").strip()
        if not size_field.isdigit():
            raise RepoError(f"{path.name}: invalid ar member size {size_field!r}")
        size = int(size_field)
        offset += 60
        body = data[offset : offset + size]
        if len(body) != size:
            raise RepoError(f"{path.name}: truncated ar member {raw_name!r}")
        offset += size + (size & 1)
        if raw_name.startswith("#1/"):
            name_len = int(raw_name[3:])
            name = body[:name_len].decode("utf-8").rstrip("\0")
            body = body[name_len:]
        else:
            name = raw_name.rstrip("/")
        if not name:
            raise RepoError(f"{path.name}: empty ar member name")
        members[name] = body
    if not members:
        raise RepoError(f"{path.name}: empty ar archive")
    return members


def parse_control_text(text: str, what: str) -> dict[str, str]:
    fields: dict[str, str] = {}
    current: str | None = None
    for line in text.splitlines():
        if line.startswith((" ", "\t")):
            if current is None:
                raise RepoError(f"{what}: continuation line without field")
            fields[current] += "\n" + line
        elif ":" in line:
            key, value = line.split(":", 1)
            key = key.strip()
            if not key or key in fields:
                raise RepoError(f"{what}: invalid or duplicate control field {key!r}")
            current = key
            fields[current] = value.strip()
        elif line.strip():
            raise RepoError(f"{what}: malformed control line {line!r}")
    return fields


def read_deb_control(path: Path) -> dict[str, str]:
    members = read_ar_members(path)
    if "debian-binary" not in members:
        raise RepoError(f"{path.name}: missing debian-binary member")
    control_key = next((k for k in members if k.startswith("control.tar")), None)
    if control_key is None:
        raise RepoError(f"{path.name}: missing control.tar member")
    with tarfile.open(fileobj=io.BytesIO(members[control_key]), mode="r:*") as ctrl_tar:
        for member in ctrl_tar.getmembers():
            name = member.name
            while name.startswith("./"):
                name = name[2:]
            name = name.lstrip("/")
            if name != "control":
                continue
            if not member.isfile():
                raise RepoError(f"{path.name}: control member is not a regular file")
            extracted = ctrl_tar.extractfile(member)
            if extracted is None:
                raise RepoError(f"{path.name}: cannot read control member")
            return parse_control_text(
                extracted.read().decode("utf-8", errors="replace"), path.name
            )
    raise RepoError(f"{path.name}: control file missing from control tar")


def format_control_fields(fields: dict[str, str]) -> str:
    return "\n".join(f"{key}: {value}" for key, value in fields.items())


def hash_bytes(data: bytes) -> dict[str, str]:
    return {
        "MD5sum": hashlib.md5(data).hexdigest(),
        "SHA1": hashlib.sha1(data).hexdigest(),
        "SHA256": hashlib.sha256(data).hexdigest(),
        "SHA512": hashlib.sha512(data).hexdigest(),
    }


def safe_deb_filename(name: str) -> str:
    safe = name.replace(":", "_")
    if not SAFE_DEB_RE.match(safe):
        raise RepoError(f"unsafe deb filename for repository: {name!r}")
    return safe


def release_date() -> str:
    now = datetime.now(timezone.utc)
    return (
        f"{WEEKDAYS[now.weekday()]}, {now.day:02d} {MONTHS[now.month - 1]} "
        f"{now.year:04d} {now.hour:02d}:{now.minute:02d}:{now.second:02d} UTC"
    )


def gzip_deterministic(data: bytes) -> bytes:
    buffer = io.BytesIO()
    with gzip.GzipFile(
        filename="", mode="wb", fileobj=buffer, compresslevel=9, mtime=0
    ) as gz:
        gz.write(data)
    return buffer.getvalue()


def build_repo(
    debs_dir: Path,
    expected_debs: list[str],
    out_dir: Path,
) -> dict:
    if not expected_debs:
        raise RepoError("expected deb list is empty")
    if len(set(expected_debs)) != len(expected_debs):
        raise RepoError("duplicate package in expected deb list")
    expected = set(expected_debs)
    for package in expected:
        if not PACKAGE_RE.match(package):
            raise RepoError(f"invalid package name: {package!r}")

    deb_paths = sorted(debs_dir.glob("*.deb"))
    if not deb_paths:
        raise RepoError(f"no .deb files found in {debs_dir}")

    selected: dict[str, tuple[Path, dict[str, str]]] = {}
    ignored: list[str] = []
    for deb_path in deb_paths:
        fields = read_deb_control(deb_path)
        package = fields.get("Package")
        version = fields.get("Version")
        architecture = fields.get("Architecture")
        if not package or not version or not architecture:
            raise RepoError(f"{deb_path.name}: incomplete control fields")
        if package not in expected:
            ignored.append(f"{package} {version} ({deb_path.name})")
            continue
        if package in selected:
            raise RepoError(
                f"duplicate deb for {package}: {selected[package][0].name} and {deb_path.name}"
            )
        if architecture not in (ARCH, "all"):
            raise RepoError(
                f"{deb_path.name}: package {package} has unexpected architecture {architecture!r}"
            )
        if "Status" in fields:
            raise RepoError(f"{deb_path.name}: unexpected Status field in deb control")
        selected[package] = (deb_path, fields)

    missing = sorted(expected - set(selected))
    if missing:
        raise RepoError(f"missing expected debs: {missing}")

    repo_dir = out_dir / "apt"
    pool_root = repo_dir / "pool" / "main"
    dist_dir = repo_dir / "dists" / SUITE
    index_dir = dist_dir / "main" / f"binary-{ARCH}"
    for directory in (out_dir, repo_dir, pool_root, index_dir):
        directory.mkdir(parents=True, exist_ok=True)
    (out_dir / ".nojekyll").write_text("", encoding="utf-8")
    (out_dir / "index.html").write_text(
        "<!doctype html>\n"
        "<html lang=\"en\"><head><meta charset=\"utf-8\">"
        "<title>Antimatter APT repository</title></head>\n"
        "<body><h1>Antimatter APT repository</h1>\n"
        f"<p>Signed aarch64 bootstrap packages for <code>me.shadow.antimatter</code>.</p>\n"
        "<p>Configure apt with:</p>\n"
        f"<pre>deb [signed-by=/data/data/me.shadow.antimatter/files/usr/{APT_KEYRING_REL}] "
        f"{APT_REPO_URL} {SUITE} main</pre>\n"
        "</body></html>\n",
        encoding="utf-8",
    )

    stanzas: list[str] = []
    total_bytes = 0
    published: list[dict] = []
    for package in sorted(selected):
        deb_path, fields = selected[package]
        data = deb_path.read_bytes()
        hashes = hash_bytes(data)
        safe_name = safe_deb_filename(deb_path.name)
        package_dir = pool_root / package
        package_dir.mkdir(parents=True, exist_ok=True)
        pool_rel = f"pool/main/{package}/{safe_name}"
        destination = repo_dir / pool_rel
        if destination.exists():
            raise RepoError(f"duplicate repository filename: {pool_rel}")
        shutil.copyfile(deb_path, destination)
        total_bytes += len(data)

        stanza_fields = dict(fields)
        stanza_fields["Filename"] = pool_rel
        stanza_fields["Size"] = str(len(data))
        stanza_fields.update(hashes)
        stanzas.append(format_control_fields(stanza_fields))
        published.append(
            {
                "package": package,
                "version": fields.get("Version", ""),
                "filename": pool_rel,
                "size": len(data),
            }
        )

    packages_bytes = ("\n\n".join(stanzas) + "\n").encode("utf-8")
    packages_gz = gzip_deterministic(packages_bytes)
    (index_dir / "Packages").write_bytes(packages_bytes)
    (index_dir / "Packages.gz").write_bytes(packages_gz)

    release_lines = [
        f"Origin: {ORIGIN}",
        f"Label: {LABEL}",
        f"Suite: {SUITE}",
        f"Codename: {CODENAME}",
        f"Date: {release_date()}",
        f"Architectures: {ARCH}",
        "Components: main",
        f"Description: {DESCRIPTION}",
    ]
    release_files = (
        (f"main/binary-{ARCH}/Packages", packages_bytes),
        (f"main/binary-{ARCH}/Packages.gz", packages_gz),
    )
    for section, algorithm in (
        ("MD5Sum", hashlib.md5),
        ("SHA1", hashlib.sha1),
        ("SHA256", hashlib.sha256),
        ("SHA512", hashlib.sha512),
    ):
        release_lines.append(f"{section}:")
        for rel_path, content in release_files:
            digest = algorithm(content).hexdigest()
            release_lines.append(f" {digest} {len(content)} {rel_path}")
    release_text = "\n".join(release_lines) + "\n"
    (dist_dir / "Release").write_text(release_text, encoding="utf-8")

    return {
        "pages_dir": str(out_dir),
        "apt_dir": str(repo_dir),
        "packages": len(selected),
        "total_deb_bytes": total_bytes,
        "packages_size": len(packages_bytes),
        "packages_gz_size": len(packages_gz),
        "published": published,
        "ignored_debs": ignored,
    }


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--debs-dir", required=True)
    parser.add_argument("--expected-debs", required=True, help="space-separated deb package names")
    parser.add_argument("--out-dir", default="dist/pages", help="Pages site root output directory")
    args = parser.parse_args()

    expected = args.expected_debs.split()
    try:
        summary = build_repo(Path(args.debs_dir), expected, Path(args.out_dir))
    except RepoError as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1

    print(f"APT repository tree: {summary['apt_dir']}")
    print(f"published packages: {summary['packages']} ({summary['total_deb_bytes']} deb bytes)")
    print(
        f"Packages index: {summary['packages_size']} bytes, "
        f"Packages.gz: {summary['packages_gz_size']} bytes"
    )
    print("unsigned Release written; sign with bootstrap/sign_apt_repo.sh")
    if summary["ignored_debs"]:
        print("ignored debs (outside expected closure):")
        for deb in summary["ignored_debs"]:
            print(f"  {deb}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
