#!/usr/bin/env python3
"""Resolve and validate the minimal Antimatter bootstrap package closure.

Reads bootstrap/packages.txt (roots), bootstrap/tiers.txt (expected build tiers),
the pinned termux-packages checkout, and hashes the build-defining inputs.

Outputs (stdout summary, optional JSON file, optional GitHub Actions output):
  - closure of main packages and subpackages (e.g. libcurl -> curl subpackage)
  - validated tier lists (exact closure, dependency-respecting build order)
  - expected .deb package names
  - inputs hash used for cache keys
"""

from __future__ import annotations

import argparse
import hashlib
import importlib.util
import json
import os
import re
import sys
from collections import deque
from pathlib import Path

APP_PACKAGE = "me.shadow.antimatter"
PREFIX = f"/data/data/{APP_PACKAGE}/files/usr"
ARCH = "aarch64"
EXPECTED_TIERS = tuple(f"tier{i}" for i in range(1, 12))

# termux-tools installs com.termux-specific tooling and is not needed by the
# minimal bootstrap; it is intentionally excluded from the dependency closure.
EXCLUDED_PACKAGES = {"termux-tools"}

# Files whose contents affect the built debs (cache key inputs).
HASH_INPUTS = (
    "packages.txt",
    "tiers.txt",
    "termux-packages.commit",
    "builder-image.txt",
    "termuxrc.sh",
    "build-packages.sh",
    "resolve_packages.py",
    "patches/bash-remove-termux-tools-dependency.patch",
    "patches/openssh-sv-ssh-agent-remove-termux-path.patch",
)

NAME_RE = re.compile(r"^[a-z0-9][a-z0-9.+-]*$")


class ResolveError(Exception):
    pass


def parse_name_list(path: Path) -> list[str]:
    names: list[str] = []
    for lineno, raw in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
        line = raw.split("#", 1)[0].strip()
        if not line:
            continue
        for name in line.split():
            check_name(name, f"{path.name}:{lineno}")
            names.append(name)
    if not names:
        raise ResolveError(f"{path}: no package names found")
    return names


def check_name(name: str, where: str) -> None:
    if not NAME_RE.match(name):
        raise ResolveError(f"{where}: invalid package name {name!r}")


def parse_tiers(path: Path) -> dict[str, list[str]]:
    tiers: dict[str, list[str]] = {}
    for lineno, raw in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
        line = raw.split("#", 1)[0].strip()
        if not line:
            continue
        if ":" not in line:
            raise ResolveError(f"{path.name}:{lineno}: expected 'tierN: pkg ...'")
        key, rest = line.split(":", 1)
        key = key.strip()
        if not re.fullmatch(r"tier[1-9][0-9]*", key):
            raise ResolveError(f"{path.name}:{lineno}: invalid tier name {key!r}")
        if key in tiers:
            raise ResolveError(f"{path.name}:{lineno}: duplicate tier {key!r}")
        pkgs = rest.split()
        if not pkgs:
            raise ResolveError(f"{path.name}:{lineno}: tier {key!r} is empty")
        for pkg in pkgs:
            check_name(pkg, f"{path.name}:{lineno}")
        tiers[key] = pkgs
    if tuple(tiers.keys()) != EXPECTED_TIERS:
        raise ResolveError(
            f"{path}: tiers must be exactly {list(EXPECTED_TIERS)} in order; "
            f"got {list(tiers.keys())}"
        )
    return tiers


def load_termux_metadata(termux_dir: Path):
    scripts_dir = termux_dir / "scripts"
    packages_dir = termux_dir / "packages"
    buildorder_path = scripts_dir / "buildorder.py"
    if not buildorder_path.is_file():
        raise ResolveError(f"termux-packages checkout missing {buildorder_path}")
    if not packages_dir.is_dir():
        raise ResolveError(f"termux-packages checkout missing {packages_dir}")

    # buildorder.py reads these at import time.
    os.environ["TERMUX_ARCH"] = ARCH
    os.environ["TERMUX_PACKAGE_LIBRARY"] = "bionic"
    os.environ["TERMUX_GLOBAL_LIBRARY"] = "false"

    spec = importlib.util.spec_from_file_location("antimatter_tp_buildorder", buildorder_path)
    if spec is None or spec.loader is None:
        raise ResolveError(f"cannot import {buildorder_path}")
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)

    pkgs_map = mod.read_packages_from_directories([str(packages_dir)], False, False)

    main_by_name = {}
    subpkg_by_name = {}
    for entry in pkgs_map.values():
        if isinstance(entry, mod.TermuxPackage):
            main_by_name[entry.name] = entry
    for main in main_by_name.values():
        for sub in main.subpkgs:
            if sub.name in subpkg_by_name:
                raise ResolveError(f"duplicate subpackage {sub.name!r}")
            subpkg_by_name[sub.name] = sub
    # A subpackage name must not collide with a main package name.
    collisions = set(main_by_name) & set(subpkg_by_name)
    if collisions:
        raise ResolveError(f"name collisions between packages and subpackages: {sorted(collisions)}")
    if not main_by_name:
        raise ResolveError("no packages parsed from termux-packages")
    return mod, main_by_name, subpkg_by_name


def resolve_closure(roots, main_by_name, subpkg_by_name):
    included_mains: set[str] = set()
    included_subpkgs: set[str] = set()
    excluded: set[str] = set()

    queue = deque(roots)
    seen: set[str] = set()
    while queue:
        name = queue.popleft()
        if name in seen:
            continue
        seen.add(name)
        if name in EXCLUDED_PACKAGES:
            excluded.add(name)
            continue
        if name in subpkg_by_name:
            sub = subpkg_by_name[name]
            if name.endswith("-static"):
                raise ResolveError(f"static subpackage {name!r} is not supported in bootstrap")
            if name not in included_subpkgs:
                included_subpkgs.add(name)
                for dep in sorted(sub.deps):
                    queue.append(dep)
            continue
        if name in main_by_name:
            main = main_by_name[name]
            if name not in included_mains:
                included_mains.add(name)
                for dep in sorted(main.deps):
                    queue.append(dep)
            continue
        raise ResolveError(f"package {name!r} not found in termux-packages (arch {ARCH})")

    if not included_mains:
        raise ResolveError("dependency closure is empty")
    return included_mains, included_subpkgs, excluded


def build_edges(included_mains, included_subpkgs, main_by_name, subpkg_by_name):
    """Return provider-main -> dependent-main edges for build ordering."""

    def provider(dep: str) -> str | None:
        if dep in EXCLUDED_PACKAGES:
            return None
        if dep in main_by_name:
            return dep
        if dep in subpkg_by_name:
            return subpkg_by_name[dep].parent.name
        raise ResolveError(f"dependency {dep!r} missing from termux-packages")

    deps_of: dict[str, set[str]] = {name: set() for name in included_mains}
    for name in sorted(included_mains):
        for dep in main_by_name[name].deps:
            prov = provider(dep)
            if prov is None:
                continue
            if prov not in included_mains:
                raise ResolveError(f"{name} depends on {dep!r} whose provider {prov!r} is not in closure")
            if prov != name:
                deps_of[name].add(prov)
    for sub_name in sorted(included_subpkgs):
        parent_name = subpkg_by_name[sub_name].parent.name
        if parent_name not in included_mains:
            raise ResolveError(f"subpackage {sub_name} parent {parent_name} missing from closure")
        for dep in subpkg_by_name[sub_name].deps:
            prov = provider(dep)
            if prov is None:
                continue
            if prov not in included_mains:
                raise ResolveError(f"{sub_name} depends on {dep!r} whose provider {prov!r} is not in closure")
            if prov != parent_name:
                deps_of[parent_name].add(prov)
    return deps_of


def validate_tiers(tiers, included_mains, deps_of):
    flat = [pkg for key in EXPECTED_TIERS for pkg in tiers[key]]
    if len(flat) != len(set(flat)):
        dupes = sorted({p for p in flat if flat.count(p) > 1})
        raise ResolveError(f"packages listed in multiple tiers: {dupes}")
    listed = set(flat)
    missing = sorted(included_mains - listed)
    extra = sorted(listed - included_mains)
    if missing or extra:
        raise ResolveError(
            "tiers.txt must match the resolved closure exactly; "
            f"missing from tiers: {missing}; not in closure: {extra}"
        )
    seen: set[str] = set()
    for pkg in flat:
        for prov in sorted(deps_of[pkg]):
            if prov not in seen:
                raise ResolveError(
                    f"tier order invalid: {pkg!r} is built before its dependency {prov!r}"
                )
        seen.add(pkg)


def compute_inputs_hash(bootstrap_dir: Path) -> str:
    digest = hashlib.sha256()
    for name in HASH_INPUTS:
        path = bootstrap_dir / name
        if not path.is_file():
            raise ResolveError(f"missing hashed input {path}")
        digest.update(name.encode("utf-8"))
        digest.update(b"\0")
        digest.update(path.read_bytes())
        digest.update(b"\0")
    return digest.hexdigest()[:16]


def main() -> int:
    bootstrap_dir = Path(__file__).resolve().parent
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--termux-dir", required=True, help="termux-packages checkout")
    parser.add_argument("--packages-file", default=str(bootstrap_dir / "packages.txt"))
    parser.add_argument("--tiers-file", default=str(bootstrap_dir / "tiers.txt"))
    parser.add_argument("--commit-file", default=str(bootstrap_dir / "termux-packages.commit"))
    parser.add_argument("--image-file", default=str(bootstrap_dir / "builder-image.txt"))
    parser.add_argument("--json-out", help="write the resolved plan JSON here")
    parser.add_argument("--github-output", help="append step outputs to this GitHub output file")
    args = parser.parse_args()

    try:
        roots = parse_name_list(Path(args.packages_file))
        tiers = parse_tiers(Path(args.tiers_file))
        commit = Path(args.commit_file).read_text(encoding="utf-8").strip()
        if not re.fullmatch(r"[0-9a-f]{40}", commit):
            raise ResolveError(f"invalid termux-packages commit: {commit!r}")
        image = Path(args.image_file).read_text(encoding="utf-8").strip()
        if not image or "\n" in image:
            raise ResolveError("builder-image.txt must contain exactly one image reference")
        if "@sha256:" not in image:
            raise ResolveError("builder image must be pinned by digest (@sha256:...)")

        _mod, main_by_name, subpkg_by_name = load_termux_metadata(Path(args.termux_dir))
        included_mains, included_subpkgs, excluded = resolve_closure(
            roots, main_by_name, subpkg_by_name
        )
        deps_of = build_edges(included_mains, included_subpkgs, main_by_name, subpkg_by_name)
        validate_tiers(tiers, included_mains, deps_of)
        inputs_hash = compute_inputs_hash(bootstrap_dir)
    except ResolveError as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1

    deb_names = sorted(included_mains | included_subpkgs)
    plan = {
        "app_package": APP_PACKAGE,
        "prefix": PREFIX,
        "arch": ARCH,
        "roots": roots,
        "excluded_packages": sorted(excluded),
        "included_mains": sorted(included_mains),
        "included_subpackages": sorted(included_subpkgs),
        "deb_names": deb_names,
        "tiers": {key: tiers[key] for key in EXPECTED_TIERS},
        "dependencies": {name: sorted(deps_of[name]) for name in sorted(deps_of)},
        "termux_packages_commit": commit,
        "builder_image": image,
        "inputs_hash": inputs_hash,
    }

    if args.json_out:
        out = Path(args.json_out)
        out.parent.mkdir(parents=True, exist_ok=True)
        out.write_text(json.dumps(plan, indent=2, sort_keys=True) + "\n", encoding="utf-8")

    if args.github_output:
        lines = [
            f"commit={commit}",
            f"commit8={commit[:8]}",
            f"image={image}",
            f"inputs_hash={inputs_hash}",
            f"deb_names={' '.join(deb_names)}",
            f"roots={' '.join(roots)}",
            f"plan_json={json.dumps(plan, separators=(',', ':'), sort_keys=True)}",
        ]
        for key in EXPECTED_TIERS:
            lines.append(f"{key}_packages={' '.join(tiers[key])}")
        with open(args.github_output, "a", encoding="utf-8") as fh:
            for line in lines:
                fh.write(line + "\n")

    print(f"termux-packages commit: {commit}")
    print(f"builder image: {image}")
    print(f"inputs hash: {inputs_hash}")
    print(f"roots: {' '.join(roots)}")
    print(f"excluded: {' '.join(sorted(excluded)) or '(none)'}")
    print(f"main packages ({len(included_mains)}): {' '.join(sorted(included_mains))}")
    print(f"subpackages ({len(included_subpkgs)}): {' '.join(sorted(included_subpkgs))}")
    print(f"expected debs ({len(deb_names)}): {' '.join(deb_names)}")
    for key in EXPECTED_TIERS:
        print(f"  {key} ({len(tiers[key])}): {' '.join(tiers[key])}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
