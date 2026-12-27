#!/usr/bin/env bash
# Sign the APT repository Release metadata with the Antimatter repository key.
#
# Usage: sign_apt_repo.sh <apt-repo-dir>
#   <apt-repo-dir> contains dists/stable/Release (built by build_apt_repo.py).
#
# Required environment (from GitHub Secrets in CI; never logged):
#   APT_REPO_GPG_PRIVATE_KEY  ASCII-armored private signing key
#   APT_REPO_GPG_PASSPHRASE   passphrase for that key
#
# Writes dists/stable/Release.gpg (armored detached signature) and
# dists/stable/InRelease (clearsigned Release), using a temporary GNUPGHOME
# that is removed on exit.
set -euo pipefail

if [[ $# -ne 1 ]]; then
  echo "usage: $0 <apt-repo-dir>" >&2
  exit 2
fi

REPO_DIR="$1"
RELEASE="$REPO_DIR/dists/stable/Release"
if [[ ! -s "$RELEASE" ]]; then
  echo "ERROR: missing $RELEASE" >&2
  exit 1
fi
: "${APT_REPO_GPG_PRIVATE_KEY:?APT_REPO_GPG_PRIVATE_KEY is required}"
: "${APT_REPO_GPG_PASSPHRASE:?APT_REPO_GPG_PASSPHRASE is required}"

GNUPGHOME="$(mktemp -d)"
chmod 700 "$GNUPGHOME"
export GNUPGHOME
cleanup() {
  rm -rf "$GNUPGHOME"
}
trap cleanup EXIT

printf '%s' "$APT_REPO_GPG_PRIVATE_KEY" | gpg --batch --quiet --import
FPR="$(gpg --batch --with-colons --list-secret-keys |
  awk -F: '$1 == "sec" { want = 1; next } $1 == "fpr" && want { print $10; exit }')"
if [[ -z "$FPR" ]]; then
  echo "ERROR: no secret signing key found after import" >&2
  exit 1
fi
echo "Signing APT Release with key $FPR"

printf '%s' "$APT_REPO_GPG_PASSPHRASE" | gpg --batch --yes --quiet \
  --pinentry-mode loopback --passphrase-fd 0 \
  --local-user "$FPR" --digest-algo SHA256 --armor --detach-sign \
  --output "$REPO_DIR/dists/stable/Release.gpg" "$RELEASE"

printf '%s' "$APT_REPO_GPG_PASSPHRASE" | gpg --batch --yes --quiet \
  --pinentry-mode loopback --passphrase-fd 0 \
  --local-user "$FPR" --digest-algo SHA256 --clearsign \
  --output "$REPO_DIR/dists/stable/InRelease" "$RELEASE"

test -s "$REPO_DIR/dists/stable/Release.gpg"
test -s "$REPO_DIR/dists/stable/InRelease"
echo "Wrote Release.gpg and InRelease"
