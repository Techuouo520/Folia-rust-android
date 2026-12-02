// Settings persistence: each domain is one versioned TOML file in the config directory.

mod appearance;
mod cache_move;
mod general;
mod playback;
mod sources;
mod storage;

pub use appearance::{
    AppearanceSettings, FontSettings, FontStyle, FrameRate, RowSource, SubtitleContentMode, SubtitleLayout,
    SubtitleSettings, ThemeMode, WallAppearance, WallLook,
};
pub use cache_move::{CacheLease, CacheMigration, CacheMoveResult};
pub use general::{GeneralSettings, HomeTab};
pub use playback::PlaybackSettings;
pub use sources::{CustomSource, SourceMetadata, SourcePlatform, SourceSettings};
pub use storage::StorageSettings;

/// `error: cause: cause` on one line, for showing an error chain in the interface.
pub fn error_chain(err: &dyn std::error::Error) -> String {
    let mut text = err.to_string();
    let mut source = err.source();
    while let Some(cause) = source {
        text.push_str(": ");
        text.push_str(&cause.to_string());
        source = cause.source();
    }
    text
}

use std::fs;
use std::io;
use std::path::{Path, PathBuf};

use serde::de::DeserializeOwned;
use serde::{Deserialize, Serialize};

const VERSION_KEY: &str = "schema_version";

#[derive(Debug, thiserror::Error)]
pub enum StoreError {
    #[error("cannot access {path}")]
    Io {
        path: PathBuf,
        #[source]
        source: io::Error,
    },
    #[error("cannot parse {path}")]
    Parse {
        path: PathBuf,
        #[source]
        source: toml::de::Error,
    },
    #[error("cannot serialize {file}")]
    Serialize {
        file: &'static str,
        #[source]
        source: toml::ser::Error,
    },
    #[error("{file} has schema version {found}, expected {expected}")]
    SchemaVersion { file: &'static str, found: u32, expected: u32 },
}

/// A group of settings stored in its own file; bump `SCHEMA_VERSION` whenever the layout changes.
pub trait Domain: Serialize + DeserializeOwned + Default {
    const FILE: &'static str;
    const SCHEMA_VERSION: u32;
}

#[derive(Deserialize)]
struct Header {
    schema_version: Option<u32>,
}

#[derive(Debug, Clone)]
pub struct Store {
    dir: PathBuf,
}

/// Platform directories of one app name: settings, data such as databases, and caches.
#[derive(Debug, Clone)]
pub struct AppDirs {
    pub config: PathBuf,
    pub data: PathBuf,
    pub cache: PathBuf,
}

impl Store {
    pub fn at(dir: impl Into<PathBuf>) -> Self {
        Self { dir: dir.into() }
    }

    pub fn dir(&self) -> &Path {
        &self.dir
    }

    /// Reads a domain; an unreadable file is logged and replaced by the defaults.
    pub fn load_or_default<T: Domain>(&self) -> T {
        self.load().unwrap_or_else(|err| {
            tracing::warn!(
                file = T::FILE,
                error = &err as &dyn std::error::Error,
                "settings unreadable, using defaults"
            );
            T::default()
        })
    }

    /// Reads a domain, returning its default when the file does not exist yet.
    pub fn load<T: Domain>(&self) -> Result<T, StoreError> {
        let path = self.dir.join(T::FILE);
        let text = match fs::read_to_string(&path) {
            Ok(text) => text,
            Err(err) if err.kind() == io::ErrorKind::NotFound => return Ok(T::default()),
            Err(source) => return Err(StoreError::Io { path, source }),
        };

        let parse_err = |source| StoreError::Parse { path: path.clone(), source };
        let found = toml::from_str::<Header>(&text).map_err(parse_err)?.schema_version.unwrap_or(0);
        if found != T::SCHEMA_VERSION {
            return Err(StoreError::SchemaVersion { file: T::FILE, found, expected: T::SCHEMA_VERSION });
        }
        toml::from_str(&text).map_err(parse_err)
    }

    /// Writes a domain atomically through a temporary file.
    pub fn save<T: Domain>(&self, value: &T) -> Result<(), StoreError> {
        let body = toml::to_string(value).map_err(|source| StoreError::Serialize { file: T::FILE, source })?;
        let text = format!("{VERSION_KEY} = {}\n{body}", T::SCHEMA_VERSION);

        let path = self.dir.join(T::FILE);
        let tmp = path.with_extension("toml.tmp");
        let io_err = |source| StoreError::Io { path: path.clone(), source };
        fs::create_dir_all(&self.dir).map_err(io_err)?;
        fs::write(&tmp, text).map_err(io_err)?;
        fs::rename(&tmp, &path).map_err(io_err)
    }
}
