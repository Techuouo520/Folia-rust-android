// Signed Android remote update checks, Ed25519 verification, streaming SHA-256 download, and cache cleanup.

use std::collections::BTreeMap;
use std::io::{Read, Seek, SeekFrom, Write};
use std::path::{Component, Path, PathBuf};
use std::sync::Arc;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{Duration, Instant};

use base64::Engine as _;
use flate2::read::DeflateDecoder;
use parking_lot::Mutex;
use ring::digest::{Context, SHA256};
use ring::signature::{ED25519, UnparsedPublicKey};
use serde::Deserialize;

pub const OFFICIAL_MANIFEST_URL: &str = "https://update.folia-rust.techuouo.com/android/stable/latest.json";
pub const OFFICIAL_BETA_MANIFEST_URL: &str = "https://update.folia-rust.techuouo.com/android/beta/latest.json";
pub const GITHUB_MANIFEST_URL: &str =
    "https://github.com/Techuouo520/Folia-rust-android/releases/latest/download/latest.json";

const MANIFEST_TIMEOUT: Duration = Duration::from_secs(15);
const DOWNLOAD_TIMEOUT: Duration = Duration::from_secs(600);
const DOWNLOAD_THREADS: u64 = 4;
const MIN_RANGE_DOWNLOAD_BYTES: u64 = 2 * 1024 * 1024;
const CHUNK_RETRIES: usize = 2;
const MAX_MANIFEST_BYTES: usize = 256 * 1024;
const MAX_SIG_BYTES: usize = 1024;

// Ed25519 public key matching the offline release signing key (32 bytes raw).
pub const PUBLIC_KEY: [u8; 32] = [
    0x32, 0x6d, 0xc7, 0x49, 0xba, 0xd7, 0x50, 0xe0, 0xae, 0xdb, 0xc3, 0x45, 0xe6, 0x5e, 0x38, 0xa0, 0x8e, 0xeb, 0x86,
    0x35, 0xb5, 0x30, 0x00, 0x1b, 0xb0, 0x85, 0xf7, 0x32, 0x44, 0x90, 0x42, 0x31,
];

#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum UpdateSource {
    Official,
    Github,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum UpdateChannel {
    Stable,
    Beta,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum UpdatePhase {
    Idle,
    Checking,
    UpToDate,
    Available,
    Downloading,
    Ready,
    Error,
}

#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct UpdateSnapshot {
    pub phase: UpdatePhase,
    pub version: String,
    pub published_at: String,
    pub notes: String,
    pub target_id: String,
    pub url: String,
    pub sha256: String,
    pub total_bytes: u64,
    pub downloaded_bytes: u64,
    pub speed_bps: u64,
    pub apk_path: String,
    pub error: String,
}

impl Default for UpdateSnapshot {
    fn default() -> Self {
        Self {
            phase: UpdatePhase::Idle,
            version: String::new(),
            published_at: String::new(),
            notes: String::new(),
            target_id: String::new(),
            url: String::new(),
            sha256: String::new(),
            total_bytes: 0,
            downloaded_bytes: 0,
            speed_bps: 0,
            apk_path: String::new(),
            error: String::new(),
        }
    }
}

#[derive(Debug, Clone, Deserialize, PartialEq, Eq)]
pub struct Manifest {
    pub version: String,
    #[serde(default)]
    pub published_at: String,
    #[serde(default)]
    pub notes: BTreeMap<String, String>,
    #[serde(default)]
    pub targets: BTreeMap<String, TargetArtifact>,
}

#[derive(Debug, Clone, Deserialize, PartialEq, Eq)]
pub struct TargetArtifact {
    pub url: String,
    pub sha256: String,
    #[serde(default)]
    pub size: u64,
}

pub fn manifest_url_for(source: UpdateSource, channel: UpdateChannel) -> String {
    if cfg!(debug_assertions)
        && let Ok(url) = std::env::var("FOLIA_UPDATE_URL")
        && !url.trim().is_empty()
    {
        return url;
    }
    match (source, channel) {
        (UpdateSource::Official, UpdateChannel::Stable) => OFFICIAL_MANIFEST_URL.to_owned(),
        (UpdateSource::Github, UpdateChannel::Stable) => GITHUB_MANIFEST_URL.to_owned(),
        (_, UpdateChannel::Beta) => OFFICIAL_BETA_MANIFEST_URL.to_owned(),
    }
}

pub fn check_https_url(url: &str) -> Result<(), String> {
    if url.starts_with("https://") || (cfg!(debug_assertions) && url.starts_with("http://127.0.0.1")) {
        Ok(())
    } else {
        Err("update URL must use HTTPS".to_owned())
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum PreIdent {
    Numeric(u64),
    AlphaNum(String),
}

impl Ord for PreIdent {
    fn cmp(&self, other: &Self) -> std::cmp::Ordering {
        match (self, other) {
            (Self::Numeric(a), Self::Numeric(b)) => a.cmp(b),
            (Self::Numeric(_), Self::AlphaNum(_)) => std::cmp::Ordering::Less,
            (Self::AlphaNum(_), Self::Numeric(_)) => std::cmp::Ordering::Greater,
            (Self::AlphaNum(a), Self::AlphaNum(b)) => a.cmp(b),
        }
    }
}

impl PartialOrd for PreIdent {
    fn partial_cmp(&self, other: &Self) -> Option<std::cmp::Ordering> {
        Some(self.cmp(other))
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SemVer {
    pub major: u64,
    pub minor: u64,
    pub patch: u64,
    pub pre: Vec<PreIdent>,
}

impl Ord for SemVer {
    fn cmp(&self, other: &Self) -> std::cmp::Ordering {
        (self.major, self.minor, self.patch).cmp(&(other.major, other.minor, other.patch)).then_with(|| {
            match (self.pre.is_empty(), other.pre.is_empty()) {
                (true, true) => std::cmp::Ordering::Equal,
                (true, false) => std::cmp::Ordering::Greater,
                (false, true) => std::cmp::Ordering::Less,
                (false, false) => self.pre.cmp(&other.pre),
            }
        })
    }
}

impl PartialOrd for SemVer {
    fn partial_cmp(&self, other: &Self) -> Option<std::cmp::Ordering> {
        Some(self.cmp(other))
    }
}

pub fn parse_semver(raw: &str) -> Option<SemVer> {
    let trimmed = raw.trim().trim_start_matches('v');
    let without_build = match trimmed.split_once('+') {
        Some((head, build)) if !build.is_empty() => head,
        Some(_) => return None,
        None => trimmed,
    };
    let (core, pre_str) = match without_build.split_once('-') {
        Some((c, p)) => (c, Some(p)),
        None => (without_build, None),
    };
    let mut parts = core.split('.');
    let major = parts.next()?.parse().ok()?;
    let minor = parts.next()?.parse().ok()?;
    let patch = parts.next()?.parse().ok()?;
    if parts.next().is_some() {
        return None;
    }
    let mut pre = Vec::new();
    if let Some(p) = pre_str {
        if p.is_empty() {
            return None;
        }
        for seg in p.split('.') {
            if seg.is_empty() || !seg.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-') {
                return None;
            }
            if seg.bytes().all(|b| b.is_ascii_digit()) {
                pre.push(PreIdent::Numeric(seg.parse().ok()?));
            } else {
                pre.push(PreIdent::AlphaNum(seg.to_owned()));
            }
        }
    }
    Some(SemVer { major, minor, patch, pre })
}

/// Returns true when candidate is strictly newer than current under SemVer 2.0 ordering.
pub fn is_newer(current: &str, candidate: &str) -> bool {
    let (Some(cur), Some(cand)) = (parse_semver(current), parse_semver(candidate)) else {
        return false;
    };
    cand > cur
}

/// Verifies standard Base64 64-byte Ed25519 signature over the exact raw manifest bytes.
pub fn verify_manifest_signature(payload: &[u8], sig_b64: &str, public_key: &[u8]) -> Result<(), String> {
    let sig = base64::engine::general_purpose::STANDARD
        .decode(sig_b64.trim())
        .map_err(|_| "invalid update signature encoding".to_owned())?;
    if sig.len() != 64 {
        return Err("invalid update signature length".to_owned());
    }
    UnparsedPublicKey::new(&ED25519, public_key)
        .verify(payload, &sig)
        .map_err(|_| "update manifest signature verification failed".to_owned())
}

pub fn parse_manifest(payload: &[u8]) -> Result<Manifest, String> {
    serde_json::from_slice(payload).map_err(|err| format!("invalid update manifest: {err}"))
}

pub fn target_id_for_abi(abi: &str) -> &'static str {
    match abi.trim().to_ascii_lowercase().as_str() {
        "arm64-v8a" | "android-arm64" | "aarch64" => "android-arm64",
        "armeabi-v7a" | "android-armv7" | "armv7" => "android-armv7",
        "x86_64" | "android-x86_64" | "amd64" => "android-x86_64",
        "x86" | "android-x86" => "android-x86",
        _ => "android-universal",
    }
}

/// Picks the device primary ABI artifact first, falling back to android-universal.
pub fn select_target<'a>(manifest: &'a Manifest, abi: &str) -> Option<(&'a str, &'a TargetArtifact)> {
    let primary = target_id_for_abi(abi);
    if let Some((key, artifact)) = manifest.targets.get_key_value(primary) {
        return Some((key.as_str(), artifact));
    }
    manifest.targets.get_key_value("android-universal").map(|(key, artifact)| (key.as_str(), artifact))
}

/// Resolves localized release notes with exact match, language prefix, zh-CN, en, and first-entry fallback.
pub fn select_notes(notes: &BTreeMap<String, String>, locale: &str) -> String {
    let normalized = locale.trim().replace('_', "-");
    if let Some(exact) = notes.get(&normalized)
        && !exact.trim().is_empty()
    {
        return exact.trim().to_owned();
    }
    let lower = normalized.to_ascii_lowercase();
    if let Some((_, value)) = notes.iter().find(|(k, v)| k.eq_ignore_ascii_case(&normalized) && !v.trim().is_empty()) {
        return value.trim().to_owned();
    }
    if let Some((lang, _)) = lower.split_once('-')
        && let Some((_, value)) = notes.iter().find(|(k, v)| {
            let kl = k.to_ascii_lowercase();
            (kl == lang || kl.starts_with(&format!("{lang}-"))) && !v.trim().is_empty()
        })
    {
        return value.trim().to_owned();
    }
    for fallback in ["zh-CN", "en"] {
        if let Some(value) = notes.get(fallback)
            && !value.trim().is_empty()
        {
            return value.trim().to_owned();
        }
    }
    notes.values().find(|v| !v.trim().is_empty()).map(|v| v.trim().to_owned()).unwrap_or_default()
}

pub fn hex_lower(bytes: &[u8]) -> String {
    let mut out = String::with_capacity(bytes.len() * 2);
    for byte in bytes {
        use std::fmt::Write as _;
        let _ = write!(out, "{byte:02x}");
    }
    out
}

pub fn sha256_hex(data: &[u8]) -> String {
    let mut ctx = Context::new(&SHA256);
    ctx.update(data);
    hex_lower(ctx.finish().as_ref())
}

/// Removes leftover .part/.extract/.zip downloads and APKs/markers whose version is <= current_version.
pub fn cleanup_old_updates(cache_dir: &Path, current_version: &str) {
    let dir = cache_dir.join("updates");
    let Ok(entries) = std::fs::read_dir(&dir) else {
        return;
    };
    for entry in entries.flatten() {
        let path = entry.path();
        let Some(name) = path.file_name().and_then(|n| n.to_str()) else {
            continue;
        };
        if name.ends_with(".part") || name.ends_with(".extract") || name.ends_with(".zip") {
            let _ = std::fs::remove_file(&path);
            continue;
        }
        if let Some(ver) = extract_artifact_version(name)
            && !is_newer(current_version, ver)
        {
            let _ = std::fs::remove_file(&path);
        }
    }
}

fn extract_artifact_version(file_name: &str) -> Option<&str> {
    let rest = file_name.strip_prefix("folia-v")?;
    let trimmed = rest.strip_suffix(".apk.sha256").or_else(|| rest.strip_suffix(".apk"))?;
    Some(trimmed.split('-').next().unwrap_or(trimmed))
}

enum FetchOutcome {
    Ok(Vec<u8>),
    NotFound,
}

async fn fetch_bounded(client: &reqwest::Client, url: &str, max_bytes: usize) -> Result<FetchOutcome, String> {
    check_https_url(url)?;
    match fetch_bounded_once(client, url, max_bytes).await {
        Ok(outcome) => Ok(outcome),
        Err(err) if err.starts_with("网络请求失败:") || err.starts_with("读取更新信息失败:") => {
            tokio::time::sleep(Duration::from_millis(600)).await;
            fetch_bounded_once(client, url, max_bytes).await
        }
        Err(err) => Err(err),
    }
}

async fn fetch_bounded_once(client: &reqwest::Client, url: &str, max_bytes: usize) -> Result<FetchOutcome, String> {
    let mut resp = client.get(url).send().await.map_err(|err| format!("网络请求失败: {err}"))?;
    if resp.status() == reqwest::StatusCode::NOT_FOUND {
        return Ok(FetchOutcome::NotFound);
    }
    if !resp.status().is_success() {
        return Err(format!("HTTP {}", resp.status().as_u16()));
    }
    if resp.content_length().is_some_and(|len| len as usize > max_bytes) {
        return Err("更新清单体积超出限制".to_owned());
    }
    let mut bytes = Vec::new();
    while let Some(chunk) = resp.chunk().await.map_err(|err| format!("读取更新信息失败: {err}"))? {
        if bytes.len().saturating_add(chunk.len()) > max_bytes {
            return Err("更新清单体积超出限制".to_owned());
        }
        bytes.extend_from_slice(&chunk);
    }
    Ok(FetchOutcome::Ok(bytes))
}

fn build_http_client(timeout: Duration, current_version: &str) -> Result<reqwest::Client, String> {
    reqwest::Client::builder()
        .tls_backend_preconfigured(folia_omni::tls_client_config())
        .connect_timeout(Duration::from_secs(15))
        .timeout(timeout)
        .user_agent(format!("Folia-Android/{current_version}"))
        .build()
        .map_err(|err| format!("网络客户端初始化失败: {err}"))
}

async fn check_remote(
    url: &str,
    current_version: &str,
    abi: &str,
    locale: &str,
    cache_dir: &Path,
) -> Result<Option<UpdateSnapshot>, String> {
    let client = build_http_client(MANIFEST_TIMEOUT, current_version)?;
    let sig_url = format!("{url}.sig");
    let (manifest_res, sig_res) =
        tokio::join!(fetch_bounded(&client, url, MAX_MANIFEST_BYTES), fetch_bounded(&client, &sig_url, MAX_SIG_BYTES));
    let payload = match manifest_res? {
        FetchOutcome::Ok(bytes) => bytes,
        FetchOutcome::NotFound => return Ok(None),
    };
    let sig_bytes = match sig_res? {
        FetchOutcome::Ok(bytes) => bytes,
        FetchOutcome::NotFound => return Err("签名文件缺失 (HTTP 404)".to_owned()),
    };
    let sig_text = std::str::from_utf8(&sig_bytes).map_err(|_| "签名编码无效".to_owned())?;
    verify_manifest_signature(&payload, sig_text, &PUBLIC_KEY)?;
    let manifest = parse_manifest(&payload)?;
    if !is_newer(current_version, &manifest.version) {
        return Ok(None);
    }
    let Some((target_id, artifact)) = select_target(&manifest, abi) else {
        return Err("当前设备架构暂无可用安装包".to_owned());
    };
    let target_id = target_id.to_owned();
    let artifact = artifact.clone();
    check_https_url(&artifact.url)?;
    let notes = select_notes(&manifest.notes, locale);
    let ready_path = apk_final_path(cache_dir, &manifest.version);
    let already_ready = ready_path.is_file() && is_ready_apk_matching(&ready_path, &artifact.sha256);
    Ok(Some(UpdateSnapshot {
        phase: if already_ready { UpdatePhase::Ready } else { UpdatePhase::Available },
        version: manifest.version,
        published_at: manifest.published_at,
        notes,
        target_id,
        url: artifact.url,
        sha256: artifact.sha256,
        total_bytes: artifact.size,
        downloaded_bytes: if already_ready { artifact.size } else { 0 },
        speed_bps: 0,
        apk_path: if already_ready { ready_path.to_string_lossy().into_owned() } else { String::new() },
        error: String::new(),
    }))
}

fn apk_final_path(cache_dir: &Path, version: &str) -> PathBuf {
    cache_dir.join("updates").join(format!("folia-v{version}.apk"))
}

fn apk_part_path(cache_dir: &Path, version: &str) -> PathBuf {
    cache_dir.join("updates").join(format!("folia-v{version}.pkg.part"))
}

fn apk_marker_path(final_apk: &Path) -> PathBuf {
    let mut name = final_apk.as_os_str().to_os_string();
    name.push(".sha256");
    PathBuf::from(name)
}

fn is_ready_apk_matching(apk_path: &Path, expected_sha256: &str) -> bool {
    let marker = apk_marker_path(apk_path);
    if let Ok(saved) = std::fs::read_to_string(&marker)
        && saved.trim().eq_ignore_ascii_case(expected_sha256.trim())
    {
        return true;
    }
    verify_file_sha256(apk_path, expected_sha256)
}

fn verify_file_sha256(path: &Path, expected_hex: &str) -> bool {
    let Ok(mut file) = std::fs::File::open(path) else {
        return false;
    };
    let mut hasher = Context::new(&SHA256);
    let mut buf = [0u8; 32 * 1024];
    loop {
        match file.read(&mut buf) {
            Ok(0) => break,
            Ok(n) => hasher.update(&buf[..n]),
            Err(_) => return false,
        }
    }
    hex_lower(hasher.finish().as_ref()).eq_ignore_ascii_case(expected_hex.trim())
}

struct ZipEntry {
    name: String,
    method: u16,
    compressed_size: u64,
    uncompressed_size: u64,
    local_header_offset: u64,
}

fn read_u16_le(bytes: &[u8], off: usize) -> Option<u16> {
    Some(u16::from_le_bytes(bytes.get(off..off + 2)?.try_into().ok()?))
}

fn read_u32_le(bytes: &[u8], off: usize) -> Option<u32> {
    Some(u32::from_le_bytes(bytes.get(off..off + 4)?.try_into().ok()?))
}

fn read_zip_entries(file: &mut std::fs::File) -> Result<Vec<ZipEntry>, String> {
    let file_len = file.seek(SeekFrom::End(0)).map_err(|err| format!("读取安装包失败: {err}"))?;
    if file_len < 22 {
        return Err("下载文件不是有效的 APK 或 ZIP 安装包".to_owned());
    }
    let tail_len = file_len.min(65_557) as usize;
    file.seek(SeekFrom::End(-(tail_len as i64))).map_err(|err| format!("读取安装包失败: {err}"))?;
    let mut tail = vec![0u8; tail_len];
    file.read_exact(&mut tail).map_err(|err| format!("读取安装包失败: {err}"))?;
    let eocd_pos = (0..=tail.len() - 22)
        .rev()
        .find(|&i| tail.get(i..i + 4) == Some(&[0x50, 0x4b, 0x05, 0x06]))
        .ok_or_else(|| "下载文件不是有效的 APK 或 ZIP 安装包".to_owned())?;
    let total_entries = read_u16_le(&tail, eocd_pos + 10).ok_or_else(|| "ZIP 目录损坏".to_owned())? as usize;
    let cd_size = read_u32_le(&tail, eocd_pos + 12).ok_or_else(|| "ZIP 目录损坏".to_owned())? as usize;
    let cd_offset = read_u32_le(&tail, eocd_pos + 16).ok_or_else(|| "ZIP 目录损坏".to_owned())? as u64;
    if cd_offset.saturating_add(cd_size as u64) > file_len || cd_size > 16 * 1024 * 1024 {
        return Err("ZIP 目录边界无效".to_owned());
    }
    file.seek(SeekFrom::Start(cd_offset)).map_err(|err| format!("读取 ZIP 目录失败: {err}"))?;
    let mut cd = vec![0u8; cd_size];
    file.read_exact(&mut cd).map_err(|err| format!("读取 ZIP 目录失败: {err}"))?;
    let mut entries = Vec::with_capacity(total_entries.min(4096));
    let mut pos = 0usize;
    for _ in 0..total_entries {
        if pos + 46 > cd.len() || cd.get(pos..pos + 4) != Some(&[0x50, 0x4b, 0x01, 0x02]) {
            return Err("ZIP 目录项损坏".to_owned());
        }
        let method = read_u16_le(&cd, pos + 10).ok_or_else(|| "ZIP 目录项损坏".to_owned())?;
        let compressed_size = read_u32_le(&cd, pos + 20).ok_or_else(|| "ZIP 目录项损坏".to_owned())? as u64;
        let uncompressed_size = read_u32_le(&cd, pos + 24).ok_or_else(|| "ZIP 目录项损坏".to_owned())? as u64;
        let name_len = read_u16_le(&cd, pos + 28).ok_or_else(|| "ZIP 目录项损坏".to_owned())? as usize;
        let extra_len = read_u16_le(&cd, pos + 30).ok_or_else(|| "ZIP 目录项损坏".to_owned())? as usize;
        let comment_len = read_u16_le(&cd, pos + 32).ok_or_else(|| "ZIP 目录项损坏".to_owned())? as usize;
        let local_header_offset = read_u32_le(&cd, pos + 42).ok_or_else(|| "ZIP 目录项损坏".to_owned())? as u64;
        let name_end = pos + 46 + name_len;
        let Some(name_bytes) = cd.get(pos + 46..name_end) else {
            return Err("ZIP 文件名越界".to_owned());
        };
        let name = String::from_utf8_lossy(name_bytes).into_owned();
        entries.push(ZipEntry { name, method, compressed_size, uncompressed_size, local_header_offset });
        pos = name_end.saturating_add(extra_len).saturating_add(comment_len);
    }
    Ok(entries)
}

fn is_safe_zip_entry_path(name: &str) -> bool {
    if name.is_empty() || name.starts_with('/') || name.starts_with('\\') || name.contains('\\') || name.contains(':') {
        return false;
    }
    Path::new(name).components().all(|c| matches!(c, Component::Normal(_)))
}

/// Finalizes a SHA-256-verified downloaded package into `final_apk`, supporting both direct `.apk` and `.zip`-wrapped `.apk`.
pub fn finalize_package(downloaded_part: &Path, final_apk: &Path, source_url: &str) -> Result<(), String> {
    const MAX_APK_BYTES: u64 = 512 * 1024 * 1024;
    let mut archive = std::fs::File::open(downloaded_part).map_err(|err| format!("无法打开下载文件: {err}"))?;
    let entries = read_zip_entries(&mut archive)?;
    let url_is_apk = source_url.split('?').next().unwrap_or(source_url).to_ascii_lowercase().ends_with(".apk");
    let has_manifest = entries.iter().any(|entry| entry.name == "AndroidManifest.xml");
    if has_manifest || url_is_apk {
        drop(archive);
        if final_apk.exists() {
            let _ = std::fs::remove_file(final_apk);
        }
        std::fs::rename(downloaded_part, final_apk).map_err(|err| format!("保存安装包失败: {err}"))?;
        return Ok(());
    }
    // Outer .zip wrapping an .apk (e.g. Bitiful S4 object storage): validate entry path and extract safely.
    let mut apk_entry: Option<&ZipEntry> = None;
    for entry in &entries {
        if entry.name.to_ascii_lowercase().ends_with(".apk") {
            if !is_safe_zip_entry_path(&entry.name) {
                let _ = std::fs::remove_file(downloaded_part);
                return Err("压缩包内存在不安全路径，已拒绝解压".to_owned());
            }
            apk_entry = Some(entry);
            break;
        }
    }
    let Some(entry) = apk_entry else {
        let _ = std::fs::remove_file(downloaded_part);
        return Err("更新压缩包中未找到 APK 安装包".to_owned());
    };
    if entry.uncompressed_size > MAX_APK_BYTES {
        let _ = std::fs::remove_file(downloaded_part);
        return Err("安装包体积超出安全限制".to_owned());
    }
    archive.seek(SeekFrom::Start(entry.local_header_offset)).map_err(|err| format!("读取压缩包条目失败: {err}"))?;
    let mut lfh = [0u8; 30];
    archive.read_exact(&mut lfh).map_err(|err| format!("读取压缩包条目头失败: {err}"))?;
    if lfh.get(0..4) != Some(&[0x50, 0x4b, 0x03, 0x04]) {
        let _ = std::fs::remove_file(downloaded_part);
        return Err("压缩包本地文件头损坏".to_owned());
    }
    let lfh_name_len = read_u16_le(&lfh, 26).ok_or_else(|| "压缩包头损坏".to_owned())? as u64;
    let lfh_extra_len = read_u16_le(&lfh, 28).ok_or_else(|| "压缩包头损坏".to_owned())? as u64;
    archive
        .seek(SeekFrom::Current((lfh_name_len + lfh_extra_len) as i64))
        .map_err(|err| format!("定位安装包数据失败: {err}"))?;
    let extract_path = final_apk.with_extension("apk.extract");
    let mut out = std::fs::File::create(&extract_path).map_err(|err| format!("无法创建解压文件: {err}"))?;
    let limited = archive.take(entry.compressed_size);
    let copy_result = match entry.method {
        0 => std::io::copy(&mut limited.take(MAX_APK_BYTES), &mut out),
        8 => {
            let decoder = DeflateDecoder::new(limited);
            std::io::copy(&mut decoder.take(MAX_APK_BYTES), &mut out)
        }
        other => {
            drop(out);
            let _ = std::fs::remove_file(&extract_path);
            let _ = std::fs::remove_file(downloaded_part);
            return Err(format!("不支持的压缩算法 ({other})"));
        }
    };
    drop(out);
    if let Err(err) = copy_result {
        let _ = std::fs::remove_file(&extract_path);
        let _ = std::fs::remove_file(downloaded_part);
        return Err(format!("解压安装包失败: {err}"));
    }
    let _ = std::fs::remove_file(downloaded_part);
    if final_apk.exists() {
        let _ = std::fs::remove_file(final_apk);
    }
    std::fs::rename(&extract_path, final_apk).map_err(|err| format!("保存解压后的安装包失败: {err}"))?;
    Ok(())
}

async fn probe_range_support(client: &reqwest::Client, url: &str) -> Option<u64> {
    let resp = client.head(url).send().await.ok()?;
    if !resp.status().is_success() {
        return None;
    }
    let accepts_bytes = resp
        .headers()
        .get(reqwest::header::ACCEPT_RANGES)
        .and_then(|v| v.to_str().ok())
        .is_some_and(|v| v.to_ascii_lowercase().contains("bytes"));
    if !accepts_bytes {
        return None;
    }
    let total = resp.content_length()?;
    (total >= MIN_RANGE_DOWNLOAD_BYTES).then_some(total)
}

async fn download_chunk_with_retry(
    client: reqwest::Client,
    url: String,
    start: u64,
    end: u64,
    chunk_path: PathBuf,
    counter: Arc<AtomicU64>,
) -> Result<(), String> {
    let expected_len = end - start + 1;
    let mut written: u64 = 0;
    let mut file = std::fs::File::create(&chunk_path).map_err(|err| format!("无法创建分片文件: {err}"))?;
    let mut attempts = 0usize;
    while written < expected_len {
        let range_header = format!("bytes={}-{end}", start + written);
        let send_res = client.get(&url).header(reqwest::header::RANGE, range_header).send().await;
        let mut resp = match send_res {
            Ok(resp) if resp.status() == reqwest::StatusCode::PARTIAL_CONTENT => resp,
            Ok(resp) => {
                if attempts < CHUNK_RETRIES {
                    attempts += 1;
                    tokio::time::sleep(Duration::from_millis(500)).await;
                    continue;
                }
                return Err(format!("分片下载失败 (HTTP {})", resp.status().as_u16()));
            }
            Err(err) => {
                if attempts < CHUNK_RETRIES {
                    attempts += 1;
                    tokio::time::sleep(Duration::from_millis(500)).await;
                    continue;
                }
                return Err(format!("分片下载失败: {err}"));
            }
        };
        let mut stream_err = None;
        while let Some(chunk_res) = resp.chunk().await.transpose() {
            match chunk_res {
                Ok(chunk) => {
                    let remaining = (expected_len - written) as usize;
                    let take = chunk.len().min(remaining);
                    if take > 0 {
                        file.write_all(&chunk[..take]).map_err(|err| format!("写入分片失败: {err}"))?;
                        written += take as u64;
                        counter.fetch_add(take as u64, Ordering::Relaxed);
                    }
                    if written >= expected_len {
                        break;
                    }
                }
                Err(err) => {
                    stream_err = Some(err);
                    break;
                }
            }
        }
        if let Some(err) = stream_err {
            if attempts < CHUNK_RETRIES {
                attempts += 1;
                tokio::time::sleep(Duration::from_millis(500)).await;
                continue;
            }
            return Err(format!("下载中断: {err}"));
        }
        if written < expected_len {
            if attempts < CHUNK_RETRIES {
                attempts += 1;
                tokio::time::sleep(Duration::from_millis(500)).await;
                continue;
            }
            return Err("分片下载未完整结束".to_owned());
        }
    }
    Ok(())
}

async fn download_parallel_ranges(
    client: &reqwest::Client,
    url: &str,
    total: u64,
    part_path: &Path,
    on_progress: &mut impl FnMut(u64, u64, u64),
) -> Result<String, String> {
    let chunk_size = total.div_ceil(DOWNLOAD_THREADS);
    let counter = Arc::new(AtomicU64::new(0));
    let mut chunk_paths = Vec::with_capacity(DOWNLOAD_THREADS as usize);
    let mut handles = Vec::with_capacity(DOWNLOAD_THREADS as usize);
    for idx in 0..DOWNLOAD_THREADS {
        let start = idx * chunk_size;
        if start >= total {
            break;
        }
        let end = (start + chunk_size - 1).min(total - 1);
        let chunk_path = part_path.with_extension(format!("part.{idx}"));
        chunk_paths.push(chunk_path.clone());
        let handle = tokio::spawn(download_chunk_with_retry(
            client.clone(),
            url.to_owned(),
            start,
            end,
            chunk_path,
            Arc::clone(&counter),
        ));
        handles.push(handle);
    }

    let mut last_bytes: u64 = 0;
    let mut window_start = Instant::now();
    let mut speed_bps: u64 = 0;
    on_progress(0, total, 0);
    while !handles.iter().all(tokio::task::JoinHandle::is_finished) {
        tokio::time::sleep(Duration::from_millis(110)).await;
        let now_bytes = counter.load(Ordering::Relaxed);
        let elapsed = window_start.elapsed();
        let delta = now_bytes.saturating_sub(last_bytes);
        if elapsed >= Duration::from_millis(100) {
            let instant_bps = (delta as f64 / elapsed.as_secs_f64()) as u64;
            speed_bps = if speed_bps == 0 { instant_bps } else { (speed_bps * 3 + instant_bps) / 4 };
            on_progress(now_bytes.min(total), total, speed_bps);
            last_bytes = now_bytes;
            window_start = Instant::now();
        }
    }

    let mut first_err: Option<String> = None;
    for handle in handles {
        match handle.await {
            Ok(Ok(())) => {}
            Ok(Err(err)) => {
                if first_err.is_none() {
                    first_err = Some(err);
                }
            }
            Err(err) => {
                if first_err.is_none() {
                    first_err = Some(format!("下载任务异常: {err}"));
                }
            }
        }
    }
    if let Some(err) = first_err {
        for path in &chunk_paths {
            let _ = std::fs::remove_file(path);
        }
        return Err(err);
    }
    on_progress(total, total, speed_bps);

    // Merge chunks sequentially into part_path while hashing SHA-256.
    let mut out = std::fs::File::create(part_path).map_err(|err| format!("无法创建安装包文件: {err}"))?;
    let mut hasher = Context::new(&SHA256);
    let mut buf = vec![0u8; 64 * 1024];
    for path in &chunk_paths {
        let mut reader = std::fs::File::open(path).map_err(|err| format!("读取分片失败: {err}"))?;
        loop {
            let n = reader.read(&mut buf).map_err(|err| format!("读取分片失败: {err}"))?;
            if n == 0 {
                break;
            }
            out.write_all(&buf[..n]).map_err(|err| format!("合并安装包失败: {err}"))?;
            hasher.update(&buf[..n]);
        }
        drop(reader);
        let _ = std::fs::remove_file(path);
    }
    drop(out);
    Ok(hex_lower(hasher.finish().as_ref()))
}

async fn download_single_stream(
    client: &reqwest::Client,
    url: &str,
    expected_size: u64,
    part_path: &Path,
    on_progress: &mut impl FnMut(u64, u64, u64),
) -> Result<String, String> {
    let mut resp = client.get(url).send().await.map_err(|err| format!("下载失败: {err}"))?;
    if !resp.status().is_success() {
        return Err(format!("下载失败 (HTTP {})", resp.status().as_u16()));
    }
    let total = resp.content_length().unwrap_or(expected_size);
    let mut file = std::fs::File::create(part_path).map_err(|err| format!("无法创建安装包文件: {err}"))?;
    let mut hasher = Context::new(&SHA256);
    let mut downloaded: u64 = 0;
    let mut window_bytes: u64 = 0;
    let mut window_start = Instant::now();
    let mut speed_bps: u64 = 0;
    on_progress(0, total, 0);
    while let Some(chunk) = resp.chunk().await.map_err(|err| format!("下载中断: {err}"))? {
        if let Err(err) = file.write_all(&chunk) {
            drop(file);
            let _ = std::fs::remove_file(part_path);
            return Err(format!("写入安装包失败: {err}"));
        }
        hasher.update(&chunk);
        let len = chunk.len() as u64;
        downloaded = downloaded.saturating_add(len);
        window_bytes = window_bytes.saturating_add(len);
        let elapsed = window_start.elapsed();
        if elapsed >= Duration::from_millis(110) {
            let instant_bps = (window_bytes as f64 / elapsed.as_secs_f64()) as u64;
            speed_bps = if speed_bps == 0 { instant_bps } else { (speed_bps * 3 + instant_bps) / 4 };
            on_progress(downloaded, total, speed_bps);
            window_bytes = 0;
            window_start = Instant::now();
        }
    }
    on_progress(downloaded, total, speed_bps);
    drop(file);
    Ok(hex_lower(hasher.finish().as_ref()))
}

async fn download_apk(
    version: &str,
    url: &str,
    expected_sha256: &str,
    expected_size: u64,
    current_version: &str,
    cache_dir: &Path,
    mut on_progress: impl FnMut(u64, u64, u64),
) -> Result<PathBuf, String> {
    check_https_url(url)?;
    let dir = cache_dir.join("updates");
    std::fs::create_dir_all(&dir).map_err(|err| format!("无法创建更新缓存目录: {err}"))?;
    let final_path = apk_final_path(cache_dir, version);
    let part_path = apk_part_path(cache_dir, version);
    let client = build_http_client(DOWNLOAD_TIMEOUT, current_version)?;
    let actual = if let Some(total) = probe_range_support(&client, url).await {
        tracing::info!(threads = DOWNLOAD_THREADS, total, "updater using parallel range download");
        match download_parallel_ranges(&client, url, total, &part_path, &mut on_progress).await {
            Ok(hash) => hash,
            Err(err) => {
                tracing::warn!(%err, "parallel range download failed, falling back to single stream");
                download_single_stream(&client, url, expected_size, &part_path, &mut on_progress).await?
            }
        }
    } else {
        download_single_stream(&client, url, expected_size, &part_path, &mut on_progress).await?
    };
    if !actual.eq_ignore_ascii_case(expected_sha256.trim()) {
        let _ = std::fs::remove_file(&part_path);
        return Err("安装包 SHA-256 校验失败，已自动删除损坏文件".to_owned());
    }
    finalize_package(&part_path, &final_path, url)?;
    let _ = std::fs::write(apk_marker_path(&final_path), expected_sha256.trim());
    Ok(final_path)
}

struct UpdateState {
    generation: u64,
    task: Option<tokio::task::AbortHandle>,
    snapshot: UpdateSnapshot,
    current_version: String,
}

pub(crate) struct UpdateHost {
    runtime: tokio::runtime::Runtime,
    cache_dir: PathBuf,
    state: Arc<Mutex<UpdateState>>,
}

impl UpdateHost {
    pub(crate) fn start(cache_dir: PathBuf) -> Result<Self, crate::BridgeError> {
        let runtime =
            tokio::runtime::Builder::new_multi_thread().worker_threads(1).enable_all().build().map_err(|error| {
                crate::BridgeError::Directory { reason: format!("cannot start updater runtime: {error}") }
            })?;
        Ok(Self {
            runtime,
            cache_dir,
            state: Arc::new(Mutex::new(UpdateState {
                generation: 0,
                task: None,
                snapshot: UpdateSnapshot::default(),
                current_version: String::new(),
            })),
        })
    }

    pub(crate) fn snapshot(&self) -> UpdateSnapshot {
        self.state.lock().snapshot.clone()
    }

    pub(crate) fn cleanup(&self, current_version: &str) {
        cleanup_old_updates(&self.cache_dir, current_version);
    }

    pub(crate) fn reset(&self) {
        let mut guard = self.state.lock();
        guard.generation = guard.generation.wrapping_add(1);
        if let Some(prev) = guard.task.take() {
            prev.abort();
        }
        guard.snapshot = UpdateSnapshot::default();
    }

    pub(crate) fn begin_check(
        &self,
        source: UpdateSource,
        channel: UpdateChannel,
        current_version: String,
        abi: String,
        locale: String,
    ) {
        let mut guard = self.state.lock();
        guard.generation = guard.generation.wrapping_add(1);
        if let Some(prev) = guard.task.take() {
            prev.abort();
        }
        guard.current_version = current_version.clone();
        guard.snapshot = UpdateSnapshot { phase: UpdatePhase::Checking, ..UpdateSnapshot::default() };
        let generation = guard.generation;
        let state = Arc::clone(&self.state);
        let cache_dir = self.cache_dir.clone();
        let url = manifest_url_for(source, channel);
        tracing::info!(?source, ?channel, %url, %current_version, %abi, "update check started");
        let task = self.runtime.spawn(async move {
            let result = check_remote(&url, &current_version, &abi, &locale, &cache_dir).await;
            let mut guard = state.lock();
            if guard.generation != generation {
                return;
            }
            match result {
                Ok(Some(snapshot)) => {
                    tracing::info!(version = %snapshot.version, target = %snapshot.target_id, "update available");
                    guard.snapshot = snapshot;
                }
                Ok(None) => {
                    tracing::info!("update check finished: up to date");
                    guard.snapshot = UpdateSnapshot { phase: UpdatePhase::UpToDate, ..UpdateSnapshot::default() };
                }
                Err(error) => {
                    tracing::warn!(%error, "update check failed");
                    guard.snapshot = UpdateSnapshot { phase: UpdatePhase::Error, error, ..UpdateSnapshot::default() };
                }
            }
        });
        guard.task = Some(task.abort_handle());
    }

    pub(crate) fn begin_download(&self) {
        let mut guard = self.state.lock();
        if guard.snapshot.phase != UpdatePhase::Available && guard.snapshot.phase != UpdatePhase::Error {
            return;
        }
        if guard.snapshot.url.is_empty() || guard.snapshot.sha256.is_empty() || guard.snapshot.version.is_empty() {
            return;
        }
        guard.generation = guard.generation.wrapping_add(1);
        if let Some(prev) = guard.task.take() {
            prev.abort();
        }
        let generation = guard.generation;
        let version = guard.snapshot.version.clone();
        let url = guard.snapshot.url.clone();
        let sha256 = guard.snapshot.sha256.clone();
        let expected_size = guard.snapshot.total_bytes;
        let current_version = guard.current_version.clone();
        guard.snapshot.phase = UpdatePhase::Downloading;
        guard.snapshot.downloaded_bytes = 0;
        guard.snapshot.speed_bps = 0;
        guard.snapshot.error.clear();
        let state = Arc::clone(&self.state);
        let cache_dir = self.cache_dir.clone();
        let task = self.runtime.spawn(async move {
            let progress_state = Arc::clone(&state);
            let result = download_apk(
                &version,
                &url,
                &sha256,
                expected_size,
                &current_version,
                &cache_dir,
                move |downloaded, total, speed_bps| {
                    let mut guard = progress_state.lock();
                    if guard.generation == generation && guard.snapshot.phase == UpdatePhase::Downloading {
                        guard.snapshot.downloaded_bytes = downloaded;
                        if total > 0 {
                            guard.snapshot.total_bytes = total;
                        }
                        guard.snapshot.speed_bps = speed_bps;
                    }
                },
            )
            .await;
            let mut guard = state.lock();
            if guard.generation != generation {
                return;
            }
            match result {
                Ok(path) => {
                    guard.snapshot.phase = UpdatePhase::Ready;
                    guard.snapshot.apk_path = path.to_string_lossy().into_owned();
                    guard.snapshot.speed_bps = 0;
                    if guard.snapshot.total_bytes > 0 {
                        guard.snapshot.downloaded_bytes = guard.snapshot.total_bytes;
                    }
                }
                Err(error) => {
                    guard.snapshot.phase = UpdatePhase::Error;
                    guard.snapshot.speed_bps = 0;
                    guard.snapshot.error = error;
                }
            }
        });
        guard.task = Some(task.abort_handle());
    }
}
