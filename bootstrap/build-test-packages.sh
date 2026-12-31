#!/usr/bin/env bash
# Build one tier of the minimal x86_64 Termux packages used only by emulator tests.
# The production aarch64 build lives in build-packages.sh and is unaffected.
set -euo pipefail

if [[ $# -eq 0 ]]; then
  echo "usage: $0 <package> [<package>...]" >&2
  exit 2
fi

export HOME=/home/builder
export TERMUX_TOPDIR=/home/builder/.termux-build
export TMPDIR=/home/builder/.termux-build/tmp
export TERMUX_PACKAGES_OFFLINE=false

mkdir -p "$HOME/.config/termux" "$TERMUX_TOPDIR" "$TMPDIR" \
  /data/output /data/data/.built-packages \
  /data/data/me.shadow.antimatter/files/usr \
  /data/data/me.shadow.antimatter/files/home

install -m 600 /antimatter/bootstrap/termuxrc.sh "$HOME/.config/termux/termuxrc.sh"

cd /home/builder/termux-packages
git config --global --add safe.directory /home/builder/termux-packages

resolved_prefix="$(bash -c 'source scripts/properties.sh >/dev/null 2>&1; printf "%s" "$TERMUX_PREFIX"')"
if [[ "$resolved_prefix" != "/data/data/me.shadow.antimatter/files/usr" ]]; then
  echo "ERROR: TERMUX_PREFIX resolved to '$resolved_prefix'" >&2
  exit 1
fi

echo "Building test-only packages for me.shadow.antimatter (x86_64): $*"
exec ./build-package.sh -s -a x86_64 -o /data/output "$@"
