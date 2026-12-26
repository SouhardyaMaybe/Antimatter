#!/usr/bin/env bash
# Host-side wrapper that runs bootstrap/build-packages.sh inside the pinned
# termux package-builder image with the privileges its toolchain setup needs.
#
# Usage: run-package-builder.sh <termux-packages-dir> <package> [<package>...]
#
# Environment:
#   IMAGE        pinned builder image reference (builtin-image digest)
#   SCRATCH_DIR  host scratch directory (mounted at /work in the container)
#
# The build toolchain is mounted with fuse-overlayfs (see termux-packages
# scripts/build/toolchain/termux_setup_toolchain_30.sh), so the container needs
# /dev/fuse, CAP_SYS_ADMIN and the seccomp profile from upstream run-docker.sh.
set -euo pipefail

if [[ $# -lt 2 ]]; then
  echo "usage: $0 <termux-packages-dir> <package> [<package>...]" >&2
  exit 2
fi

TP_DIR="$1"
shift
: "${IMAGE:?IMAGE must be set to the pinned builder image}"
: "${SCRATCH_DIR:?SCRATCH_DIR must be set}"

# Make sure the FUSE device exists on the runner (GitHub-hosted runners are
# full VMs; the module is normally loaded already).
if [[ ! -e /dev/fuse ]]; then
  sudo modprobe fuse 2>/dev/null || true
fi
if [[ ! -e /dev/fuse ]]; then
  sudo mknod -m 666 /dev/fuse c 10 229 2>/dev/null || true
fi
if [[ ! -e /dev/fuse ]]; then
  echo "ERROR: /dev/fuse is unavailable; the Termux toolchain requires fuse-overlayfs" >&2
  exit 1
fi
ls -l /dev/fuse

SECCOMP_PROFILE="$TP_DIR/scripts/profile.json"
if [[ ! -f "$SECCOMP_PROFILE" ]]; then
  echo "ERROR: missing seccomp profile $SECCOMP_PROFILE" >&2
  exit 1
fi

mkdir -p ci-data "$SCRATCH_DIR/work"

echo "Running builder image: $IMAGE"
echo "Packages: $*"
docker run --rm --init \
  --user 1001:1001 \
  -e HOME=/home/builder \
  --device /dev/fuse \
  --cap-add CAP_SYS_ADMIN \
  --security-opt "seccomp=$SECCOMP_PROFILE" \
  --security-opt apparmor=unconfined \
  -v "$PWD:/antimatter:ro" \
  -v "$TP_DIR:/home/builder/termux-packages" \
  -v "$SCRATCH_DIR/work:/work" \
  -v "$PWD/ci-data:/data" \
  "$IMAGE" \
  bash /antimatter/bootstrap/build-packages.sh "$@"
