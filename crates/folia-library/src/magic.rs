// Fast audio file pre-filtering and 16-byte magic-header detection for local scans.
use std::fs::File;
use std::io::{Read, Seek, SeekFrom};
use std::path::Path;

use crate::is_audio;

// Skip tiny fragments (< 64 KiB) during deep magic scanning to avoid opening cache/icon files.
const MIN_MAGIC_SCAN_BYTES: u64 = 64 * 1024;

// Known non-audio extensions skipped without opening the file on Android FUSE storage.
const NON_AUDIO_EXTENSIONS: &[&str] = &[
    "jpg",
    "jpeg",
    "png",
    "webp",
    "gif",
    "bmp",
    "heic",
    "heif",
    "avif",
    "svg",
    "ico",
    "tif",
    "tiff",
    "raw",
    "dng",
    "mp4",
    "mkv",
    "mov",
    "avi",
    "wmv",
    "flv",
    "webm",
    "3gp",
    "m4v",
    "ts",
    "m2ts",
    "rmvb",
    "vob",
    "zip",
    "rar",
    "7z",
    "tar",
    "gz",
    "bz2",
    "xz",
    "zst",
    "apk",
    "aab",
    "obb",
    "dex",
    "odex",
    "vdex",
    "so",
    "jar",
    "pdf",
    "doc",
    "docx",
    "xls",
    "xlsx",
    "ppt",
    "pptx",
    "txt",
    "md",
    "log",
    "json",
    "xml",
    "yaml",
    "yml",
    "toml",
    "ini",
    "cfg",
    "conf",
    "csv",
    "html",
    "htm",
    "css",
    "js",
    "wasm",
    "db",
    "sqlite",
    "sqlite3",
    "wal",
    "shm",
    "bak",
    "tmp",
    "part",
    "crdownload",
    "lrc",
    "srt",
    "ass",
    "vtt",
    "ttf",
    "otf",
    "woff",
    "woff2",
    "nomedia",
    "bin",
    "dat",
    "img",
    "iso",
    "exe",
    "dll",
];

// System and cache directory names excluded from recursive scans unless explicitly chosen as root.
pub(crate) fn should_skip_dir(path: &Path, depth: usize) -> bool {
    if depth == 0 {
        return false;
    }
    let Some(name) = path.file_name().and_then(|n| n.to_str()) else {
        return false;
    };
    if name.starts_with('.') {
        return true;
    }
    if name.eq_ignore_ascii_case("LOST.DIR") || name.eq_ignore_ascii_case("thumbnails") {
        return true;
    }
    if let Some(parent) = path.parent().and_then(|p| p.file_name()).and_then(|n| n.to_str())
        && parent.eq_ignore_ascii_case("Android")
        && (name.eq_ignore_ascii_case("data") || name.eq_ignore_ascii_case("obb") || name.eq_ignore_ascii_case("media"))
    {
        return true;
    }
    false
}

// Decide whether a file is an audio candidate using either extension mode or tiered magic-byte matching.
pub(crate) fn probe_audio(path: &Path, size: u64, magic_scan: bool) -> bool {
    if !magic_scan {
        return is_audio(path);
    }
    let known_audio_ext = is_audio(path);
    if !known_audio_ext {
        if size < MIN_MAGIC_SCAN_BYTES {
            return false;
        }
        if is_known_non_audio(path) {
            return false;
        }
    }
    if has_audio_magic(path) {
        return true;
    }
    known_audio_ext
}

fn is_known_non_audio(path: &Path) -> bool {
    path.extension()
        .and_then(|ext| ext.to_str())
        .is_some_and(|ext| NON_AUDIO_EXTENSIONS.iter().any(|bad| bad.eq_ignore_ascii_case(ext)))
}

// Read only the leading header bytes to match common audio container magic signatures.
pub(crate) fn has_audio_magic(path: &Path) -> bool {
    let Ok(mut file) = File::open(path) else {
        return false;
    };
    let mut buf = [0u8; 32];
    let Ok(read) = file.read(&mut buf) else {
        return false;
    };
    if read < 4 {
        return false;
    }
    if matches_container_magic(&buf[..read]) {
        return true;
    }
    matches_mp3_frame_sync(&mut file, &buf[..read])
}

fn matches_container_magic(head: &[u8]) -> bool {
    // FLAC: "fLaC"
    if head.starts_with(b"fLaC") {
        return true;
    }
    // ID3v2 tag header (MP3/AAC/FLAC wrapped): "ID3" + valid version bytes
    if head.starts_with(b"ID3") && head.len() >= 6 && head[3] < 0xFF && head[4] < 0xFF {
        return true;
    }
    // OGG / Opus / Vorbis: "OggS"
    if head.starts_with(b"OggS") {
        return true;
    }
    // WAV: "RIFF" .... "WAVE"
    if head.len() >= 12 && head.starts_with(b"RIFF") && &head[8..12] == b"WAVE" {
        return true;
    }
    // AIFF / AIFC: "FORM" .... "AIFF" / "AIFC"
    if head.len() >= 12 && head.starts_with(b"FORM") && (&head[8..12] == b"AIFF" || &head[8..12] == b"AIFC") {
        return true;
    }
    // MP4 / M4A / ALAC audio brands: .... "ftyp" <brand>
    if head.len() >= 12 && &head[4..8] == b"ftyp" {
        let brand = &head[8..12];
        if matches!(brand, b"M4A " | b"M4B " | b"M4P " | b"m4a " | b"mp42" | b"isom" | b"dash" | b"3gp4") {
            return true;
        }
    }
    // Monkey's Audio (APE), WavPack, TTA, CAF, DSD (DSF)
    if head.starts_with(b"MAC ")
        || head.starts_with(b"wvpk")
        || head.starts_with(b"TTA1")
        || head.starts_with(b"caff")
        || head.starts_with(b"DSD ")
    {
        return true;
    }
    // ASF / WMA GUID
    if head.len() >= 8 && head[..8] == [0x30, 0x26, 0xB2, 0x75, 0x8E, 0x66, 0xCF, 0x11] {
        return true;
    }
    false
}

// Validate two consecutive MPEG audio frame syncs to recognize tagless MP3 streams without false positives.
fn matches_mp3_frame_sync(file: &mut File, head: &[u8]) -> bool {
    let Some(frame_len) = mp3_frame_len(head) else {
        return false;
    };
    if file.seek(SeekFrom::Start(frame_len as u64)).is_err() {
        return false;
    }
    let mut next = [0u8; 4];
    if file.read_exact(&mut next).is_err() {
        return false;
    }
    mp3_frame_len(&next).is_some()
}

fn mp3_frame_len(hdr: &[u8]) -> Option<usize> {
    if hdr.len() < 4 || hdr[0] != 0xFF || (hdr[1] & 0xE0) != 0xE0 {
        return None;
    }
    let version = (hdr[1] >> 3) & 0x03;
    let layer = (hdr[1] >> 1) & 0x03;
    let bitrate_idx = (hdr[2] >> 4) & 0x0F;
    let sample_idx = (hdr[2] >> 2) & 0x03;
    let padding = ((hdr[2] >> 1) & 0x01) as usize;
    // Reject reserved version/layer, free/bad bitrate, and reserved sample rate.
    if version == 1 || layer != 1 || bitrate_idx == 0 || bitrate_idx == 15 || sample_idx == 3 {
        return None;
    }
    let bitrate_kbps = match version {
        3 => [0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 0][bitrate_idx as usize],
        _ => [0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160, 0][bitrate_idx as usize],
    };
    let sample_rate = match version {
        3 => [44100, 48000, 32000][sample_idx as usize],
        2 => [22050, 24000, 16000][sample_idx as usize],
        _ => [11025, 12000, 8000][sample_idx as usize],
    };
    let coeff = if version == 3 { 144_000usize } else { 72_000usize };
    let len = (coeff * bitrate_kbps) / sample_rate + padding;
    (len >= 24).then_some(len)
}
