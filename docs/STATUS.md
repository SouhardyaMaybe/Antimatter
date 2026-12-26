# Antimatter - Project Status

## Phase 1: Skeleton (Gradle + Rust + UniFFI "hello", all workflows)

**Status: in CI verification** (fixes for Compose UI, real UniFFI bindings and the emulator job just pushed; awaiting green run)

| Feature | Status | Notes |
|---------|--------|-------|
| Gradle build system | Pending CI | AGP 9.5.3, Gradle 9.9.4, Kotlin 2.5.0 (built-in Kotlin), compileSdk 37.2 |
| Rust core with UniFFI | Pending CI | `hello()` exported via `#[uniffi::export]`, `uniffi::setup_scaffolding!()` |
| UniFFI Kotlin bindings | Pending CI | Generated in CI from built `libantimatter.so`; not committed |
| MainActivity (Compose + Material 3) | Pending CI | `ComponentActivity` + `setContent`, Material 3 theme, shows `hello()` |
| Debug APK build | Pending CI | APK artifact uploaded |
| Android lint | Pending CI | `lintDebug` in `android-build` job |
| APK contains arm64-v8a .so | Pending CI | Verified in build step |
| Instrumented test | Pending CI | API 28 x86_64 emulator, Compose test checks "Hello from Antimatter" |
| Rust fmt/clippy/test | Pending CI | `hello()` unit test added |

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
