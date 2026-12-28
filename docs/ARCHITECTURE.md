# Antimatter Architecture

## Tech Stack

| Layer | Technology | Purpose |
|-------|-----------|---------|
| Core | Rust (tokio, reqwest+rustls, serde, rusqlite, tracing) | Agent loop, providers, tools, PTY, processes, storage |
| Bridge | UniFFI 0.33 | Streaming events as typed callbacks between Rust and Kotlin |
| UI/Android | Kotlin, Jetpack Compose, Material 3, coroutines | App UI, no WebView for app UI |
| Native build | cargo-ndk, arm64-v8a only, LTO, strip, panic=unwind | Native library for Android |
| Userland | termux-packages built from source for /data/data/me.shadow.antimatter/files/usr | Phase 2: bash, coreutils, git, curl, ca-certificates, dash, termux-licenses, nodejs-lts, python, openssh, ripgrep, make, tar, unzip, grep, sed, gawk, findutils, apt, dpkg (+ dependencies; 96 debs) |

## Build Configuration

- **Package ID**: `me.shadow.antimatter` (debug and release variants, no flavors)
- **Versioning**: CI builds use `versionCode = 10000 + GITHUB_RUN_NUMBER` in Gradle, so each CI run produces a higher versionCode; a `-Pantimatter.versionCode=<n>` Gradle property overrides it, and local builds without `GITHUB_RUN_NUMBER` default to `1`
- **Debug signing**: a permanent PKCS12 debug keystore (`CN=Antimatter Debug`, O=Antimatter, C=IN; certificate SHA-256 `dae886c0672ca945846ebd928078fc9f79662692e5151231c2aa0d088a9e6061`) is stored base64 in GitHub Secrets and decoded to `$RUNNER_TEMP/signing/antimatter-debug.p12` in CI; Gradle uses a custom `antimatterDebug` signing config when the `ANTIMATTER_DEBUG_KEYSTORE`, `ANTIMATTER_DEBUG_KEYSTORE_PASSWORD`, `ANTIMATTER_DEBUG_KEY_ALIAS`, and `ANTIMATTER_DEBUG_KEY_PASSWORD` environment variables are complete, and fails if they are only partially set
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
2. **Android debug build** (`android-build` job): decodes the permanent debug keystore from GitHub Secrets into `$RUNNER_TEMP/signing/`; builds `libantimatter.so` for arm64-v8a via cargo-ndk; copies it to `android/app/src/main/jniLibs/arm64-v8a/`; generates UniFFI Kotlin bindings from the built `.so` with `cargo run --features=uniffi/cli --bin uniffi-bindgen -- generate <so> --language kotlin --out-dir android/app/build/generated/uniffi/main/kotlin`; assembles the debug APK signed with `antimatterDebug`; runs `lintDebug`; verifies the APK with `apksigner` (single certificate SHA-256 equals the pinned debug fingerprint and DN matches `CN=Antimatter Debug`) and `aapt2` (`versionCode` equals `10000 + GITHUB_RUN_NUMBER`); verifies APK contains `lib/arm64-v8a/libantimatter.so`; uploads APK artifact; always removes `$RUNNER_TEMP/signing/`
3. **Instrumented test** (`android-instrumented-test` job): decodes the same permanent debug keystore; builds `libantimatter.so` for x86_64 (test only), generates bindings from that `.so`, runs `connectedDebugAndroidTest` on an API 28 x86_64 emulator via `reactivecircus/android-emulator-runner` with `-Pantimatter.abis=x86_64`; verifies the resulting debug APK certificate fingerprint and versionCode with the same pinned values; `MainActivityTest` covers the Rust greeting and unsupported-ABI fallback, and `RuntimeContractTest` covers the clean-environment contract; always removes `$RUNNER_TEMP/signing/`
4. **Bootstrap userland and APT repository** (`.github/workflows/bootstrap.yml` + reusable `bootstrap-tier.yml`):
   - `plan`: checks out pinned `termux-packages` (`bootstrap/termux-packages.commit`), runs `bootstrap/resolve_packages.py` to compute the closure for app package `me.shadow.antimatter` (roots listed above; 88 main packages + 8 subpackages = 96 debs, excluding `termux-tools`), validates `bootstrap/tiers.txt`, and emits deb package names, tier package lists and `inputs_hash`.
   - `tier1`-`tier11`: each job restores `ci-data` state from `actions/cache` (prefix, built markers, built debs), checks out pinned `termux-packages`, pulls the pinned `ghcr.io/termux/package-builder` image (digest in `bootstrap/builder-image.txt`), and runs `bootstrap/run-package-builder.sh`. The wrapper applies local patches in `bootstrap/patches/` to the host checkout, then runs the container with `/dev/fuse`, `CAP_SYS_ADMIN`, upstream `scripts/profile.json` seccomp and the upstream restricted AppArmor profile (fuse-overlayfs mount only under `/home/builder/.termux-build/`). `bootstrap/build-packages.sh` installs `bootstrap/termuxrc.sh` (overrides app package/prefix to `me.shadow.antimatter`), validates `TERMUX_PREFIX`, and runs `./build-package.sh -s -a aarch64 -o /data/output <packages>` (no prebuilt binaries fetched, no prefix rewriting). Tiers 1–4 cover base libraries, bash/openssl, coreutils/network libs/libcurl, and git; tier 5 is `nodejs-lts` alone; tiers 6–11 add dpkg/openssh/curl components, python, git/unbound/libxml2, docbook/libgnutls/libxslt, docbook-xsl/gnupg, and apt. `bootstrap/patches/` removes bash's runtime dependency on the excluded `termux-tools` and removes a `com.termux` path from an OpenSSH service comment.
   - `assemble`: downloads the `bootstrap-debs` artifact, runs `bootstrap/assemble.py` (rejects unsafe entries/duplicates/special modes, requires all 96 expected debs, scans every path/byte/symlink target for literal `com.termux`, prunes `termux-keyring` payloads and the compile-time-only `termux-auth.h` fallback header, prunes documented dangling manpage symlinks, writes deterministic `bootstrap-aarch64.zip` with `SYMLINKS.txt`/`PERMISSIONS.txt`/`DIRECTORIES.txt` plus `.sha256`), injects `etc/apt/sources.list` pointing only at Antimatter's signed Pages repository and the public keyring, and seeds `var/lib/dpkg/status`, `available`, and per-package `info/` metadata (lists, md5sums, conffiles, maintainer scripts) for all 96 packages. It also builds the unsigned APT repository under `dist/pages/apt/` (pool by package, `Packages`, `Packages.gz`, `Release`).
   - `sign`: `bootstrap/sign_apt_repo.sh` imports the GPG private key from `APT_REPO_GPG_PRIVATE_KEY` into a temporary `GNUPGHOME`, signs `Release` with the passphrase from `APT_REPO_GPG_PASSPHRASE` (clearsign `InRelease` and detached `Release.gpg`), and removes the temporary keyring. The workflow then verifies the archive and local signed repo with `verify_bootstrap.py` and `verify_apt_repo.py`, uploads the Pages artifact, and publishes both bootstrap assets to the rolling prerelease tag `bootstrap` (`softprops/action-gh-release`, `overwrite_files`).
   - `deploy-pages`: deploys the signed repository and index page to GitHub Pages (`https://souhardyamaybe.github.io/Antimatter/apt`).
   - `verify`: independently downloads the published release assets and runs `verify_bootstrap.py` (SHA-256 sidecar, zip integrity, metadata consistency, required files/directories, AArch64 ELF headers, rewritten shebangs, no `com.termux` bytes, exact APT source line/keyring, dpkg status/info/conffiles consistency), then verifies the live signed APT repository with `verify_apt_repo.py` using the committed public keyring, checking every metadata file and deb pool entry/hash/control.
5. **Release** (`release` job, tag `v*`): fetches the published bootstrap assets, decodes the PKCS12 keystore from GitHub Secrets into `$RUNNER_TEMP/signing/` (`KEYSTORE_PATH`), builds arm64-v8a `libantimatter.so` and bindings, assembles the release APK signed via AGP injected signing properties (`android.injected.signing.store.file`, `store.type=PKCS12`, passwords, alias), removes the decoded keystore, verifies signature/certificate with `apksigner verify --print-certs`, checks the APK contains `lib/arm64-v8a/libantimatter.so` and the bootstrap assets, writes SHA-256 checksums, creates the GitHub release.
6. **Bootstrap assets in app builds**: `build.yml` (debug APK + instrumented test jobs) and `release.yml` download `bootstrap-aarch64.zip` and `.sha256` from the `bootstrap` release into `android/app/src/main/assets/` (gitignored) and verify `sha256sum -c` before Gradle packages them into the APK.

Generated bindings are never committed: they live under `android/app/build/generated/uniffi/` (ignored by git) and are only generated during CI builds.

## Data Flow

```
MainActivity (ComponentActivity + Compose Material 3)
    ├── me.shadow.antimatter.uniffi.hello()   [generated Kotlin binding, JNA]
    │       └── UniFFI scaffolding in libantimatter.so   [Rust]
    │               └── "Hello from Antimatter"
    └── AntimatterScreen
            ├── runtime/Userland.kt           fixed paths, clean env, ABI check (arm64-v8a)
            ├── runtime/BootstrapInstaller.kt verify SHA-256, stage files/usr.staging,
            │                                 validate/extract dirs, permissions, symlinks,
            │                                 atomic swap via files/usr.old, smoke test,
            │                                 rollback, marker files/bootstrap.sha256,
            │                                 first-install and upgrade wording/progress
            └── runtime/CommandRunner.kt      clean env, 30 s timeout, 64 KiB output cap
                    └── runtime/CommandScreen temporary command input + output UI
```

## Bootstrap Userland Runtime (Phase 2)

- **Prefix**: `/data/data/me.shadow.antimatter/files/usr`; `HOME` `/data/data/me.shadow.antimatter/files/home`; `TMPDIR` `$PREFIX/tmp`; `SSL_CERT_FILE` `$PREFIX/etc/tls/cert.pem`.
- **Archive**: `bootstrap-aarch64.zip` (assets in APK) contains prefix-relative regular files, `PERMISSIONS.txt` (`<4-digit octal> <path>`), `SYMLINKS.txt` (`<target>←<path>`), `DIRECTORIES.txt` (prefix-relative directory list, no zip directory entries), injected `etc/apt/sources.list` and `etc/apt/trusted.gpg.d/antimatter-archive-keyring.gpg`, and seeded dpkg metadata under `var/lib/dpkg/`. Its `.sha256` sidecar is verified by the app before extraction.
- **Install/upgrade**: verify SHA-256, extract into `files/usr.staging` (validating relative paths, sizes, metadata consistency, safe symlink targets), apply modes with `Os.chmod`, symlinks with `Os.symlink`, and create all `DIRECTORIES.txt` directories (plus required runtime dirs) with mode `0700`. Move any existing `files/usr` to `files/usr.old`, atomically move staging to `files/usr`, run the smoke test (`bash --noprofile --norc -c` with the clean env: `git`, `curl`, `ls`, `node`, `python3`, `ssh`, `rg`, `make`, `tar`, `unzip`, `grep`, `sed`, `gawk`, `find`, `apt`, `apt-get`, `dpkg`, plus directory/symlink/APT/dpkg checks), then remove `usr.old` and write `files/bootstrap.sha256`; any failure removes the new prefix and restores `usr.old`. An interrupted swap is recovered on next launch, and the UI keeps a Retry button on failure.
- **Upgrade vs first install**: if the marker differs from the bundled archive's SHA-256 (app update), the same staging/swap flow runs with upgrade progress and "Userland upgraded" status; `files/home` and projects are never modified. The rest of `files/usr` (including packages installed beyond the bundled closure) is replaced by the bundled userland.
- **Already installed**: if `files/bootstrap.sha256` matches the bundled archive's SHA-256 and required files/directories exist, the install is skipped on subsequent launches and UI shows "Userland ready".
- **Clean environment** for all userland commands: `HOME`, `PREFIX`, `PATH=$PREFIX/bin:/system/bin`, `TMPDIR`, `TERM=xterm-256color`, `LANG=C.UTF-8`, `SSL_CERT_FILE` only.
- **ABI gating**: the installer and command screen are only used when `Build.SUPPORTED_ABIS` contains `arm64-v8a`. On the x86_64 CI emulator the app shows "Bootstrap userland requires arm64-v8a..." and never installs/executes userland binaries. Instrumented tests: `testRustTextAppears`, `testUnsupportedAbiDegradesGracefully`, and the two `RuntimeContractTest` clean-environment tests.
- **APT repository**: signed with the committed public keyring `bootstrap/apt/antimatter-archive-keyring.gpg` (fingerprint `4EE773B88E983D6ADE54C70B20C9C96A6E7D847C`). The archive's `etc/apt/sources.list` contains only `deb [signed-by=/data/data/me.shadow.antimatter/files/usr/etc/apt/trusted.gpg.d/antimatter-archive-keyring.gpg] https://souhardyamaybe.github.io/Antimatter/apt stable main`. The private signing key and passphrase are stored only in GitHub Secrets; no Termux repositories or keyrings are present.
- **Signing**: PKCS12 release keystore (generated with `openssl`, RSA 4096, alias `antimatter`, subject `CN=Antimatter Release, O=Antimatter, C=IN`) is stored base64 in GitHub Secrets outside the repo; `release.yml` decodes it to `$RUNNER_TEMP/signing/antimatter-release.p12`, sets `KEYSTORE_PATH`, signs with the `android.injected.signing.*` properties (including `store.type=PKCS12`), deletes the decoded keystore afterwards, and checks the signer certificate DN and SHA-256 digest with `apksigner`. Debug CI builds use the separate permanent debug PKCS12 keystore (`CN=Antimatter Debug`, alias `antimatter-debug`, SHA-256 `dae886c0672ca945846ebd928078fc9f79662692e5151231c2aa0d088a9e6061`) stored in GitHub Secrets (`DEBUG_KEYSTORE_BASE64`, `DEBUG_KEYSTORE_PASSWORD`, `DEBUG_KEY_ALIAS`, `DEBUG_KEY_PASSWORD`) outside the repo; `build.yml` decodes it into `$RUNNER_TEMP/signing/`, sets `ANTIMATTER_DEBUG_*` environment variables, fails on incomplete configuration, and verifies every debug APK against the pinned fingerprint. This replaces AGP's per-runner ephemeral debug key, which caused `INSTALL_FAILED_UPDATE_INCOMPATIBLE` package conflicts between CI debug builds.

## Security

- No Google binaries, glibc loader, PRoot, chroot, VM, or Termux app
- TLS errors fail closed
- Secrets encrypted with Android Keystore
- File tools confined to workspace using canonical paths
