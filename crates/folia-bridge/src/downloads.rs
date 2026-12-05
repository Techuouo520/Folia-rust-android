// Online track download queue: fetches full audio via omni, embeds tags/cover with lofty, writes .lrc, and indexes locally.

use std::collections::HashMap;
use std::io::Cursor;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::Duration;

use folia_core::{AudioQuality, Lyrics, OnlineId, Track};
use folia_omni::Omni;
use lofty::config::WriteOptions;
use lofty::file::{AudioFile, TaggedFileExt};
use lofty::picture::{MimeType, Picture, PictureType};
use lofty::probe::Probe;
use lofty::tag::{Accessor, Tag};
use parking_lot::Mutex;
use tokio::sync::Semaphore;

use crate::library::LibraryHost;
use crate::online::SourceReadiness;
use crate::{BridgeError, LibraryTrack};

const DEFAULT_DOWNLOAD_FOLDER: &str = "/storage/emulated/0/Music/Folia";
const CONCURRENT_DOWNLOADS: usize = 2;

#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum DownloadPhase {
    Queued,
    Downloading,
    Completed,
    Failed,
    Cancelled,
}

#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct DownloadTask {
    pub id: String,
    pub title: String,
    pub artist: String,
    pub album: String,
    pub provider: String,
    pub song_id: String,
    pub quality: String,
    pub phase: DownloadPhase,
    pub saved_path: String,
    pub error: String,
}

struct StoredTask {
    view: DownloadTask,
    track: LibraryTrack,
}

struct DownloadState {
    tasks: Vec<StoredTask>,
    handles: HashMap<String, tokio::task::AbortHandle>,
}

pub(crate) struct DownloadHost {
    omni: Omni,
    runtime: tokio::runtime::Handle,
    sources_ready: SourceReadiness,
    library: LibraryHost,
    fallback_dir: PathBuf,
    semaphore: Arc<Semaphore>,
    state: Arc<Mutex<DownloadState>>,
}

impl DownloadHost {
    pub(crate) fn new(
        omni: Omni,
        runtime: tokio::runtime::Handle,
        sources_ready: SourceReadiness,
        library: LibraryHost,
        data_dir: &Path,
    ) -> Self {
        Self {
            omni,
            runtime,
            sources_ready,
            library,
            fallback_dir: data_dir.join("downloads"),
            semaphore: Arc::new(Semaphore::new(CONCURRENT_DOWNLOADS)),
            state: Arc::new(Mutex::new(DownloadState { tasks: Vec::new(), handles: HashMap::new() })),
        }
    }

    pub(crate) fn directory(&self) -> String {
        resolve_download_dir(&self.fallback_dir).to_string_lossy().into_owned()
    }

    pub(crate) fn tasks(&self) -> Vec<DownloadTask> {
        self.state.lock().tasks.iter().map(|entry| entry.view.clone()).collect()
    }

    pub(crate) fn enqueue(&self, track: LibraryTrack, quality_id: String) -> Result<String, BridgeError> {
        if track.provider.trim().is_empty() || track.online_id.trim().is_empty() {
            return Err(BridgeError::Playback { reason: "仅支持下载在线歌曲".to_owned() });
        }
        let quality = parse_quality(&quality_id);
        let quality_label = quality.id().to_owned();
        let id = format!("{}:{}:{}", track.provider, track.online_id, quality_label);

        {
            let mut state = self.state.lock();
            if let Some(existing) = state.tasks.iter_mut().find(|entry| entry.view.id == id) {
                match existing.view.phase {
                    DownloadPhase::Queued | DownloadPhase::Downloading => return Ok(id),
                    DownloadPhase::Completed if Path::new(&existing.view.saved_path).exists() => return Ok(id),
                    _ => {
                        existing.view.phase = DownloadPhase::Queued;
                        existing.view.error.clear();
                        existing.view.saved_path.clear();
                        existing.track = track.clone();
                    }
                }
            } else {
                let view = DownloadTask {
                    id: id.clone(),
                    title: track.title.clone(),
                    artist: track.artist.clone(),
                    album: track.album.clone(),
                    provider: track.provider.clone(),
                    song_id: track.online_id.clone(),
                    quality: quality_label,
                    phase: DownloadPhase::Queued,
                    saved_path: String::new(),
                    error: String::new(),
                };
                state.tasks.insert(0, StoredTask { view, track: track.clone() });
            }
        }

        self.spawn_worker(id.clone(), track, quality);
        Ok(id)
    }

    pub(crate) fn cancel(&self, id: &str) {
        let mut state = self.state.lock();
        if let Some(handle) = state.handles.remove(id) {
            handle.abort();
        }
        if let Some(entry) = state.tasks.iter_mut().find(|entry| entry.view.id == id)
            && matches!(entry.view.phase, DownloadPhase::Queued | DownloadPhase::Downloading)
        {
            entry.view.phase = DownloadPhase::Cancelled;
            entry.view.error.clear();
        }
    }

    pub(crate) fn retry(&self, id: &str) -> Result<(), BridgeError> {
        let (track, quality) = {
            let mut state = self.state.lock();
            let Some(entry) = state.tasks.iter_mut().find(|entry| entry.view.id == id) else {
                return Err(BridgeError::Playback { reason: "下载任务不存在".to_owned() });
            };
            if matches!(entry.view.phase, DownloadPhase::Queued | DownloadPhase::Downloading) {
                return Ok(());
            }
            entry.view.phase = DownloadPhase::Queued;
            entry.view.error.clear();
            entry.view.saved_path.clear();
            (entry.track.clone(), parse_quality(&entry.view.quality))
        };
        self.spawn_worker(id.to_owned(), track, quality);
        Ok(())
    }

    pub(crate) fn clear_finished(&self) {
        let mut state = self.state.lock();
        state.tasks.retain(|entry| matches!(entry.view.phase, DownloadPhase::Queued | DownloadPhase::Downloading));
    }

    fn spawn_worker(&self, id: String, track: LibraryTrack, quality: AudioQuality) {
        let omni = self.omni.clone();
        let sources_ready = self.sources_ready.clone();
        let library = self.library.clone();
        let fallback_dir = self.fallback_dir.clone();
        let semaphore = Arc::clone(&self.semaphore);
        let state = Arc::clone(&self.state);
        let task_id = id.clone();

        let join = self.runtime.spawn(async move {
            let Ok(_permit) = semaphore.acquire_owned().await else { return };
            set_phase(&state, &task_id, DownloadPhase::Downloading, String::new(), String::new());
            let result = run_download(omni, sources_ready, library, fallback_dir, track, quality).await;
            let mut guard = state.lock();
            guard.handles.remove(&task_id);
            if let Some(entry) = guard.tasks.iter_mut().find(|entry| entry.view.id == task_id) {
                match result {
                    Ok(saved) => {
                        entry.view.phase = DownloadPhase::Completed;
                        entry.view.saved_path = saved.to_string_lossy().into_owned();
                        entry.view.error.clear();
                    }
                    Err(err) => {
                        entry.view.phase = DownloadPhase::Failed;
                        entry.view.error = err;
                    }
                }
            }
        });
        let mut state = self.state.lock();
        if let Some(previous) = state.handles.insert(id, join.abort_handle()) {
            previous.abort();
        }
    }
}

fn set_phase(state: &Mutex<DownloadState>, id: &str, phase: DownloadPhase, saved_path: String, error: String) {
    let mut guard = state.lock();
    if let Some(entry) = guard.tasks.iter_mut().find(|entry| entry.view.id == id) {
        entry.view.phase = phase;
        entry.view.saved_path = saved_path;
        entry.view.error = error;
    }
}

async fn run_download(
    omni: Omni,
    sources_ready: SourceReadiness,
    library: LibraryHost,
    fallback_dir: PathBuf,
    track: LibraryTrack,
    quality: AudioQuality,
) -> Result<PathBuf, String> {
    crate::online::await_sources(sources_ready).await?;
    let core_track = to_core_track(&track);
    tracing::info!(
        provider = %track.provider,
        song_id = %track.online_id,
        title = %track.title,
        ?quality,
        "online track download started"
    );
    let cached_path = omni.fetch_track_audio(&core_track, quality).await.map_err(|err| err.to_string())?;
    let ext = cached_path.extension().and_then(|s| s.to_str()).unwrap_or("mp3");
    let target_dir = resolve_download_dir(&fallback_dir);
    std::fs::create_dir_all(&target_dir).map_err(|err| format!("无法创建下载目录: {err}"))?;
    let dest_path = target_audio_path(&target_dir, &track.artist, &track.title, ext);
    let part_path = dest_path.with_extension(format!("{ext}.part"));
    std::fs::copy(&cached_path, &part_path).map_err(|err| format!("保存音频文件失败: {err}"))?;
    std::fs::rename(&part_path, &dest_path).map_err(|err| {
        let _ = std::fs::remove_file(&part_path);
        format!("写入目标文件失败: {err}")
    })?;

    // Best-effort cover download + tag embedding.
    let cover_bytes = if !track.cover_url.trim().is_empty() {
        match tokio::time::timeout(Duration::from_secs(15), omni.fetch_cover(&track.cover_url, 1024)).await {
            Ok(Ok(path)) => std::fs::read(&path).ok().filter(|b| !b.is_empty()),
            _ => None,
        }
    } else {
        None
    };
    let tag_path = dest_path.clone();
    let tag_title = track.title.clone();
    let tag_artist = track.artist.clone();
    let tag_album = track.album.clone();
    let _ = tokio::task::spawn_blocking(move || {
        embed_metadata(&tag_path, &tag_title, &tag_artist, &tag_album, cover_bytes.as_deref());
    })
    .await;

    // Best-effort .lrc sidecar download for offline lyric rendering.
    let online_id = OnlineId { provider: track.provider.clone(), id: track.online_id.clone() };
    if let Ok(Ok(Some(lyrics))) = tokio::time::timeout(Duration::from_secs(15), omni.lyrics(&online_id)).await {
        let lrc = format_lrc(&lyrics);
        if !lrc.is_empty() {
            let lrc_path = dest_path.with_extension("lrc");
            let _ = std::fs::write(&lrc_path, lrc);
        }
    }

    // Index immediately into local library.db so the song appears in Local Music without a full rescan.
    let index_path = dest_path.clone();
    let index_res = tokio::task::spawn_blocking(move || library.upsert_downloaded_file(&index_path)).await;
    if let Ok(Err(err)) = index_res {
        tracing::warn!(%err, path = %dest_path.display(), "downloaded track saved but library index update failed");
    }
    tracing::info!(path = %dest_path.display(), title = %track.title, "online track download completed");
    Ok(dest_path)
}

fn to_core_track(track: &LibraryTrack) -> Track {
    Track {
        id: track.id,
        path: PathBuf::from(&track.path),
        title: track.title.clone(),
        artist: (!track.artist.is_empty()).then(|| track.artist.clone()),
        album: (!track.album.is_empty()).then(|| track.album.clone()),
        album_artist: None,
        track_no: None,
        disc_no: None,
        duration: track.duration_seconds,
        replay_gain: None,
        online: Some(OnlineId { provider: track.provider.clone(), id: track.online_id.clone() }),
        cover_url: (!track.cover_url.is_empty()).then(|| track.cover_url.clone()),
        online_info: serde_json::from_str(&track.source_metadata).ok(),
    }
}

fn parse_quality(id: &str) -> AudioQuality {
    match id.trim().to_ascii_lowercase().as_str() {
        "standard" => AudioQuality::Standard,
        "high" => AudioQuality::High,
        "lossless" => AudioQuality::Lossless,
        "hires" => AudioQuality::Hires,
        _ => AudioQuality::High,
    }
}

fn resolve_download_dir(fallback: &Path) -> PathBuf {
    let public = PathBuf::from(DEFAULT_DOWNLOAD_FOLDER);
    if std::fs::create_dir_all(&public).is_ok() {
        let probe = public.join(".folia_write_probe");
        if std::fs::write(&probe, b"").is_ok() {
            let _ = std::fs::remove_file(&probe);
            return public;
        }
    }
    fallback.to_path_buf()
}

fn sanitize_filename_part(input: &str) -> String {
    let cleaned: String = input
        .chars()
        .map(|c| match c {
            '/' | '\\' | ':' | '*' | '?' | '"' | '<' | '>' | '|' => '_',
            c if c.is_control() => ' ',
            c => c,
        })
        .collect();
    cleaned.trim().trim_matches('.').to_owned()
}

fn target_audio_path(dir: &Path, artist: &str, title: &str, ext: &str) -> PathBuf {
    let a = sanitize_filename_part(artist);
    let t = sanitize_filename_part(title);
    let stem = match (a.is_empty(), t.is_empty()) {
        (false, false) => format!("{a} - {t}"),
        (true, false) => t,
        (false, true) => a,
        (true, true) => "Folia Track".to_owned(),
    };
    dir.join(format!("{stem}.{ext}"))
}

fn embed_metadata(path: &Path, title: &str, artist: &str, album: &str, cover: Option<&[u8]>) {
    let Ok(mut tagged) = Probe::open(path).and_then(|p| p.read()) else { return };
    let tag_type = tagged.primary_tag_type();
    if tagged.primary_tag_mut().is_none() {
        tagged.insert_tag(Tag::new(tag_type));
    }
    let Some(tag) = tagged.primary_tag_mut() else { return };
    if !title.trim().is_empty() {
        tag.set_title(title.to_owned());
    }
    if !artist.trim().is_empty() {
        tag.set_artist(artist.to_owned());
    }
    if !album.trim().is_empty() {
        tag.set_album(album.to_owned());
    }
    if let Some(bytes) = cover {
        let mime = if bytes.starts_with(&[0x89, 0x50, 0x4E, 0x47]) {
            MimeType::Png
        } else {
            MimeType::Jpeg
        };
        let mut cursor = Cursor::new(bytes);
        if let Ok(mut pic) = Picture::from_reader(&mut cursor) {
            pic.set_pic_type(PictureType::CoverFront);
            let _ = mime;
            tag.remove_picture_type(PictureType::CoverFront);
            tag.push_picture(pic);
        }
    }
    if let Err(err) = tagged.save_to_path(path, WriteOptions::default()) {
        tracing::debug!(%err, path = %path.display(), "skipped embedding metadata on downloaded track");
    }
}

fn format_lrc(lyrics: &Lyrics) -> String {
    let mut out = String::new();
    for line in &lyrics.lines {
        let text = line.text.trim();
        if text.is_empty() {
            continue;
        }
        let stamp = format_lrc_stamp(line.start);
        out.push_str(&stamp);
        out.push_str(text);
        out.push('\n');
        if let Some(tr) = line.translation.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
            out.push_str(&stamp);
            out.push_str(tr);
            out.push('\n');
        }
    }
    out
}

fn format_lrc_stamp(seconds: f64) -> String {
    let total_cs = (seconds.max(0.0) * 100.0).round() as u64;
    let mins = total_cs / 6000;
    let secs = (total_cs % 6000) / 100;
    let cs = total_cs % 100;
    format!("[{mins:02}:{secs:02}.{cs:02}]")
}
