# Antimatter - Project Status

## Phase 1: Skeleton (Gradle + Rust + UniFFI "hello", all workflows)

**Status: CI verified** — run [51919116675](https://github.com/SouhardyaMaybe/Antimatter/actions/runs/51919116675) on commit `1e4dbbe` passed all jobs (2026-12-26).

| Feature | Status | Notes |
|---------|--------|-------|
| Gradle build system | CI verified | AGP 9.5.3, Gradle 9.9.4, Kotlin 2.5.0 (built-in Kotlin), compileSdk 37.2 |
| Rust core with UniFFI | CI verified | `hello()` exported via `#[uniffi::export]`, `uniffi::setup_scaffolding!()`, unit test passes |
| UniFFI Kotlin bindings | CI verified | Generated in CI from built `libantimatter.so`; not committed |
| MainActivity (Compose + Material 3) | CI verified | `ComponentActivity` + `setContent`, Material 3 theme, shows `hello()` |
| Debug APK build | CI verified | `antimatter-debug-apk` artifact |
| Android lint | CI verified | `lintDebug` green (spec-mandated `targetSdk 28` check disabled explicitly) |
| APK contains arm64-v8a .so | CI verified | `lib/arm64-v8a/libantimatter.so` verified in build step |
| Instrumented test | CI verified | API 28 x86_64 emulator; Rust greeting and unsupported-ABI tests pass |
| Rust fmt/clippy/test | CI verified | `cargo fmt --check`, `clippy -D warnings`, tests passed |
| Cargo.lock generation | CI verified | Generated and committed by workflow (`8ca90bd`); subsequent run reports up to date |

**Not yet device-tested.** Needs testing on a real arm64 device.

### Phase 1 device test checklist
- [ ] Install debug APK on an arm64 Android 8.0+ device
- [ ] Launch Antimatter; confirm "Hello from Antimatter" is displayed
- [ ] Confirm rotation keeps the greeting visible

## Phase 2: Bootstrap

**Status: CI verified on the x86_64 emulator and build runners — Bootstrap pipeline run [52261512264](https://github.com/SouhardyaMaybe/Antimatter/actions/runs/52261512264) on commit `6e76201` (2026-12-28) passed all 15 jobs (plan, 11 tiers, assemble/sign/Pages/release publish, deploy-pages, live verify). App run [52270217524](https://github.com/SouhardyaMaybe/Antimatter/actions/runs/52270217524) on commit `d26e62e` passed all 3 jobs with the permanently signed debug APK (`versionCode=10064`); earlier app run [52261512237](https://github.com/SouhardyaMaybe/Antimatter/actions/runs/52261512237) on `6e76201` also passed all 3 jobs.**

**Needs device test.** The arm64 install/upgrade, smoke test, clean-environment command execution, rollback/retry, and on-device `apt-get`/`dpkg` paths cannot run on the x86_64 CI emulator and must be verified on a physical arm64 Android device.

| Feature | Status | Notes |
|---------|--------|-------|
| Expanded userland build | CI verified | 96 debs = 88 main packages + 8 subpackages built from pinned termux-packages for `me.shadow.antimatter`, aarch64, no prebuilt binaries, no prefix rewriting. Roots: `bash`, `coreutils`, `git`, `curl`, `ca-certificates`, `dash`, `termux-licenses`, `nodejs-lts`, `python`, `openssh`, `ripgrep`, `make`, `tar`, `unzip`, `grep`, `sed`, `gawk`, `findutils`, `apt`, `dpkg`; `termux-tools` excluded. All 11 tiers built from source in run `52104253978` and completed cached in run `52256889464` |
| Published bootstrap release | CI verified | Rolling prerelease `bootstrap`: `bootstrap-aarch64.zip` (123,773,147 bytes, SHA-256 `6c1d74ab47d63e297c338a20b1020b8cb1262a80814312422fb0dd83aba6bc83`) + `.sha256`; 10,448 regular files, 466 directories, 2,662 symlinks, 411 AArch64 ELF files, 154 rewritten scripts, 96 seeded dpkg packages. Uncompressed 347.6 MB (largest entry 46.5 MB), within the app's 512 MiB total / 128 MiB entry limits |
| Signed APT repository | CI verified; on-device apt needs device test | GitHub Pages <https://souhardyamaybe.github.io/Antimatter/apt>, suite `stable`, component `main`, architecture `aarch64`: 96 debs (75,255,876 bytes), signed `InRelease`/`Release.gpg` verified with committed keyring fingerprint `4EE773B88E983D6ADE54C70B20C9C96A6E7D847C`. Private key only in GitHub Secrets; public key at `bootstrap/apt/antimatter-archive-keyring.gpg`. Live verify job and independent local `verify_apt_repo.py` pass; local `apt-get update`, `check`, `-s upgrade`, and simulated reinstall of roots against the real repo/dpkg status passed on host |
| APT configuration and dpkg seed | CI verified in archive; needs device test | Archive `etc/apt/sources.list` points only at the Antimatter Pages repo using the committed keyring; no Termux repos/keys. Seeded `var/lib/dpkg/status` has 96 installed stanzas; `available` and per-package `info/` lists, md5sums, conffiles, scripts included; verifier rejects any `termux-tools` dependency |
| Empty directories and TLS symlink | CI verified in archive; needs device test | `DIRECTORIES.txt` lists 466 directories created with mode `0700`, including `etc/tls/certs` so `etc/tls-3/certs -> ../tls/certs` resolves. Verifier checks all relative symlinks resolve (intermediate-component aware) and all required dirs exist |
| No `com.termux` paths or bytes | CI verified | Assemble and independent verify jobs fail on any literal `com.termux` path, symlink target, or file byte; `termux-keyring` payload and compile-time-only `termux-auth.h` header pruned; published asset scan passed |
| App installer and upgrade flow | CI verified (build/lint); **needs device test** | Verifies SHA-256, extracts to `files/usr.staging`, creates directories, applies permissions/symlinks, swaps via `files/usr.old`, runs expanded smoke test (all added tools plus dirs/APT/dpkg checks), rolls back on failure, reports "Userland upgraded" with progress when marker differs; `files/home` and projects untouched. CI cannot execute arm64 binaries; arm64 install/upgrade/rollback must be tested on device |
| Clean command environment | CI verified (build + emulator contract tests); **needs device test** | Exact 7 variables (`HOME`, `PREFIX`, `PATH`, `TMPDIR`, `TERM=xterm-256color`, `LANG=C.UTF-8`, `SSL_CERT_FILE`). `RuntimeContractTest` passed on API 28 x86_64 emulator (clean env keys and `/system/bin/sh` output match contract); bundled-bash execution must be tested on device |
| Temporary command screen | CI verified (build/lint); **needs device test** | Type a command, output shown; 30 s timeout, 64 KiB cap |
| Debug APK and bootstrap asset packaging | CI verified | Run `52270217524` fetched the published expanded archive and passed `sha256sum -c`; `app-debug.apk` (141,338,345 bytes, `versionCode=10064`, `versionName=0.1.0`) is signed by the permanent debug certificate (`CN=Antimatter Debug`, SHA-256 `dae886c0672ca945846ebd928078fc9f79662692e5151231c2aa0d088a9e6061`) and contains `lib/arm64-v8a/libantimatter.so` (6,713,400 bytes), `assets/bootstrap-aarch64.zip` (123,773,147 bytes, embedded SHA-256 matches `6c1d74ab…bc83`), and `assets/bootstrap-aarch64.zip.sha256`; debug build and `lintDebug` green |
| Debug APK signing and update compatibility | CI verified (builds); **needs device test** | Earlier debug APKs (runs `52256889417` and `52262804260`, `versionCode=1`) had different ephemeral AGP debug certificates (`054c8f37…38ab` vs `388d1e35…a65a`, both `CN=Android Debug`), proving the package-conflict cause. CI now decodes the permanent PKCS12 debug keystore from `DEBUG_KEYSTORE_BASE64`/`DEBUG_KEYSTORE_PASSWORD`/`DEBUG_KEY_ALIAS`/`DEBUG_KEY_PASSWORD` into `$RUNNER_TEMP/signing/`, signs with the `antimatterDebug` signing config, and fails if the APK does not verify with the pinned SHA-256 and DN `CN=Antimatter Debug`. Both debug jobs run this check and remove the decoded keystore. Backups and passwords remain outside the repository. Install-over-previous must be verified on device after one-time uninstall of the old ephemeral-signed app |
| CI versionCode | CI verified | `android/app/build.gradle.kts` sets `versionCode = 10000 + GITHUB_RUN_NUMBER` (override `-Pantimatter.versionCode`, local default `1`). Run `52270217524` built `versionCode=10064`; both debug jobs verify `aapt2 dump badging` reports `10000 + GITHUB_RUN_NUMBER` |
| Unsupported ABI fallback | CI verified | x86_64 API 28 emulator run `52270217524`: 4 tests, 0 failures, 0 skipped — `testRustTextAppears`, `testUnsupportedAbiDegradesGracefully`, `RuntimeContractTest.cleanEnvironmentHasOnlyContractVariables`, `RuntimeContractTest.commandRunnerPassesOnlyCleanEnvironment` |
| Release signing workflow | Prepared, not run end-to-end | Keystore backup outside repo; base64 + passwords in GitHub Secrets; PKCS12 parsed and cert fingerprint validated locally; `release.yml` decodes to `KEYSTORE_PATH`, signs with PKCS12 props, removes decoded file, verifies DN + SHA-256 with `apksigner`. Tag-triggered release run is out of scope until requested |

**Known limitation:** An app update replaces the entire `files/usr` prefix with the bundled userland. `files/home` and projects are preserved, but packages installed later with `apt`/`dpkg` beyond the bundled 96 are not yet carried across app updates.

### Phase 2 device test checklist
- [ ] Uninstall the old ephemeral-signed debug app once (earlier debug builds cannot be updated in place because their keys were not permanent; this clears old app data). After this one-time step, all newer CI debug APKs share the permanent debug certificate and update each other in place
- [ ] Install the arm64 debug APK from CI (`antimatter-debug-apk`, permanently signed, `versionCode=10064` or newer); launch and confirm the expanded userland installs and finishes with "Userland ready (`6c1d74ab47d6`…)" or, if upgrading an already expanded permanent-signed build, "Userland upgraded (`6c1d74ab47d6`…)"
- [ ] Open the command screen and create preservation markers: `mkdir -p ~/projects/demo && echo keep-home > ~/keep.txt && echo keep-project > ~/projects/demo/keep.txt`
- [ ] Install a newer CI debug APK over the current app without uninstalling: installation must succeed (no "package conflicts"), `versionCode` must be higher (install the newer build artifact from a run after `52270217524`), and `versionName` remains `0.1.0`
- [ ] Launch the updated app; if the bundled archive changed, upgrade progress/finish wording should appear; confirm home/projects survived: `cat ~/keep.txt ~/projects/demo/keep.txt`
- [ ] Check added tools: `node --version`, `python3 --version`, `ssh -V`, `rg --version`, `make --version`, `tar --version`, `unzip -v`, `grep --version`, `sed --version`, `gawk --version`, `find --version`, `apt --version`, `apt-get --version`, `dpkg --version`
- [ ] Check directories/TLS/APT/dpkg seed: `test -d "$PREFIX/etc/tls/certs" && test -d "$PREFIX/etc/tls-3/certs" && echo dirs-ok`; `grep -n . "$PREFIX/etc/apt/sources.list"` shows only the Antimatter Pages repo; `grep -c '^Package: ' "$PREFIX/var/lib/dpkg/status"` prints `96`; `dpkg --audit` prints nothing; `dpkg -s apt`
- [ ] Check network: `curl -fsS https://example.com >/dev/null && echo net-ok`
- [ ] Check signed APT repository on device: `apt-get update` succeeds; `apt-cache policy apt nodejs-lts python` shows the Pages repo; `apt-get -s upgrade` reports 0 upgraded/0 newly installed; `apt-get -s install --reinstall ripgrep` resolves cleanly
- [ ] Optional but recommended: real apt/dpkg round-trip: `apt-get install --reinstall ripgrep` succeeds and `dpkg -s ripgrep` shows installed
- [ ] Kill and relaunch the app; status should show "Userland ready (`6c1d74ab47d6`…)" and install should be skipped
- [ ] Confirm "Hello from Antimatter" remains visible and the temporary command screen still works
- [ ] Report results (including any apt/dpkg or upgrade issues) before starting Phase 3

## Phases 3-7

**Status: Not started**

PTY terminal, workspaces, providers, agent tools, terminal polish, skills, plugins, remaining priorities.
