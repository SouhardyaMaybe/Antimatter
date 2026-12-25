# Antimatter - Project Status

## Phase 1: Skeleton (Gradle + Rust + UniFFI "hello", all workflows)

**Status: CI verified**

| Feature | Status | Notes |
|---------|--------|-------|
| Gradle build system | CI verified | AGP 8.5.0, Kotlin 2.0.20 |
| Rust core with UniFFI | CI verified | `cargo-ndk` build for arm64-v8a |
| UniFFI Kotlin bindings | CI verified | Generated in CI from `libantimatter.so` |
| MainActivity (Compose + Material 3) | CI verified | Displays `Antimatter.hello()` |
| Debug APK build | CI verified | APK artifact uploaded |
| APK contains arm64-v8a .so | CI verified | Verified in build step |
| Instrumented test | CI verified | x86_64 emulator, checks Rust text |
| Rust fmt/clippy/test | CI verified | All pass |

**Not yet device-tested.** Needs testing on a real arm64 device.

## Phase 2: Bootstrap

**Status: Not started**

Userland build (termux-packages for me.shadow.antimatter prefix), first-run install with progress, SHA-256 check, atomic staging, smoke test, rollback and retry.

## Phases 3-7

**Status: Not started**

PTY terminal, workspaces, providers, agent tools, terminal polish, skills, plugins, remaining priorities.
