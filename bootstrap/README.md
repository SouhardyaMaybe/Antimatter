# Antimatter bootstrap userland and APT repository

This directory contains the sources and CI build scripts for the Phase 2
bootstrap userland bundled with Antimatter and its signed APT repository:

- Root packages: `bash`, `bash-completion`, `coreutils`, `git`, `curl`,
  `ca-certificates`, `dash` (provides `/bin/sh`), `termux-licenses`,
  `nodejs-lts`, `python`, `openssh`, `ripgrep`, `make`, `tar`, `unzip`,
  `grep`, `sed`, `gawk`, `findutils`, `apt`, and `dpkg`, plus their runtime
  dependency closure: **96 `.deb` packages** (88 main packages and 8
  subpackages). `termux-tools` is deliberately excluded. `bash-completion` is
  an explicit root (it also happens to be a build dependency of `p11-kit`) so
  interactive completion cannot silently drop out of the closure.
- Built from source with [termux-packages](https://github.com/termux/termux-packages)
  at the commit in `termux-packages.commit` for the app package
  `me.shadow.antimatter` and installed under
  `/data/data/me.shadow.antimatter/files/usr`.
- No prebuilt Termux binaries are downloaded or prefix-rewritten.
- The built packages are also published in a signed APT repository on GitHub
  Pages at <https://souhardyamaybe.github.io/Antimatter/apt>. The app's
  `etc/apt/sources.list` points only at this repository.

## Build and signing flow

`.github/workflows/bootstrap.yml` runs:

1. `plan`: resolves the dependency closure from the pinned termux-packages
   checkout, validates the 11 build tiers, and computes the cache input hash.
2. `tier1`–`tier11`: builds each tier in the pinned package-builder image (one
   reusable workflow job per tier), caching `ci-data` state between tiers.
   `nodejs-lts` is isolated in tier 5 because its source build takes over two
   hours on a cold cache; the other tiers cover base libraries,
   bash/openssl, coreutils/network libs/libcurl, git, dpkg/openssh/curl
   components, python, git-adjacent libs, docbook/gnutls/libxslt,
   docbook-xsl/gnupg, and apt.
3. `assemble`: assembles the deterministic bootstrap archive, injects the
   Antimatter APT configuration and keyring, seeds dpkg metadata, builds the
   APT repository, signs it, verifies both outputs locally, uploads the Pages
   artifact, and publishes the rolling prerelease assets.
4. `deploy-pages`: deploys the signed repository to GitHub Pages.
5. `verify`: independently downloads the published release assets and verifies
   them, then verifies the live signed APT repository and every included deb.

Local patches in `bootstrap/patches/` are applied on the host checkout by
`run-package-builder.sh` before the container starts (the restricted AppArmor
profile does not allow writing the source tree inside the container):

- `bash-remove-termux-tools-dependency.patch` removes bash's runtime
  dependency on the excluded `termux-tools` package.
- `openssh-sv-ssh-agent-remove-termux-path.patch` removes a `com.termux` path
  from an OpenSSH service comment.

## APT repository

- Base URL: <https://souhardyamaybe.github.io/Antimatter/apt>
- Suite/component/architecture: `stable main aarch64`
- Layout: `pool/main/<package>/<deb>` plus
  `dists/stable/main/binary-aarch64/{Packages,Packages.gz}`,
  `dists/stable/{Release,Release.gpg,InRelease}`, and a small `index.html`
  page (all under `/apt` on the Pages site).
- Signing: `sign_apt_repo.sh` imports `APT_REPO_GPG_PRIVATE_KEY` into a
  temporary `GNUPGHOME`, uses `APT_REPO_GPG_PASSPHRASE` from GitHub Secrets,
  and signs `Release` (clearsigned `InRelease` plus detached `Release.gpg`).
  The private key and passphrase exist only in GitHub Secrets and a backup
  outside the repository; the committed public keyring is
  `apt/antimatter-archive-keyring.gpg` (fingerprint
  `4EE773B88E983D6ADE54C70B20C9C96A6E7D847C`).
- The archive's `etc/apt/sources.list` (mode `0600`) contains exactly:

  ```
  deb [signed-by=/data/data/me.shadow.antimatter/files/usr/etc/apt/trusted.gpg.d/antimatter-archive-keyring.gpg] https://souhardyamaybe.github.io/Antimatter/apt stable main
  ```

- No Termux repository entries or Termux keyring files are included.
  `termux-keyring` payloads (`share/termux-keyring/`, `share/pacman/keyrings/`)
  are pruned.
- `var/lib/dpkg/status`, `var/lib/dpkg/available`, and per-package `info/`
  metadata are seeded for all 96 packages so `dpkg` and `apt` recognize the
  installed userland and can resolve upgrades/reinstalls from the signed
  repository.

## Files

| File | Purpose |
|------|---------|
| `packages.txt` | Root packages included in the bootstrap userland |
| `tiers.txt` | Validated build tiers (dependency order, one job per tier) |
| `termux-packages.commit` | Pinned termux-packages commit built in CI |
| `builder-image.txt` | Pinned `ghcr.io/termux/package-builder` image digest |
| `termuxrc.sh` | Overrides termux-packages' app package/prefix to `me.shadow.antimatter` |
| `patches/` | Local source patches applied on the host before building |
| `resolve_packages.py` | Resolves the dependency closure from the pinned termux-packages checkout, validates `tiers.txt`, and computes the cache input hash |
| `build-packages.sh` | Runs inside the builder container: installs `termuxrc.sh` and invokes `build-package.sh -s -a aarch64 -o /data/output` |
| `run-package-builder.sh` | Host-side wrapper applying local patches, then running the builder container with `/dev/fuse`, `CAP_SYS_ADMIN`, the upstream seccomp profile and the restricted AppArmor profile required by `fuse-overlayfs` |
| `assemble.py` | Selects expected `.deb`s, rejects unsafe/unexpected contents and any `com.termux` path or byte sequence, injects APT/dpkg state, writes deterministic `bootstrap-aarch64.zip`, `SYMLINKS.txt`, `PERMISSIONS.txt`, `DIRECTORIES.txt`, and the `.sha256` sidecar |
| `build_apt_repo.py` | Builds the unsigned APT repository (copying expected debs into the pool, generating `Packages`, `Packages.gz`, `Release`, and `index.html`) |
| `sign_apt_repo.sh` | Signs `Release` as `InRelease` and `Release.gpg` using GitHub Secrets |
| `verify_bootstrap.py` | Independently re-verifies the published release asset (SHA-256, zip integrity, metadata consistency, required files/directories, AArch64 ELF headers, rewritten shebangs, no `com.termux` strings, APT config and dpkg metadata consistency) |
| `verify_apt_repo.py` | Verifies a local or live APT repository, its GPG signatures with the committed keyring, metadata, closure, and every deb hash/control |
| `apt/antimatter-archive-keyring.gpg` | Public APT repository signing keyring |

## Archive format

`bootstrap-aarch64.zip` unpacks relative to the prefix
`/data/data/me.shadow.antimatter/files/usr`:

- Regular files at their prefix-relative paths, including injected
  `etc/apt/sources.list`, `etc/apt/trusted.gpg.d/antimatter-archive-keyring.gpg`,
  and seeded dpkg metadata under `var/lib/dpkg/`.
- `PERMISSIONS.txt`: `<4-digit octal> <path>` for every regular file.
- `SYMLINKS.txt`: `<target>←<path>` for every symlink, where path is
  prefix-relative and target is relative or an allowed absolute path under the
  prefix or `/system/`.
- `DIRECTORIES.txt`: prefix-relative directories (including empty runtime
  directories such as `etc/tls/certs`, apt state/cache directories, dpkg state
  directories, `tmp`, and `var/run`). There are no directory entries in the
  zip itself; the app creates listed directories with mode `0700`.
- The archive currently contains 10,448 regular files, 466 directories, 2,662
  symlinks, and 96 seeded dpkg package records.

The archive and its `.sha256` sidecar are published as assets of the rolling
prerelease tag [`bootstrap`](https://github.com/SouhardyaMaybe/Antimatter/releases/tag/bootstrap)
by `.github/workflows/bootstrap.yml` (manual dispatch or changes under
`bootstrap/`). The CI jobs also package the downloaded assets into the app.

## Runtime environment

The bundled `bash` reads its prefix-rewritten `etc/profile` as a login shell
(`bash -l` in the terminal PTY). `etc/profile` sources `etc/profile.d/*.sh` and,
for interactive non-POSIX Bash, `etc/bash.bashrc`; both
`etc/profile.d/bash_completion.sh` and `etc/bash.bashrc` source
`share/bash-completion/bash_completion`, with completion scripts under
`share/bash-completion/` and `etc/bash_completion.d/` (including Git's
completion). `bootstrap/verify_bootstrap.py` checks the package and those
profile sourcing paths in the published archive.

Antimatter starts userland processes (the installer smoke test, `CommandRunner`, and the PTY terminal launcher) with only these environment variables:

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
`files/usr.staging`, applies permissions, symlinks, and directories, swaps it
into `files/usr` atomically, runs a smoke test covering the installed tools
(`bash`, `git`, `curl`, `ls`, `node`, `python3`, `ssh`, `rg`, `make`, `tar`,
`unzip`, `grep`, `sed`, `gawk`, `find`, `apt`, `apt-get`, `dpkg`, plus
directory/APT/dpkg checks), and rolls back to the previous prefix if the smoke
test fails. On an app update whose bundled archive SHA differs from the
installed marker, the same flow upgrades the userland with upgrade progress
and wording; `files/home` and projects are preserved. Before swapping the new
prefix into place, `UserlandPreserver` carries installed packages outside the
bundled set into `files/usr.staging`: it copies their `var/lib/dpkg/info/`
metadata (list, md5sums, conffiles, maintainer scripts, triggers, shlibs,
symbols, templates, config), the payload files/symlinks/directories listed in
`.list` without overwriting bundled files, appends their dpkg status stanzas,
and keeps `var/lib/apt/extended_states` if missing. The bundled 96 packages are
always reset to the versions shipped in the app update (local upgrades of
bundled packages are not preserved), and extra package files that collide with
bundled paths keep the bundled version. The Phase 3 terminal workspace replaces
the former temporary command screen: it starts the bundled `bash -l` in a real
PTY with the seven launcher environment variables above (the shell may add its
own variables such as `PWD`/`SHLVL` afterwards) and stores projects under
`files/projects`.

## Test-only x86_64 emulator bootstrap

Production `packages.txt`, `tiers.txt`, `resolve_packages.py`,
`build-packages.sh` and the local patches above are unchanged and still
resolve exactly 96 aarch64 debs (`inputs_hash` `0119f07bd571662b`). For the
x86_64 API 28 emulator instrumented tests, `build.yml` separately builds a
minimal test-only bootstrap from `test-packages.txt` and `test-tiers.txt`:

- 15 main packages, 0 subpackages, 4 tiers: `bash`, `bash-completion`,
  `coreutils` and their runtime closure (`ca-certificates`,
  `libandroid-support`, `libc++`, `libiconv`, `ncurses`, `pcre2`, `zlib`,
  `libandroid-selinux`, `libgmp`, `openssl3`, `readline`, `openssl`).
- `resolve_test_packages.py` validates the closure and prints its plan
  `inputs_hash` `20f2c63886f33391`; `build-test-packages.sh` runs the same builder image
  against `test-tier1`..`test-tier4`; `assemble_test.py` packages the debs as
  `bootstrap-test-x86_64.zip` with the same `PERMISSIONS.txt`/`SYMLINKS.txt`/
  `DIRECTORIES.txt` format.
- CI stages the archive as the androidTest asset
  `android/app/src/androidTest/assets/bootstrap-test-x86_64.zip`; it is never
  packaged into the production debug/release APK. `RealPtyBootstrap` extracts
  it into the test app's private `/data/data/me.shadow.antimatter/files/usr`
  during instrumentation tests, allowing `RealTerminalPtyTest` to run the
  production Rust PTY code with a real x86_64 bash.

| File | Purpose |
|------|---------|
| `test-packages.txt` | Root packages for the minimal x86_64 test-only userland |
| `test-tiers.txt` | Validated build tiers for the test closure (4 tiers) |
| `resolve_test_packages.py` | Resolves and validates the test closure; computes its plan `inputs_hash` |
| `build-test-packages.sh` | Builder-container entry point for test tiers |
| `assemble_test.py` | Assembles `bootstrap-test-x86_64.zip` and the test metadata files |

## Licensing and source

Antimatter's userland is built from open-source packages in termux-packages at
the commit in `termux-packages.commit`, plus the local patches in
`patches/`; the exact build scripts and patches are those sources. The built
archive includes license texts under `share/LICENSES/` (25 files, including
`GPL-2.0.txt`, `GPL-3.0.txt`, `LGPL-2.1.txt`, `LGPL-3.0.txt`, and
`AGPL-3.0.txt` for GPL-family components such as `bash`, `git`, `make`, `tar`,
`grep`, `sed`, `gawk`, `findutils`, `dpkg`, `gnupg`, and `apt`). Antimatter's
own build scripts in this directory are provided to reproduce the build and to
satisfy source-availability requirements for the GPL-licensed components.
`Antimatter` itself is a separate application and is not affiliated with or
endorsed by the Termux project.
