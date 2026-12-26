# Antimatter - Project Status

## Phase 1: Skeleton (Gradle + Rust + UniFFI "hello", all workflows)

**Status: CI verified** — run [51919116675](https://github.com/SouhardyaMaybe/Antimatter/actions/runs/51919116675) on commit `1e4dbbe` passed all jobs (2026-12-26).

| Feature | Status | Notes |
|---------|--------|-------|
| Gradle build system | CI verified | AGP 9.5.3, Gradle 9.9.4, Kotlin 2.5.0 (built-in Kotlin), compileSdk 37.2 |
| Rust core with UniFFI | CI verified | `hello()` exported via `#[uniffi::export]`, `uniffi::setup_scaffolding!()`, unit test passes |
| UniFFI Kotlin bindings | CI verified | Generated in CI from built `libantimatter.so`; not committed |
| MainActivity (Compose + Material 3) | CI verified | `ComponentActivity` + `setContent`, Material 3 theme, shows `hello()` |
| Debug APK build | CI verified | `antimatter-debug-apk` artifact (20 MB) |
| Android lint | CI verified | `lintDebug` green (spec-mandated `targetSdk 28` check disabled explicitly) |
| APK contains arm64-v8a .so | CI verified | `lib/arm64-v8a/libantimatter.so` verified in build step |
| Instrumented test | CI verified | API 28 x86_64 emulator; `MainActivityTest.testRustTextAppears` 1 test, 0 failures, 0 skipped; asserts UI shows "Hello from Antimatter" from Rust via UniFFI |
| Rust fmt/clippy/test | CI verified | `cargo fmt --check`, `clippy -D warnings`, 1 test passed |
| Cargo.lock generation | CI verified | Generated and committed by workflow (`8ca90bd`); subsequent run reports up to date |

**Not yet device-tested.** Needs testing on a real arm64 device.

### Phase 1 device test checklist
- [ ] Install debug APK on an arm64 Android 8.0+ device
- [ ] Launch Antimatter; confirm "Hello from Antimatter" is displayed
- [ ] Confirm rotation keeps the greeting visible

## Phase 2: Bootstrap

**Status: Not started**

Userland build (termux-packages for me.shadow.antimatter prefix), first-run install with progress, SHA-256 check, atomic staging, smoke test, rollback and retry.

## Phases 3-7

**Status: Not started**

PTY terminal, workspaces, providers, agent tools, terminal polish, skills, plugins, remaining priorities.
