# Antimatter Architecture

## Tech Stack

| Layer | Technology | Purpose |
|-------|-----------|---------|
| Core | Rust (tokio, reqwest+rustls, serde, rusqlite, tracing) | Agent loop, providers, tools, PTY, processes, storage |
| Bridge | UniFFI 0.33 | Streaming events as typed callbacks between Rust and Kotlin |
| UI/Android | Kotlin, Jetpack Compose, Material 3, coroutines | App UI, no WebView for app UI |
| Native build | cargo-ndk, arm64-v8a only, LTO, strip, panic=unwind | Native library for Android |
| Userland | termux-packages for /data/data/me.shadow.antimatter/files/usr | Bash, coreutils, git, openssh, etc. |

## Build Configuration

- **Package ID**: `me.shadow.antimatter` (debug and release variants, no flavors)
- **minSdk**: 26
- **targetSdk**: 28
- **compileSdk**: latest stable — API 37.2 (`compileSdk { version = release(37) { minorApiLevel = 2 } }`; required by Compose UI 1.13.1, which needs compileSdk 37.1+)
- **ABI**: arm64-v8a only (default builds). The instrumented-test job overrides this with `-Pantimatter.abis=x86_64` because GitHub-hosted runners are x86_64; the test-only x86_64 `.so` is never part of debug/release artifacts.
- **Build system**: Gradle 9.9.4 + AGP 9.5.3 + built-in Kotlin (KGP 2.5.0 via `org.jetbrains.kotlin.plugin.compose` 2.5.0) + cargo-ndk 4.1.2 + UniFFI 0.33.0 bindgen, JDK 17
- **UI dependencies**: Compose BOM 2026.12.00 (UI 1.13.1, Material 3 1.5.0), activity-compose 1.13.1, kotlinx-coroutines-android 1.11.0, JNA 5.19.1 (`@aar`)
- **Rust crate**: `crate-type = ["lib", "cdylib"]`, `uniffi::setup_scaffolding!()`, `#[uniffi::export] pub fn hello() -> String`, proc-macro only (no UDL)
- **UniFFI config**: `uniffi.toml` sets Kotlin package `me.shadow.antimatter.uniffi`, `cdylib_name = "antimatter"`, `java_8_compatible = true` (minSdk 26 < 28)
- **Cargo.lock**: generated and committed by the `rust-checks` CI job; never generated locally (CI-only rule)

## Build Pipeline

1. **Rust checks** (`rust-checks` job): generates `Cargo.lock`, commits it when changed on `push` to `main`, runs `cargo fmt --check --all`, `cargo clippy --all-targets -- -D warnings`, `cargo test --all-targets`
2. **Android debug build** (`android-build` job): builds `libantimatter.so` for arm64-v8a via cargo-ndk; copies it to `android/app/src/main/jniLibs/arm64-v8a/`; generates UniFFI Kotlin bindings from the built `.so` with `cargo run --features=uniffi/cli --bin uniffi-bindgen -- generate <so> --language kotlin --out-dir android/app/build/generated/uniffi/main/kotlin`; assembles debug APK; runs `lintDebug`; verifies APK contains `lib/arm64-v8a/libantimatter.so`; uploads APK artifact
3. **Instrumented test** (`android-instrumented-test` job): builds `libantimatter.so` for x86_64 (test only), generates bindings from that `.so`, runs `connectedDebugAndroidTest` on an API 28 x86_64 emulator via `reactivecircus/android-emulator-runner` with `-Pantimatter.abis=x86_64`; `MainActivityTest` asserts the Compose UI shows the string returned by Rust
4. **Release** (`release` job, tag `v*`): builds release `libantimatter.so` for arm64-v8a, generates bindings, assembles signed release APK, writes SHA-256 checksum, creates GitHub release. Requires signing secrets (not yet configured).

Generated bindings are never committed: they live under `android/app/build/generated/uniffi/` (ignored by git) and are only generated during CI builds.

## Data Flow

```
MainActivity (ComponentActivity + Compose Material 3)
    └── me.shadow.antimatter.uniffi.hello()   [generated Kotlin binding, JNA]
            └── UniFFI scaffolding in libantimatter.so   [Rust]
                    └── "Hello from Antimatter"
```

## Security

- No Google binaries, glibc loader, PRoot, chroot, VM, or Termux app
- TLS errors fail closed
- Secrets encrypted with Android Keystore
- File tools confined to workspace using canonical paths
