# Antimatter

On-device agentic coding app for Android.

**Package**: `me.shadow.antimatter`  
**Author**: Souhardya

## Overview

Antimatter is an autonomous AI development environment for Android. It runs a Rust agent engine inside the app with a bundled Bionic userland, providing a full PTY terminal, Git, and agentic coding capabilities entirely on-device—no Google binaries, glibc loader, PRoot, chroot, VM, or Termux app required.

## Tech Stack

- **Core**: Rust (tokio, reqwest with rustls, serde, rusqlite, tracing)
- **Bridge**: UniFFI (Kotlin bindings generated in CI)
- **UI**: Kotlin, Jetpack Compose, Material 3, coroutines
- **Native build**: cargo-ndk, arm64-v8a only, LTO, strip, panic=unwind
- **Build**: GitHub Actions only (debug and release variants)

## Bootstrap userland (Phase 2)

A minimal aarch64 userland (`bash`, `coreutils`, `git`, `curl`, `ca-certificates`, plus `dash` for `/bin/sh`, `termux-licenses` for license texts, and their runtime dependency closure) is built from source in CI from pinned [termux-packages](https://github.com/termux/termux-packages) for the app package `me.shadow.antimatter` under `/data/data/me.shadow.antimatter/files/usr`. No prebuilt Termux binaries are downloaded and no prefixes are rewritten.

- `bootstrap.yml` builds tiers 1-4 of packages in the pinned package-builder image, publishes `bootstrap-aarch64.zip` + `bootstrap-aarch64.zip.sha256` on the rolling `bootstrap` prerelease, and verifies the published assets in a separate job (including failing on any `com.termux` path/byte in the archive).
- On first launch on an arm64 device, the app verifies the bundled archive's SHA-256, extracts into `files/usr.staging`, applies permissions and symlinks, swaps it atomically into `files/usr`, runs a smoke test (`bash`, `git`, `curl`, `ls`) and rolls back on failure; the UI shows install progress and a Retry button on failure (retryable).
- Commands run through the bundled `bash` with a clean environment:
  `HOME=.../files/home`, `PREFIX=.../files/usr`, `PATH=.../files/usr/bin:/system/bin`, `TMPDIR=.../files/usr/tmp`, `TERM=xterm-256color`, `LANG=C.UTF-8`, `SSL_CERT_FILE=.../files/usr/etc/tls/cert.pem`.
- A temporary command screen lets you type a command and see its output (30 s timeout, 64 KiB output cap).

On non-arm64 devices (including the x86_64 CI emulator), no userland is installed or executed; the app shows an unsupported-ABI message and keeps "Hello from Antimatter" visible.

`nodejs-lts` and the remaining packages are added only after this minimal bootstrap is verified on a physical arm64 device.

See [bootstrap/README.md](bootstrap/README.md) for the build scripts, package list, archive format, runtime environment, and source/licensing details.

## Signing

Release builds (`release.yml`, tag `v*`) sign the APK with a PKCS12 keystore stored base64-encoded in GitHub Secrets (`KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`). The workflow decodes it into `$RUNNER_TEMP/signing/` (never into the repository), signs via AGP injected signing properties, removes the decoded file, and verifies the APK with `apksigner`. The keystore backup is kept outside the repository and is not committed.

## Build

All builds run in GitHub Actions. Locally, only edit files and run git/gh commands.

- `build.yml` — push/PR: fmt, clippy, tests, lint, debug APK, instrumented emulator test
- `bootstrap.yml` — manual/on package-list change: builds userland, publishes release asset + SHA-256
- `release.yml` — tag v*: signed release APK + checksums

## Status

See [docs/STATUS.md](docs/STATUS.md) for current phase status and [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) for architecture details.

## License

See individual component licenses. Much of the userland is GPL; notices and source/build scripts are included in [bootstrap/](bootstrap/README.md) and in the archive's `share/LICENSES/`.
