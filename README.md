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

## Build

All builds run in GitHub Actions. Locally, only edit files and run git/gh commands.

- `build.yml` — push/PR: fmt, clippy, tests, lint, debug APK, instrumented emulator test
- `bootstrap.yml` — manual/on package-list change: builds userland, publishes release asset + SHA-256
- `release.yml` — tag v*: signed release APK + checksums

## Status

See [docs/STATUS.md](docs/STATUS.md) for current phase status and [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) for architecture details.

## License

See individual component licenses. Much of the userland is GPL; notices and source/build scripts are included.
