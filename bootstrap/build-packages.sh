#!/usr/bin/env bash
# Build one tier of Termux packages inside the pinned package-builder image.
#
# Expected container layout (see .github/workflows/bootstrap.yml):
#   /antimatter                    read-only mount of this repository
#   /home/builder/termux-packages  termux-packages checkout at the pinned commit
#   /data                          persistent bootstrap state:
#                                    data/data/me.shadow.antimatter/files/usr (live prefix)
#                                    data/data/.built-packages (per-package built markers)
#                                    data/output (*.deb output)
#
# Usage: build-packages.sh <package> [<package>...]
# Packages must be passed in tier/dependency build order.
set -euo pipefail

if [[ $# -eq 0 ]]; then
  echo "usage: $0 <package> [<package>...]" >&2
  exit 2
fi

export HOME=/home/builder
# Keep the scratch tree under /home/builder/.termux-build: the AppArmor profile
# loaded by run-package-builder.sh only allows fuse-overlayfs mounts there.
export TERMUX_TOPDIR=/home/builder/.termux-build
export TMPDIR=/home/builder/.termux-build/tmp
export TERMUX_PACKAGES_OFFLINE=false

mkdir -p "$HOME/.config/termux" "$TERMUX_TOPDIR" "$TMPDIR" \
  /data/output /data/data/.built-packages \
  /data/data/me.shadow.antimatter/files/usr \
  /data/data/me.shadow.antimatter/files/home

# Make termux-packages build for me.shadow.antimatter instead of com.termux.
install -m 600 /antimatter/bootstrap/termuxrc.sh "$HOME/.config/termux/termuxrc.sh"

cd /home/builder/termux-packages
git config --global --add safe.directory /home/builder/termux-packages

# Fail fast if the application-package override did not take effect.
resolved_prefix="$(bash -c 'source scripts/properties.sh >/dev/null 2>&1; printf "%s" "$TERMUX_PREFIX"')"
if [[ "$resolved_prefix" != "/data/data/me.shadow.antimatter/files/usr" ]]; then
  echo "ERROR: TERMUX_PREFIX resolved to '$resolved_prefix'" >&2
  exit 1
fi

# Apply Antimatter-local patches to the pinned upstream checkout. Patches are
# committed under bootstrap/patches and included in the cache inputs hash.
shopt -s nullglob
for patch_file in /antimatter/bootstrap/patches/*.patch; do
  echo "Applying local patch: $(basename "$patch_file")"
  git apply --check "$patch_file"
  git apply "$patch_file"
done
shopt -u nullglob

echo "Building packages for me.shadow.antimatter (aarch64): $*"
# -s: dependencies are already built in earlier tiers and present in the live
#     prefix restored from cache; never download prebuilt binaries from the
#     official Termux repository (which would contain com.termux paths).
# -o: write built debs to the persistent /data/output directory.
exec ./build-package.sh -s -a aarch64 -o /data/output "$@"
