# Antimatter Architecture

## Tech Stack

| Layer | Technology | Purpose |
|-------|-----------|---------|
| Core | Rust (tokio, reqwest+rustls, serde, rusqlite, tracing) | Agent loop, providers, tools, PTY, processes, storage |
| Bridge | UniFFI | Streaming events as typed callbacks between Rust and Kotlin |
| UI/Android | Kotlin, Jetpack Compose, Material 3, coroutines | App UI, no WebView for app UI |
| Native build | cargo-ndk, arm64-v8a only, LTO, strip, panic=unwind | Native library for Android |
| Userland | termux-packages for /data/data/me.shadow.antimatter/files/usr | Bash, coreutils, git, openssh, etc. |

## Build Configuration

- **Package ID**: `me.shadow.antimatter` (debug and release variants, no flavors)
- **minSdk**: 26
- **targetSdk**: 28
- **compileSdk**: Latest stable (35)
- **ABI**: arm64-v8a only
- **Build system**: Gradle 8.11 + cargo-ndk + UniFFI bindgen

## Build Pipeline

1. **Rust checks** (`rust-checks` job): `cargo fmt --check`, `cargo clippy --all-targets -- -D warnings`, `cargo test --all-targets`
2. **Android debug build** (`android-build` job): Builds `libantimatter.so` for arm64-v8a via cargo-ndk, generates UniFFI Kotlin bindings, assembles debug APK, verifies APK contains `lib/arm64-v8a/libantimatter.so`
3. **Instrumented test** (`android-instrumented-test` job): Builds `libantimatter.so` for x86_64 (test only), launches x86_64 emulator, runs `MainActivityTest` verifying "Hello from Antimatter" text appears
4. **Release** (`release` job): Builds signed release APK, generates SHA-256 checksums, creates GitHub release

## Data Flow

```
Kotlin UI (Compose) <── UniFFI bindings ── Rust core (cdylib)
```

The `Antimatter.hello()` UniFFI export returns a String from Rust to Kotlin.

## Security

- No Google binaries, glibc loader, PRoot, chroot, VM, or Termux app
- TLS errors fail closed
- Secrets encrypted with Android Keystore
- File tools confined to workspace using canonical paths
