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

A full aarch64 userland is built from source in CI from pinned [termux-packages](https://github.com/SouhardyaMaybe/Antimatter/blob/main/bootstrap/termux-packages.commit) for the app package `me.shadow.antimatter` under `/data/data/me.shadow.antimatter/files/usr`. The roots are `bash`, `bash-completion`, `coreutils`, `git`, `curl`, `ca-certificates`, `dash` (provides `/bin/sh`), `termux-licenses`, `nodejs-lts`, `python`, `openssh`, `ripgrep`, `make`, `tar`, `unzip`, `grep`, `sed`, `gawk`, `findutils`, `apt`, and `dpkg`, plus their runtime closure: **96 `.deb` packages** (88 main packages and 8 subpackages). No prebuilt Termux binaries are downloaded and no prefixes are rewritten; `termux-tools` is excluded. Interactive `bash -l` reads the prefix `etc/profile`, which sources `etc/profile.d/bash_completion.sh` and `etc/bash.bashrc`; both source the bundled `share/bash-completion/bash_completion`, so programmable Tab completion works without manual setup.

- `.github/workflows/bootstrap.yml` builds the 96 packages in 11 dependency-ordered tiers inside the pinned package-builder image, assembles `bootstrap-aarch64.zip` deterministically, builds and signs the APT repository, publishes `bootstrap-aarch64.zip` + `bootstrap-aarch64.zip.sha256` on the rolling `bootstrap` prerelease, deploys the APT repository to GitHub Pages at <https://souhardyamaybe.github.io/Antimatter/apt>, and independently verifies the published archive and live signed repository. Both build and verify fail on any `com.termux` path or byte in the archive.
- The archive contains the prefix payload plus `PERMISSIONS.txt`, `SYMLINKS.txt`, and `DIRECTORIES.txt` (466 directories, including `etc/tls/certs`, so the `etc/tls-3/certs -> ../tls/certs` symlink is not dangling), injected Antimatter-only `etc/apt/sources.list`, the public APT keyring, and seeded `dpkg` status/info files for all 96 packages. APT is pointed only at Antimatter's signed repository, never at Termux repositories; the APT signing private key lives only in GitHub Secrets and the public key is committed under `bootstrap/apt/`.
- On first launch on an arm64 device, the app verifies the bundled archive's SHA-256, extracts into `files/usr.staging`, applies permissions, symlinks, and directories, swaps it atomically into `files/usr`, runs a smoke test covering the installed tools, and rolls back on failure. When the bundled archive differs from the installed marker (for example after an app update), the same flow upgrades the userland and reports upgrade progress; `files/home` and projects are never touched.
- Commands and PTY shells are started with exactly these seven environment variables:
  `HOME=.../files/home`, `PREFIX=.../files/usr`, `PATH=.../files/usr/bin:/system/bin`, `TMPDIR=.../files/usr/tmp`, `TERM=xterm-256color`, `LANG=C.UTF-8`, `SSL_CERT_FILE=.../files/usr/etc/tls/cert.pem`. Interactive shells may then set their own variables such as `PWD`/`SHLVL`.
- During an app update that replaces the userland, installed packages outside the bundled 96 are carried into the new prefix (metadata, payload files, and dpkg status) so packages installed with `apt`/`dpkg` survive app updates. Bundled packages are always reset to the versions shipped in the update.

## Terminal and workspaces (Phase 3)

- **Real PTY terminal** in Rust (`libc::openpty` + bundled `bash -l`), exposed through UniFFI: `create_terminal_session`, `terminal_status`, `terminal_snapshot`, `terminal_write`, `terminal_resize`, `terminal_scroll`, `close_terminal_session`. Interactive `cd`, environment, Ctrl+C and foreground process groups, window resize (`TIOCSWINSZ`), and full-screen programs on the alternate screen work over a real PTY.
- **Terminal emulation** uses the maintained [vt100](https://crates.io/crates/vt100) 0.18.1 crate (MIT; `vte` 0.15.0) with 2000 lines of scrollback, ANSI/256/RGB colours, bold/dim/italic/underline/inverse attributes, cursor and alternate-screen state, application-cursor mode, and bracketed paste. No escape-sequence parser is written from scratch.
- **App shell**: opens to a Chat empty state ("Add a model provider") with the composer and Send disabled until Phase 4; the left navigation drawer has Conversations, Projects, Terminal and Settings, and the top bar also opens Terminal and Projects. Version and userland SHA-256 are shown only under Settings > About, and install progress/errors appear in a status banner only while installing or on failure (the "Hello from Antimatter" greeting and main-screen hash were removed).
- **Compose terminal UI** replaces the temporary command screen: full-screen black edge-to-edge terminal that respects status-bar and keyboard insets, monospace text with pinch-to-zoom, long-press selection/copy/share via `SelectionContainer` (a `Share` action opens the system share sheet for the selected text), touch drag/fling scrollback, tap-to-open URL confirmation (a dialog shows the full http/https address before opening it in a browser; Cancel/Dismiss does nothing), no horizontal scrolling and no tab pills. Two fixed flat key rows provide `ESC`, `/`, `-`, `HOME`, `UP`, `END`, `PGUP` and `TAB`, `CTRL`, `ALT`, `LEFT`, `DOWN`, `RIGHT`, `PGDN`; CTRL and ALT stay sticky until the next key. A right-hand sessions drawer opens from a leftward swipe started at the right edge or the Sessions button and provides New session, Keyboard, rename, and a per-row Close control inside each session card. The terminal opens with zero sessions (New session starts one) and closing the last session leaves an empty state and resets numbering to `shell 1` instead of auto-creating another shell. While a session is active, `TerminalInputView` stays focused so hardware/IME keys reach the shell; Tab is consumed in `onKeyPreIme` on the focused view and by a root preview key handler for the Compose-focused path, sending a single raw `0x09` byte (Alt adds ESC) without moving Compose focus.
- **IME input**: a dedicated Android `TerminalInputView` keeps one stable `InputConnection` alive across recompositions/snapshot updates (no `BasicTextField` sentinel resets or `restartInput`), shows the keyboard only on tapping the terminal or pressing Keyboard (`AndroidManifest.xml` uses `adjustResize|stateHidden` so auto-focusing the input view does not pop the IME), and reports `TYPE_CLASS_TEXT | TYPE_TEXT_VARIATION_VISIBLE_PASSWORD | TYPE_TEXT_FLAG_NO_SUGGESTIONS` with `imeOptions = IME_FLAG_NO_FULLSCREEN`. The visible-password text variation is treated as a password field by AOSP/Gboard, which suppresses the suggestion strip and autocorrect while keeping the text class and `InputConnection` text/composing calls working; it handles `commitText`, composing text, `deleteSurroundingText` (code units and code points), key events, and sticky CTRL/ALT without dropped or duplicated characters.
- **Background sessions**: terminal sessions live in the Rust session manager (app process), and `TerminalService` runs as an Android foreground service with an ongoing notification while sessions exist. The notification has an **Exit** action that closes all sessions, stops the service, and removes the notification. On Android 13+ the app requests `POST_NOTIFICATIONS` once when opening Terminal; denying it only hides the service notification, and sessions still run.
- **Projects** live in app-private storage at `/data/data/me.shadow.antimatter/files/projects` (mode `0700`). The card-contained Projects panel (vertical scrolling only, no horizontal overflow) creates projects, opens one in a terminal session, imports a folder through the Android Storage Access Framework picker (`OpenDocumentTree`) by copying it into `files/projects/<name>`, and exports a project into a picked folder (persisting access for Quick export). Exports skip symlinks and pick MIME types by file extension.
- **Package preservation across app updates**: before swapping in a new userland, installed packages not in the bundled set are carried over from `var/lib/dpkg` (status, package info metadata, payload files explicitly listed in `.list`) unless that would overwrite a bundled file; `extended_states` is kept. Bundled packages are reset to the bundled versions, and local upgrades of bundled packages are not carried across an app update.
- **Still deferred** (not yet implemented): file tree/code editor with syntax highlighting, Git clone/status/diff/commit/branch/push/pull UI, download/share of files and zips, sending selected terminal output to chat, and an agent background-process list/stop UI. Other Termux terminal gaps (mouse tracking/wheel, OSC 52 clipboard, OSC 8 links, configurable extra keys/popups, cursor style/blink, bell, themes/fonts, volume/Back-as-Esc keys, hardware session shortcuts, extended SGR, margins/transcript/IME toggles, Sixel/iTerm2 images, and Termux plugins) are recorded as Later in [docs/STATUS.md](docs/STATUS.md).

On non-arm64 devices (including the x86_64 CI emulator), no userland is installed or executed; the app shows an unsupported-ABI status banner and still opens the Chat/drawer shell (its terminal uses test-only fake sessions on the CI emulator, while real PTY sessions require arm64).

See [bootstrap/README.md](bootstrap/README.md) for the build scripts, package list, APT repository details, archive format, runtime environment, and source/licensing details, and [docs/STATUS.md](docs/STATUS.md) for verification status and the device checklists.

## Signing

Release builds (`release.yml`, tag `v*`) sign the APK with a PKCS12 keystore stored base64-encoded in GitHub Secrets (`KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`). The workflow decodes it into `$RUNNER_TEMP/signing/` (never into the repository), signs via AGP injected signing properties, removes the decoded file, and verifies the APK with `apksigner`. The keystore backup is kept outside the repository and is not committed.

Debug builds (`build.yml`) use a separate permanent Antimatter debug keystore supplied through GitHub Secrets (`DEBUG_KEYSTORE_BASE64`, `DEBUG_KEYSTORE_PASSWORD`, `DEBUG_KEY_ALIAS`, `DEBUG_KEY_PASSWORD`). Both the debug-build and instrumented-test jobs decode it into `$RUNNER_TEMP/signing/`, sign the debug APK, delete the decoded keystore afterwards, and fail if the signing certificate SHA-256 is not the pinned fingerprint `dae886c0672ca945846ebd928078fc9f79662692e5151231c2aa0d088a9e6061` (DN `CN=Antimatter Debug`). CI builds use `versionCode = 10000 + GITHUB_RUN_NUMBER` (local builds default to `1`; override with `-Pantimatter.versionCode=<n>`), so each new CI debug APK has a higher versionCode than the previous one. Because the earlier CI debug APKs were signed with ephemeral per-runner debug keys, uninstall that old app once before installing the first permanently signed debug APK; subsequent debug builds update in place.

The APT repository is signed with a dedicated GPG key stored only in GitHub Secrets (`APT_REPO_GPG_PRIVATE_KEY`, `APT_REPO_GPG_PASSPHRASE`). Its public keyring is committed at `bootstrap/apt/antimatter-archive-keyring.gpg`.

## Build

All builds run in GitHub Actions. Locally, only edit files and run git/gh commands.

- `build.yml` — push/PR: fmt, clippy, tests, lint, permanently signed debug APK with pinned certificate/versionCode checks, instrumented emulator test, and `emulator-screenshots` artifact (PNG captures of each screen pulled from the emulator inside the test step)
- `bootstrap.yml` — manual/on package-list change: builds userland, APT repo and Pages site, publishes release asset + SHA-256, and verifies both published outputs
- `release.yml` — tag v*: signed release APK + checksums

## Status

See [docs/STATUS.md](docs/STATUS.md) for current phase status and [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) for architecture details.

## License

See individual component licenses. Much of the userland is GPL; notices and source/build scripts are included in [bootstrap/](bootstrap/README.md) and in the archive's `share/LICENSES/` (25 license texts, including GPL-2.0, GPL-3.0, LGPL-2.1, LGPL-3.0, and AGPL-3.0).
