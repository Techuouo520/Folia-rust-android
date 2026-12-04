// Runtime-toggleable diagnostic log capture, privacy redaction, rotation, and export.

use std::collections::VecDeque;
use std::fs::{self, OpenOptions};
use std::io::{self, Write};
use std::path::{Path, PathBuf};
use std::sync::OnceLock;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::{SystemTime, UNIX_EPOCH};

use parking_lot::Mutex;
use tracing_subscriber::fmt::MakeWriter;

const MAX_LOG_BYTES: u64 = 2 * 1024 * 1024;
const PREVIEW_LINES: usize = 8;
const ACTIVE_LOG_NAME: &str = "folia-diagnostics.log";
const PREV_LOG_NAME: &str = "folia-diagnostics.prev.log";
const FLAG_FILE_NAME: &str = "diagnostics.enabled";

#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct DiagnosticLogStats {
    pub enabled: bool,
    pub line_count: u64,
    pub size_bytes: u64,
    pub recent_lines: Vec<String>,
}

struct LogSink {
    enabled: AtomicBool,
    log_dir: PathBuf,
    flag_path: PathBuf,
    lock: Mutex<LogState>,
}

struct LogState {
    line_count: u64,
    size_bytes: u64,
    recent: VecDeque<String>,
}

static SINK: OnceLock<LogSink> = OnceLock::new();

/// Installs the global tracing subscriber backed by the runtime-toggleable diagnostic sink.
pub(crate) fn install_subscriber() {
    let filter = std::env::var("FOLIA_LOG")
        .ok()
        .and_then(|value| tracing_subscriber::EnvFilter::try_new(value).ok())
        .unwrap_or_else(|| {
            tracing_subscriber::EnvFilter::new(
                "folia_bridge=debug,folia_omni=debug,folia_lyrics=debug,folia_player=debug,folia_library=debug,folia_store=debug,info",
            )
        });
    let _ = tracing_subscriber::fmt()
        .with_env_filter(filter)
        .with_target(true)
        .with_ansi(false)
        .with_writer(SinkFactory)
        .try_init();
}

/// Configures the diagnostic log directory and restores the persisted toggle before subsystems start.
pub(crate) fn configure(config_dir: &Path, cache_dir: &Path) {
    install_subscriber();
    install_panic_hook();
    let log_dir = cache_dir.join("logs");
    let flag_path = config_dir.join(FLAG_FILE_NAME);
    let enabled = flag_path.is_file();
    let (line_count, size_bytes, recent) = scan_existing(&log_dir);
    let _ = SINK.set(LogSink {
        enabled: AtomicBool::new(enabled),
        log_dir,
        flag_path,
        lock: Mutex::new(LogState { line_count, size_bytes, recent }),
    });
}

fn install_panic_hook() {
    static HOOK: std::sync::Once = std::sync::Once::new();
    HOOK.call_once(|| {
        let prev = std::panic::take_hook();
        std::panic::set_hook(Box::new(move |info| {
            let location = info
                .location()
                .map(|loc| format!("{}:{}:{}", loc.file(), loc.line(), loc.column()))
                .unwrap_or_else(|| "unknown".to_owned());
            let payload = info
                .payload()
                .downcast_ref::<&str>()
                .copied()
                .or_else(|| info.payload().downcast_ref::<String>().map(String::as_str))
                .unwrap_or("non-string panic payload");
            tracing::error!(location = %location, panic = %payload, "fatal rust panic");
            prev(info);
        }));
    });
}

pub(crate) fn record_crash(report: &str) {
    for line in report.lines().take(24) {
        tracing::error!(crash = %line, "uncaught exception");
    }
}

pub(crate) fn set_enabled(enabled: bool) {
    let Some(sink) = SINK.get() else {
        return;
    };
    sink.enabled.store(enabled, Ordering::Relaxed);
    if enabled {
        if let Some(parent) = sink.flag_path.parent() {
            let _ = fs::create_dir_all(parent);
        }
        let _ = fs::write(&sink.flag_path, b"1");
        let _ = fs::create_dir_all(&sink.log_dir);
        tracing::info!("diagnostic logging enabled");
    } else {
        let _ = fs::remove_file(&sink.flag_path);
    }
}

pub(crate) fn stats() -> DiagnosticLogStats {
    let Some(sink) = SINK.get() else {
        return DiagnosticLogStats { enabled: false, line_count: 0, size_bytes: 0, recent_lines: Vec::new() };
    };
    let guard = sink.lock.lock();
    DiagnosticLogStats {
        enabled: sink.enabled.load(Ordering::Relaxed),
        line_count: guard.line_count,
        size_bytes: guard.size_bytes,
        recent_lines: guard.recent.iter().cloned().collect(),
    }
}

pub(crate) fn clear() {
    let Some(sink) = SINK.get() else {
        return;
    };
    let mut guard = sink.lock.lock();
    let _ = fs::remove_file(sink.log_dir.join(ACTIVE_LOG_NAME));
    let _ = fs::remove_file(sink.log_dir.join(PREV_LOG_NAME));
    if let Ok(entries) = fs::read_dir(&sink.log_dir) {
        for entry in entries.flatten() {
            let name = entry.file_name();
            if name.to_string_lossy().starts_with("folia-log-") {
                let _ = fs::remove_file(entry.path());
            }
        }
    }
    guard.line_count = 0;
    guard.size_bytes = 0;
    guard.recent.clear();
}

pub(crate) fn export(device_header: &str) -> Result<String, crate::BridgeError> {
    let Some(sink) = SINK.get() else {
        return Err(crate::BridgeError::Directory { reason: "diagnostic logger not initialized".to_owned() });
    };
    let _guard = sink.lock.lock();
    fs::create_dir_all(&sink.log_dir)
        .map_err(|err| crate::BridgeError::Directory { reason: format!("cannot create log directory: {err}") })?;
    // Remove previous exported snapshots so cache/logs stays small.
    if let Ok(entries) = fs::read_dir(&sink.log_dir) {
        for entry in entries.flatten() {
            if entry.file_name().to_string_lossy().starts_with("folia-log-") {
                let _ = fs::remove_file(entry.path());
            }
        }
    }
    let stamp = SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_secs()).unwrap_or(0);
    let out_path = sink.log_dir.join(format!("folia-log-{stamp}.txt"));
    let mut out = fs::File::create(&out_path)
        .map_err(|err| crate::BridgeError::Directory { reason: format!("cannot create export log: {err}") })?;
    let header = format!(
        "=== Folia-rust-android Diagnostic Log ===\n{}\nexported_unix={}\n=========================================\n\n",
        device_header.trim(),
        stamp
    );
    out.write_all(header.as_bytes())
        .map_err(|err| crate::BridgeError::Directory { reason: format!("cannot write log header: {err}") })?;
    let mut wrote_any = false;
    for name in [PREV_LOG_NAME, ACTIVE_LOG_NAME] {
        let path = sink.log_dir.join(name);
        if let Ok(bytes) = fs::read(&path)
            && !bytes.is_empty()
        {
            out.write_all(&bytes)
                .map_err(|err| crate::BridgeError::Directory { reason: format!("cannot write log body: {err}") })?;
            wrote_any = true;
        }
    }
    if !wrote_any {
        let _ = out.write_all(b"(no log entries recorded yet)\n");
    }
    let _ = out.flush();
    Ok(out_path.to_string_lossy().into_owned())
}

fn scan_existing(log_dir: &Path) -> (u64, u64, VecDeque<String>) {
    let mut lines = 0u64;
    let mut bytes = 0u64;
    let mut recent = VecDeque::with_capacity(PREVIEW_LINES);
    for name in [PREV_LOG_NAME, ACTIVE_LOG_NAME] {
        if let Ok(data) = fs::read(log_dir.join(name)) {
            bytes = bytes.saturating_add(data.len() as u64);
            let text = String::from_utf8_lossy(&data);
            for line in text.lines() {
                lines = lines.saturating_add(1);
                push_recent(&mut recent, line);
            }
        }
    }
    (lines, bytes, recent)
}

fn push_recent(recent: &mut VecDeque<String>, line: &str) {
    let trimmed = line.trim();
    if trimmed.is_empty() {
        return;
    }
    if recent.len() >= PREVIEW_LINES {
        recent.pop_front();
    }
    recent.push_back(trimmed.to_owned());
}

fn redact_sensitive(raw: &str) -> String {
    let mut out = raw.to_owned();
    for key in ["cookie=", "sessionid=", "authorization:", "password=", "token=", "music_u="] {
        out = redact_key_case_insensitive(&out, key);
    }
    out
}

fn redact_key_case_insensitive(input: &str, needle_lower: &str) -> String {
    let lower = input.to_ascii_lowercase();
    if !lower.contains(needle_lower) {
        return input.to_owned();
    }
    let mut result = String::with_capacity(input.len());
    let mut pos = 0usize;
    while let Some(rel) = lower[pos..].find(needle_lower) {
        let start = pos + rel;
        let val_start = start + needle_lower.len();
        result.push_str(&input[pos..val_start]);
        result.push_str("[REDACTED]");
        let mut end = val_start;
        for (idx, ch) in input[val_start..].char_indices() {
            if ch.is_whitespace() || ch == ';' || ch == '&' || ch == '"' || ch == '\'' || ch == ',' {
                end = val_start + idx;
                break;
            }
            end = val_start + idx + ch.len_utf8();
        }
        pos = end;
    }
    result.push_str(&input[pos..]);
    result
}

#[derive(Clone, Copy)]
struct SinkFactory;

impl<'a> MakeWriter<'a> for SinkFactory {
    type Writer = SinkWriter;

    fn make_writer(&'a self) -> Self::Writer {
        match SINK.get() {
            Some(sink) if sink.enabled.load(Ordering::Relaxed) => SinkWriter::Active(Vec::with_capacity(256)),
            _ => SinkWriter::Disabled,
        }
    }
}

enum SinkWriter {
    Disabled,
    Active(Vec<u8>),
}

impl Write for SinkWriter {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        if let Self::Active(out) = self {
            out.extend_from_slice(buf);
        }
        Ok(buf.len())
    }

    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

impl Drop for SinkWriter {
    fn drop(&mut self) {
        let Self::Active(buf) = self else {
            return;
        };
        if buf.is_empty() {
            return;
        }
        let Some(sink) = SINK.get() else {
            return;
        };
        let text = String::from_utf8_lossy(buf);
        let cleaned = redact_sensitive(&text);
        let bytes = cleaned.as_bytes();
        let added_lines = bytes.iter().filter(|&&b| b == b'\n').count() as u64;
        let mut guard = sink.lock.lock();
        let _ = fs::create_dir_all(&sink.log_dir);
        let active = sink.log_dir.join(ACTIVE_LOG_NAME);
        let active_size = fs::metadata(&active).map(|m| m.len()).unwrap_or(0);
        if active_size.saturating_add(bytes.len() as u64) > MAX_LOG_BYTES {
            let prev = sink.log_dir.join(PREV_LOG_NAME);
            let _ = fs::remove_file(&prev);
            let _ = fs::rename(&active, &prev);
            let (lines, total, recent) = scan_existing(&sink.log_dir);
            guard.line_count = lines;
            guard.size_bytes = total;
            guard.recent = recent;
        }
        if let Ok(mut file) = OpenOptions::new().create(true).append(true).open(&active)
            && file.write_all(bytes).is_ok()
        {
            guard.line_count = guard.line_count.saturating_add(added_lines);
            guard.size_bytes = guard.size_bytes.saturating_add(bytes.len() as u64);
            for line in cleaned.lines() {
                push_recent(&mut guard.recent, line);
            }
        }
    }
}
