#!/usr/bin/env bash
# Host-side wrapper that runs bootstrap/build-packages.sh inside the pinned
# termux package-builder image with the privileges its toolchain setup needs.
#
# Usage: run-package-builder.sh <termux-packages-dir> <package> [<package>...]
#
# Environment:
#   IMAGE        pinned builder image reference (pinned by digest)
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

# Apply Antimatter-local patches to the pinned checkout on the host. The
# restricted AppArmor profile allows the container to write only under
# output/, so the checkout is effectively read-only inside the container.
shopt -s nullglob
for patch_file in "$PWD/bootstrap/patches"/*.patch; do
  echo "Applying local patch: $(basename "$patch_file")"
  git -C "$TP_DIR" apply --check "$patch_file"
  git -C "$TP_DIR" apply "$patch_file"
done
shopt -u nullglob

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

# Ubuntu 24.04+ no longer honours apparmor=unconfined for FUSE mounts, so load
# the same restricted AppArmor profile that termux-packages' run-docker.sh uses.
# It permits fuse-overlayfs mounts only under /home/builder/.termux-build/.
APPARMOR_PROFILE_NAME="antimatter-builder"
DOCKER_SECURITY_OPTS=(--security-opt "seccomp=$SECCOMP_PROFILE")
if command -v apparmor_parser >/dev/null 2>&1 && sudo aa-status --enabled >/dev/null 2>&1; then
  APPARMOR_PROFILE_SRC="$TP_DIR/scripts/profile-restricted.apparmor"
  if [[ ! -f "$APPARMOR_PROFILE_SRC" ]]; then
    echo "ERROR: missing AppArmor profile $APPARMOR_PROFILE_SRC" >&2
    exit 1
  fi
  APPARMOR_PROFILE_TMP="$(mktemp)"
  trap 'rm -f "$APPARMOR_PROFILE_TMP"' EXIT
  sed "s/{{CONTAINER_NAME}}/$APPARMOR_PROFILE_NAME/g" "$APPARMOR_PROFILE_SRC" > "$APPARMOR_PROFILE_TMP"
  sudo apparmor_parser -rK "$APPARMOR_PROFILE_TMP"
  DOCKER_SECURITY_OPTS+=(--security-opt "apparmor=_custom-termux-package-builder-$APPARMOR_PROFILE_NAME")
else
  echo "WARNING: AppArmor is unavailable; using Docker's default profile" >&2
fi

# Host paths used by .github/workflows/bootstrap.yml are relative to
# ci-data/data, which is mounted at /data inside the container:
#   container /data/data/.built-packages            -> ci-data/data/data/.built-packages
#   container /data/data/me.shadow.antimatter/...   -> ci-data/data/data/me.shadow.antimatter/...
#   container /data/output                          -> ci-data/data/output
mkdir -p ci-data/data

echo "Running builder image: $IMAGE"
echo "Packages: $*"
docker run --rm --init \
  --user 1001:1001 \
  -e HOME=/home/builder \
  --device /dev/fuse \
  --cap-add CAP_SYS_ADMIN \
  "${DOCKER_SECURITY_OPTS[@]}" \
  -v "$PWD:/antimatter:ro" \
  -v "$TP_DIR:/home/builder/termux-packages" \
  -v "$PWD/ci-data/data:/data" \
  "$IMAGE" \
  bash "/antimatter/${BOOTSTRAP_SCRIPT:-bootstrap/build-packages.sh}" "$@"
