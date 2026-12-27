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

**Status: Bootstrap userland pipeline CI verified (run [52086786198](https://github.com/SouhardyaMaybe/Antimatter/actions/runs/52086786198) on commit `78b9375`, 2026-12-27); app installer/signing integration pending CI verification; not yet device-tested.**

| Feature | Status | Notes |
|---------|--------|-------|
| Minimal userland build | CI verified | `bootstrap.yml`: plan + tier 1-4 + assemble + publish + verify all green. Built from pinned termux-packages for `me.shadow.antimatter`, aarch64, no prebuilt binaries, no prefix rewriting |
| Published bootstrap release | CI verified | Prerelease tag `bootstrap`: `bootstrap-aarch64.zip` (30,962,215 bytes, SHA-256 `e894dbb949a018271ff0515fa789286eec519428d9281905ed225c8732791f95`) + `.sha256`; 28 expected deb packages (mains), 2,238 regular files, 1,126 symlinks, 96 AArch64 ELF files, 42 rewritten scripts |
| No `com.termux` paths | CI verified | Assemble and independent verify jobs fail on any literal `com.termux` path, symlink target, or file byte; scan passed on published asset |
| App first-run installer | Pending CI | SHA-256 sidecar check, extraction to `files/usr.staging`, permissions/symlinks, atomic swap via `files/usr.old`, smoke test (`bash`, `git`, `curl`, `ls`), rollback, retry, marker; needs device test on arm64 |
| Clean command environment | Pending CI | `HOME`, `PREFIX`, `PATH`, `TMPDIR`, `TERM=xterm-256color`, `LANG=C.UTF-8`, `SSL_CERT_FILE` |
| Temporary command screen | Pending CI | Type a command, output shown; 30 s timeout, 64 KiB cap |
| Unsupported ABI fallback | Pending CI | x86_64 CI emulator shows unsupported-ABI message and keeps greeting; `MainActivityTest.testRustTextAppears` + `testUnsupportedAbiDegradesGracefully` |
| PKCS12 signing setup | Prepared, not run | Keystore backup outside repo; base64 + passwords in GitHub Secrets; `release.yml` decodes to `KEYSTORE_PATH`, signs with PKCS12 props, removes decoded file, verifies DN + SHA-256 with `apksigner`. Tag-triggered release run is out of scope until requested |

**Not yet device-tested.** Needs testing on a real arm64 Android device.

### Phase 2 device test checklist
- [ ] Build/install the arm64 debug APK from CI (`antimatter-debug-apk`) on an arm64 device (Android 8.0+)
- [ ] Launch Antimatter; first-run install should show progress and finish with "Userland ready"
- [ ] In the command screen run `echo hello`, `bash --version`, `git --version`, `curl --version`, `ls --version`
- [ ] Confirm network access with `curl -fsS https://example.com >/dev/null && echo ok`
- [ ] Kill and relaunch the app; confirm install is skipped (marker match) and command screen works
- [ ] Confirm "Hello from Antimatter" remains visible
- [ ] Report results before `nodejs-lts` and the rest of the package list are added

## Phases 3-7

**Status: Not started**

PTY terminal, workspaces, providers, agent tools, terminal polish, skills, plugins, remaining priorities.
