// Background scan of local music folders into the library database under the app data directory.
use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};

use folia_library::{Library, LibraryError, ScanOptions, ScanProgress, ScanReport, ScanStep, has_cover};
use parking_lot::Mutex;

use crate::{BridgeError, CoverImage, LibraryTrack, ScanPhase, ScanSnapshot};

const DEFAULT_MUSIC_FOLDER: &str = "/storage/emulated/0/Music";
const FULL_STORAGE_ROOT: &str = "/storage/emulated/0";

struct LibraryInner {
    library: Library,
    covers: HashMap<i64, bool>,
}

#[derive(Clone)]
pub(crate) struct LibraryHost {
    inner: Arc<Mutex<LibraryInner>>,
    snapshot: Arc<Mutex<ScanSnapshot>>,
    running: Arc<AtomicBool>,
    cancelled: Arc<AtomicBool>,
}

struct ScanGuard {
    running: Arc<AtomicBool>,
    snapshot: Arc<Mutex<ScanSnapshot>>,
}

impl Drop for ScanGuard {
    fn drop(&mut self) {
        self.running.store(false, Ordering::Release);
        let mut snapshot = self.snapshot.lock();
        if snapshot.phase == ScanPhase::Running {
            snapshot.phase = ScanPhase::Failed;
            if snapshot.error.is_empty() {
                snapshot.error = "scan interrupted".to_owned();
            }
            tracing::error!("library scan interrupted");
        }
    }
}

impl LibraryHost {
    pub(crate) fn open(db: &Path) -> Result<Self, BridgeError> {
        let library = Library::open(db).map_err(lib_err)?;
        Ok(Self {
            inner: Arc::new(Mutex::new(LibraryInner { library, covers: HashMap::new() })),
            snapshot: Arc::new(Mutex::new(ScanSnapshot::default())),
            running: Arc::new(AtomicBool::new(false)),
            cancelled: Arc::new(AtomicBool::new(false)),
        })
    }

    pub(crate) fn folder(&self) -> Result<String, BridgeError> {
        let guard = self.inner.lock();
        let folders = guard.library.folders().map_err(lib_err)?;
        match folders.into_iter().next() {
            Some(path) => path_string(&path),
            None => Ok(DEFAULT_MUSIC_FOLDER.to_owned()),
        }
    }

    pub(crate) fn folders(&self) -> Result<Vec<String>, BridgeError> {
        let guard = self.inner.lock();
        let folders = guard.library.folders().map_err(lib_err)?;
        folders.into_iter().map(|path| path_string(&path)).collect()
    }

    pub(crate) fn set_folder(&self, path: &str) -> Result<(), BridgeError> {
        let folder = PathBuf::from(path);
        if path.is_empty() || !folder.is_absolute() {
            tracing::warn!(path, "music folder must be absolute");
            return Err(BridgeError::InvalidDirectory);
        }
        let mut guard = self.inner.lock();
        let existing = guard.library.folders().map_err(lib_err)?;
        for old in existing {
            if old != folder {
                guard.library.remove_folder(&old).map_err(lib_err)?;
            }
        }
        guard.library.add_folder(&folder).map_err(lib_err)?;
        tracing::info!(folder = %folder.display(), "music folder set");
        Ok(())
    }

    pub(crate) fn add_folder(&self, path: &str) -> Result<(), BridgeError> {
        let folder = PathBuf::from(path);
        if path.is_empty() || !folder.is_absolute() {
            tracing::warn!(path, "music folder must be absolute");
            return Err(BridgeError::InvalidDirectory);
        }
        let guard = self.inner.lock();
        guard.library.add_folder(&folder).map_err(lib_err)?;
        tracing::info!(folder = %folder.display(), "music folder added");
        Ok(())
    }

    pub(crate) fn remove_folder(&self, path: &str) -> Result<(), BridgeError> {
        let folder = PathBuf::from(path);
        let mut guard = self.inner.lock();
        guard.library.remove_folder(&folder).map_err(lib_err)?;
        tracing::info!(folder = %folder.display(), "music folder removed");
        Ok(())
    }

    pub(crate) fn upsert_downloaded_file(&self, path: &Path) -> Result<LibraryTrack, BridgeError> {
        let mut guard = self.inner.lock();
        if let Some(parent) = path.parent() {
            let _ = guard.library.add_folder(parent);
        }
        let track = guard.library.upsert_file(path).map_err(lib_err)?;
        let cover = has_cover(&track.path);
        guard.covers.insert(track.id, cover);
        to_track(&guard.covers, track)
    }

    pub(crate) fn start_scan(&self) -> Result<(), BridgeError> {
        self.start_scan_with(false, 30, true)
    }

    pub(crate) fn start_scan_with(
        &self,
        scan_all: bool,
        min_duration_secs: i32,
        magic_scan: bool,
    ) -> Result<(), BridgeError> {
        if self.running.swap(true, Ordering::AcqRel) {
            tracing::info!("library scan already running");
            return Ok(());
        }
        self.cancelled.store(false, Ordering::Release);
        {
            let mut snapshot = self.snapshot.lock();
            *snapshot = ScanSnapshot { phase: ScanPhase::Running, stage: "dirs".to_owned(), ..ScanSnapshot::default() };
        }
        let inner = Arc::clone(&self.inner);
        let snapshot = Arc::clone(&self.snapshot);
        let running = Arc::clone(&self.running);
        let cancelled = Arc::clone(&self.cancelled);
        let min_duration = f64::from(min_duration_secs.max(0));
        let spawned = std::thread::Builder::new().name("folia-scan".into()).spawn(move || {
            let guard = ScanGuard { running, snapshot: Arc::clone(&snapshot) };
            let outcome = scan_folders(&inner, &snapshot, &cancelled, scan_all, min_duration, magic_scan);
            publish(&snapshot, outcome);
            drop(guard);
        });
        if let Err(error) = spawned {
            self.running.store(false, Ordering::Release);
            let mut snapshot = self.snapshot.lock();
            snapshot.phase = ScanPhase::Failed;
            snapshot.error = error.to_string();
            tracing::error!(error = &error as &dyn std::error::Error, "cannot start library scan");
            return Err(BridgeError::Library { reason: error.to_string() });
        }
        tracing::info!(scan_all, min_duration_secs, magic_scan, "library scan started");
        Ok(())
    }

    pub(crate) fn cancel_scan(&self) {
        self.cancelled.store(true, Ordering::Release);
    }

    pub(crate) fn snapshot(&self) -> ScanSnapshot {
        self.snapshot.lock().clone()
    }

    pub(crate) fn tracks(&self) -> Result<Vec<LibraryTrack>, BridgeError> {
        let guard = self.inner.lock();
        let tracks = guard.library.tracks().map_err(lib_err)?;
        tracks.into_iter().map(|track| to_track(&guard.covers, track)).collect()
    }

    pub(crate) fn track(&self, track_id: i64) -> Result<Option<LibraryTrack>, BridgeError> {
        let guard = self.inner.lock();
        let Some(track) = guard.library.track(track_id).map_err(lib_err)? else { return Ok(None) };
        Ok(Some(to_track(&guard.covers, track)?))
    }

    pub(crate) fn rename_track(&self, track_id: i64, new_name: &str) -> Result<LibraryTrack, BridgeError> {
        let mut guard = self.inner.lock();
        let updated = guard.library.rename_track(track_id, new_name).map_err(lib_err)?;
        guard.covers.insert(updated.id, has_cover(&updated.path));
        tracing::info!(track_id, path = %updated.path.display(), "local track renamed");
        to_track(&guard.covers, updated)
    }

    pub(crate) fn cover(&self, track_id: i64, edge: i32) -> Result<Option<CoverImage>, BridgeError> {
        let path = {
            let guard = self.inner.lock();
            guard.library.track(track_id).map_err(lib_err)?.map(|track| track.path)
        };
        let Some(path) = path else {
            tracing::info!(track_id, "cover requested for an unknown track");
            return Ok(None);
        };
        let edge = u32::try_from(edge).unwrap_or(1).max(1);
        let Some(cover) = folia_library::cover_for(&path, edge, edge) else {
            return Ok(None);
        };
        Ok(Some(CoverImage {
            width: i32::try_from(cover.width).unwrap_or(i32::MAX),
            height: i32::try_from(cover.height).unwrap_or(i32::MAX),
            rgba: cover.rgba,
        }))
    }
}

fn scan_folders(
    inner: &Mutex<LibraryInner>,
    snapshot: &Mutex<ScanSnapshot>,
    cancelled: &AtomicBool,
    scan_all: bool,
    min_duration_secs: f64,
    magic_scan: bool,
) -> Result<ScanReport, BridgeError> {
    let mut guard = inner.lock();
    let roots = if scan_all {
        vec![PathBuf::from(FULL_STORAGE_ROOT)]
    } else {
        let saved = guard.library.folders().map_err(lib_err)?;
        if saved.is_empty() {
            guard.library.add_folder(Path::new(DEFAULT_MUSIC_FOLDER)).map_err(lib_err)?;
            tracing::info!(folder = DEFAULT_MUSIC_FOLDER, "using the default music folder");
            vec![PathBuf::from(DEFAULT_MUSIC_FOLDER)]
        } else {
            saved
        }
    };
    let options = ScanOptions { roots, min_duration_secs, magic_scan };
    let report = guard
        .library
        .scan_with_options(&options, cancelled, |progress| note_progress(snapshot, &progress))
        .map_err(lib_err)?;
    if !report.cancelled {
        let tracks = guard.library.tracks().map_err(lib_err)?;
        let mut covers = HashMap::with_capacity(tracks.len());
        for track in &tracks {
            covers.insert(track.id, has_cover(&track.path));
        }
        guard.covers = covers;
    }
    Ok(report)
}

fn note_progress(snapshot: &Mutex<ScanSnapshot>, progress: &ScanProgress) {
    let mut current = snapshot.lock();
    current.current_file = progress.path.display().to_string();
    current.dirs_scanned = as_i32(progress.dirs_scanned);
    current.seen = as_i32(progress.matched_files);
    current.filtered_short = as_i32(progress.filtered_short);
    match progress.step {
        ScanStep::Dir | ScanStep::Found => {
            current.stage = "dirs".to_owned();
        }
        ScanStep::Reading => {
            current.stage = "reading".to_owned();
            current.reading = as_i32(progress.index);
            current.reading_total = progress.total.map(as_i32).unwrap_or(0);
        }
    }
}

fn publish(snapshot: &Mutex<ScanSnapshot>, outcome: Result<ScanReport, BridgeError>) {
    let mut current = snapshot.lock();
    match outcome {
        Ok(report) => {
            current.phase = ScanPhase::Done;
            current.updated = as_i32(report.updated);
            current.removed = as_i32(report.removed);
            current.total = as_i32(report.total);
            current.dirs_scanned = as_i32(report.dirs_scanned);
            current.filtered_short = as_i32(report.filtered_short);
            current.stage = if report.cancelled { "cancelled".to_owned() } else { "done".to_owned() };
            current.error.clear();
            tracing::info!(
                updated = current.updated,
                removed = current.removed,
                total = current.total,
                dirs = current.dirs_scanned,
                filtered_short = current.filtered_short,
                cancelled = report.cancelled,
                "library scan finished"
            );
        }
        Err(error) => {
            current.phase = ScanPhase::Failed;
            current.stage = "failed".to_owned();
            current.error = error.to_string();
        }
    }
}

fn to_track(covers: &HashMap<i64, bool>, track: folia_core::Track) -> Result<LibraryTrack, BridgeError> {
    Ok(LibraryTrack {
        id: track.id,
        title: track.title,
        artist: track.artist.unwrap_or_default(),
        album: track.album.unwrap_or_default(),
        duration_seconds: track.duration,
        path: path_string(&track.path)?,
        has_cover: covers.get(&track.id).copied().unwrap_or(false),
        provider: String::new(),
        online_id: String::new(),
        cover_url: String::new(),
        source_metadata: String::new(),
    })
}

fn path_string(path: &Path) -> Result<String, BridgeError> {
    path.to_str().map(str::to_owned).ok_or_else(|| {
        tracing::error!(path = %path.display(), "library path is not valid UTF-8");
        BridgeError::Library { reason: format!("path is not valid UTF-8: {}", path.display()) }
    })
}

fn lib_err(error: LibraryError) -> BridgeError {
    tracing::error!(error = &error as &dyn std::error::Error, "library request failed");
    BridgeError::Library { reason: error.to_string() }
}

fn as_i32(value: usize) -> i32 {
    i32::try_from(value).unwrap_or(i32::MAX)
}
