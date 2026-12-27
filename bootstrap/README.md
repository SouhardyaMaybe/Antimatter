# Antimatter minimal bootstrap userland

This directory contains the sources and CI build scripts for the Phase 2
minimal bootstrap userland bundled with Antimatter:

- `bash`, `coreutils`, `git`, `curl`, `ca-certificates`, `dash` (provides
  `/bin/sh`) and `termux-licenses` (license texts), plus their runtime
  dependency closure.
- Built from source with [termux-packages](https://github.com/termux/termux-packages)
  for the app package `me.shadow.antimatter` and installed under
  `/data/data/me.shadow.antimatter/files/usr`.
- No prebuilt Termux binaries are downloaded or prefix-rewritten.

`nodejs-lts` and the remaining Phase 2 packages are added only after this
minimal bootstrap has been verified on a real arm64 device.

## Files

| File | Purpose |
|------|---------|
| `packages.txt` | Root packages included in the minimal bootstrap |
| `tiers.txt` | Validated build tiers (dependency order, one job per tier) |
| `termux-packages.commit` | Pinned termux-packages commit built in CI |
| `builder-image.txt` | Pinned `ghcr.io/termux/package-builder` image digest |
| `termuxrc.sh` | Overrides termux-packages' app package/prefix to `me.shadow.antimatter` |
| `resolve_packages.py` | Resolves the dependency closure from the pinned termux-packages checkout, validates `tiers.txt` and computes the cache input hash |
| `build-packages.sh` | Runs inside the builder container: installs `termuxrc.sh` and invokes `build-package.sh -s -a aarch64 -o /data/output` |
| `run-package-builder.sh` | Host-side wrapper adding `/dev/fuse`, `CAP_SYS_ADMIN`, the upstream seccomp profile and the restricted AppArmor profile required by `fuse-overlayfs` |
| `assemble.py` | Selects the expected `.deb`s, rejects unsafe/unexpected contents and any `com.termux` path or byte sequence, writes deterministic `bootstrap-aarch64.zip`, `SYMLINKS.txt`, `PERMISSIONS.txt` and the `.sha256` sidecar |
| `verify_bootstrap.py` | Independently re-verifies the published release asset (SHA-256, zip integrity, metadata consistency, required files, AArch64 ELF headers, rewritten shebangs, no `com.termux` strings) |

## Archive format

`bootstrap-aarch64.zip` unpacks relative to the prefix
`/data/data/me.shadow.antimatter/files/usr`:

- Regular files at their prefix-relative paths.
- `PERMISSIONS.txt`: `<4-digit octal> <path>` for every regular file.
- `SYMLINKS.txt`: `<target>←<path>` for every symlink, where path is
  prefix-relative and target is relative or an allowed absolute path under the
  prefix or `/system/`.
- Directories are not stored in the zip; the app creates them with mode `0700`.

The archive and its `.sha256` sidecar are published as assets of the rolling
prerelease tag [`bootstrap`](https://github.com/SouhardyaMaybe/Antimatter/releases/tag/bootstrap)
by `.github/workflows/bootstrap.yml` (manual dispatch or changes under
`bootstrap/`). The CI jobs also package the downloaded assets into the app.

## Runtime environment

The app runs userland commands with only these environment variables:

```
HOME=/data/data/me.shadow.antimatter/files/home
PREFIX=/data/data/me.shadow.antimatter/files/usr
PATH=/data/data/me.shadow.antimatter/files/usr/bin:/system/bin
TMPDIR=/data/data/me.shadow.antimatter/files/usr/tmp
TERM=xterm-256color
LANG=C.UTF-8
SSL_CERT_FILE=/data/data/me.shadow.antimatter/files/usr/etc/tls/cert.pem
```

On first run the app verifies the bundled archive's SHA-256, extracts it into
`files/usr.staging`, applies permissions and symlinks, swaps it into
`files/usr` atomically, runs a smoke test (`bash`, `git`, `curl`, `ls`), and
rolls back to the previous prefix if the smoke test fails. The temporary
command screen accepts a command, runs it through the bundled `bash` with the
clean environment above, and shows its output.

## Licensing and source

Antimatter's userland is built from open-source packages in termux-packages at
the commit in `termux-packages.commit`; the exact build scripts and patches are
those sources. The built archive includes license texts under
`share/LICENSES/` (including `GPL-3.0.txt` for `bash`, `git` and other GPL
components). Antimatter's own build scripts in this directory are provided to
reproduce the build and to satisfy source-availability requirements for the
GPL-licensed components. `Antimatter` itself is a separate application and is
not affiliated with or endorsed by the Termux project.
