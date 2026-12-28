//! Real PTY sessions and terminal emulation exposed through UniFFI.
//!
//! Each session owns a Linux/Android PTY master/slave pair running the bundled
//! Bionic `bash`, a reader thread feeding bytes into `vt100`, and structured
//! cell snapshots for the Android Compose renderer. Sessions live in a
//! process-wide map so they keep running while the UI is in the background.

use std::collections::HashMap;
use std::fmt;
use std::fs::File;
use std::io::{self, Read, Write};
use std::num::NonZeroU16;
use std::os::fd::{AsRawFd, FromRawFd, RawFd};
use std::os::unix::process::CommandExt;
use std::path::{Component, Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::sync::atomic::{AtomicBool, AtomicI64, Ordering};
use std::sync::{Arc, Mutex, MutexGuard, OnceLock};
use std::thread;
use std::time::Duration;
use vt100::{Color, Parser, Screen};

const ANDROID_FILES_ROOT: &str = "/data/data/me.shadow.antimatter/files";
const ANDROID_PREFIX: &str = "/data/data/me.shadow.antimatter/files/usr";
const ANDROID_PREFIX_BIN: &str = "/data/data/me.shadow.antimatter/files/usr/bin";
const ANDROID_HOME: &str = "/data/data/me.shadow.antimatter/files/home";
const ANDROID_TMPDIR: &str = "/data/data/me.shadow.antimatter/files/usr/tmp";
const ANDROID_SSL_CERT_FILE: &str = "/data/data/me.shadow.antimatter/files/usr/etc/tls/cert.pem";
const ANDROID_BASH: &str = "/data/data/me.shadow.antimatter/files/usr/bin/bash";
const PATH_VALUE: &str = "/data/data/me.shadow.antimatter/files/usr/bin:/system/bin";
const TERM_VALUE: &str = "xterm-256color";
const LANG_VALUE: &str = "C.UTF-8";

const SCROLLBACK_CAPACITY: usize = 2000;
const MAX_DIMENSION: i32 = 1000;

const ATTR_BOLD: i32 = 1;
const ATTR_ITALIC: i32 = 2;
const ATTR_UNDERLINE: i32 = 4;
const ATTR_DIM: i32 = 8;
const ATTR_CURSOR: i32 = 16;

const ANSI_16: [u32; 16] = [
    0xFF00_0000,
    0xFFCD_0000,
    0xFF00_CD00,
    0xFFCD_CD00,
    0xFF00_00EE,
    0xFFCD_00CD,
    0xFF00_CDCD,
    0xFFE5_E5E5,
    0xFF7F_7F7F,
    0xFFFF_0000,
    0xFF00_FF00,
    0xFFFF_FF00,
    0xFF5C_5CFF,
    0xFFFF_00FF,
    0xFF00_FFFF,
    0xFFFF_FFFF,
];
const CUBE_LEVELS: [u32; 6] = [0, 95, 135, 175, 215, 255];
const DEFAULT_FG: i32 = 0xFFE0_E0E0u32 as i32;
const DEFAULT_BG: i32 = 0xFF10_1010u32 as i32;

/// Error returned by terminal session operations.
#[derive(Debug, uniffi::Error)]
#[uniffi(flat_error)]
pub enum TerminalError {
    InvalidArgument(String),
    SessionNotFound(String),
    SpawnFailed(String),
    IoError(String),
}

impl fmt::Display for TerminalError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::InvalidArgument(message)
            | Self::SessionNotFound(message)
            | Self::SpawnFailed(message)
            | Self::IoError(message) => f.write_str(message),
        }
    }
}

impl std::error::Error for TerminalError {}

/// A merged run of terminal cells sharing the same colours and attributes.
#[derive(uniffi::Record, Clone, Debug)]
pub struct TerminalRun {
    pub text: String,
    /// Packed ARGB foreground colour.
    pub fg: i32,
    /// Packed ARGB background colour.
    pub bg: i32,
    /// Bit flags: bold=1, italic=2, underline=4, dim=8, cursor=16.
    pub attrs: i32,
}

/// One visible terminal row.
#[derive(uniffi::Record, Clone, Debug)]
pub struct TerminalRow {
    pub runs: Vec<TerminalRun>,
}

/// Structured snapshot of the visible terminal grid and cursor state.
#[derive(uniffi::Record, Clone, Debug)]
pub struct TerminalSnapshot {
    pub rows: Vec<TerminalRow>,
    pub cols: i32,
    pub row_count: i32,
    pub cursor_row: i32,
    pub cursor_col: i32,
    pub cursor_visible: bool,
    pub alternate_screen: bool,
    pub scrollback_len: i32,
    pub scrollback_offset: i32,
    pub application_cursor: bool,
    pub bracketed_paste: bool,
    pub revision: i64,
    pub exited: bool,
    pub exit_status: String,
}

/// Cheap status used to avoid rebuilding snapshots when nothing changed.
#[derive(uniffi::Record, Clone, Debug)]
pub struct TerminalStatus {
    pub revision: i64,
    pub exited: bool,
    pub exit_status: String,
    pub scrollback_len: i32,
    pub scrollback_offset: i32,
}

fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
}

struct SpawnConfig {
    shell: String,
    args: Vec<String>,
    env: Vec<(String, String)>,
    cwd: PathBuf,
    rows: u16,
    cols: u16,
}

fn set_cloexec(fd: RawFd) -> io::Result<()> {
    // SAFETY: fcntl operates on an open descriptor owned by the caller.
    let flags = unsafe { libc::fcntl(fd, libc::F_GETFD) };
    if flags < 0 {
        return Err(io::Error::last_os_error());
    }
    // SAFETY: fcntl operates on an open descriptor owned by the caller.
    let result = unsafe { libc::fcntl(fd, libc::F_SETFD, flags | libc::FD_CLOEXEC) };
    if result < 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(())
}

fn open_pty(rows: u16, cols: u16) -> Result<(File, File), TerminalError> {
    let mut master: RawFd = -1;
    let mut slave: RawFd = -1;
    let size = libc::winsize {
        ws_row: rows,
        ws_col: cols,
        ws_xpixel: 0,
        ws_ypixel: 0,
    };
    // SAFETY: openpty writes into the two valid descriptor slots and reads the
    // initialized window size; no name or termios overrides are requested.
    let result = unsafe {
        libc::openpty(
            &mut master,
            &mut slave,
            std::ptr::null_mut(),
            std::ptr::null_mut(),
            &size,
        )
    };
    if result != 0 {
        return Err(TerminalError::SpawnFailed(format!(
            "openpty failed: {}",
            io::Error::last_os_error()
        )));
    }
    // SAFETY: openpty succeeded and returned two newly owned descriptors.
    let master_file = unsafe { File::from_raw_fd(master) };
    // SAFETY: openpty succeeded and returned two newly owned descriptors.
    let slave_file = unsafe { File::from_raw_fd(slave) };
    set_cloexec(master_file.as_raw_fd()).map_err(|error| {
        TerminalError::SpawnFailed(format!("failed to configure PTY master: {error}"))
    })?;
    set_cloexec(slave_file.as_raw_fd()).map_err(|error| {
        TerminalError::SpawnFailed(format!("failed to configure PTY slave: {error}"))
    })?;
    Ok((master_file, slave_file))
}

fn resize_pty(master: &File, rows: u16, cols: u16) -> io::Result<()> {
    let size = libc::winsize {
        ws_row: rows,
        ws_col: cols,
        ws_xpixel: 0,
        ws_ypixel: 0,
    };
    // SAFETY: TIOCSWINSZ reads the initialized winsize pointed to by the third
    // argument for the open PTY master descriptor.
    let result = unsafe {
        libc::ioctl(
            master.as_raw_fd(),
            libc::TIOCSWINSZ,
            &size as *const libc::winsize,
        )
    };
    if result != 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(())
}

fn reset_child_signals_and_session() -> io::Result<()> {
    for signo in [
        libc::SIGCHLD,
        libc::SIGHUP,
        libc::SIGINT,
        libc::SIGQUIT,
        libc::SIGTERM,
        libc::SIGALRM,
    ] {
        // SAFETY: restoring default handling for these signals.
        unsafe {
            libc::signal(signo, libc::SIG_DFL);
        }
    }
    // SAFETY: zeroed sigset_t represents an empty signal mask.
    let empty_set: libc::sigset_t = unsafe { std::mem::zeroed() };
    // SAFETY: sigprocmask and the following session/terminal calls operate on
    // the freshly forked child inherited state.
    if unsafe { libc::sigprocmask(libc::SIG_SETMASK, &empty_set, std::ptr::null_mut()) } != 0 {
        return Err(io::Error::last_os_error());
    }
    // SAFETY: setsid fails only in the parent process, not this forked child.
    if unsafe { libc::setsid() } == -1 {
        return Err(io::Error::last_os_error());
    }
    // Make the PTY on standard input the controlling terminal so job control,
    // SIGWINCH and Ctrl+C process groups work.
    // SAFETY: ioctl with TIOCSCTTY takes an integer argument and operates on
    // the PTY already attached to standard input.
    if unsafe { libc::ioctl(0, libc::TIOCSCTTY, 0) } == -1 {
        return Err(io::Error::last_os_error());
    }
    Ok(())
}

struct Session {
    parser: Arc<Mutex<Parser>>,
    revision: Arc<AtomicI64>,
    exited: Arc<AtomicBool>,
    exit_status: Arc<Mutex<Option<String>>>,
    child: Arc<Mutex<Child>>,
    writer: Mutex<File>,
    master: Mutex<File>,
}

impl Session {
    fn spawn(config: SpawnConfig) -> Result<Self, TerminalError> {
        let rows = NonZeroU16::new(config.rows)
            .ok_or_else(|| TerminalError::InvalidArgument("rows must be positive".to_string()))?;
        let cols = NonZeroU16::new(config.cols)
            .ok_or_else(|| TerminalError::InvalidArgument("cols must be positive".to_string()))?;

        let (master, slave) = open_pty(config.rows, config.cols)?;
        let mut reader = master.try_clone().map_err(|error| {
            TerminalError::SpawnFailed(format!("failed to open PTY reader: {error}"))
        })?;
        let writer = master.try_clone().map_err(|error| {
            TerminalError::SpawnFailed(format!("failed to open PTY writer: {error}"))
        })?;
        let slave_stdin = slave.try_clone().map_err(|error| {
            TerminalError::SpawnFailed(format!("failed to clone PTY stdin: {error}"))
        })?;
        let slave_stdout = slave.try_clone().map_err(|error| {
            TerminalError::SpawnFailed(format!("failed to clone PTY stdout: {error}"))
        })?;
        let slave_stderr = slave.try_clone().map_err(|error| {
            TerminalError::SpawnFailed(format!("failed to clone PTY stderr: {error}"))
        })?;
        drop(slave);

        let mut command = Command::new(config.shell.as_str());
        command.args(config.args.iter().map(String::as_str));
        command.env_clear();
        for (key, value) in &config.env {
            command.env(key.as_str(), value.as_str());
        }
        command.current_dir(&config.cwd);
        command.stdin(Stdio::from(slave_stdin));
        command.stdout(Stdio::from(slave_stdout));
        command.stderr(Stdio::from(slave_stderr));
        // SAFETY: the pre-exec function only invokes async-signal-safe libc
        // calls (signal, sigprocmask, setsid, ioctl) before exec.
        unsafe {
            command.pre_exec(reset_child_signals_and_session);
        }
        let child = command.spawn().map_err(|error| {
            TerminalError::SpawnFailed(format!("failed to spawn shell: {error}"))
        })?;
        drop(command);

        let parser = Arc::new(Mutex::new(Parser::new(rows, cols, SCROLLBACK_CAPACITY)));
        let revision = Arc::new(AtomicI64::new(0));
        let exited = Arc::new(AtomicBool::new(false));
        let exit_status = Arc::new(Mutex::new(None));
        let child = Arc::new(Mutex::new(child));

        let reader_parser = Arc::clone(&parser);
        let reader_revision = Arc::clone(&revision);
        let reader_exited = Arc::clone(&exited);
        let reader_exit_status = Arc::clone(&exit_status);
        let reader_child = Arc::clone(&child);
        let cleanup_child = Arc::clone(&child);

        let spawn_result = thread::Builder::new()
            .name("antimatter-pty-reader".to_string())
            .spawn(move || {
                let mut buffer = [0_u8; 8192];
                loop {
                    match reader.read(&mut buffer) {
                        Ok(0) => break,
                        Ok(read) => {
                            {
                                let mut parser = lock(&reader_parser);
                                parser.process(&buffer[..read]);
                            }
                            reader_revision.fetch_add(1, Ordering::SeqCst);
                        }
                        Err(error) if error.kind() == std::io::ErrorKind::Interrupted => continue,
                        Err(_) => break,
                    }
                }

                let mut status_text = String::new();
                for _ in 0..100 {
                    let wait_result = {
                        let mut child = lock(&reader_child);
                        child.try_wait()
                    };
                    match wait_result {
                        Ok(Some(status)) => {
                            status_text = status.to_string();
                            break;
                        }
                        Ok(None) => {}
                        Err(error) => {
                            status_text = format!("wait failed: {error}");
                            break;
                        }
                    }
                    thread::sleep(Duration::from_millis(10));
                }
                if status_text.is_empty() {
                    status_text = "exited".to_string();
                }
                *lock(&reader_exit_status) = Some(status_text);
                reader_exited.store(true, Ordering::SeqCst);
                reader_revision.fetch_add(1, Ordering::SeqCst);
            });

        if let Err(error) = spawn_result {
            {
                let mut child = lock(&cleanup_child);
                let _ = child.kill();
                let _ = child.wait();
            }
            return Err(TerminalError::SpawnFailed(format!(
                "failed to start PTY reader thread: {error}"
            )));
        }

        Ok(Self {
            parser,
            revision,
            exited,
            exit_status,
            child,
            writer: Mutex::new(writer),
            master: Mutex::new(master),
        })
    }

    fn write_input(&self, data: &str) -> Result<(), TerminalError> {
        if data.is_empty() {
            return Ok(());
        }
        let mut writer = lock(&self.writer);
        writer
            .write_all(data.as_bytes())
            .and_then(|()| writer.flush())
            .map_err(|error| TerminalError::IoError(format!("failed to write to PTY: {error}")))
    }

    fn resize(&self, rows: u16, cols: u16) -> Result<(), TerminalError> {
        let rows = NonZeroU16::new(rows)
            .ok_or_else(|| TerminalError::InvalidArgument("rows must be positive".to_string()))?;
        let cols = NonZeroU16::new(cols)
            .ok_or_else(|| TerminalError::InvalidArgument("cols must be positive".to_string()))?;
        {
            let master = lock(&self.master);
            resize_pty(&master, rows.get(), cols.get()).map_err(|error| {
                TerminalError::IoError(format!("failed to resize PTY: {error}"))
            })?;
        }
        lock(&self.parser).set_size(rows, cols);
        self.revision.fetch_add(1, Ordering::SeqCst);
        Ok(())
    }

    fn set_scrollback(&self, offset: i32) {
        let offset = usize::try_from(offset.max(0)).unwrap_or(usize::MAX);
        lock(&self.parser).screen_mut().set_scrollback(offset);
        self.revision.fetch_add(1, Ordering::SeqCst);
    }

    fn status(&self) -> TerminalStatus {
        let parser = lock(&self.parser);
        let screen = parser.screen();
        let scrollback_len = i32::try_from(screen.scrollback_len()).unwrap_or(i32::MAX);
        let scrollback_offset = i32::try_from(screen.scrollback()).unwrap_or(i32::MAX);
        drop(parser);
        let exit_status = lock(&self.exit_status).clone().unwrap_or_default();
        TerminalStatus {
            revision: self.revision.load(Ordering::SeqCst),
            exited: self.exited.load(Ordering::SeqCst),
            exit_status,
            scrollback_len,
            scrollback_offset,
        }
    }

    fn snapshot(&self) -> TerminalSnapshot {
        let exit_status = lock(&self.exit_status).clone().unwrap_or_default();
        let exited = self.exited.load(Ordering::SeqCst);
        let revision = self.revision.load(Ordering::SeqCst);
        let parser = lock(&self.parser);
        snapshot_from_screen(parser.screen(), revision, exited, exit_status)
    }

    fn close(&self) {
        let foreground_group = {
            let master = lock(&self.master);
            // SAFETY: tcgetpgrp queries the foreground process group of the
            // open PTY master descriptor owned by this session.
            unsafe { libc::tcgetpgrp(master.as_raw_fd()) }
        };
        if foreground_group > 0 {
            // SAFETY: kill(2) with a negative pid signals the foreground
            // process group of the PTY session we own.
            unsafe {
                libc::kill(-foreground_group, libc::SIGHUP);
            }
        }
        let mut child = lock(&self.child);
        let _ = child.kill();
    }
}

struct SessionManager {
    next_id: i64,
    sessions: HashMap<i64, Session>,
}

impl SessionManager {
    fn new() -> Self {
        Self {
            next_id: 1,
            sessions: HashMap::new(),
        }
    }
}

fn manager() -> &'static Mutex<SessionManager> {
    static MANAGER: OnceLock<Mutex<SessionManager>> = OnceLock::new();
    MANAGER.get_or_init(|| Mutex::new(SessionManager::new()))
}

fn validate_dimension(value: i32, name: &str) -> Result<u16, TerminalError> {
    if value <= 0 || value > MAX_DIMENSION {
        return Err(TerminalError::InvalidArgument(format!(
            "{name} must be between 1 and {MAX_DIMENSION}"
        )));
    }
    u16::try_from(value)
        .map_err(|_| TerminalError::InvalidArgument(format!("{name} is out of range")))
}

fn android_environment() -> Vec<(String, String)> {
    vec![
        ("HOME".to_string(), ANDROID_HOME.to_string()),
        ("PREFIX".to_string(), ANDROID_PREFIX.to_string()),
        ("PATH".to_string(), PATH_VALUE.to_string()),
        ("TMPDIR".to_string(), ANDROID_TMPDIR.to_string()),
        ("TERM".to_string(), TERM_VALUE.to_string()),
        ("LANG".to_string(), LANG_VALUE.to_string()),
        (
            "SSL_CERT_FILE".to_string(),
            ANDROID_SSL_CERT_FILE.to_string(),
        ),
    ]
}

fn resolve_android_cwd(requested: Option<&str>) -> Result<PathBuf, TerminalError> {
    let candidate = match requested {
        None => PathBuf::from(ANDROID_HOME),
        Some(raw) => {
            if raw.is_empty() || raw.contains('\0') {
                return Err(TerminalError::InvalidArgument(
                    "working directory is invalid".to_string(),
                ));
            }
            if raw != ANDROID_FILES_ROOT
                && !raw
                    .strip_prefix(ANDROID_FILES_ROOT)
                    .is_some_and(|rest| rest.starts_with('/'))
            {
                return Err(TerminalError::InvalidArgument(format!(
                    "working directory must be inside {ANDROID_FILES_ROOT}"
                )));
            }
            let path = Path::new(raw);
            if path
                .components()
                .any(|component| matches!(component, Component::ParentDir))
            {
                return Err(TerminalError::InvalidArgument(
                    "working directory may not contain '..'".to_string(),
                ));
            }
            path.to_path_buf()
        }
    };

    if !candidate.is_dir() {
        return Err(TerminalError::InvalidArgument(format!(
            "working directory does not exist: {}",
            candidate.display()
        )));
    }
    let canonical_root = std::fs::canonicalize(ANDROID_FILES_ROOT).map_err(|error| {
        TerminalError::InvalidArgument(format!("cannot resolve app files directory: {error}"))
    })?;
    let canonical_candidate = std::fs::canonicalize(&candidate).map_err(|error| {
        TerminalError::InvalidArgument(format!(
            "cannot resolve working directory {}: {error}",
            candidate.display()
        ))
    })?;
    if !canonical_candidate.starts_with(&canonical_root) {
        return Err(TerminalError::InvalidArgument(
            "working directory escapes app storage".to_string(),
        ));
    }
    Ok(canonical_candidate)
}

fn palette_color(index: u8, bold: bool) -> u32 {
    let index = if bold && index < 8 { index + 8 } else { index };
    if index < 16 {
        return ANSI_16[usize::from(index)];
    }
    if index < 232 {
        let value = usize::from(index - 16);
        let red = CUBE_LEVELS[value / 36];
        let green = CUBE_LEVELS[(value % 36) / 6];
        let blue = CUBE_LEVELS[value % 6];
        return 0xFF00_0000 | (red << 16) | (green << 8) | blue;
    }
    let gray = 8_u32 + 10_u32 * u32::from(index - 232);
    0xFF00_0000 | (gray << 16) | (gray << 8) | gray
}

fn resolve_color(color: Color, default: u32, bold: bool) -> u32 {
    match color {
        Color::Default => default,
        Color::Idx(index) => palette_color(index, bold),
        Color::Rgb(red, green, blue) => {
            0xFF00_0000 | (u32::from(red) << 16) | (u32::from(green) << 8) | u32::from(blue)
        }
    }
}

fn snapshot_from_screen(
    screen: &Screen,
    revision: i64,
    exited: bool,
    exit_status: String,
) -> TerminalSnapshot {
    let (row_count, col_count) = screen.size();
    let rows = row_count.get();
    let cols = col_count.get();
    let (cursor_row, cursor_col) = screen.cursor_position();
    let scrollback_offset = screen.scrollback();
    let cursor_visible = !exited && !screen.hide_cursor() && scrollback_offset == 0;

    let mut rendered_rows = Vec::with_capacity(usize::from(rows));
    for row in 0..rows {
        let mut cells: Vec<(String, i32, i32, i32)> = Vec::with_capacity(usize::from(cols));
        let mut last_interesting: Option<usize> = None;

        for col in 0..cols {
            let Some(cell) = screen.cell(row, col) else {
                cells.push((" ".to_string(), DEFAULT_FG, DEFAULT_BG, 0));
                continue;
            };
            if cell.is_wide_continuation() {
                continue;
            }

            let bold = cell.bold();
            let mut fg = resolve_color(cell.fgcolor(), DEFAULT_FG as u32, bold) as i32;
            let mut bg = resolve_color(cell.bgcolor(), DEFAULT_BG as u32, false) as i32;
            if cell.inverse() {
                std::mem::swap(&mut fg, &mut bg);
            }

            let mut attrs = 0_i32;
            if bold {
                attrs |= ATTR_BOLD;
            }
            if cell.italic() {
                attrs |= ATTR_ITALIC;
            }
            if cell.underline() {
                attrs |= ATTR_UNDERLINE;
            }
            if cell.dim() {
                attrs |= ATTR_DIM;
            }
            if cursor_visible && row == cursor_row && col == cursor_col {
                attrs |= ATTR_CURSOR;
            }

            let text = if cell.has_contents() {
                cell.contents().to_string()
            } else {
                " ".to_string()
            };
            if cell.has_contents() || fg != DEFAULT_FG || bg != DEFAULT_BG || attrs != 0 {
                last_interesting = Some(cells.len());
            }
            cells.push((text, fg, bg, attrs));
        }

        let limit = last_interesting.map_or(0, |index| index + 1);
        let mut runs: Vec<TerminalRun> = Vec::new();
        for (text, fg, bg, attrs) in cells.into_iter().take(limit) {
            if text.is_empty() {
                continue;
            }
            if let Some(last) = runs.last_mut() {
                if last.fg == fg && last.bg == bg && last.attrs == attrs {
                    last.text.push_str(&text);
                    continue;
                }
            }
            runs.push(TerminalRun {
                text,
                fg,
                bg,
                attrs,
            });
        }
        rendered_rows.push(TerminalRow { runs });
    }

    TerminalSnapshot {
        rows: rendered_rows,
        cols: i32::from(cols),
        row_count: i32::from(rows),
        cursor_row: i32::from(cursor_row),
        cursor_col: i32::from(cursor_col),
        cursor_visible,
        alternate_screen: screen.alternate_screen(),
        scrollback_len: i32::try_from(screen.scrollback_len()).unwrap_or(i32::MAX),
        scrollback_offset: i32::try_from(scrollback_offset).unwrap_or(i32::MAX),
        application_cursor: screen.application_cursor(),
        bracketed_paste: screen.bracketed_paste(),
        revision,
        exited,
        exit_status,
    }
}

/// Create a new PTY-backed terminal session running the bundled bash.
#[uniffi::export]
pub fn create_terminal_session(
    rows: i32,
    cols: i32,
    cwd: Option<String>,
) -> Result<i64, TerminalError> {
    let rows = validate_dimension(rows, "rows")?;
    let cols = validate_dimension(cols, "cols")?;
    let cwd = resolve_android_cwd(cwd.as_deref())?;
    let session = Session::spawn(SpawnConfig {
        shell: ANDROID_BASH.to_string(),
        args: vec!["-l".to_string()],
        env: android_environment(),
        cwd,
        rows,
        cols,
    })?;

    let mut manager = lock(manager());
    let id = manager.next_id;
    manager.next_id = manager.next_id.saturating_add(1);
    manager.sessions.insert(id, session);
    Ok(id)
}

/// Return cheap session status used for polling.
#[uniffi::export]
pub fn terminal_status(session_id: i64) -> Result<TerminalStatus, TerminalError> {
    let manager = lock(manager());
    let session = manager.sessions.get(&session_id).ok_or_else(|| {
        TerminalError::SessionNotFound(format!("terminal session {session_id} not found"))
    })?;
    Ok(session.status())
}

/// Return a structured snapshot of the visible terminal grid.
#[uniffi::export]
pub fn terminal_snapshot(session_id: i64) -> Result<TerminalSnapshot, TerminalError> {
    let manager = lock(manager());
    let session = manager.sessions.get(&session_id).ok_or_else(|| {
        TerminalError::SessionNotFound(format!("terminal session {session_id} not found"))
    })?;
    Ok(session.snapshot())
}

/// Write UTF-8 text (including control characters and escape sequences) to a session.
#[uniffi::export]
pub fn terminal_write(session_id: i64, data: String) -> Result<(), TerminalError> {
    let manager = lock(manager());
    let session = manager.sessions.get(&session_id).ok_or_else(|| {
        TerminalError::SessionNotFound(format!("terminal session {session_id} not found"))
    })?;
    session.write_input(&data)
}

/// Resize the PTY (TIOCSWINSZ) and the emulated screen.
#[uniffi::export]
pub fn terminal_resize(session_id: i64, rows: i32, cols: i32) -> Result<(), TerminalError> {
    let rows = validate_dimension(rows, "rows")?;
    let cols = validate_dimension(cols, "cols")?;
    let manager = lock(manager());
    let session = manager.sessions.get(&session_id).ok_or_else(|| {
        TerminalError::SessionNotFound(format!("terminal session {session_id} not found"))
    })?;
    session.resize(rows, cols)
}

/// Scroll the viewport back by `offset` lines (0 returns to the live view).
#[uniffi::export]
pub fn terminal_scroll(session_id: i64, offset: i32) -> Result<(), TerminalError> {
    let manager = lock(manager());
    let session = manager.sessions.get(&session_id).ok_or_else(|| {
        TerminalError::SessionNotFound(format!("terminal session {session_id} not found"))
    })?;
    session.set_scrollback(offset);
    Ok(())
}

/// Terminate and remove a terminal session. Returns true if it existed.
#[uniffi::export]
pub fn close_terminal_session(session_id: i64) -> bool {
    let removed = {
        let mut manager = lock(manager());
        manager.sessions.remove(&session_id)
    };
    if let Some(session) = removed {
        session.close();
        true
    } else {
        false
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;
    use std::sync::atomic::AtomicUsize;
    use std::time::Instant;

    static TEMP_COUNTER: AtomicUsize = AtomicUsize::new(0);

    struct TempDir(PathBuf);

    impl TempDir {
        fn new() -> Self {
            let counter = TEMP_COUNTER.fetch_add(1, Ordering::SeqCst);
            let path = std::env::temp_dir().join(format!(
                "antimatter-terminal-test-{}-{counter}",
                std::process::id()
            ));
            let _ = fs::remove_dir_all(&path);
            fs::create_dir_all(&path).expect("create temp dir");
            Self(path)
        }

        fn path(&self) -> &Path {
            &self.0
        }
    }

    impl Drop for TempDir {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.0);
        }
    }

    fn test_environment(home: &Path) -> Vec<(String, String)> {
        vec![
            ("HOME".to_string(), home.display().to_string()),
            ("PREFIX".to_string(), home.join("usr").display().to_string()),
            ("PATH".to_string(), "/usr/bin:/bin".to_string()),
            ("TMPDIR".to_string(), home.display().to_string()),
            ("TERM".to_string(), TERM_VALUE.to_string()),
            ("LANG".to_string(), LANG_VALUE.to_string()),
            (
                "SSL_CERT_FILE".to_string(),
                home.join("cert.pem").display().to_string(),
            ),
        ]
    }

    fn spawn_shell(
        dir: &TempDir,
        args: &[&str],
        rows: u16,
        cols: u16,
    ) -> Result<Session, TerminalError> {
        let cwd = fs::canonicalize(dir.path()).expect("canonical temp dir");
        Session::spawn(SpawnConfig {
            shell: "/bin/sh".to_string(),
            args: args.iter().map(|arg| (*arg).to_string()).collect(),
            env: test_environment(dir.path()),
            cwd,
            rows,
            cols,
        })
    }

    fn interactive_shell(dir: &TempDir) -> Session {
        spawn_shell(dir, &["-i"], 24, 80).expect("spawn interactive shell")
    }

    fn marker_command(marker: &str) -> String {
        let mut escaped = String::new();
        for byte in marker.bytes() {
            escaped.push_str(&format!("\\{byte:03o}"));
        }
        format!("printf '{escaped}'\n")
    }

    fn snapshot_text(session: &Session) -> String {
        let snapshot = session.snapshot();
        snapshot
            .rows
            .iter()
            .map(|row| {
                let mut line = String::new();
                for run in &row.runs {
                    line.push_str(&run.text);
                }
                line.trim_end().to_string()
            })
            .collect::<Vec<_>>()
            .join("\n")
    }

    fn wait_for_text(session: &Session, needle: &str, timeout: Duration) -> bool {
        let deadline = Instant::now() + timeout;
        loop {
            if snapshot_text(session).contains(needle) {
                return true;
            }
            if Instant::now() >= deadline {
                return false;
            }
            thread::sleep(Duration::from_millis(20));
        }
    }

    fn wait_for_exit(session: &Session, timeout: Duration) -> bool {
        let deadline = Instant::now() + timeout;
        loop {
            if session.status().exited {
                return true;
            }
            if Instant::now() >= deadline {
                return false;
            }
            thread::sleep(Duration::from_millis(20));
        }
    }

    fn sync_marker(session: &Session, marker: &str) {
        session
            .write_input(&marker_command(marker))
            .expect("write marker command");
        assert!(
            wait_for_text(session, marker, Duration::from_secs(5)),
            "shell did not print marker {marker}: {}",
            snapshot_text(session)
        );
    }

    #[test]
    fn android_environment_matches_contract() {
        let env = android_environment();
        let keys: Vec<&str> = env.iter().map(|(key, _)| key.as_str()).collect();
        assert_eq!(
            keys,
            [
                "HOME",
                "PREFIX",
                "PATH",
                "TMPDIR",
                "TERM",
                "LANG",
                "SSL_CERT_FILE",
            ]
        );
        assert_eq!(env.len(), 7);
        let term = env.iter().find(|(key, _)| key == "TERM").unwrap();
        assert_eq!(term.1, "xterm-256color");
        let lang = env.iter().find(|(key, _)| key == "LANG").unwrap();
        assert_eq!(lang.1, "C.UTF-8");
        let path = env.iter().find(|(key, _)| key == "PATH").unwrap();
        assert_eq!(path.1, format!("{ANDROID_PREFIX_BIN}:/system/bin"));
    }

    #[test]
    fn shell_receives_clean_environment_and_working_directory() {
        let dir = TempDir::new();
        let script = "printf 'CWD=%s\\nHOME=%s\\nPREFIX=%s\\nPATH=%s\\nTMPDIR=%s\\nTERM=%s\\nLANG=%s\\nCERT=%s\\n' \"$(pwd)\" \"$HOME\" \"$PREFIX\" \"$PATH\" \"$TMPDIR\" \"$TERM\" \"$LANG\" \"$SSL_CERT_FILE\"";
        let session = spawn_shell(&dir, &["-c", script], 24, 80).expect("spawn shell");
        assert!(wait_for_exit(&session, Duration::from_secs(5)));
        let text = snapshot_text(&session);
        let canonical = fs::canonicalize(dir.path()).unwrap();
        assert!(
            text.contains(&format!("CWD={}", canonical.display())),
            "{text}"
        );
        assert!(
            text.contains(&format!("HOME={}", dir.path().display())),
            "{text}"
        );
        assert!(
            text.contains(&format!("PREFIX={}", dir.path().join("usr").display())),
            "{text}"
        );
        assert!(text.contains("PATH=/usr/bin:/bin"), "{text}");
        assert!(text.contains("TERM=xterm-256color"), "{text}");
        assert!(text.contains("LANG=C.UTF-8"), "{text}");
        let status = session.status();
        assert!(status.exited);
        assert!(!status.exit_status.is_empty());
        session.close();
    }

    #[test]
    fn spawned_process_receives_exactly_seven_environment_variables() {
        let dir = TempDir::new();
        let env_program = Path::new("/usr/bin/env");
        if !env_program.is_file() {
            return;
        }
        let cwd = fs::canonicalize(dir.path()).expect("canonical temp dir");
        let session = Session::spawn(SpawnConfig {
            shell: env_program.display().to_string(),
            args: Vec::new(),
            env: test_environment(dir.path()),
            cwd,
            rows: 24,
            cols: 80,
        })
        .expect("spawn env");
        assert!(wait_for_exit(&session, Duration::from_secs(5)));
        let text = snapshot_text(&session);
        let mut lines: Vec<&str> = text.lines().filter(|line| !line.is_empty()).collect();
        lines.sort_unstable();
        let expected = [
            format!("HOME={}", dir.path().display()),
            "LANG=C.UTF-8".to_string(),
            "PATH=/usr/bin:/bin".to_string(),
            format!("PREFIX={}", dir.path().join("usr").display()),
            format!("SSL_CERT_FILE={}", dir.path().join("cert.pem").display()),
            "TERM=xterm-256color".to_string(),
            format!("TMPDIR={}", dir.path().display()),
        ];
        let mut expected_sorted = expected.iter().map(String::as_str).collect::<Vec<_>>();
        expected_sorted.sort_unstable();
        assert_eq!(lines, expected_sorted, "{text}");
        session.close();
    }

    #[test]
    fn ctrl_c_interrupts_foreground_process() {
        let dir = TempDir::new();
        let session = interactive_shell(&dir);
        sync_marker(&session, "SYNC_INTERACTIVE");
        let command = format!("{}sleep 30\n", marker_command("SLEEPING"));
        session.write_input(&command).expect("start sleep");
        assert!(
            wait_for_text(&session, "SLEEPING", Duration::from_secs(4)),
            "sleep marker did not appear: {}",
            snapshot_text(&session)
        );
        thread::sleep(Duration::from_millis(150));
        session.write_input("\u{3}").expect("send ctrl-c");
        session
            .write_input(&marker_command("AFTER_INTERRUPT"))
            .expect("write marker");
        assert!(
            wait_for_text(&session, "AFTER_INTERRUPT", Duration::from_secs(4)),
            "ctrl-c did not interrupt sleep: {}",
            snapshot_text(&session)
        );
        session.close();
    }

    #[test]
    fn resize_updates_pty_and_emulator_size() {
        let dir = TempDir::new();
        let session = interactive_shell(&dir);
        sync_marker(&session, "SYNC_RESIZE");
        session.resize(33, 101).expect("resize session");
        session.write_input("stty size\n").expect("query pty size");
        assert!(
            wait_for_text(&session, "33 101", Duration::from_secs(4)),
            "resize did not update PTY size: {}",
            snapshot_text(&session)
        );
        let snapshot = session.snapshot();
        assert_eq!(snapshot.row_count, 33);
        assert_eq!(snapshot.cols, 101);
        session.close();
    }

    #[test]
    fn scrollback_preserves_earlier_output() {
        let dir = TempDir::new();
        let script = "i=1; while [ \"$i\" -le 60 ]; do echo \"LINE-$i\"; i=$((i + 1)); done";
        let session = spawn_shell(&dir, &["-c", script], 24, 80).expect("spawn shell");
        assert!(wait_for_exit(&session, Duration::from_secs(5)));
        let status = session.status();
        assert!(status.scrollback_len > 0, "expected scrollback output");
        session.set_scrollback(status.scrollback_len);
        let snapshot = session.snapshot();
        let text = snapshot
            .rows
            .iter()
            .map(|row| {
                row.runs
                    .iter()
                    .map(|run| run.text.as_str())
                    .collect::<String>()
                    .trim_end()
                    .to_string()
            })
            .collect::<Vec<_>>()
            .join("\n");
        assert!(
            text.lines().any(|line| line == "LINE-1"),
            "top scrollback row missing LINE-1: {text}"
        );
        session.close();
    }

    #[test]
    fn renders_ansi_colours_and_alternate_screen() {
        let dir = TempDir::new();
        let script = "printf '\\033[31mRED\\033[0m \\033[38;5;214mORANGE\\033[0m\\n'";
        let session = spawn_shell(&dir, &["-c", script], 24, 80).expect("spawn shell");
        assert!(wait_for_exit(&session, Duration::from_secs(5)));
        let snapshot = session.snapshot();
        let red_run = snapshot
            .rows
            .iter()
            .flat_map(|row| row.runs.iter())
            .find(|run| run.text.contains("RED"))
            .expect("red run rendered");
        assert_eq!(red_run.fg, ANSI_16[1] as i32);
        let orange_run = snapshot
            .rows
            .iter()
            .flat_map(|row| row.runs.iter())
            .find(|run| run.text.contains("ORANGE"))
            .expect("orange run rendered");
        assert_ne!(orange_run.fg, DEFAULT_FG);
        session.close();

        let alt_dir = TempDir::new();
        let alt_script = "printf '\\033[?1049hFULLSCREEN'; sleep 1";
        let alt_session = spawn_shell(&alt_dir, &["-c", alt_script], 24, 80)
            .expect("spawn alternate screen shell");
        assert!(
            wait_for_text(&alt_session, "FULLSCREEN", Duration::from_secs(3)),
            "alternate screen output missing"
        );
        let alt_snapshot = alt_session.snapshot();
        assert!(alt_snapshot.alternate_screen);
        assert_eq!(alt_snapshot.scrollback_len, 0);
        alt_session.close();
    }
}
